package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automates Sportzfy (com.blaze.sportzfy) TV UI, 12h ad-gate recovery, overlay dismissal,
 * live football direct playback, and server failover on Uncle's Sony Bravia + Fire TV Stick setup.
 *
 * Implements:
 *  1. Zero-ad 12-hour session unlock via exported PlayerActivity bounce (ported from Mi TV).
 *  2. Fast 350ms countdown ad closer for CustomBrowserActivity (clicking browser_close at <=1s or 11.8s).
 *  3. Physical touch-gesture dispatch (dispatchTap) for clicking Sportzfy tabs and RecyclerView cards
 *     where ACTION_CLICK is ignored by Android TV CardViews.
 *  4. Direct auto-pilot for both targeted matches (e.g. ISL, Premier League) and live football streams.
 *  5. Continuous playback verification and link failover (SP - 1, SP - 2).
 */
public final class SportzfyAutoPilot {

    private static final String TAG = "SportzfyAutoPilot";
    public static final String PKG_SPORTZFY = "com.blaze.sportzfy";
    private static final String ID_PREFIX = PKG_SPORTZFY + ":id/";

    private static final long TICK_INTERVAL_MS = 350L;
    private static final long NAVIGATE_TIMEOUT_MS = 120_000L;
    private static final long UNLOCK_TIMEOUT_MS = 22_000L;
    private static final long UNLOCK_COOLDOWN_MS = 6_000L;
    private static final long PLAYER_STUCK_TIMEOUT_MS = 14_000L;
    private static final long OVERLAY_SCAN_INTERVAL_MS = 1_500L;
    private static final long CONTENT_THROTTLE_IDLE_MS = 1_400L;
    private static final int MAX_AUTO_SWITCHES_PER_PLAYER = 2;

    private static final Pattern COUNTDOWN_DIGIT = Pattern.compile("\\b(\\d+)\\s*s\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLOCK_OR_TIME = Pattern.compile("^\\d{1,2}:\\d{2}(:\\d{2})?(\\s*(AM|PM))?$", Pattern.CASE_INSENSITIVE);

    public interface Listener {
        void onSportzfyPlaying(String matchedCardTitle);
        void onSportzfyFailed(String reason);
    }

    private enum UnlockStage {
        IDLE,
        LAUNCHING_PLAYER,
        BACKING_TO_MAIN,
        RECLICKING_CARD
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile HomeKeyService service;
    private Listener listener;

    // Navigation state
    private volatile boolean navigating = false;
    private volatile boolean autoPlayLiveFootball = false;
    private volatile long navigateDeadlineMs = 0L;
    private String targetHome = "";
    private String targetAway = "";
    private String targetLabel = "";
    private final Set<String> rejectedCardKeys = new HashSet<>();

    // Multi-stage 12h ad gate unlock state (Mi TV engine)
    private UnlockStage unlockStage = UnlockStage.IDLE;
    private long unlockStartedAtMs = 0L;
    private long lastActionAtMs = 0L;
    private long lastBackActionAtMs = 0L;
    private long lastUnlockFinishedAtMs = 0L;
    private int consecutiveUnlockFailures = 0;
    private boolean sawBrowserDuringUnlock = false;
    private long playerFirstSeenDuringUnlockMs = 0L;
    private long backingStartedAtMs = 0L;
    private int backAttemptsDuringUnlock = 0;
    private long reclickReadyAtMs = 0L;

    // CustomBrowser countdown tracking
    private long customBrowserFirstSeenMs = 0L;
    private boolean sawCountdownDigits = false;

    // Player screen tracking
    private long playerEnteredAtMs = 0L;
    private long lastLinkSwitchAtMs = 0L;
    private int currentLinkIndex = 0;
    private int autoLinkSwitchCount = 0;
    private long lastIdleContentStepAtMs = 0L;
    private long lastOverlayScanAtMs = 0L;
    private long mainListFirstSeenAtMs = 0L;
    private int scrollAttempts = 0;
    private boolean refreshedOnce = false;
    private boolean reportedPlaying = false;
    private String lastClickedCardTitle = "";

    // Saved card tokens & bounds for auto-reclick after unlock
    private final List<String> pendingCardTokens = new ArrayList<>();
    private final Rect pendingCardBounds = new Rect();
    private long pendingCardSavedAtMs = 0L;
    private final List<String> activeUnlockTokens = new ArrayList<>();
    private final Rect activeUnlockBounds = new Rect();

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            HomeKeyService svc = service;
            if (svc == null) return;

            String pkg = HomeKeyService.sCurrentPackage;
            try {
                AccessibilityNodeInfo winRoot = svc.getRootInActiveWindow();
                if (winRoot != null) {
                    if (winRoot.getPackageName() != null) {
                        pkg = winRoot.getPackageName().toString();
                    }
                    winRoot.recycle();
                }
            } catch (Throwable ignored) {}

            if (PKG_SPORTZFY.equals(pkg)) {
                try {
                    stepSportzfy(svc);
                } catch (Throwable t) {
                    Log.w(TAG, "Tick error: " + t.getMessage());
                }
            }

            long now = System.currentTimeMillis();
            if (unlockStage != UnlockStage.IDLE && (now - unlockStartedAtMs) >= UNLOCK_TIMEOUT_MS) {
                Log.w(TAG, "Unlock flow timed out in stage=" + unlockStage + "; resetting to IDLE");
                resetUnlockState(false);
            }

            if (navigating && now < navigateDeadlineMs) {
                handler.postDelayed(this, TICK_INTERVAL_MS);
            } else if (navigating) {
                navigating = false;
                autoPlayLiveFootball = false;
                notifyFailure("timeout_waiting_for_playback");
            } else if (shouldKeepPolling(pkg, now)) {
                handler.postDelayed(this, TICK_INTERVAL_MS);
            }
        }
    };

    public void attach(HomeKeyService service, Listener listener) {
        this.service = service;
        this.listener = listener;
    }

    public void detach() {
        handler.removeCallbacks(tickRunnable);
        this.service = null;
        this.unlockStage = UnlockStage.IDLE;
        this.navigating = false;
        this.autoPlayLiveFootball = false;
    }

    public synchronized void startNavigation(String homeTeam, String awayTeam, String fullTitle) {
        this.targetHome = homeTeam != null ? homeTeam.trim() : "";
        this.targetAway = awayTeam != null ? awayTeam.trim() : "";
        this.targetLabel = fullTitle != null ? fullTitle.trim() : "";
        this.autoPlayLiveFootball = false;
        this.navigating = true;
        this.navigateDeadlineMs = System.currentTimeMillis() + NAVIGATE_TIMEOUT_MS;
        this.lastActionAtMs = 0L;
        this.mainListFirstSeenAtMs = 0L;
        this.customBrowserFirstSeenMs = 0L;
        this.playerEnteredAtMs = 0L;
        this.lastLinkSwitchAtMs = 0L;
        this.currentLinkIndex = 0;
        this.autoLinkSwitchCount = 0;
        this.scrollAttempts = 0;
        this.refreshedOnce = false;
        this.reportedPlaying = false;
        this.lastClickedCardTitle = "";

        handler.removeCallbacks(tickRunnable);
        handler.postDelayed(tickRunnable, 400L);
        Log.i(TAG, "SportzfyAutoPilot started for target: [" + this.targetLabel + "]");
    }

    /**
     * Directs Sportzfy straight into live football stream without stopping at the card list.
     */
    public synchronized void startAutoPlayLiveFootball() {
        this.targetHome = "";
        this.targetAway = "";
        this.targetLabel = "LIVE_FOOTBALL_AUTOPLAY";
        this.autoPlayLiveFootball = true;
        this.navigating = true;
        this.navigateDeadlineMs = System.currentTimeMillis() + NAVIGATE_TIMEOUT_MS;
        this.lastActionAtMs = 0L;
        this.mainListFirstSeenAtMs = 0L;
        this.customBrowserFirstSeenMs = 0L;
        this.playerEnteredAtMs = 0L;
        this.lastLinkSwitchAtMs = 0L;
        this.currentLinkIndex = 0;
        this.autoLinkSwitchCount = 0;
        this.scrollAttempts = 0;
        this.refreshedOnce = false;
        this.reportedPlaying = false;
        this.lastClickedCardTitle = "";

        handler.removeCallbacks(tickRunnable);
        handler.postDelayed(tickRunnable, 400L);
        Log.i(TAG, "SportzfyAutoPilot started in autoPlayLiveFootball mode (direct live match streaming)");
    }

    public synchronized void startBrowseFootball() {
        startAutoPlayLiveFootball();
    }

    public synchronized void stopNavigation() {
        navigating = false;
        autoPlayLiveFootball = false;
        handler.removeCallbacks(tickRunnable);
    }

    public synchronized void markCardRejected(String cardKey) {
        if (cardKey != null && !cardKey.isEmpty()) {
            rejectedCardKeys.add(cardKey.toLowerCase(Locale.ROOT));
        }
    }

    public synchronized void clearRejectedCards() {
        rejectedCardKeys.clear();
    }

    public boolean isNavigating() {
        return navigating && System.currentTimeMillis() < navigateDeadlineMs;
    }

    public void onAccessibilityActivityOrContent(HomeKeyService svc, boolean isWindowStateChanged) {
        if (svc == null) return;
        this.service = svc;
        if (!SmartMatchDirector.isUncleTvDevice()) return;
        if (isWindowStateChanged || navigating) {
            handler.removeCallbacks(tickRunnable);
            handler.post(tickRunnable);
        }
    }

    public void onAccessibilityEvent(HomeKeyService svc, AccessibilityEvent event) {
        if (svc == null || event == null) return;
        this.service = svc;

        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();

        if (PKG_SPORTZFY.equals(pkg)) {
            long now = System.currentTimeMillis();
            int type = event.getEventType();

            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && unlockStage == UnlockStage.IDLE
                    && customBrowserFirstSeenMs == 0L
                    && (now - lastIdleContentStepAtMs) < CONTENT_THROTTLE_IDLE_MS) {
                return;
            }
            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                lastIdleContentStepAtMs = now;
            }

            try {
                stepSportzfy(svc);
            } catch (Throwable t) {
                Log.w(TAG, "onAccessibilityEvent error: " + t.getMessage());
            }

            if (shouldKeepPolling(pkg, System.currentTimeMillis())) {
                handler.removeCallbacks(tickRunnable);
                handler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
            }
        }
    }

    private boolean shouldKeepPolling(String pkg, long now) {
        if (unlockStage != UnlockStage.IDLE && (now - unlockStartedAtMs) < UNLOCK_TIMEOUT_MS) {
            return true;
        }
        if (PKG_SPORTZFY.equals(pkg) && customBrowserFirstSeenMs > 0L) {
            return true;
        }
        if (navigating && now < navigateDeadlineMs) {
            return true;
        }
        return false;
    }

    private synchronized void stepSportzfy(HomeKeyService svc) {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return;
        try {
            if (root.getPackageName() != null && !PKG_SPORTZFY.equals(root.getPackageName().toString())) {
                return;
            }
            long now = System.currentTimeMillis();

            // 1. Timeout safety check
            if (unlockStage != UnlockStage.IDLE && (now - unlockStartedAtMs) >= UNLOCK_TIMEOUT_MS) {
                Log.w(TAG, "Unlock timeout exceeded; resetting");
                resetUnlockState(false);
            }

            // 2. CustomBrowserActivity ad countdown overlay (dismisses at <=1s or 11.8s)
            if (handleCustomBrowser(svc, root, now)) {
                playerEnteredAtMs = 0L;
                return;
            }
            customBrowserFirstSeenMs = 0L;
            sawCountdownDigits = false;

            // 3. SupportActivity 12h ad gate ("Support the App" / "WATCH AD NOW")
            // Unlocks session cleanly via PlayerActivity without forcing user to watch ads!
            if (handleSupportActivity(svc, root, now)) {
                playerEnteredAtMs = 0L;
                return;
            }

            // 4. PlayerActivity (playback verification / server link failover)
            if (findFirstById(root, "player_view") != null || findFirstById(root, "link_recycler_view") != null) {
                handlePlayerActivity(svc, root, now);
                return;
            }
            playerEnteredAtMs = 0L;
            lastLinkSwitchAtMs = 0L;
            currentLinkIndex = 0;
            autoLinkSwitchCount = 0;

            // 5. Dismiss generic dialog overlays ("Later", "No thanks", "Skip", "Close", "X")
            if (handleOverlayDialogs(svc, root, now)) {
                return;
            }

            // 6. MainActivity handling: tab selection + card clicking
            boolean onMain = findFirstById(root, "event_type_rv") != null
                    || findFirstById(root, "recycler_view") != null;
            if (!onMain) return;

            if (unlockStage == UnlockStage.BACKING_TO_MAIN) {
                unlockStage = UnlockStage.RECLICKING_CARD;
                reclickReadyAtMs = now + 350L;
                return;
            }
            if (unlockStage == UnlockStage.RECLICKING_CARD) {
                if (now >= reclickReadyAtMs) {
                    handleMainReclick(svc, root, now);
                }
                return;
            }
            if (unlockStage == UnlockStage.LAUNCHING_PLAYER && (now - unlockStartedAtMs) > 6_000L) {
                resetUnlockState(false);
            }

            // If Auto-Pilot is navigating, drive Football selection + card clicking
            if (navigating) {
                handleMainMatchList(svc, root, now);
            }
        } finally {
            root.recycle();
        }
    }

    private boolean handleSupportActivity(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        AccessibilityNodeInfo watchBtn = findFirstById(root, "btnClickHere");
        AccessibilityNodeInfo supportCard = findFirstById(root, "support_card");
        if (watchBtn == null && supportCard == null) return false;

        if (unlockStage == UnlockStage.BACKING_TO_MAIN || unlockStage == UnlockStage.RECLICKING_CARD) {
            if (now - lastBackActionAtMs >= 650L) {
                AccessibilityNodeInfo closeBtn = findFirstById(root, "btnClose");
                if (closeBtn != null && clickOrTapNode(svc, closeBtn)) {
                    lastBackActionAtMs = now;
                    Log.i(TAG, "Closed SupportActivity via btnClose on way back to MainActivity");
                } else {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    lastBackActionAtMs = now;
                    Log.i(TAG, "Pressed BACK to dismiss SupportActivity");
                }
            }
            return true;
        }

        if (unlockStage == UnlockStage.LAUNCHING_PLAYER) {
            if ((now - unlockStartedAtMs) >= 3_500L && (now - lastActionAtMs) >= 2_000L) {
                launchExportedPlayerActivity(svc);
                lastActionAtMs = now;
            }
            return true;
        }

        // unlockStage == IDLE
        if ((now - lastUnlockFinishedAtMs) < UNLOCK_COOLDOWN_MS || (now - lastActionAtMs) < 1_800L) {
            return true;
        }

        // 12-hour session unlock via exported PlayerActivity bounce
        if (consecutiveUnlockFailures < 2) {
            activeUnlockTokens.clear();
            activeUnlockBounds.setEmpty();
            if ((now - pendingCardSavedAtMs) < 120_000L) {
                activeUnlockTokens.addAll(pendingCardTokens);
                activeUnlockBounds.set(pendingCardBounds);
            }
            unlockStage = UnlockStage.LAUNCHING_PLAYER;
            unlockStartedAtMs = now;
            sawBrowserDuringUnlock = false;
            playerFirstSeenDuringUnlockMs = 0L;
            backingStartedAtMs = 0L;
            backAttemptsDuringUnlock = 0;

            if (launchExportedPlayerActivity(svc)) {
                lastActionAtMs = now;
                Log.i(TAG, "SupportActivity detected -> unlocking 12h session via PlayerActivity bounce");
                return true;
            }
            resetUnlockState(false);
        }

        // Fallback: tap WATCH AD NOW
        if (watchBtn != null && clickOrTapNode(svc, watchBtn)) {
            lastActionAtMs = now;
            Log.i(TAG, "SupportActivity fallback -> clicked WATCH AD NOW");
        }
        return true;
    }

    private boolean launchExportedPlayerActivity(Context ctx) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(PKG_SPORTZFY, PKG_SPORTZFY + ".activities.PlayerActivity"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed launching PlayerActivity: " + e.getMessage());
            return false;
        }
    }

    private boolean handleCustomBrowser(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        AccessibilityNodeInfo closeBtn = findFirstById(root, "browser_close");
        AccessibilityNodeInfo toolbar = findFirstById(root, "browser_toolbar");
        if (closeBtn == null && toolbar == null) return false;

        if (customBrowserFirstSeenMs == 0L) {
            customBrowserFirstSeenMs = now;
            sawCountdownDigits = false;
            Log.i(TAG, "CustomBrowserActivity ad detected; monitoring closing countdown...");
        }
        if (unlockStage == UnlockStage.LAUNCHING_PLAYER) {
            sawBrowserDuringUnlock = true;
        }

        AccessibilityNodeInfo pill = findFirstById(root, "browser_closing_pill");
        String pillText = readNodeText(pill);
        int remainingSec = parseCountdownSeconds(pillText);
        if (remainingSec >= 2) {
            sawCountdownDigits = true;
            navigateDeadlineMs = Math.max(navigateDeadlineMs, now + 30_000L);
            return true;
        }

        long elapsed = now - customBrowserFirstSeenMs;
        boolean readyToClose = (!sawCountdownDigits && elapsed >= 350L)
                || (sawCountdownDigits && (remainingSec <= 1 || elapsed >= 11_800L))
                || elapsed >= 14_000L;

        if (readyToClose && closeBtn != null && (now - lastActionAtMs) >= 1_000L) {
            if (clickOrTapNode(svc, closeBtn)) {
                lastActionAtMs = now;
                Log.i(TAG, "Closed CustomBrowserActivity via browser_close (pill='" + pillText
                        + "', elapsed=" + elapsed + "ms)");
            }
        }
        return true;
    }

    static int parseCountdownSeconds(String pillText) {
        if (pillText == null || pillText.trim().isEmpty()) return -1;
        String lower = pillText.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("closing...") || lower.endsWith("...")) return 0;
        Matcher m = COUNTDOWN_DIGIT.matcher(lower);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private void handlePlayerActivity(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        if (unlockStage == UnlockStage.LAUNCHING_PLAYER) {
            if (playerFirstSeenDuringUnlockMs == 0L) {
                playerFirstSeenDuringUnlockMs = now;
            }
            AccessibilityNodeInfo linkRv = findFirstById(root, "link_recycler_view");
            int chipCount = linkRv != null ? linkRv.getChildCount() : 0;
            if (chipCount > 0) {
                resetUnlockState(true);
                return;
            }
            long waitInPlayer = now - playerFirstSeenDuringUnlockMs;
            if (sawBrowserDuringUnlock || waitInPlayer >= 1_800L) {
                unlockStage = UnlockStage.BACKING_TO_MAIN;
                backingStartedAtMs = now;
                backAttemptsDuringUnlock = 1;
                lastBackActionAtMs = now;
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                Log.i(TAG, "PlayerActivity 12h bounce complete -> backing to MainActivity to select stream");
            }
            return;
        }

        if (unlockStage == UnlockStage.BACKING_TO_MAIN) {
            if ((now - lastBackActionAtMs) >= 650L) {
                if (backAttemptsDuringUnlock < 4) {
                    backAttemptsDuringUnlock++;
                    lastBackActionAtMs = now;
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    Log.i(TAG, "Backing out of empty PlayerActivity (attempt " + backAttemptsDuringUnlock + ")");
                } else {
                    resetUnlockState(false);
                }
            }
            return;
        }

        // Live playback monitoring & failover
        if (playerEnteredAtMs == 0L) {
            playerEnteredAtMs = now;
            lastLinkSwitchAtMs = now;
            Log.i(TAG, "Entered Sportzfy PlayerActivity");
        }

        AccessibilityNodeInfo titleNode = findFirstById(root, "title_text");
        String title = titleNode != null && titleNode.getText() != null
                ? titleNode.getText().toString().trim() : lastClickedCardTitle;

        AccessibilityNodeInfo errorNode = findFirstById(root, "exo_error_message");
        boolean hasExoError = errorNode != null && errorNode.isVisibleToUser()
                && !readNodeText(errorNode).isEmpty();

        String statusText = readNodeText(findFirstById(root, "tvStatus")).toLowerCase(Locale.ROOT);
        boolean hasStatusError = statusText.contains("fail") || statusText.contains("error")
                || statusText.contains("offline") || statusText.contains("not available");

        boolean audioActive = false;
        AudioManager am = (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            audioActive = am.isMusicActive();
        }
        String posText = readNodeText(findFirstById(root, "exo_position"));
        boolean posAdvancing = !posText.isEmpty()
                && !"00:00".equals(posText) && !"0:00".equals(posText) && !"00:00:00".equals(posText);
        AccessibilityNodeInfo shutter = findFirstById(root, "exo_shutter");
        boolean shutterGone = shutter != null && !shutter.isVisibleToUser();

        boolean mediaActive = audioActive || posAdvancing || shutterGone;
        if (mediaActive && !hasExoError && !hasStatusError && (now - playerEnteredAtMs >= 2500L)) {
            if (navigating && !reportedPlaying) {
                reportedPlaying = true;
                navigating = false;
                autoPlayLiveFootball = false;
                Log.i(TAG, "Verified live Sportzfy stream playback: " + title
                        + " (audio=" + audioActive + ", pos=" + posText + ")");
                if (listener != null) listener.onSportzfyPlaying(title);
            }
            return;
        }

        // Server link failover
        AccessibilityNodeInfo linkRv = findFirstById(root, "link_recycler_view");
        int chipCount = linkRv != null ? linkRv.getChildCount() : 0;
        boolean stalled = (now - lastLinkSwitchAtMs) >= PLAYER_STUCK_TIMEOUT_MS;

        if (chipCount == 0 && (now - playerEnteredAtMs) >= 10_000L) {
            navigating = false;
            autoPlayLiveFootball = false;
            notifyFailure("no_links_available:" + title);
            return;
        }

        if ((hasExoError || hasStatusError || stalled) && chipCount > 1
                && autoLinkSwitchCount < MAX_AUTO_SWITCHES_PER_PLAYER && (now - lastActionAtMs) >= 3_500L) {
            AccessibilityNodeInfo chosen = null;
            int chosenIdx = -1;
            for (int offset = 1; offset < chipCount; offset++) {
                int idx = (currentLinkIndex + offset) % chipCount;
                AccessibilityNodeInfo candidate = linkRv.getChild(idx);
                if (candidate == null || !candidate.isVisibleToUser() || !candidate.isEnabled()) continue;
                String chipTxt = collectSubtreeText(candidate).toLowerCase(Locale.ROOT);
                if (isQualityOnlyChip(chipTxt)) continue;
                chosen = candidate;
                chosenIdx = idx;
                break;
            }
            if (chosen != null && clickOrTapNode(svc, chosen)) {
                currentLinkIndex = chosenIdx;
                lastLinkSwitchAtMs = now;
                lastActionAtMs = now;
                autoLinkSwitchCount++;
                Log.i(TAG, "Stream server failover -> clicked link chip index " + chosenIdx);
            }
        } else if (chipCount > 0 && autoLinkSwitchCount >= MAX_AUTO_SWITCHES_PER_PLAYER && stalled) {
            navigating = false;
            autoPlayLiveFootball = false;
            notifyFailure("all_server_links_failed:" + title);
        }
    }

    private void handleMainReclick(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        AccessibilityNodeInfo target = findBestMatchingCard(root, activeUnlockTokens);
        boolean clicked = false;
        if (target != null) {
            clicked = clickOrTapNode(svc, target);
            Log.i(TAG, "Auto-reclicking matched card (" + activeUnlockTokens + ") -> clicked=" + clicked);
        } else if (!activeUnlockBounds.isEmpty() && activeUnlockBounds.width() >= 40 && activeUnlockBounds.height() >= 40) {
            clicked = svc.dispatchTap(activeUnlockBounds.centerX(), activeUnlockBounds.centerY());
            Log.i(TAG, "Auto-reclicking saved coordinates (" + activeUnlockBounds.centerX() + ","
                    + activeUnlockBounds.centerY() + ") -> clicked=" + clicked);
        }
        resetUnlockState(true);
        lastActionAtMs = now;
    }

    private void handleMainMatchList(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        if (now - lastActionAtMs < 900L) return;
        if (mainListFirstSeenAtMs == 0L) {
            mainListFirstSeenAtMs = now;
        }

        AccessibilityNodeInfo eventTypeRv = findFirstById(root, "event_type_rv");
        if (eventTypeRv == null) {
            AccessibilityNodeInfo navHome = findFirstById(root, "tv_nav_home");
            if (navHome != null && clickOrTapNode(svc, navHome)) {
                lastActionAtMs = now;
                Log.i(TAG, "Clicked tv_nav_home");
            }
            return;
        }

        // Wait up to 5s for Sportzfy's initial feed load
        if (eventTypeRv.getChildCount() == 0 && (now - mainListFirstSeenAtMs) < 5_000L) {
            return;
        }

        // 1. Ensure Sport category index 2 (Football) is selected using touch tap
        if (eventTypeRv.getChildCount() >= 3) {
            AccessibilityNodeInfo footballTab = eventTypeRv.getChild(2);
            if (footballTab != null && !isSelectedInSubtree(footballTab)) {
                AccessibilityNodeInfo card = findFirstById(footballTab, "card");
                if (clickOrTapNode(svc, card != null ? card : footballTab)) {
                    lastActionAtMs = now;
                    scrollAttempts = 0;
                    Log.i(TAG, "Selected Football sport tab (index 2) via touch tap");
                    return;
                }
            }
        }

        // 2. Ensure filter is not stuck on "Recent"
        AccessibilityNodeInfo chipRecent = findFirstById(root, "chipRecent");
        AccessibilityNodeInfo chipAll = findFirstById(root, "chipAll");
        AccessibilityNodeInfo chipLive = findFirstById(root, "chipLive");

        boolean recentSelected = chipRecent != null && chipRecent.isVisibleToUser()
                && (chipRecent.isChecked() || chipRecent.isSelected());
        if (recentSelected && chipAll != null && chipAll.isVisibleToUser()) {
            if (clickOrTapNode(svc, chipAll)) {
                lastActionAtMs = now;
                Log.i(TAG, "Switched filter from Recent -> All");
                return;
            }
        }

        // 3. Inspect cards inside recycler_view
        AccessibilityNodeInfo recyclerView = findFirstById(root, "recycler_view");
        if (recyclerView == null) return;

        if (recyclerView.getChildCount() == 0 && (now - mainListFirstSeenAtMs) < 5_000L) {
            return;
        }

        AccessibilityNodeInfo bestCard = null;
        int bestScore = Integer.MIN_VALUE;
        String bestTitle = "";
        boolean hasSpecificTarget = !targetHome.isEmpty() || !targetAway.isEmpty();

        int count = recyclerView.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo card = recyclerView.getChild(i);
            if (card == null) continue;

            String details = readNodeText(findFirstById(card, "event_details"));
            String teamA = readNodeText(findFirstById(card, "teamAName"));
            String teamB = readNodeText(findFirstById(card, "teamBName"));
            String matchTitle = (teamA + " vs " + teamB).trim();
            if (teamA.isEmpty() && teamB.isEmpty()) continue;

            AccessibilityNodeInfo liveTextNode = findFirstById(card, "liveText");
            AccessibilityNodeInfo liveContainer = findFirstById(card, "live_container");
            boolean isCardLive = (liveTextNode != null && liveTextNode.isVisibleToUser())
                    || (liveContainer != null && liveContainer.isVisibleToUser());

            boolean matchesTarget = matchesTargetTeams(teamA + " " + teamB + " " + details);

            if (hasSpecificTarget && !matchesTarget) {
                continue;
            }
            if (!hasSpecificTarget && !isCardLive && !autoPlayLiveFootball) {
                continue;
            }
            if (rejectedCardKeys.contains(matchTitle.toLowerCase(Locale.ROOT))) {
                continue;
            }

            int score = 0;
            String combined = details + " " + matchTitle;
            boolean isIsl = FootballScheduleService.isIslText(combined);
            boolean isILeague = FootballScheduleService.isILeagueText(combined);
            boolean isIndia = FootballScheduleService.isIndiaTeam(teamA) || FootballScheduleService.isIndiaTeam(teamB);

            if (isIsl && (isCardLive || matchesTarget)) score += 30_000;
            else if (isILeague && (isCardLive || matchesTarget)) score += 25_000;
            else if (isIndia && (isCardLive || matchesTarget)) score += 20_000;
            if (matchesTarget) score += 20_000;
            if (isCardLive) score += 10_000;

            if (isIsl) score += 3_000;
            else if (isILeague) score += 2_500;
            else if (isIndia) score += 2_000;
            else score += 1_000;

            if (score > bestScore) {
                bestScore = score;
                bestCard = card;
                bestTitle = matchTitle;
            }
        }

        // CRITICAL: Click card via clickOrTapNode (dispatches touch tap at card center)
        if (bestCard != null && clickOrTapNode(svc, bestCard)) {
            lastClickedCardTitle = bestTitle;
            lastActionAtMs = now;
            playerEnteredAtMs = 0L;
            currentLinkIndex = 0;
            Log.i(TAG, "Directing stream: Clicked Football card [" + bestTitle + "] score=" + bestScore);
            return;
        }

        // If target wasn't found, try Live chip if Live count > 0
        if (chipLive != null && chipLive.isVisibleToUser() && !chipLive.isChecked() && !chipLive.isSelected()) {
            String txt = chipLive.getText() != null ? chipLive.getText().toString() : "";
            if (!txt.contains("(0)") && clickOrTapNode(svc, chipLive)) {
                lastActionAtMs = now;
                Log.i(TAG, "Selected Football Live filter chip: " + txt);
                return;
            }
        }

        // Scroll once if target hasn't appeared yet
        if (scrollAttempts < 2 && recyclerView.isScrollable()) {
            scrollAttempts++;
            recyclerView.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            lastActionAtMs = now;
            return;
        }

        // Refresh feed once after waiting
        if (!refreshedOnce && (now - mainListFirstSeenAtMs) >= 5_000L && (now - lastActionAtMs) >= 3_500L) {
            refreshedOnce = true;
            scrollAttempts = 0;
            AccessibilityNodeInfo refreshBtn = findFirstById(root, "refresh");
            if (refreshBtn != null && clickOrTapNode(svc, refreshBtn)) {
                lastActionAtMs = now + 1500L;
                Log.i(TAG, "Refreshed Sportzfy feed looking for live match");
                return;
            }
        }

        if (hasSpecificTarget && refreshedOnce && scrollAttempts >= 2 && (now - mainListFirstSeenAtMs) >= 14_000L) {
            navigating = false;
            autoPlayLiveFootball = false;
            notifyFailure("target_match_not_found:" + targetLabel);
        } else if (!hasSpecificTarget && refreshedOnce && (now - mainListFirstSeenAtMs) >= 12_000L) {
            navigating = false;
            autoPlayLiveFootball = false;
            notifyFailure("no_live_football_matches_in_sportzfy");
        }
    }

    private boolean matchesTargetTeams(String cardText) {
        if (cardText == null) return false;
        String lower = cardText.toLowerCase(Locale.ROOT);
        boolean hasHome = !targetHome.isEmpty() && containsTeamToken(lower, targetHome);
        boolean hasAway = !targetAway.isEmpty() && containsTeamToken(lower, targetAway);
        if (!targetHome.isEmpty() && !targetAway.isEmpty()) {
            return hasHome && hasAway;
        }
        return hasHome || hasAway;
    }

    private static boolean containsTeamToken(String haystackLower, String team) {
        String clean = team.toLowerCase(Locale.ROOT)
                .replace("fc", "").replace("sc", "").replace("af", "").trim();
        if (clean.length() < 3) return false;
        if (haystackLower.contains(clean)) return true;
        String[] parts = clean.split("\\s+");
        for (String p : parts) {
            if (p.length() >= 4 && haystackLower.contains(p)) return true;
        }
        return false;
    }

    private void resetUnlockState(boolean succeeded) {
        unlockStage = UnlockStage.IDLE;
        unlockStartedAtMs = 0L;
        sawBrowserDuringUnlock = false;
        playerFirstSeenDuringUnlockMs = 0L;
        backingStartedAtMs = 0L;
        backAttemptsDuringUnlock = 0;
        reclickReadyAtMs = 0L;
        activeUnlockTokens.clear();
        activeUnlockBounds.setEmpty();
        lastUnlockFinishedAtMs = System.currentTimeMillis();
        consecutiveUnlockFailures = succeeded ? 0 : (consecutiveUnlockFailures + 1);
    }

    private boolean handleOverlayDialogs(HomeKeyService svc, AccessibilityNodeInfo root, long now) {
        if ((now - lastActionAtMs) < 1_500L || (now - lastOverlayScanAtMs) < OVERLAY_SCAN_INTERVAL_MS) {
            return false;
        }
        lastOverlayScanAtMs = now;
        for (String id : new String[]{"exo_ad_skip", "btn_close", "close_btn", "iv_close", "skip_btn"}) {
            AccessibilityNodeInfo node = findFirstById(root, id);
            if (node != null && node.isVisibleToUser() && node.isEnabled() && clickOrTapNode(svc, node)) {
                lastActionAtMs = now;
                Log.i(TAG, "Dismissed overlay control id=" + id);
                return true;
            }
        }
        return clickExactButton(svc, root, now, "Later", "LATER", "No thanks", "NO THANKS", "Not now", "Skip", "SKIP", "Skip Ad", "Close Ad");
    }

    private AccessibilityNodeInfo findBestMatchingCard(AccessibilityNodeInfo root, List<String> wantTokens) {
        if (root == null || wantTokens == null || wantTokens.isEmpty()) return null;

        List<AccessibilityNodeInfo> candidates = new ArrayList<>();
        AccessibilityNodeInfo recycler = findFirstById(root, "recycler_view");
        if (recycler != null && recycler.getChildCount() > 0) {
            for (int i = 0; i < recycler.getChildCount(); i++) {
                AccessibilityNodeInfo child = recycler.getChild(i);
                if (child != null) candidates.add(child);
            }
        }

        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        for (AccessibilityNodeInfo card : candidates) {
            List<String> cardTokens = new ArrayList<>();
            collectCardTokens(card, cardTokens);
            if (cardTokens.isEmpty()) continue;

            int score = 0;
            for (String want : wantTokens) {
                String wantLower = want.toLowerCase(Locale.ROOT);
                for (String got : cardTokens) {
                    String gotLower = got.toLowerCase(Locale.ROOT);
                    if (gotLower.equals(wantLower)) {
                        score += 10;
                    } else if (gotLower.contains(wantLower) || wantLower.contains(gotLower)) {
                        score += 5;
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = card;
            }
        }
        return bestScore >= 5 ? best : null;
    }

    private static void collectCardTokens(AccessibilityNodeInfo node, List<String> out) {
        if (node == null || out.size() >= 12) return;
        CharSequence txtCs = node.getText();
        CharSequence descCs = node.getContentDescription();
        addTokenIfUseful(txtCs, out);
        addTokenIfUseful(descCs, out);
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            collectCardTokens(node.getChild(i), out);
        }
    }

    private static void addTokenIfUseful(CharSequence cs, List<String> out) {
        if (cs == null) return;
        String s = cs.toString().trim();
        if (s.isEmpty() || s.length() < 2) return;
        String lower = s.toLowerCase(Locale.ROOT);
        if ("vs".equals(lower) || "live".equals(lower) || "upcoming".equals(lower)) return;
        if (CLOCK_OR_TIME.matcher(s).matches()) return;
        if (!out.contains(s)) out.add(s);
    }

    static boolean isQualityOnlyChip(String text) {
        if (text == null || text.isEmpty()) return false;
        String trimmed = text.trim().toLowerCase(Locale.ROOT);
        return "low".equals(trimmed) || "high".equals(trimmed) || "medium".equals(trimmed)
                || "auto".equals(trimmed) || "sd".equals(trimmed) || "hd".equals(trimmed)
                || "fhd".equals(trimmed) || "360p".equals(trimmed) || "480p".equals(trimmed)
                || "720p".equals(trimmed) || "1080p".equals(trimmed);
    }

    private static String collectSubtreeText(AccessibilityNodeInfo node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        collectSubtreeTextInner(node, sb, 0);
        return sb.toString().trim();
    }

    private static void collectSubtreeTextInner(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 4 || sb.length() > 80) return;
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectSubtreeTextInner(node.getChild(i), sb, depth + 1);
        }
    }

    private boolean clickExactButton(HomeKeyService svc, AccessibilityNodeInfo root, long now, String... labels) {
        Set<String> wanted = new HashSet<>();
        for (String l : labels) wanted.add(l.toLowerCase(Locale.ROOT));
        for (String label : labels) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(label);
            if (nodes == null) continue;
            for (AccessibilityNodeInfo node : nodes) {
                if (node == null || !node.isVisibleToUser() || !node.isEnabled()) continue;
                CharSequence txt = node.getText();
                if (txt != null && wanted.contains(txt.toString().trim().toLowerCase(Locale.ROOT))) {
                    if (clickOrTapNode(svc, node)) {
                        lastActionAtMs = now;
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void notifyFailure(String reason) {
        Log.w(TAG, "SportzfyAutoPilot failed: " + reason);
        if (listener != null) listener.onSportzfyFailed(reason);
    }

    private static AccessibilityNodeInfo findFirstById(AccessibilityNodeInfo root, String simpleId) {
        if (root == null) return null;
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(ID_PREFIX + simpleId);
        if (list == null || list.isEmpty()) return null;
        return list.get(0);
    }

    private static String readNodeText(AccessibilityNodeInfo node) {
        if (node == null || node.getText() == null) return "";
        return node.getText().toString().trim();
    }

    private static boolean isSelectedInSubtree(AccessibilityNodeInfo node) {
        if (node == null) return false;
        if (node.isSelected()) return true;
        int n = node.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (isSelectedInSubtree(child)) return true;
        }
        return false;
    }

    /**
     * Executes click via standard performAction(ACTION_CLICK); if ignored or fails,
     * falls back to physical gesture touch tap at the view's center coordinates!
     */
    private static boolean clickOrTapNode(HomeKeyService svc, AccessibilityNodeInfo node) {
        if (performClickOnNode(node)) return true;
        if (svc != null && node != null && node.isVisibleToUser()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (!r.isEmpty() && r.centerX() > 0 && r.centerY() > 0) {
                return svc.dispatchTap(r.centerX(), r.centerY());
            }
        }
        return false;
    }

    public static boolean performClickOnNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        while (current != null) {
            if (current.isClickable() && current.isEnabled()) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            current = current.getParent();
        }
        return false;
    }
}

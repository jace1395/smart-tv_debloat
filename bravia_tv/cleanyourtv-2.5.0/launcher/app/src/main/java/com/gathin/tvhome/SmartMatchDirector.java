package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SmartMatchDirector (Uncle's Sony Bravia + Fire TV Stick Edition):
 *
 * Orchestrates 100% hands-free football streaming strictly in user priority order:
 *   1. ISL teams
 *   2. Indian National Football Team (e.g. SAFF Championship, Friendlies)
 *   3. Other live Football matches (continuous queue: next match starts when current finishes)
 *
 * Scoped ONLY to Uncle's Fire TV Stick setup (AFT* / Amazon), leaving Mi TV untouched.
 * Tracks external TV HDMI state via sticky HDMI_PLUGGED broadcasts so we:
 *  - Switch TV from Tata Sky -> Fire Stick ONLY when NOT already viewing Fire Stick Home,
 *  - Respect manual switching back to Tata Sky for the active match,
 *  - Auto-navigate Sportzfy Football + clear countdown ads / Support prompts via SportzfyAutoPilot.
 */
public class SmartMatchDirector implements SportzfyAutoPilot.Listener {

    private static final String TAG = "SmartMatchDirector";
    private static final long CHECK_INTERVAL_MS = 45_000L;
    private static final long RETRY_FAILED_PRE_MS = 150_000L;  // 2.5 min retry if 0 links right around kickoff
    private static final long RETRY_FAILED_LIVE_MS = 480_000L; // 8 min skip if all servers failed
    private static final long USER_DISMISS_MATCH_MS = 60L * 60_000L; // 60 min respect user switch back to Tata Sky
    private static final long HOME_SETTLE_DELAY_MS = 1_800L;

    private static SmartMatchDirector sInstance;

    private final Context appContext;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SportzfyAutoPilot autoPilot = new SportzfyAutoPilot();

    private boolean isMonitoring = false;
    private boolean receiverRegistered = false;
    private volatile boolean isLauncherForeground = false;
    private volatile boolean isHdmiActive = true;
    private boolean pendingFailureFallbackReturn = false;

    private HomeKeyService attachedService;

    // Currently active / queued stream tracking
    private String activeMatchKey = null;
    private int activeMatchTier = Integer.MAX_VALUE;
    private long activeLaunchTimeMs = 0L;
    private String activePlatform = ""; // "youtube" or "sportzfy"
    private String activeStreamUrl = null;
    private FootballScheduleService.FootballMatch activeMatch = null;

    // Respect Uncle switching back to Tata Sky or pressing Back to Home
    private String userDismissedMatchKey = null;
    private int userDismissedMatchTier = Integer.MAX_VALUE;
    private long userDismissedUntilMs = 0L;

    // Cooldown map for matches whose streams weren't up or failed temporarily
    private final Map<String, Long> matchRetryCooldownUntil = new HashMap<>();

    private final BroadcastReceiver hdmiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if ("android.intent.action.HDMI_PLUGGED".equals(intent.getAction())) {
                boolean plugged = intent.getBooleanExtra("state", true);
                handleHdmiPluggedState(plugged);
            }
        }
    };

    private final Runnable checkLoopRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isMonitoring) return;
            evaluateAndDirect();
            handler.postDelayed(this, CHECK_INTERVAL_MS);
        }
    };

    public static synchronized SmartMatchDirector getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new SmartMatchDirector(context.getApplicationContext());
        }
        return sInstance;
    }

    private SmartMatchDirector(Context context) {
        this.appContext = context.getApplicationContext();
        registerHdmiReceiver();
    }

    /**
     * Scopes automated HDMI switching & Sportzfy auto-pilot strictly to Uncle's Fire TV Stick.
     */
    public static boolean isUncleTvDevice() {
        String mfg = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
        String model = Build.MODEL != null ? Build.MODEL : "";
        return "Amazon".equalsIgnoreCase(mfg) || model.toUpperCase(Locale.ROOT).startsWith("AFT");
    }

    public SportzfyAutoPilot getSportzfyAutoPilot() {
        return autoPilot;
    }

    public boolean hasActiveMatch() {
        return activeMatchKey != null;
    }

    public String getActiveMatchKey() {
        return activeMatchKey;
    }

    public long getActiveLaunchTimeMs() {
        return activeLaunchTimeMs;
    }

    public boolean isHdmiActive() {
        return isHdmiActive;
    }

    public void attachAccessibilityService(HomeKeyService service) {
        if (service == null) return;
        this.attachedService = service;
        this.autoPilot.attach(service, this);
        registerHdmiReceiver();
        if (isUncleTvDevice() && !isMonitoring) {
            startMonitoring();
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private synchronized void registerHdmiReceiver() {
        if (receiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter("android.intent.action.HDMI_PLUGGED");
            Intent sticky = appContext.registerReceiver(hdmiReceiver, filter);
            if (sticky != null) {
                isHdmiActive = sticky.getBooleanExtra("state", true);
            }
            receiverRegistered = true;
            Log.i(TAG, "HDMI_PLUGGED monitor active (initial isHdmiActive=" + isHdmiActive + ")");
        } catch (Exception e) {
            Log.w(TAG, "Could not register HDMI_PLUGGED receiver: " + e.getMessage());
        }
    }

    private void handleHdmiPluggedState(boolean plugged) {
        boolean wasActive = isHdmiActive;
        isHdmiActive = plugged;
        Log.i(TAG, "HDMI_PLUGGED changed: " + wasActive + " -> " + plugged);

        if (wasActive && !plugged && activeMatchKey != null) {
            // TV switched away from HDMI 1 while match is active -> automatically restore HDMI 1 in 2s
            Log.w(TAG, "HDMI input switched away during match (" + activeMatchKey + ") -> Restoring HDMI 1 in 2s");
            handler.postDelayed(this::verifyAndRestoreActiveHdmiStream, 2_000L);
        }
    }

    public void onLauncherResumed() {
        isLauncherForeground = true;
        if (!isUncleTvDevice()) return;

        // If user backed straight out of an auto-launched stream back into our launcher, snooze it
        if (activeMatchKey != null && "sportzfy".equals(activePlatform) && !autoPilot.isNavigating()) {
            String curPkg = HomeKeyService.sCurrentPackage;
            if ("com.gathin.tvhome".equals(curPkg) && (System.currentTimeMillis() - activeLaunchTimeMs) > 6000L) {
                userDismissedMatchKey = activeMatchKey;
                userDismissedMatchTier = activeMatchTier;
                userDismissedUntilMs = System.currentTimeMillis() + 15 * 60_000L;
                activeMatchKey = null;
                activeMatchTier = Integer.MAX_VALUE;
                activePlatform = "";
            }
        }

        if (!isMonitoring) {
            startMonitoring();
        }
    }

    public void onLauncherPaused() {
        isLauncherForeground = false;
    }

    public void recordLastHdmiInput(String inputId) {
        if (inputId != null && !inputId.isEmpty()) {
            Log.d(TAG, "Recorded passthrough HDMI input hint: " + inputId);
        }
    }

    public void startMonitoring() {
        if (isMonitoring || !isUncleTvDevice()) return;
        isMonitoring = true;
        Log.i(TAG, "Starting SmartMatchDirector queue loop (" + (CHECK_INTERVAL_MS / 1000) + "s)");
        handler.removeCallbacks(checkLoopRunnable);
        handler.postDelayed(checkLoopRunnable, 5_000L);
    }

    public void evaluateAndDirect() {
        if (!isUncleTvDevice()) return;
        if (autoPilot.isNavigating()) {
            Log.d(TAG, "SportzfyAutoPilot currently navigating; skipping overlapping check");
            return;
        }

        // --- Every-minute HDMI integrity check ---
        // If a match is actively streaming, ensure HDMI 1 is active; if switched away, switch back!
        if (activeMatchKey != null) {
            verifyAndRestoreActiveHdmiStream();
        }

        // Refresh ISL summary cache + evaluate priority football queue live from ESPN APIs
        IslLiveScoreService.fetchLiveScore(info -> {});
        FootballScheduleService.fetchPriorityQueueAsync(this::processFootballQueue);
    }

    public void verifyAndRestoreActiveHdmiStream() {
        if (activeMatchKey == null) return;

        // 1. Only force-switch HDMI away from Tata Sky during ISL (Tier 1) games.
        if (!isHdmiActive) {
            if (activeMatchTier == FootballScheduleService.TIER_ISL) {
                Log.w(TAG, "TV HDMI not active during ISL match (" + activeMatchKey + ")! Restoring Fire Stick...");
                switchTvInputToFireStick();
            } else {
                return;
            }
        }

        // 2. If the streaming app (YouTube or Sportzfy) is currently in the foreground
        // (or HomeKeyService is not connected to check), DO NOT touch or relaunch playback intents!
        if (HomeKeyService.isStreamingAppInForeground(appContext) || !HomeKeyService.isConnected()) {
            return;
        }

        // 3. Stream app dropped out of foreground: restore active stream after settle delay
        handler.postDelayed(() -> {
            if (activeMatchKey != null && !HomeKeyService.isStreamingAppInForeground(appContext)) {
                if ("youtube".equals(activePlatform) && activeStreamUrl != null) {
                    try {
                        Intent ytIntent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(activeStreamUrl));
                        ytIntent.setPackage("com.amazon.firetv.youtube");
                        ytIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        appContext.startActivity(ytIntent);
                        Log.i(TAG, "Restored YouTube stream to foreground: " + activeStreamUrl);
                    } catch (Exception e) {
                        Log.w(TAG, "Failed restoring YouTube: " + e.getMessage());
                    }
                } else if ("sportzfy".equals(activePlatform)) {
                    try {
                        Intent intent = appContext.getPackageManager().getLaunchIntentForPackage(SportzfyAutoPilot.PKG_SPORTZFY);
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            appContext.startActivity(intent);
                            Log.i(TAG, "Restored Sportzfy to foreground");
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Failed restoring Sportzfy: " + e.getMessage());
                    }
                }
            }
        }, 2200L);
    }

    private void processFootballQueue(List<FootballScheduleService.FootballMatch> queue) {
        if (queue == null || queue.isEmpty()) {
            Log.i(TAG, "Queue evaluated: 0 matches returned");
            return;
        }

        long now = System.currentTimeMillis();
        FootballScheduleService.FootballMatch nextUpcoming = null;
        for (FootballScheduleService.FootballMatch m : queue) {
            if (!m.isFinished()) {
                nextUpcoming = m;
                break;
            }
        }
        if (nextUpcoming != null) {
            long minsToGo = Math.round((nextUpcoming.startTimeMs - now) / 60_000.0);
            Log.i(TAG, "Queue evaluated: total=" + queue.size()
                    + " top=T" + nextUpcoming.priorityTier + " [" + nextUpcoming.title
                    + "] state=" + nextUpcoming.state + " deltaMin=" + minsToGo
                    + " isHdmiActive=" + isHdmiActive);
        }

        // Check if currently tracked match explicitly ended ("post") or duration elapsed -> clear it so queue advances!
        if (activeMatchKey != null) {
            FootballScheduleService.FootballMatch activeState = findMatchByKey(queue, activeMatchKey);
            boolean finished = isCurrentMatchOver(now, activeState);
            if (finished) {
                Log.i(TAG, "Active match finished: " + activeMatchKey + " -> Advancing queue to next match");
                matchRetryCooldownUntil.put(activeMatchKey, now + 6 * 3600_000L);
                boolean wasIsl = (activeMatchTier == FootballScheduleService.TIER_ISL);
                activeMatchKey = null;
                activeMatchTier = Integer.MAX_VALUE;
                activePlatform = "";
                activeStreamUrl = null;
                activeMatch = null;

                if (wasIsl) {
                    // Check if another ISL match is already starting
                    boolean anotherIslUpcoming = false;
                    for (FootballScheduleService.FootballMatch m : queue) {
                        if (m.priorityTier == FootballScheduleService.TIER_ISL && !m.isFinished() && m.isEligibleToStream(now)) {
                            anotherIslUpcoming = true;
                            break;
                        }
                    }
                    if (!anotherIslUpcoming) {
                        Log.i(TAG, "ISL match finished and no other ISL game active -> Releasing HDMI 1 back to Tata Sky / Standby");
                        MatchAutoWakeReceiver.deactivateHdmiAndSleep(appContext);
                    }
                }
            }
        }

        // Select best eligible live/kickoff-window match obeying Priority 1 > 2 > 3 > 4
        FootballScheduleService.FootballMatch candidate = pickBestCandidate(queue, now);
        if (candidate == null) {
            if (pendingFailureFallbackReturn) {
                pendingFailureFallbackReturn = false;
                returnToLauncherIfStrandedInSportzfy();
            }
            return;
        }
        pendingFailureFallbackReturn = false;

        String candidateKey = candidate.queueKey();

        // Check if we are already tracking this candidate match:
        if (candidateKey.equals(activeMatchKey)) {
            boolean streamInForeground = HomeKeyService.isStreamingAppInForeground(appContext);
            if (isHdmiActive && (streamInForeground || !HomeKeyService.isConnected())) {
                // Truly active and playing smoothly on HDMI 1 (or accessibility service not connected to verify), nothing to do
                return;
            }
            Log.i(TAG, "Candidate match " + candidateKey + " active but stream/HDMI not established (isHdmiActive="
                    + isHdmiActive + ", streamInFg=" + streamInForeground + ") -> Enforcing HDMI switch & stream!");
            verifyAndRestoreActiveHdmiStream();
            return;
        }

        if (activeMatchKey != null) {
            FootballScheduleService.FootballMatch activeState = findMatchByKey(queue, activeMatchKey);
            if (isCurrentMatchOver(now, activeState)) {
                Log.i(TAG, "Active match " + activeMatchKey + " duration elapsed. Switching to candidate: " + candidate.title);
                activeMatchKey = null;
                activeMatchTier = Integer.MAX_VALUE;
                activePlatform = "";
                activeStreamUrl = null;
                activeMatch = null;
            } else if (candidate.priorityTier == FootballScheduleService.TIER_ISL
                    && activeMatchTier > FootballScheduleService.TIER_ISL) {
                // Tier 1 (ISL) is absolute top priority: preempt any lower-tier match (I-League, India, Other)
                Log.i(TAG, "Preempting lower priority active match (" + activeMatchKey + ", T" + activeMatchTier
                        + ") for Priority 1 ISL match: " + candidate.title);
                activeMatchKey = null;
                activeMatchTier = Integer.MAX_VALUE;
                activePlatform = "";
                activeStreamUrl = null;
                activeMatch = null;
            } else if (activeMatchTier == FootballScheduleService.TIER_ISL) {
                // NEVER interrupt or switch away from an ongoing ISL match!
                Log.d(TAG, "Active Priority 1 ISL match is playing (" + activeMatchKey
                        + "). Holding stream until match is fully over.");
                return;
            } else if (candidate.priorityTier >= activeMatchTier) {
                Log.d(TAG, "Current match playing (" + activeMatchKey + ", T" + activeMatchTier
                        + "). Letting it finish before next T" + candidate.priorityTier + " match.");
                return;
            } else if (activeMatchTier <= FootballScheduleService.TIER_INDIA) {
                // Tier 2 or 3 match currently active; lower tier cannot preempt
                Log.d(TAG, "Active Priority " + activeMatchTier + " match is playing (" + activeMatchKey
                        + "). Holding stream until match is over.");
                return;
            } else {
                Log.d(TAG, "Active match is playing (" + activeMatchKey + ", T" + activeMatchTier
                        + "). Holding stream until match is over.");
                return;
            }
        }

        // Check if Uncle explicitly switched away from this exact match back to Tata Sky
        if (candidateKey.equals(userDismissedMatchKey) && now < userDismissedUntilMs) {
            if (candidate.priorityTier >= userDismissedMatchTier) {
                return;
            }
        }

        Log.i(TAG, "Directing Priority " + candidate.priorityTier + " match: " + candidate.title
                + " (state=" + candidate.state + ", isHdmiActive=" + isHdmiActive + ")");
        launchPriorityMatch(candidate);
    }

    private FootballScheduleService.FootballMatch pickBestCandidate(
            List<FootballScheduleService.FootballMatch> queue, long now) {
        for (FootballScheduleService.FootballMatch m : queue) {
            if (m.isFinished()) continue;

            // Must be within 5 minutes before kickoff or actively live
            if (!m.isEligibleToStream(now)) continue;

            Long cd = matchRetryCooldownUntil.get(m.queueKey());
            if (cd != null && now < cd) continue;

            // If this is a Tier 4 ("other football teams") match, ensure a higher priority Tier 1 (ISL),
            // Tier 2 (I-League), or Tier 3 (Indian football team) match is not active or scheduled to start within 45 minutes!
            if (m.priorityTier >= FootballScheduleService.TIER_OTHER_FOOTBALL) {
                if (isHigherPriorityMatchActiveOrUpcoming(queue, now, m.priorityTier)) {
                    Log.d(TAG, "Holding queue: Higher priority match (ISL/I-League/India) active or kicking off soon. Suppressing T4: " + m.title);
                    continue;
                }
            }

            return m;
        }
        return null;
    }

    private boolean isHigherPriorityMatchActiveOrUpcoming(
            List<FootballScheduleService.FootballMatch> queue, long now, int currentTier) {
        for (FootballScheduleService.FootballMatch m : queue) {
            if (m.priorityTier < currentTier && !m.isFinished()) {
                if (m.isExplicitlyLive() || m.isEligibleToStream(now)) {
                    return true;
                }
                if (m.startTimeMs > 0) {
                    long delta = m.startTimeMs - now;
                    if (delta > 0 && delta <= 45 * 60_000L) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean isCurrentMatchOver(long now, FootballScheduleService.FootballMatch activeState) {
        if (activeMatchKey == null) return true;

        // 1. If ESPN scoreboard explicitly reports the match is currently live ("in"), it is NEVER over!
        // Prevents premature cutoff during extra time, VAR delays, or long stoppage time.
        if (activeState != null && activeState.isExplicitlyLive()) {
            return false;
        }

        // 2. Confirmed completed by ESPN scoreboard ("post" / "final" / "ft")
        if (activeState != null && activeState.isFinished()) {
            return true;
        }

        long durationMs = FootballScheduleService.FootballMatch.MATCH_DURATION_MS; // 145 mins (2h 25m)

        // 3. For ISL (Tier 1), protect Uncle's match at all costs:
        // NEVER declare an active ISL match over before at least 145 mins have elapsed from kickoff/launch
        // unless ESPN confirmed it is "post"!
        if (activeMatchTier == FootballScheduleService.TIER_ISL) {
            if (activeState != null && activeState.startTimeMs > 0) {
                return now >= (activeState.startTimeMs + durationMs);
            }
            if (activeMatch != null && activeMatch.startTimeMs > 0) {
                return now >= (activeMatch.startTimeMs + durationMs);
            }
            return (activeLaunchTimeMs > 0) && ((now - activeLaunchTimeMs) >= durationMs);
        }

        // 4. For other tiers:
        if (activeState != null && activeState.startTimeMs > 0 && now >= (activeState.startTimeMs + durationMs)) {
            return true;
        }
        if (activeMatch != null && activeMatch.startTimeMs > 0 && now >= (activeMatch.startTimeMs + durationMs)) {
            return true;
        }
        long elapsedSinceLaunch = now - activeLaunchTimeMs;
        if (activeLaunchTimeMs > 0 && elapsedSinceLaunch >= durationMs) {
            return true;
        }
        return false;
    }

    private FootballScheduleService.FootballMatch findMatchByKey(
            List<FootballScheduleService.FootballMatch> queue, String key) {
        for (FootballScheduleService.FootballMatch m : queue) {
            if (key.equals(m.queueKey())) return m;
        }
        return null;
    }

    private void launchPriorityMatch(FootballScheduleService.FootballMatch match) {
        activeMatch = match;
        activeMatchKey = match.queueKey();
        activeMatchTier = match.priorityTier;
        activeLaunchTimeMs = System.currentTimeMillis();

        // Only force-switch TV input from Tata Sky to Fire Stick during ISL (Tier 1) games.
        if (match.priorityTier == FootballScheduleService.TIER_ISL) {
            Log.i(TAG, "Directing 5-minute pre-match stream for ISL: " + match.title);
            switchTvInputToFireStick();
        } else if (!isHdmiActive) {
            Log.i(TAG, "Non-ISL match (" + match.title + ", T" + match.priorityTier + ") while TV is on Tata Sky -> skipping force-switch.");
            return;
        }

        // Delay 2000ms for HDMI CEC input switch & audio handshake to settle, then open YouTube/Sportzfy
        handler.postDelayed(() -> dispatchMatchStream(match), 2000L);
    }

    @SuppressWarnings("deprecation")
    private void wakeFireStickScreen() {
        try {
            PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
                        "TvHome:MatchWakeLock");
                wl.acquire(5_000L);
            }
        } catch (Exception e) {
            Log.w(TAG, "WakeLock failed: " + e.getMessage());
        }
    }

    private void switchTvInputToFireStick() {
        Log.i(TAG, "Asserting HDMI 1 Active Source (switching TV from Tata Sky -> Fire Stick)");
        wakeFireStickScreen();
        MatchAutoWakeReceiver.triggerOneTouchPlay(appContext);
        MatchAutoWakeReceiver.ensureAccessibilityEnabled(appContext);
    }

    private void dispatchMatchStream(FootballScheduleService.FootballMatch match) {
        // Priority 1 (ISL): Open official English YouTube stream (com.amazon.firetv.youtube) directly.
        // If not live on YouTube, seamlessly fall back to Sportzfy Auto-Pilot!
        if (match.priorityTier == FootballScheduleService.TIER_ISL) {
            IslStreamResolver.checkLiveStreamStatus(match.title, (isLive, streamUrl) -> {
                if (streamUrl != null && !streamUrl.contains("/results?")) {
                    openYouTubeStreamPlayer(match, streamUrl);
                } else {
                    Log.i(TAG, "Official YouTube ISL stream not live; trying Sportzfy for " + match.title);
                    openSportzfyWithAutoPilot(match);
                }
            });
            return;
        }

        // Priority 2 (I-League), Priority 3 (Indian Football Team), Priority 4 (Other Football):
        // Use Sportzfy Auto-Pilot (verified Football cards + pre-stream ad/X closer + multi-server player failover).
        openSportzfyWithAutoPilot(match);
    }

    private void openYouTubeStreamPlayer(FootballScheduleService.FootballMatch match, String url) {
        activePlatform = "youtube";
        activeStreamUrl = url;
        activeLaunchTimeMs = System.currentTimeMillis();
        HomeKeyService.sCurrentStreamingMatch = match.title;

        try {
            Intent ytIntent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            ytIntent.setPackage("com.amazon.firetv.youtube");
            ytIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            appContext.startActivity(ytIntent);
            Log.i(TAG, "Launched official English YouTube TV stream for: " + match.title + " -> " + url);
        } catch (Exception e) {
            Log.w(TAG, "Failed launching com.amazon.firetv.youtube, trying generic intent: " + e.getMessage());
            try {
                Intent generic = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                generic.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                appContext.startActivity(generic);
            } catch (Exception ex) {
                Log.e(TAG, "Failed launching YouTube app, falling back to Sportzfy: " + ex.getMessage());
                openSportzfyWithAutoPilot(match);
            }
        }
    }

    private void openSportzfyWithAutoPilot(FootballScheduleService.FootballMatch match) {
        if (!isPackageInstalled(SportzfyAutoPilot.PKG_SPORTZFY)) {
            Log.w(TAG, "Sportzfy not installed on device");
            matchRetryCooldownUntil.put(match.queueKey(), System.currentTimeMillis() + RETRY_FAILED_LIVE_MS);
            activeMatchKey = null;
            return;
        }

        activePlatform = "sportzfy";
        activeLaunchTimeMs = System.currentTimeMillis();
        autoPilot.startNavigation(match.homeTeam, match.awayTeam, match.title);

        Intent sportzfy = appContext.getPackageManager().getLaunchIntentForPackage(SportzfyAutoPilot.PKG_SPORTZFY);
        if (sportzfy != null) {
            sportzfy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            appContext.startActivity(sportzfy);
            Log.i(TAG, "Launched Sportzfy Auto-Pilot for: " + match.title);
        } else {
            autoPilot.stopNavigation();
            activeMatchKey = null;
        }
    }

    @Override
    public void onSportzfyPlaying(String matchedCardTitle) {
        activeLaunchTimeMs = System.currentTimeMillis();
        Log.i(TAG, "Sportzfy Auto-Pilot confirmed playback: " + matchedCardTitle);
    }

    @Override
    public void onSportzfyFailed(String reason) {
        Log.w(TAG, "Sportzfy Auto-Pilot failed (" + reason + ") for activeMatch=" + activeMatchKey);
        if (activeMatchKey != null) {
            long delay;
            if (activeMatchTier <= FootballScheduleService.TIER_INDIA) {
                // Priority 1 (ISL) and Priority 2 (India): retry quickly (45s) instead of long cooldown!
                delay = 45_000L;
            } else {
                delay = reason != null && reason.startsWith("no_links_available")
                        ? RETRY_FAILED_PRE_MS : RETRY_FAILED_LIVE_MS;
            }
            matchRetryCooldownUntil.put(activeMatchKey, System.currentTimeMillis() + delay);
            activeMatchKey = null;
            activeMatchTier = Integer.MAX_VALUE;
            activePlatform = "";
            activeStreamUrl = null;
            activeMatch = null;
        }
        // Immediately check next queued football match so screen never stays dead!
        pendingFailureFallbackReturn = true;
        handler.postDelayed(this::evaluateAndDirect, 1_500L);
    }

    private void returnToLauncherIfStrandedInSportzfy() {
        if (!SportzfyAutoPilot.PKG_SPORTZFY.equals(HomeKeyService.sCurrentPackage) || autoPilot.isNavigating()) {
            return;
        }
        // Back out of Sportzfy PlayerActivity first so Android doesn't shrink PlayerActivity into PiP
        if (attachedService != null) {
            attachedService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        }
        handler.postDelayed(() -> {
            try {
                Intent home = new Intent(appContext, MainActivity.class);
                home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                appContext.startActivity(home);
                Log.i(TAG, "Returned to custom launcher cleanly (no fallback Sportzfy stream available)");
            } catch (Exception e) {
                Log.w(TAG, "Failed returning to MainActivity: " + e.getMessage());
            }
        }, 450L);
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            appContext.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}

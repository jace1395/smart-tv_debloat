package com.gathin.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.util.Log;

/**
 * BroadcastReceiver for match automation:
 * 1) ACTION_MATCH_AUTO_WAKE (5 minutes before kickoff):
 *    Wakes the Fire TV Stick, powers on the display, and brings MainActivity to front,
 *    triggering an HDMI-CEC <Active Source> command to switch the TV from HDMI 2 to HDMI 1.
 *
 * 2) ACTION_MATCH_AUTO_OFF (2-5 minutes after match ends):
 *    Closes playback and puts Fire TV into sleep / inactive state (releasing HDMI-CEC active source),
 *    allowing Sony BRAVIA to revert to HDMI 2 (Tata Sky) or stay cleanly inactive.
 */
public class MatchAutoWakeReceiver extends BroadcastReceiver {

    private static final String TAG = "MatchAutoWakeReceiver";

    public static final String ACTION_MATCH_AUTO_WAKE = "com.gathin.tvhome.ACTION_MATCH_AUTO_WAKE";
    public static final String ACTION_MATCH_AUTO_OFF = "com.gathin.tvhome.ACTION_MATCH_AUTO_OFF";
    public static final String ACTION_ASSERT_HDMI_ACTIVE = "com.gathin.tvhome.ACTION_ASSERT_HDMI_ACTIVE";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;

        // Ensure accessibility service is active across any boot or wake event
        ensureAccessibilityEnabled(context);

        if (ACTION_ASSERT_HDMI_ACTIVE.equals(action) || ACTION_MATCH_AUTO_WAKE.equals(action)) {
            Log.i(TAG, "Explicit HDMI wake/assert action received (" + action + ")");
            assertHdmiActiveSource(context);
        }

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            Log.i(TAG, "Device booted. Launching custom launcher and starting SmartMatchDirector...");
            SportsCalendarSync.syncCalendarAsync(context, null);
            Config cfg = Config.load(context);
            if (cfg != null && cfg.raceCalendar != null) {
                MatchAutoWakeScheduler.scheduleNextMatchEvents(context, cfg.raceCalendar);
            }

            Intent bootLaunch = new Intent(context, MainActivity.class);
            bootLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(bootLaunch);
            return;
        }

        // Delegate any legacy alarm cleanly to SmartMatchDirector (no forceful HDMI hijack or forced sleep)
        Log.i(TAG, "Delegating alarm (" + action + ") to SmartMatchDirector queue evaluation");
        SmartMatchDirector.getInstance(context).evaluateAndDirect();
    }

    public static void ensureAccessibilityEnabled(Context context) {
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            String enabled = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String target = "com.gathin.tvhome/.HomeKeyService";
            if (enabled == null || !enabled.contains(target)) {
                String newVal = (enabled == null || enabled.isEmpty()) ? target : enabled + ":" + target;
                android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newVal);
            }
            android.provider.Settings.Secure.putInt(cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.i(TAG, "ensureAccessibilityEnabled: verified and enforced HomeKeyService in secure settings.");
        } catch (Exception e) {
            Log.w(TAG, "ensureAccessibilityEnabled error: " + e.getMessage());
        }
    }

    public static void assertHdmiActiveSource(Context context) {
        ensureAccessibilityEnabled(context);
        triggerOneTouchPlay(context);
    }

    public static boolean isHdmiActiveSource(Context context) {
        return true;
    }

    /**
     * Silent HDMI-CEC Active Source assertion:
     * Commands Sony Bravia TV to switch its input to HDMI 1 (Fire Stick)
     * WITHOUT pressing Home, starting activities, or touching the playing video.
     */
    public static void assertHdmiActiveSourceSilent(Context context) {
        triggerOneTouchPlay(context);
    }

    public static void triggerOneTouchPlay(Context context) {
        ensureAccessibilityEnabled(context);

        // 1. Primary: Use AccessibilityService GLOBAL_ACTION_HOME to inject KEYCODE_HOME at system level.
        // On Fire OS, PhoneWindowManager intercepts KEYCODE_HOME and invokes mHdmiControlService.oneTouchPlay(),
        // broadcasting <Text View On> (0x0D) and <Active Source> (0x82:10:00) over CEC to switch the TV to HDMI 1!
        boolean globalHomeSuccess = HomeKeyService.performGlobalHome();
        Log.i(TAG, "triggerOneTouchPlay: performGlobalHome result = " + globalHomeSuccess);

        // 2. Also acquire WakeLock so the display is awake and bright
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "TvHome:CecWakeLock");
                wl.acquire(5_000L);
            }
        } catch (Exception e) {
            Log.w(TAG, "CecWakeLock failed: " + e.getMessage());
        }
    }

    public static void deactivateHdmiAndSleep(Context context) {
        try {
            Object hdmiManager = context.getSystemService("hdmi_control");
            if (hdmiManager != null) {
                java.lang.reflect.Method getClient = hdmiManager.getClass().getMethod("getPlaybackClient");
                Object client = getClient.invoke(hdmiManager);
                if (client != null) {
                    for (java.lang.reflect.Method m : client.getClass().getMethods()) {
                        String name = m.getName();
                        if ("sendStandby".equals(name) || "sendInactiveSource".equals(name)) {
                            try {
                                Class<?>[] p = m.getParameterTypes();
                                if (p.length == 0) m.invoke(client);
                                Log.i(TAG, "Invoked HdmiPlaybackClient." + name + "()");
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Error calling CEC inactive: " + e.getMessage());
        }

        try {
            // First bring MainActivity to front and signal it to stop any active video/playback
            Intent stopIntent = new Intent(context, MainActivity.class);
            stopIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            stopIntent.putExtra("extra_stop_playback", true);
            context.startActivity(stopIntent);
        } catch (Exception e) {
            Log.w(TAG, "Could not send stop playback to MainActivity: " + e.getMessage());
        }

        // Execute sleep via HomeKeyService (Accessibility GLOBAL_ACTION_LOCK_SCREEN)
        boolean slept = HomeKeyService.performSleep();
        Log.i(TAG, "HDMI 1 sleep execution via HomeKeyService result: " + slept);

        if (!slept) {
            try {
                Runtime.getRuntime().exec("input keyevent 223"); // KEYCODE_SLEEP fallback
            } catch (Exception ignored) {}
        }
    }
}

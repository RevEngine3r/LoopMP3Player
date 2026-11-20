package com.example.mp3looper;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persisted settings. {@code apply()} is used everywhere: {@code commit()} did its disk
 * I/O on the caller's thread, which is the main thread in the activities and the usual
 * source of slow starts on old devices.
 */
final class Prefs {
    private static final String PREFS_NAME = "mp3_looper_prefs";
    private static final String KEY_MP3_PATH = "mp3_path";
    private static final String KEY_USER_STOPPED = "user_stopped";

    private Prefs() {
    }

    /** Saving a file always re-arms the loop after a previous manual stop. */
    static void saveMp3Path(Context context, String path) {
        editor(context).putString(KEY_MP3_PATH, path).putBoolean(KEY_USER_STOPPED, false).apply();
    }

    static String loadMp3Path(Context context) {
        return preferences(context).getString(KEY_MP3_PATH, null);
    }

    /**
     * Remembers an explicit "Stop" press, so the boot receiver, the watchdog and
     * {@code START_STICKY} do not fight the user.
     */
    static void setUserStopped(Context context, boolean userStopped) {
        editor(context).putBoolean(KEY_USER_STOPPED, userStopped).apply();
    }

    static boolean isUserStopped(Context context) {
        return preferences(context).getBoolean(KEY_USER_STOPPED, false);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static SharedPreferences.Editor editor(Context context) {
        return preferences(context).edit();
    }
}

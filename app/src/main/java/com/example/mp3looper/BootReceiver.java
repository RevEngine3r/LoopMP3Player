package com.example.mp3looper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.util.Log;

/**
 * Wakes the app up whenever playback could have been lost:
 * boot, quick boot on OEM ROMs, unlock, storage finally mounting, the app being
 * updated, the {@link RestartScheduler} alarm, or the user simply unlocking the phone.
 *
 * <p>It never decides on its own whether the file is playable - it just starts
 * {@link PlaybackService}, which retries with backoff until storage is ready.</p>
 */
public class BootReceiver extends BroadcastReceiver {
    static final String ACTION_CHECK_PLAYBACK = "com.example.mp3looper.action.CHECK_PLAYBACK";

    private static final String TAG = "Mp3Looper";
    private static final String ACTION_LOCKED_BOOT_COMPLETED = "android.intent.action.LOCKED_BOOT_COMPLETED";
    private static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";
    // Kept as a literal: the Intent constant is deprecated away in newer SDKs, while old
    // devices still broadcast it when the media scanner is done with a freshly mounted card.
    private static final String ACTION_MEDIA_SCANNER_FINISHED = "android.intent.action.MEDIA_SCANNER_FINISHED";
    private static final long NEXT_TRY_MS = 10 * 60_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!isWakeupAction(action)) {
            return;
        }

        if (Prefs.isUserStopped(context)) {
            Log.i(TAG, "Playback stopped by the user, ignoring " + action);
            return;
        }
        if (TextUtils.isEmpty(Prefs.loadMp3Path(context))) {
            // No MP3 chosen yet - nothing to loop.
            return;
        }

        Log.i(TAG, "Wakeup (" + action + "), making sure playback runs");
        // Schedule first: a denied start must replace this with its shorter retry alarm.
        RestartScheduler.scheduleOnce(context, NEXT_TRY_MS);
        // Always ask the service to verify. The cached playing flag cannot prove that
        // MediaPlayer is still advancing, and starting an existing service is idempotent.
        PlaybackService.start(context);
    }

    private boolean isWakeupAction(String action) {
        if (action == null) {
            return true;
        }
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || ACTION_QUICKBOOT_POWERON.equals(action)
                || ACTION_HTC_QUICKBOOT_POWERON.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_USER_PRESENT.equals(action)
                || Intent.ACTION_MEDIA_MOUNTED.equals(action)
                || ACTION_MEDIA_SCANNER_FINISHED.equals(action)
                || Intent.ACTION_MEDIA_UNMOUNTED.equals(action)
                || ACTION_CHECK_PLAYBACK.equals(action);
    }
}

package com.example.mp3looper;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * Second line of defence behind {@link PlaybackService}: a one-shot alarm that wakes the
 * app up again if the whole process is killed (low RAM, "Force stop", aggressive
 * OEM task managers) and {@code START_STICKY} never brings the service back.
 *
 * <p>{@link AlarmManager#ELAPSED_REALTIME_WAKEUP} is used on purpose - it keeps working
 * when the wall clock is wrong or changed by the network, which is easy to hit on old
 * devices that sync their clock after a reboot.</p>
 */
final class RestartScheduler {
    private static final String TAG = "Mp3Looper";
    private static final int REQUEST_CODE = 4711;
    private static final long MIN_DELAY_MS = 1_000L;

    private RestartScheduler() {
    }

    static void scheduleOnce(Context context, long delayMs) {
        Context applicationContext = context.getApplicationContext();
        AlarmManager alarmManager = (AlarmManager) applicationContext.getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }

        PendingIntent pendingIntent = restartIntent(applicationContext);
        if (pendingIntent == null) {
            return;
        }

        long triggerAt = SystemClock.elapsedRealtime() + Math.max(MIN_DELAY_MS, delayMs);
        try {
            alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent);
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to schedule restart alarm", exception);
        }
    }

    private static PendingIntent restartIntent(Context context) {
        Intent intent = new Intent(context, BootReceiver.class)
                .setAction(BootReceiver.ACTION_CHECK_PLAYBACK);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }

        try {
            return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags);
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to build restart intent", exception);
            return null;
        }
    }
}

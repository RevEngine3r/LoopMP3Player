package com.example.mp3looper;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Battery-optimisation opt-out for Android 6+ devices.
 *
 * <p>All API 23 symbols live in this class, which is only entered behind an
 * {@code SDK_INT} check, so an Android 4.0.3 device never verifies or runs any of it.
 * Its only job: keep the loop alive when the OEM's sleeper/standby logic would freeze
 * a background app.</p>
 */
final class BatteryExclusions {
    private BatteryExclusions() {
    }

    static boolean isSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
    }

    static boolean shouldPrompt(Context context) {
        return isSupported() && !isIgnoring(context);
    }

    static boolean isIgnoring(Context context) {
        if (!isSupported()) {
            return true;
        }
        try {
            PowerManager powerManager = (PowerManager) context.getApplicationContext()
                    .getSystemService(Context.POWER_SERVICE);
            return powerManager != null
                    && powerManager.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Exception exception) {
            // ROMs without the feature: treat as "already fine" and do not nag.
            return true;
        }
    }

    /** BatteryLife: a permanently looping alarm is the documented acceptable use case. */
    @SuppressLint("BatteryLife")
    static void openSettings(Context context) {
        if (!isSupported()) {
            return;
        }
        Context applicationContext = context.getApplicationContext();
        try {
            Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + applicationContext.getPackageName()));
            request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            applicationContext.startActivity(request);
        } catch (Exception exception) {
            try {
                Intent list = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                list.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                applicationContext.startActivity(list);
            } catch (Exception ignored) {
                Toast.makeText(applicationContext, R.string.error_battery_settings, Toast.LENGTH_LONG).show();
            }
        }
    }
}

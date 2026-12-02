package org.telegram.messenger;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * Helper for checking and requesting battery optimization exemption.
 * {@code REQUEST_IGNORE_BATTERY_OPTIMIZATIONS} is declared for direct distribution,
 * while retaining automatic fallback to the general battery optimization settings
 * screen if the permission is unavailable or the direct intent cannot be handled.
 */
public final class BatteryOptimizationHelper {

    private static final String PREFS_NAME = "Notifications";
    private static final String KEY_PROMPT_SHOWN = "hisn_battery_opt_prompt_shown";
    private static volatile Boolean cachedHasRequestIgnorePermission;

    private BatteryOptimizationHelper() {
    }

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        if (context == null) {
            return false;
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    @SuppressLint("BatteryLife")
    public static void requestIgnoreBatteryOptimizations(Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 23) {
            return;
        }
        String pkg = activity.getPackageName();
        if (hasRequestIgnorePermission(activity, pkg)) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + pkg));
                activity.startActivity(intent);
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                FileLog.e(e);
            }
        }
        try {
            Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            activity.startActivity(fallback);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static boolean shouldShowOneTimePrompt(Context context) {
        if (Build.VERSION.SDK_INT < 23 || context == null) {
            return false;
        }
        if (!HisnPushConfig.isKeepAliveEnabled() || isIgnoringBatteryOptimizations(context)) {
            return false;
        }
        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            return false;
        }
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs != null && !prefs.getBoolean(KEY_PROMPT_SHOWN, false);
    }

    public static void markPromptShown() {
        markPromptShown(ApplicationLoader.applicationContext);
    }

    public static void markPromptShown(Context context) {
        if (context == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            return;
        }
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_PROMPT_SHOWN, true).apply();
        }
    }

    private static boolean hasRequestIgnorePermission(Context context, String pkg) {
        Boolean cached = cachedHasRequestIgnorePermission;
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
            if (info != null && info.requestedPermissions != null) {
                for (String perm : info.requestedPermissions) {
                    if (Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.equals(perm)) {
                        found = true;
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        cachedHasRequestIgnorePermission = found;
        return found;
    }
}

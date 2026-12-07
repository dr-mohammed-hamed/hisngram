package org.telegram.messenger;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.telegram.messenger.puregram.push.PuregramWebPushManager;

/**
 * Single source of truth for HisnGram push strategy and global keep-alive preferences.
 * Isolates FOSS keep-alive defaults and migration from upstream Telegram code so
 * switching to FCM / WebPush later only requires changing {@link #CURRENT_MODE}.
 * Reads and writes the {@code "Notifications"} {@link SharedPreferences} directly
 * to avoid circular initialization with {@link MessagesController}.
 */
public final class HisnPushConfig {

    public enum PushMode {
        FOSS_KEEP_ALIVE,
        FCM_WEB_PUSH
    }

    public static final PushMode CURRENT_MODE = PushMode.FCM_WEB_PUSH;

    private static final String PREFS_NAME = "Notifications";
    private static final String KEY_PUSH_SERVICE = "pushService";
    private static final String KEY_PUSH_CONNECTION = "pushConnection";
    private static final String KEY_MIGRATED_V1 = "hisn_foss_push_migrated_v1";
    private static final String KEY_MIGRATED_V2_WEBPUSH = "hisn_fcm_webpush_migrated_v2";

    private static final Object LOCK = new Object();
    private static volatile SharedPreferences cachedPrefs;
    private static volatile Boolean cachedKeepAlive;
    private static volatile Boolean cachedBackgroundConnection;

    private HisnPushConfig() {
    }

    public static void init(Context context) {
        if (context == null || cachedPrefs != null) {
            return;
        }
        synchronized (LOCK) {
            if (cachedPrefs == null) {
                Context appContext = context.getApplicationContext();
                if (appContext != null) {
                    cachedPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                }
            }
        }
    }

    private static SharedPreferences getPrefs() {
        SharedPreferences prefs = cachedPrefs;
        if (prefs != null) {
            return prefs;
        }
        synchronized (LOCK) {
            if (cachedPrefs == null && ApplicationLoader.applicationContext != null) {
                cachedPrefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            return cachedPrefs;
        }
    }

    public static boolean isEffectiveFossPushMode() {
        return CURRENT_MODE == PushMode.FOSS_KEEP_ALIVE
                || !PuregramWebPushManager.isConfigured()
                || !PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();
    }

    public static boolean isFossPushMode() {
        return isEffectiveFossPushMode();
    }

    public static boolean isKeepAliveEnabled() {
        Boolean cached = cachedKeepAlive;
        if (cached != null) {
            return cached;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return isEffectiveFossPushMode();
        }
        boolean val = prefs.getBoolean(KEY_PUSH_SERVICE, isEffectiveFossPushMode());
        cachedKeepAlive = val;
        return val;
    }

    public static boolean isBackgroundConnectionEnabled() {
        Boolean cached = cachedBackgroundConnection;
        if (cached != null) {
            return cached;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return isEffectiveFossPushMode();
        }
        boolean val = prefs.getBoolean(KEY_PUSH_CONNECTION, isEffectiveFossPushMode());
        cachedBackgroundConnection = val;
        return val;
    }

    public static void setKeepAliveEnabled(boolean enabled) {
        cachedKeepAlive = enabled;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_PUSH_SERVICE, enabled).apply();
        }
    }

    public static void setBackgroundConnectionEnabled(boolean enabled) {
        cachedBackgroundConnection = enabled;
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_PUSH_CONNECTION, enabled).apply();
        }
    }

    public static void migrateLegacyUsersIfNeeded() {
        if (!isFossPushMode()) {
            return;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return;
        }
        if (!prefs.getBoolean(KEY_MIGRATED_V1, false)) {
            SharedPreferences.Editor editor = prefs.edit();
            if (!prefs.contains(KEY_PUSH_SERVICE)) {
                editor.putBoolean(KEY_PUSH_SERVICE, true);
                cachedKeepAlive = true;
            } else {
                cachedKeepAlive = prefs.getBoolean(KEY_PUSH_SERVICE, true);
            }
            if (!prefs.contains(KEY_PUSH_CONNECTION)) {
                editor.putBoolean(KEY_PUSH_CONNECTION, true);
                cachedBackgroundConnection = true;
            } else {
                cachedBackgroundConnection = prefs.getBoolean(KEY_PUSH_CONNECTION, true);
            }
            editor.putBoolean(KEY_MIGRATED_V1, true).apply();
        }
    }

    public static void migrateToFcmWebPushIfNeeded(Context context) {
        if (isEffectiveFossPushMode()) {
            return;
        }
        if (context != null) {
            init(context);
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return;
        }
        if (!prefs.getBoolean(KEY_MIGRATED_V2_WEBPUSH, false)) {
            prefs.edit()
                    .putBoolean(KEY_PUSH_SERVICE, false)
                    .putBoolean(KEY_PUSH_CONNECTION, false)
                    .putBoolean(KEY_MIGRATED_V2_WEBPUSH, true)
                    .apply();
            cachedKeepAlive = false;
            cachedBackgroundConnection = false;
            if (context != null) {
                try {
                    context.stopService(new Intent(context, NotificationsService.class));
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
    }
}

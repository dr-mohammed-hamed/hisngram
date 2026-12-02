package org.telegram.messenger;

import android.content.SharedPreferences;

/**
 * Single source of truth for HisnGram push strategy and global keep-alive preferences.
 * Isolates FOSS keep-alive defaults and migration from upstream Telegram code so
 * switching to FCM / WebPush later only requires changing {@link #CURRENT_MODE}.
 */
public final class HisnPushConfig {

    public enum PushMode {
        FOSS_KEEP_ALIVE,
        FCM_WEB_PUSH
    }

    public static final PushMode CURRENT_MODE = PushMode.FOSS_KEEP_ALIVE;

    private static final String KEY_PUSH_SERVICE = "pushService";
    private static final String KEY_PUSH_CONNECTION = "pushConnection";
    private static final String KEY_MIGRATED_V1 = "hisn_foss_push_migrated_v1";

    private HisnPushConfig() {
    }

    public static boolean isFossPushMode() {
        return CURRENT_MODE == PushMode.FOSS_KEEP_ALIVE;
    }

    public static boolean isKeepAliveEnabled() {
        SharedPreferences prefs = MessagesController.getGlobalNotificationsSettings();
        return prefs.getBoolean(KEY_PUSH_SERVICE, isFossPushMode());
    }

    public static boolean isBackgroundConnectionEnabled() {
        SharedPreferences prefs = MessagesController.getGlobalNotificationsSettings();
        return prefs.getBoolean(KEY_PUSH_CONNECTION, isFossPushMode());
    }

    public static void setKeepAliveEnabled(boolean enabled) {
        MessagesController.getGlobalNotificationsSettings()
                .edit()
                .putBoolean(KEY_PUSH_SERVICE, enabled)
                .apply();
    }

    public static void setBackgroundConnectionEnabled(boolean enabled) {
        MessagesController.getGlobalNotificationsSettings()
                .edit()
                .putBoolean(KEY_PUSH_CONNECTION, enabled)
                .apply();
    }

    public static void migrateLegacyUsersIfNeeded() {
        if (!isFossPushMode()) {
            return;
        }
        SharedPreferences prefs = MessagesController.getGlobalNotificationsSettings();
        if (!prefs.getBoolean(KEY_MIGRATED_V1, false)) {
            SharedPreferences.Editor editor = prefs.edit();
            if (!prefs.contains(KEY_PUSH_SERVICE)) {
                editor.putBoolean(KEY_PUSH_SERVICE, true);
            }
            if (!prefs.contains(KEY_PUSH_CONNECTION)) {
                editor.putBoolean(KEY_PUSH_CONNECTION, true);
            }
            editor.putBoolean(KEY_MIGRATED_V1, true).apply();
        }
    }
}

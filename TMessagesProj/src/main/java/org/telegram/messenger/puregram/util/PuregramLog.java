package org.telegram.messenger.puregram.util;

import android.util.Log;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

import java.util.regex.Pattern;

/**
 * PuregramLog: وحدة تسجيل موحدة وخفيفة الوزن لتشخيص وتتبع دورة حياة فحص المحتوى وسحابة Puregram.
 * توفر طباعة مزدوجة متزامنة:
 * 1. Logcat عبر وسم ثابت: PuregramGuard (سهل التصفية عبر: adb logcat -s PuregramGuard).
 * 2. ملفات تليجرام النصية FileLog عندما يكون BuildVars.LOGS_ENABLED مفعلاً.
 */
public final class PuregramLog {

    public static final String TAG = "PuregramGuard";

    private static final Pattern BEARER_PATTERN = Pattern.compile("Bearer\\s+([A-Za-z0-9_\\-\\.~%+/=]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern KEY_PATTERN = Pattern.compile("([a-z0-9_\\-]*(?:key|token|auth|secret|pass)[a-z0-9_\\-]*)=([A-Za-z0-9_\\-\\.~%+/=]+)", Pattern.CASE_INSENSITIVE);

    private PuregramLog() {
    }

    public static void d(String stage, String message) {
        if (!BuildVars.LOGS_ENABLED || message == null) {
            return;
        }
        String sanitized = sanitize(message);
        String formatted = stage != null ? "[" + stage + "] " + sanitized : sanitized;

        Log.d(TAG, formatted);

        try {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d(TAG + ": " + formatted);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void w(String stage, String message) {
        if (message == null) return;
        String sanitized = sanitize(message);
        String formatted = stage != null ? "[" + stage + "] " + sanitized : sanitized;

        Log.w(TAG, formatted);

        try {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.w(TAG + ": " + formatted);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void e(String stage, String message, Throwable tr) {
        String sanitized = message != null ? sanitize(message) : "Unknown error";
        String formatted = stage != null ? "[" + stage + "] " + sanitized : sanitized;

        if (tr != null) {
            Log.e(TAG, formatted, tr);
        } else {
            Log.e(TAG, formatted);
        }

        try {
            if (BuildVars.LOGS_ENABLED) {
                if (tr != null) {
                    FileLog.e(TAG + ": " + formatted, tr);
                } else {
                    FileLog.e(TAG + ": " + formatted);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void e(String stage, String message) {
        e(stage, message, null);
    }

    private static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        try {
            String sanitized = BEARER_PATTERN.matcher(text).replaceAll("Bearer *******");
            sanitized = KEY_PATTERN.matcher(sanitized).replaceAll("$1=*******");
            return sanitized;
        } catch (Throwable ignored) {
            return text;
        }
    }
}

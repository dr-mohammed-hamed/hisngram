package org.telegram.messenger.puregram.util;

import java.util.Locale;

/**
 * Sanitizes raw technical / HTTP / exception error strings into clean,
 * user-friendly Arabic messages before displaying them in dialogs or UI.
 */
public final class PuregramErrorSanitizer {

    private static final String MSG_GENERIC = "تعذّر إتمام الفحص مؤقتاً. يرجى إعادة المحاولة.";
    private static final String MSG_TIMEOUT = "انتهت مهلة الاتصال بخادم الفحص. يرجى إعادة المحاولة.";
    private static final String MSG_BUSY = "خوادم الفحص مشغولة مؤقتاً بسبب الضغط. يرجى إعادة المحاولة بعد قليل.";

    private static final String MSG_REQ_GENERIC = "تعذّر إرسال طلب المراجعة مؤقتاً. يرجى إعادة المحاولة.";
    private static final String MSG_REQ_TIMEOUT = "انتهت مهلة الاتصال بالخادم. يرجى إعادة المحاولة.";
    private static final String MSG_REQ_BUSY = "الخادم مشغول مؤقتاً. يرجى إعادة المحاولة بعد قليل.";

    private PuregramErrorSanitizer() {
    }

    public static String sanitizeForUser(String rawError) {
        return sanitizeInternal(rawError, MSG_GENERIC, MSG_TIMEOUT, MSG_BUSY);
    }

    public static String sanitizeForRequest(String rawError) {
        return sanitizeInternal(rawError, MSG_REQ_GENERIC, MSG_REQ_TIMEOUT, MSG_REQ_BUSY);
    }

    private static String sanitizeInternal(String rawError, String msgGeneric, String msgTimeout, String msgBusy) {
        if (rawError == null) {
            return msgGeneric;
        }
        String trimmed = rawError.trim();
        if (trimmed.isEmpty()) {
            return msgGeneric;
        }
        if (trimmed.contains("CHANNEL_PRIVATE")) {
            return "CHANNEL_PRIVATE";
        }

        String lower = trimmed.toLowerCase(Locale.ROOT);

        boolean hasJsonBraces = trimmed.indexOf('{') >= 0 || trimmed.indexOf('}') >= 0;
        boolean hasHttpError = trimmed.contains("HTTP 4") || trimmed.contains("HTTP 5")
                || lower.contains("http 4") || lower.contains("http 5");
        boolean hasTechnicalPhrase = lower.contains("all providers failed")
                || lower.contains("exception")
                || lower.contains("timeout")
                || lower.contains("sockettimeout")
                || lower.contains("timed out");
        boolean isPredominantlyAscii = isPredominantlyAsciiLetters(trimmed);

        if (hasJsonBraces || hasHttpError || hasTechnicalPhrase || isPredominantlyAscii) {
            if (lower.contains("timeout") || lower.contains("sockettimeout") || lower.contains("timed out")
                    || trimmed.contains("انتهت مهلة")) {
                return msgTimeout;
            }
            if (lower.contains("429") || lower.contains("rate limit") || lower.contains("503")
                    || lower.contains("busy") || trimmed.contains("مشغول")) {
                return msgBusy;
            }
            return msgGeneric;
        }

        return trimmed;
    }

    private static boolean isPredominantlyAsciiLetters(String s) {
        if (s.isEmpty()) {
            return false;
        }
        int asciiLetters = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                asciiLetters++;
            }
        }
        return (asciiLetters * 100.0 / s.length()) > 40.0;
    }
}

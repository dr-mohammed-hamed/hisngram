package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single Source of Truth for Puregram manual review appeals and violation reports.
 * Holds quota constants, structured categories, input validation, and anti-rollback
 * daily quota tracking.
 */
public final class PuregramReviewPolicy {

    public static final int MAX_DAILY_REQUESTS = 2;
    public static final int MIN_REASON_LENGTH = 15;
    public static final int MAX_REASON_LENGTH = 300;
    public static final long PER_CHANNEL_COOLDOWN_MS = 7L * 24L * 60L * 60L * 1000L;

    private static final int MIN_UNIQUE_CHARS = 4;
    private static final int MAX_CONSECUTIVE_REPEATS = 5; // 6+ consecutive identical chars rejected

    private static final String QUOTA_PREFS_NAME = "puregram_review_quota";
    private static final String KEY_QUOTA_DAY = "quota_day";
    private static final String KEY_QUOTA_COUNT = "quota_count";
    private static final String KEY_QUOTA_LAST_TS = "quota_last_ts";

    private static final Object QUOTA_LOCK = new Object();

    private static final String[] UNBLOCK_APPEAL_CATEGORIES = new String[]{
            "تعليمية",
            "دينية / شرعية",
            "تقنية / برمجة",
            "أخبار عامة",
            "عمل / تجارة",
            "أخرى"
    };

    private static final String[] VIOLATION_REPORT_CATEGORIES = new String[]{
            "محتوى غير لائق / إباحي",
            "محتوى إيحائي / مثير",
            "رقص / تبرج",
            "احتيال / نصب",
            "أخرى"
    };

    public enum RequestType {
        UNBLOCK_APPEAL("unblock_appeal"),
        VIOLATION_REPORT("violation_report");

        private final String apiValue;

        RequestType(String apiValue) {
            this.apiValue = apiValue;
        }

        public String getApiValue() {
            return apiValue;
        }

        public static RequestType fromApiValue(String value) {
            if (value == null) {
                return UNBLOCK_APPEAL;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (RequestType type : values()) {
                if (type.apiValue.equals(normalized)) {
                    return type;
                }
            }
            return UNBLOCK_APPEAL;
        }
    }

    public enum ValidationErrorKind {
        NONE,
        CATEGORY,
        REASON_LENGTH,
        REASON_SPAM,
        PLEDGE
    }

    public static final class ValidationResult {
        public final boolean valid;
        public final String errorMessage;
        public final ValidationErrorKind errorKind;

        public ValidationResult(boolean valid, String errorMessage) {
            this(valid, errorMessage, valid ? ValidationErrorKind.NONE : ValidationErrorKind.REASON_LENGTH);
        }

        public ValidationResult(boolean valid, String errorMessage, ValidationErrorKind errorKind) {
            this.valid = valid;
            this.errorMessage = errorMessage != null ? errorMessage : "";
            this.errorKind = errorKind != null ? errorKind : ValidationErrorKind.NONE;
        }

        public static ValidationResult ok() {
            return new ValidationResult(true, "", ValidationErrorKind.NONE);
        }

        public static ValidationResult error(String message, ValidationErrorKind kind) {
            return new ValidationResult(false, message, kind);
        }

        public static ValidationResult error(String message) {
            return new ValidationResult(false, message, ValidationErrorKind.REASON_LENGTH);
        }
    }

    /**
     * Single-use reservation handle preventing double-release or slot leaks.
     */
    public static final class Reservation {
        private final String reservedDay;
        private final long reservedAtMs;
        private final AtomicBoolean settled = new AtomicBoolean(false);

        private Reservation(String reservedDay, long reservedAtMs) {
            this.reservedDay = reservedDay;
            this.reservedAtMs = reservedAtMs;
        }

        boolean trySettle() {
            return settled.compareAndSet(false, true);
        }
    }

    private PuregramReviewPolicy() {
    }

    public static String[] getCategories(RequestType type) {
        if (type == RequestType.VIOLATION_REPORT) {
            return VIOLATION_REPORT_CATEGORIES.clone();
        }
        return UNBLOCK_APPEAL_CATEGORIES.clone();
    }

    /**
     * Strips invisible control/format characters, collapses all Unicode whitespace
     * into single spaces, and trims ends.
     */
    public static String normalizeReason(String text) {
        if (text == null) {
            return "";
        }
        if (text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        boolean prevWhitespace = true; // trims leading whitespace
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT) {
                continue;
            }
            boolean isSpace = Character.isWhitespace(cp)
                    || type == Character.SPACE_SEPARATOR
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
            if (isSpace) {
                if (!prevWhitespace) {
                    sb.append(' ');
                    prevWhitespace = true;
                }
            } else {
                sb.appendCodePoint(cp);
                prevWhitespace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    /**
     * Returns the length after stripping invisible chars, collapsing whitespace, and trimming.
     */
    public static int countMeaningfulChars(String text) {
        return normalizeReason(text).length();
    }

    private static boolean isAllowedCategory(RequestType type, String category) {
        if (TextUtils.isEmpty(category)) {
            return false;
        }
        String trimmed = category.trim();
        String[] allowed = type == RequestType.VIOLATION_REPORT
                ? VIOLATION_REPORT_CATEGORIES
                : UNBLOCK_APPEAL_CATEGORIES;
        for (String item : allowed) {
            if (item.equals(trimmed)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates category selection, meaningful reason length, spam/gibberish rules, and pledge state.
     */
    public static ValidationResult validate(String category, String reason, boolean pledged) {
        return validate(null, category, reason, pledged);
    }

    public static ValidationResult validate(RequestType type, String category, String reason, boolean pledged) {
        if (TextUtils.isEmpty(category) || category.trim().isEmpty()) {
            return ValidationResult.error("يرجى اختيار التصنيف المناسب أولاً.", ValidationErrorKind.CATEGORY);
        }
        if (type != null && !isAllowedCategory(type, category)) {
            return ValidationResult.error("التصنيف المختار غير صالح.", ValidationErrorKind.CATEGORY);
        }

        String normalized = normalizeReason(reason);
        int length = normalized.length();
        if (length < MIN_REASON_LENGTH) {
            return ValidationResult.error(
                    "يرجى كتابة سبب واضح لا يقل عن " + MIN_REASON_LENGTH + " حرفاً.",
                    ValidationErrorKind.REASON_LENGTH);
        }
        if (length > MAX_REASON_LENGTH) {
            return ValidationResult.error(
                    "يجب ألا يتجاوز السبب " + MAX_REASON_LENGTH + " حرفاً.",
                    ValidationErrorKind.REASON_LENGTH);
        }

        Set<Integer> uniqueChars = new HashSet<>();
        int prevCodePoint = -1;
        int consecutiveCount = 0;
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                continue;
            }
            int lowerCp = Character.toLowerCase(cp);
            uniqueChars.add(lowerCp);
            if (lowerCp == prevCodePoint) {
                consecutiveCount++;
                if (consecutiveCount > MAX_CONSECUTIVE_REPEATS) {
                    return ValidationResult.error(
                            "يرجى كتابة سبب حقيقي وتجنّب تكرار الحروف.",
                            ValidationErrorKind.REASON_SPAM);
                }
            } else {
                prevCodePoint = lowerCp;
                consecutiveCount = 1;
            }
        }

        if (uniqueChars.size() < MIN_UNIQUE_CHARS) {
            return ValidationResult.error(
                    "يرجى كتابة سبب واضح ومفهوم بدلاً من حروف مكررة.",
                    ValidationErrorKind.REASON_SPAM);
        }

        if (!pledged) {
            return ValidationResult.error(
                    "يرجى تأكيد الإقرار قبل الإرسال.",
                    ValidationErrorKind.PLEDGE);
        }

        return ValidationResult.ok();
    }

    private static SharedPreferences getQuotaPrefs() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return null;
        }
        return ctx.getSharedPreferences(QUOTA_PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String formatDay(long timestampMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(timestampMs));
    }

    private static int getUsedTodayLocked(SharedPreferences prefs, long now) {
        String storedDay = prefs.getString(KEY_QUOTA_DAY, "");
        int storedCount = Math.max(0, prefs.getInt(KEY_QUOTA_COUNT, 0));
        long lastTs = prefs.getLong(KEY_QUOTA_LAST_TS, 0L);

        if (TextUtils.isEmpty(storedDay)) {
            return 0;
        }
        // Anti-clock-rollback guard: if device clock moved backward, stay on active day.
        if (now < lastTs) {
            return storedCount;
        }
        String today = formatDay(now);
        if (today.equals(storedDay)) {
            return storedCount;
        }
        return 0;
    }

    public static int getUsedToday() {
        synchronized (QUOTA_LOCK) {
            SharedPreferences prefs = getQuotaPrefs();
            if (prefs == null) {
                return 0;
            }
            return getUsedTodayLocked(prefs, System.currentTimeMillis());
        }
    }

    private static int inFlightReservations = 0;

    public static int getRemainingDailyQuota() {
        synchronized (QUOTA_LOCK) {
            SharedPreferences prefs = getQuotaPrefs();
            int used = prefs != null ? getUsedTodayLocked(prefs, System.currentTimeMillis()) : 0;
            return Math.max(0, MAX_DAILY_REQUESTS - used - inFlightReservations);
        }
    }

    public static boolean canSubmitToday() {
        return getRemainingDailyQuota() > 0;
    }

    /**
     * Atomically reserves one daily slot before starting a network submission.
     * Returns null if daily quota is exhausted.
     */
    public static Reservation reserveDailySlot() {
        synchronized (QUOTA_LOCK) {
            long now = System.currentTimeMillis();
            SharedPreferences prefs = getQuotaPrefs();
            int used = prefs != null ? getUsedTodayLocked(prefs, now) : 0;
            if (used + inFlightReservations >= MAX_DAILY_REQUESTS) {
                return null;
            }
            inFlightReservations++;
            String storedDay = prefs != null ? prefs.getString(KEY_QUOTA_DAY, "") : "";
            long lastTs = prefs != null ? prefs.getLong(KEY_QUOTA_LAST_TS, 0L) : 0L;
            String activeDay = (now < lastTs && !TextUtils.isEmpty(storedDay))
                    ? storedDay
                    : formatDay(now);
            return new Reservation(activeDay, Math.max(now, lastTs));
        }
    }

    /** Atomically reserves one daily slot before starting a network submission. */
    public static boolean tryReserveDailySlot() {
        return reserveDailySlot() != null;
    }

    /** Releases a previously reserved daily slot at most once if submission fails or was already resolved. */
    public static void releaseDailySlot(Reservation reservation) {
        if (reservation == null || !reservation.trySettle()) {
            return;
        }
        synchronized (QUOTA_LOCK) {
            if (inFlightReservations > 0) {
                inFlightReservations--;
            }
        }
    }

    /** Releases a previously reserved daily slot if submission fails or was already resolved. */
    public static void releaseDailySlotReservation() {
        synchronized (QUOTA_LOCK) {
            if (inFlightReservations > 0) {
                inFlightReservations--;
            }
        }
    }

    /**
     * Commits a reserved daily slot synchronously on a background thread.
     * Safe against double-decrement and throws nothing during cleanup.
     */
    public static void commitDailySubmission(Reservation reservation) {
        if (reservation == null || !reservation.trySettle()) {
            return;
        }
        synchronized (QUOTA_LOCK) {
            try {
                SharedPreferences prefs = getQuotaPrefs();
                if (prefs != null) {
                    String storedDay = prefs.getString(KEY_QUOTA_DAY, "");
                    long lastTs = prefs.getLong(KEY_QUOTA_LAST_TS, 0L);
                    int storedCount = Math.max(0, prefs.getInt(KEY_QUOTA_COUNT, 0));
                    int baseCount = reservation.reservedDay.equals(storedDay) ? storedCount : 0;
                    long effectiveTs = Math.max(reservation.reservedAtMs, lastTs);
                    prefs.edit()
                            .putString(KEY_QUOTA_DAY, reservation.reservedDay)
                            .putInt(KEY_QUOTA_COUNT, baseCount + 1)
                            .putLong(KEY_QUOTA_LAST_TS, effectiveTs)
                            .commit();
                }
            } finally {
                if (inFlightReservations > 0) {
                    inFlightReservations--;
                }
            }
        }
    }

    public static void recordDailySubmission() {
        synchronized (QUOTA_LOCK) {
            try {
                SharedPreferences prefs = getQuotaPrefs();
                if (prefs != null) {
                    long now = System.currentTimeMillis();
                    long lastTs = prefs.getLong(KEY_QUOTA_LAST_TS, 0L);
                    String storedDay = prefs.getString(KEY_QUOTA_DAY, "");
                    int usedToday = getUsedTodayLocked(prefs, now);
                    String activeDay = (now < lastTs && !TextUtils.isEmpty(storedDay))
                            ? storedDay
                            : formatDay(now);
                    long effectiveTs = Math.max(now, lastTs);
                    prefs.edit()
                            .putString(KEY_QUOTA_DAY, activeDay)
                            .putInt(KEY_QUOTA_COUNT, usedToday + 1)
                            .putLong(KEY_QUOTA_LAST_TS, effectiveTs)
                            .apply();
                }
            } finally {
                if (inFlightReservations > 0) {
                    inFlightReservations--;
                }
            }
        }
    }
}

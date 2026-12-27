package org.telegram.messenger.puregram.cloud;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.guard.PuregramReviewPolicy;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.ui.PuregramGateView;
import org.telegram.messenger.puregram.ui.PuregramReviewRequestSheet;
import org.telegram.messenger.puregram.util.PuregramErrorSanitizer;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Manages manual review appeals and violation reports for channels, groups & bots.
 * Persists per-channel cooldown state in SharedPreferences with a 7-day TTL,
 * enforces daily quota via {@link PuregramReviewPolicy}, deduplicates in-flight
 * submissions, and executes network I/O on a dedicated ExecutorService.
 */
public final class PuregramReviewRequestManager {

    private static final String PREFS_NAME = "puregram_review_requests";
    private static final String KEY_PREFIX = "requested_ts_";
    private static final long REQUEST_TTL_MS = PuregramReviewPolicy.PER_CHANNEL_COOLDOWN_MS;
    private static final long REVIEW_LIVE_CHECK_THROTTLE_MS = 30_000L;

    private static final ExecutorService NETWORK_EXECUTOR = Executors.newFixedThreadPool(2);
    private static final ConcurrentHashMap<Long, Long> lastReviewLiveCheckMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<SubmissionCallback>> inFlightRequests = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> requestedCache = new ConcurrentHashMap<>();
    private static volatile boolean requestedCacheWarmed = false;

    public enum ReviewSubmissionOutcome {
        SUBMITTED,
        ALREADY_ALLOWED,
        ALREADY_BLOCKED
    }

    public interface FinishingChecker {
        boolean isFinishing();
    }

    public interface ReviewRequestCallback {
        void onSuccess(boolean alreadyAllowed);

        void onError(String userMessage);
    }

    public interface SubmissionCallback {
        void onSuccess(ReviewSubmissionOutcome outcome);

        void onError(String userMessage);
    }

    private PuregramReviewRequestManager() {
    }

    public static boolean tryAcquireReviewLiveCheck(long canonicalId) {
        if (canonicalId == 0L) {
            return false;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        final boolean[] acquired = {false};
        lastReviewLiveCheckMs.compute(canonicalId, (id, prev) -> {
            if (prev != null && (now - prev) < REVIEW_LIVE_CHECK_THROTTLE_MS) {
                return prev;
            }
            acquired[0] = true;
            return now;
        });
        return acquired[0];
    }

    private static SharedPreferences getPrefs() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return null;
        }
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String cooldownKey(long canonicalId, PuregramReviewPolicy.RequestType type) {
        PuregramReviewPolicy.RequestType safeType =
                type != null ? type : PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL;
        return KEY_PREFIX + safeType.getApiValue() + "_" + canonicalId;
    }

    private static String inFlightKey(long canonicalId, PuregramReviewPolicy.RequestType type) {
        PuregramReviewPolicy.RequestType safeType =
                type != null ? type : PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL;
        return safeType.getApiValue() + ":" + canonicalId;
    }

    public static boolean isRequested(long canonicalId) {
        return isRequested(canonicalId, PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL);
    }

    public static boolean isRequested(long canonicalId, PuregramReviewPolicy.RequestType type) {
        if (canonicalId == 0L) {
            return false;
        }
        String key = cooldownKey(canonicalId, type);
        Long cachedTs = requestedCache.get(key);
        long ts = cachedTs != null ? cachedTs : 0L;
        if (ts <= 0L && (type == null || type == PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL)) {
            String legacyKey = KEY_PREFIX + canonicalId;
            Long legacyCachedTs = requestedCache.get(legacyKey);
            if (legacyCachedTs != null && legacyCachedTs > 0L) {
                key = legacyKey;
                ts = legacyCachedTs;
            }
        }
        if (ts <= 0L && !requestedCacheWarmed) {
            SharedPreferences prefs = getPrefs();
            if (prefs == null) {
                return false;
            }
            ts = prefs.getLong(key, 0L);
            if (ts > 0L) {
                requestedCache.put(key, ts);
            } else if (type == null || type == PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL) {
                String legacyKey = KEY_PREFIX + canonicalId;
                ts = prefs.getLong(legacyKey, 0L);
                if (ts > 0L) {
                    key = legacyKey;
                    requestedCache.put(legacyKey, ts);
                }
            }
            warmRequestedCacheAsync();
        }
        if (ts <= 0L) {
            return false;
        }
        if (System.currentTimeMillis() - ts > REQUEST_TTL_MS) {
            requestedCache.remove(key);
            SharedPreferences prefs = getPrefs();
            if (prefs != null) {
                prefs.edit().remove(key).apply();
            }
            return false;
        }
        return true;
    }

    private static void warmRequestedCacheAsync() {
        if (requestedCacheWarmed) {
            return;
        }
        NETWORK_EXECUTOR.execute(() -> {
            if (requestedCacheWarmed) {
                return;
            }
            SharedPreferences prefs = getPrefs();
            if (prefs == null) {
                return;
            }
            try {
                java.util.Map<String, ?> all = prefs.getAll();
                long now = System.currentTimeMillis();
                for (java.util.Map.Entry<String, ?> entry : all.entrySet()) {
                    if (entry.getKey() != null && entry.getKey().startsWith(KEY_PREFIX) && entry.getValue() instanceof Long) {
                        long val = (Long) entry.getValue();
                        if (val > 0L && (now - val) <= REQUEST_TTL_MS) {
                            requestedCache.putIfAbsent(entry.getKey(), val);
                        }
                    }
                }
                requestedCacheWarmed = true;
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
        });
    }

    public static void markRequested(long canonicalId) {
        markRequested(canonicalId, PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL);
    }

    public static void markRequested(long canonicalId, PuregramReviewPolicy.RequestType type) {
        if (canonicalId == 0L) {
            return;
        }
        long now = System.currentTimeMillis();
        String key = cooldownKey(canonicalId, type);
        requestedCache.put(key, now);
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putLong(key, now).apply();
        }
    }

    public static void clearRequested(long canonicalId) {
        clearRequested(canonicalId, PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL);
    }

    public static void clearRequested(long canonicalId, PuregramReviewPolicy.RequestType type) {
        if (canonicalId == 0L) {
            return;
        }
        String key = cooldownKey(canonicalId, type);
        requestedCache.remove(key);
        boolean isAppeal = (type == null || type == PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL);
        if (isAppeal) {
            requestedCache.remove(KEY_PREFIX + canonicalId);
        }
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            SharedPreferences.Editor editor = prefs.edit().remove(key);
            if (isAppeal) {
                editor.remove(KEY_PREFIX + canonicalId);
            }
            editor.apply();
        }
    }

    /**
     * Triggers a throttled live cloud check when a channel/bot is in REVIEW state.
     * Relies on {@link ContentGuardManager} NotificationCenter broadcast to unlock the fragment.
     */
    public static void triggerReviewLiveCheckIfNeeded(
            ChannelAccessGate.Verdict verdict,
            long canonicalId,
            String username) {
        if (verdict != ChannelAccessGate.Verdict.REVIEW || !tryAcquireReviewLiveCheck(canonicalId)) {
            return;
        }
        ChannelAccessGate.queryLive(canonicalId, username, new CloudFetchCallback() {
            @Override
            public void onResult(ChannelStatus status, String reason) {
                // ChannelAccessGate.queryLive updates ContentGuardManager and broadcasts
                // NotificationCenter.puregramVerdictChanged on the UI thread when ALLOWED.
            }

            @Override
            public void onError(String error) {
            }
        });
    }

    private static boolean isFragmentAlive(BaseFragment fragment, FinishingChecker finishingChecker) {
        if (fragment == null
                || fragment.isFinished
                || (finishingChecker != null && finishingChecker.isFinishing())) {
            return false;
        }
        Activity activity = fragment.getParentActivity();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static void safeDismiss(PuregramReviewRequestSheet sheet) {
        if (sheet == null) {
            return;
        }
        try {
            if (sheet.isShowing()) {
                sheet.dismiss();
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    private static void showNoticeDialog(
            BaseFragment fragment,
            FinishingChecker finishingChecker,
            String title,
            String message) {
        if (!isFragmentAlive(fragment, finishingChecker)) {
            return;
        }
        try {
            AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
            b.setTitle(title);
            b.setMessage(message);
            b.setPositiveButton(LocaleController.getString(R.string.OK), null);
            fragment.showDialog(b.create());
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    private static boolean isTrustedBuiltInHost(String host) {
        if (TextUtils.isEmpty(host)) {
            return false;
        }
        String lowerHost = host.trim().toLowerCase(Locale.ROOT);
        String[] trustedUrls = new String[]{
                BuildVars.CLOUDFLARE_URL,
                PuregramConstants.DEFAULT_CLOUDFLARE_URL
        };
        for (String trusted : trustedUrls) {
            if (TextUtils.isEmpty(trusted)) {
                continue;
            }
            try {
                String trustedHost = new URL(trusted.trim()).getHost();
                if (!TextUtils.isEmpty(trustedHost) && lowerHost.equals(trustedHost.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
        }
        return false;
    }

    private static String resolveAppealEntityLabel(BaseFragment fragment, long canonicalId) {
        if (canonicalId > 0L) {
            return "البوت";
        }
        try {
            long rawChatId = canonicalId <= -1000000000000L
                    ? -(canonicalId + 1000000000000L)
                    : -canonicalId;
            TLRPC.Chat chat = MessagesController.getInstance(fragment.getCurrentAccount()).getChat(rawChatId);
            if (chat != null && !ChatObject.isChannelAndNotMegaGroup(chat)) {
                return "المجموعة";
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
        return "القناة";
    }

    /**
     * Shared UI handler for the manual review request button across ChatActivity,
     * ProfileActivity, and TopicsFragment, with strict fragment lifecycle guards.
     */
    public static void handleReviewButtonClick(
            BaseFragment fragment,
            FinishingChecker finishingChecker,
            PuregramGateView gateView,
            long canonicalId,
            String title,
            String username,
            ChannelAccessGate.Verdict currentVerdict) {
        handleReviewButtonClick(fragment, finishingChecker, gateView, canonicalId, null, title, username, currentVerdict);
    }

    /**
     * Shared UI handler supporting both {@link PuregramGateView} and modal AlertDialogs
     * (where {@code gateView} may be {@code null}), with optional explicit {@code entityLabel}.
     */
    public static void handleReviewButtonClick(
            BaseFragment fragment,
            @Nullable FinishingChecker finishingChecker,
            @Nullable PuregramGateView gateView,
            long canonicalId,
            @Nullable String entityLabelOverride,
            @Nullable String title,
            @Nullable String username,
            ChannelAccessGate.Verdict currentVerdict) {
        if (!isFragmentAlive(fragment, finishingChecker) || canonicalId == 0L) {
            return;
        }
        final String entityLabel = !TextUtils.isEmpty(entityLabelOverride)
                ? entityLabelOverride
                : resolveAppealEntityLabel(fragment, canonicalId);
        final boolean isBot = canonicalId > 0L;
        if (isRequested(canonicalId, PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL)) {
            if (gateView != null && gateView.getCanonicalId() == canonicalId) {
                gateView.refreshReviewButtonState();
            } else {
                showNoticeDialog(
                        fragment,
                        finishingChecker,
                        "طلب المراجعة",
                        isBot
                                ? "تم إرسال طلب مراجعة لهذا البوت مؤخراً وهو قيد المراجعة."
                                : "تم إرسال طلب مراجعة لهذه " + entityLabel + " مؤخراً وهي قيد المراجعة.");
            }
            return;
        }

        final String currentStatus = (currentVerdict == ChannelAccessGate.Verdict.REVIEW) ? "review" : "blocked";
        final WeakReference<BaseFragment> fragmentRef = new WeakReference<>(fragment);
        final WeakReference<PuregramGateView> gateViewRef = gateView != null ? new WeakReference<>(gateView) : null;

        PuregramReviewRequestSheet sheet = new PuregramReviewRequestSheet(
                fragment.getParentActivity(),
                fragment.getResourceProvider(),
                PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL,
                entityLabel,
                title,
                username,
                (category, userReason, activeSheet) -> {
                    BaseFragment frag = fragmentRef.get();
                    PuregramGateView gv = gateViewRef != null ? gateViewRef.get() : null;
                    if (!isFragmentAlive(frag, finishingChecker)) {
                        safeDismiss(activeSheet);
                        return;
                    }
                    final WeakReference<PuregramReviewRequestSheet> sheetRef = new WeakReference<>(activeSheet);
                    activeSheet.setSubmitting(true);
                    if (gv != null && gv.getCanonicalId() == canonicalId) {
                        gv.setReviewRequestSubmitting(true);
                    }
                    submitRequest(
                            canonicalId,
                            title,
                            username,
                            currentStatus,
                            PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL,
                            category,
                            userReason,
                            new SubmissionCallback() {
                                @Override
                                public void onSuccess(ReviewSubmissionOutcome outcome) {
                                    BaseFragment cbFrag = fragmentRef.get();
                                    PuregramGateView cbGate = gateViewRef != null ? gateViewRef.get() : null;
                                    PuregramReviewRequestSheet cbSheet = sheetRef.get();
                                    if (cbSheet != null) {
                                        cbSheet.setSubmitting(false);
                                        safeDismiss(cbSheet);
                                    }
                                    if (!isFragmentAlive(cbFrag, finishingChecker)) {
                                        return;
                                    }
                                    if (outcome == ReviewSubmissionOutcome.ALREADY_ALLOWED) {
                                        ContentGuardManager.getInstance().updateCacheAfterScan(canonicalId, username, true);
                                    } else if (outcome == ReviewSubmissionOutcome.ALREADY_BLOCKED) {
                                        if (cbGate != null && cbGate.getCanonicalId() == canonicalId) {
                                            cbGate.refreshReviewButtonState();
                                        }
                                        showNoticeDialog(
                                                cbFrag,
                                                finishingChecker,
                                                "طلب المراجعة",
                                                "لا يزال هذا العنصر محظوراً حالياً. يمكنك المحاولة لاحقاً.");
                                    } else {
                                        if (cbGate != null && cbGate.getCanonicalId() == canonicalId) {
                                            cbGate.refreshReviewButtonState();
                                        }
                                        showNoticeDialog(
                                                cbFrag,
                                                finishingChecker,
                                                "طلب المراجعة",
                                                "تم إرسال طلب المراجعة بنجاح وسيتم مراجعته من الإدارة.");
                                    }
                                }

                                @Override
                                public void onError(String userMessage) {
                                    BaseFragment cbFrag = fragmentRef.get();
                                    PuregramGateView cbGate = gateViewRef != null ? gateViewRef.get() : null;
                                    PuregramReviewRequestSheet cbSheet = sheetRef.get();
                                    if (cbSheet != null) {
                                        cbSheet.setSubmitting(false);
                                    }
                                    if (!isFragmentAlive(cbFrag, finishingChecker)
                                            || (cbSheet != null && !cbSheet.isShowing() && cbGate == null)) {
                                        safeDismiss(cbSheet);
                                        return;
                                    }
                                    if (cbGate != null && cbGate.getCanonicalId() == canonicalId) {
                                        cbGate.setReviewRequestSubmitting(false);
                                    }
                                    showNoticeDialog(cbFrag, finishingChecker, "طلب المراجعة", userMessage);
                                }
                            });
                });
        fragment.showDialog(sheet);
    }

    /**
     * Opens the structured violation report BottomSheet for an ALLOWED channel, group, or bot.
     */
    public static void handleReportButtonClick(
            BaseFragment fragment,
            long canonicalId,
            String entityLabel,
            String title,
            String username) {
        if (!isFragmentAlive(fragment, null) || canonicalId == 0L) {
            return;
        }
        final String safeEntityLabel = !TextUtils.isEmpty(entityLabel) ? entityLabel : "القناة";
        final boolean isBot = "البوت".equals(safeEntityLabel);
        if (isRequested(canonicalId, PuregramReviewPolicy.RequestType.VIOLATION_REPORT)) {
            showNoticeDialog(
                    fragment,
                    null,
                    "إبلاغ عن مخالفة",
                    isBot
                            ? "تم إرسال بلاغ عن هذا البوت مؤخراً وهو قيد المراجعة."
                            : "تم إرسال بلاغ عن هذه " + safeEntityLabel + " مؤخراً وهي قيد المراجعة.");
            return;
        }

        final WeakReference<BaseFragment> fragmentRef = new WeakReference<>(fragment);

        PuregramReviewRequestSheet sheet = new PuregramReviewRequestSheet(
                fragment.getParentActivity(),
                fragment.getResourceProvider(),
                PuregramReviewPolicy.RequestType.VIOLATION_REPORT,
                safeEntityLabel,
                title,
                username,
                (category, userReason, activeSheet) -> {
                    BaseFragment frag = fragmentRef.get();
                    if (!isFragmentAlive(frag, null)) {
                        safeDismiss(activeSheet);
                        return;
                    }
                    final WeakReference<PuregramReviewRequestSheet> sheetRef = new WeakReference<>(activeSheet);
                    activeSheet.setSubmitting(true);
                    submitRequest(
                            canonicalId,
                            title,
                            username,
                            "allowed",
                            PuregramReviewPolicy.RequestType.VIOLATION_REPORT,
                            category,
                            userReason,
                            new SubmissionCallback() {
                                @Override
                                public void onSuccess(ReviewSubmissionOutcome outcome) {
                                    BaseFragment cbFrag = fragmentRef.get();
                                    PuregramReviewRequestSheet cbSheet = sheetRef.get();
                                    if (cbSheet != null) {
                                        cbSheet.setSubmitting(false);
                                        safeDismiss(cbSheet);
                                    }
                                    if (!isFragmentAlive(cbFrag, null)) {
                                        return;
                                    }
                                    if (outcome == ReviewSubmissionOutcome.ALREADY_BLOCKED) {
                                        ContentGuardManager.getInstance().updateCacheAfterScan(canonicalId, username, false);
                                        showNoticeDialog(
                                                cbFrag,
                                                null,
                                                "إبلاغ عن مخالفة",
                                                isBot
                                                        ? "هذا البوت محظور بالفعل وتم تحديث حالته."
                                                        : "هذه " + safeEntityLabel + " محظورة بالفعل وتم تحديث حالتها.");
                                    } else if (outcome == ReviewSubmissionOutcome.ALREADY_ALLOWED) {
                                        showNoticeDialog(
                                                cbFrag,
                                                null,
                                                "إبلاغ عن مخالفة",
                                                isBot
                                                        ? "هذا البوت مسموح حالياً وفق آخر مراجعة."
                                                        : "هذه " + safeEntityLabel + " مسموحة حالياً وفق آخر مراجعة.");
                                    } else {
                                        showNoticeDialog(
                                                cbFrag,
                                                null,
                                                "إبلاغ عن مخالفة",
                                                "تم إرسال البلاغ بنجاح وسيتم مراجعته من الإدارة.");
                                    }
                                }

                                @Override
                                public void onError(String userMessage) {
                                    BaseFragment cbFrag = fragmentRef.get();
                                    PuregramReviewRequestSheet cbSheet = sheetRef.get();
                                    if (cbSheet != null) {
                                        cbSheet.setSubmitting(false);
                                    }
                                    if (!isFragmentAlive(cbFrag, null)) {
                                        safeDismiss(cbSheet);
                                        return;
                                    }
                                    showNoticeDialog(cbFrag, null, "إبلاغ عن مخالفة", userMessage);
                                }
                            });
                });
        fragment.showDialog(sheet);
    }

    /**
     * Backward-compatible overload for legacy callers.
     * @deprecated Use {@link #submitRequest} with explicit category and validated reason.
     */
    @Deprecated
    public static void submitReviewRequest(
            long canonicalId,
            String title,
            String username,
            String currentStatus,
            String reason,
            ReviewRequestCallback callback) {
        SubmissionCallback wrapped = callback == null ? null : new SubmissionCallback() {
            @Override
            public void onSuccess(ReviewSubmissionOutcome outcome) {
                callback.onSuccess(outcome == ReviewSubmissionOutcome.ALREADY_ALLOWED);
            }

            @Override
            public void onError(String userMessage) {
                callback.onError(userMessage);
            }
        };
        submitRequest(
                canonicalId,
                title,
                username,
                currentStatus,
                PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL,
                "",
                reason,
                wrapped);
    }

    public static void submitRequest(
            long canonicalId,
            String title,
            String username,
            String currentStatus,
            PuregramReviewPolicy.RequestType requestType,
            String category,
            String userReason,
            SubmissionCallback callback) {
        if (canonicalId == 0L) {
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() ->
                        callback.onError(PuregramErrorSanitizer.sanitizeForRequest(null)));
            }
            return;
        }

        final PuregramReviewPolicy.RequestType effectiveType =
                requestType != null ? requestType : PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL;
        final String flightKey = inFlightKey(canonicalId, effectiveType);
        final String cleanReason = userReason != null ? userReason : "";
        final String cleanCategory = category != null ? category : "";

        final boolean shouldStartNetwork;
        final boolean quotaExhausted;
        PuregramReviewPolicy.Reservation reservation = null;
        synchronized (inFlightRequests) {
            List<SubmissionCallback> callbacks = inFlightRequests.get(flightKey);
            if (callbacks != null) {
                if (callback != null) {
                    callbacks.add(callback);
                }
                shouldStartNetwork = false;
                quotaExhausted = false;
            } else {
                reservation = PuregramReviewPolicy.reserveDailySlot();
                if (reservation == null) {
                    shouldStartNetwork = false;
                    quotaExhausted = true;
                } else {
                    List<SubmissionCallback> list = new ArrayList<>();
                    if (callback != null) {
                        list.add(callback);
                    }
                    inFlightRequests.put(flightKey, list);
                    shouldStartNetwork = true;
                    quotaExhausted = false;
                }
            }
        }

        if (quotaExhausted) {
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onError(
                        "استنفدت الحد اليومي للطلبات (" + PuregramReviewPolicy.MAX_DAILY_REQUESTS
                                + " من " + PuregramReviewPolicy.MAX_DAILY_REQUESTS + "). يمكنك الإرسال مجدداً غداً."));
            }
            return;
        }

        if (!shouldStartNetwork) {
            return;
        }

        final PuregramReviewPolicy.Reservation activeReservation = reservation;
        try {
            NETWORK_EXECUTOR.execute(() -> {
                HttpURLConnection conn = null;
                try {
                    String baseUrl = PuregramConfig.getInstance().getCloudflareUrl();
                    if (TextUtils.isEmpty(baseUrl)
                            || !baseUrl.trim().toLowerCase(Locale.ROOT).startsWith("https://")) {
                        baseUrl = PuregramConstants.DEFAULT_CLOUDFLARE_URL;
                    }
                    baseUrl = baseUrl.trim().replaceAll("/+$", "");

                    URL url = new URL(baseUrl + "/review-request");
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

                    String secret = PuregramConfig.getInstance().getSharedSecret();
                    boolean isBuiltInSecret = !TextUtils.isEmpty(secret)
                            && secret.equals(BuildVars.PUREGRAM_SHARED_SECRET);
                    if (!TextUtils.isEmpty(secret) && (!isBuiltInSecret || isTrustedBuiltInHost(url.getHost()))) {
                        conn.setRequestProperty("Authorization", "Bearer " + secret);
                    }

                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(15000);
                    conn.setDoOutput(true);

                    JSONObject payload = new JSONObject();
                    payload.put("channelId", String.valueOf(canonicalId));
                    payload.put("title", title != null ? title : "");
                    payload.put("username", username != null ? username : "");
                    payload.put("currentStatus", currentStatus != null ? currentStatus : "");
                    payload.put("requestType", effectiveType.getApiValue());
                    payload.put("category", cleanCategory);
                    payload.put("userReason", cleanReason);
                    payload.put("reason", cleanReason);

                    byte[] postBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(postBytes);
                    }

                    int code = conn.getResponseCode();
                    InputStream stream = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
                    StringBuilder resp = new StringBuilder();
                    if (stream != null) {
                        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                resp.append(line);
                            }
                        }
                    }

                    if (code >= 200 && code < 300) {
                        JSONObject json = resp.length() > 0 ? new JSONObject(resp.toString()) : new JSONObject();
                        boolean success = json.optBoolean("success", false);
                        if (success) {
                            boolean alreadyAllowed = json.optBoolean("alreadyAllowed", false);
                            boolean alreadyBlocked = json.optBoolean("alreadyBlocked", false);
                            final ReviewSubmissionOutcome outcome;
                            if (alreadyAllowed) {
                                outcome = ReviewSubmissionOutcome.ALREADY_ALLOWED;
                                PuregramReviewPolicy.releaseDailySlot(activeReservation);
                            } else if (alreadyBlocked) {
                                outcome = ReviewSubmissionOutcome.ALREADY_BLOCKED;
                                PuregramReviewPolicy.releaseDailySlot(activeReservation);
                            } else {
                                outcome = ReviewSubmissionOutcome.SUBMITTED;
                                PuregramReviewPolicy.commitDailySubmission(activeReservation);
                                markRequested(canonicalId, effectiveType);
                            }
                            dispatchSuccess(flightKey, outcome);
                            return;
                        }
                        String err = json.optString("error", "HTTP " + code);
                        PuregramReviewPolicy.releaseDailySlot(activeReservation);
                        dispatchError(flightKey, PuregramErrorSanitizer.sanitizeForRequest(err));
                    } else {
                        String rawErr = "HTTP " + code;
                        if (resp.length() > 0) {
                            try {
                                JSONObject errJson = new JSONObject(resp.toString());
                                String jsonErr = errJson.optString("error", "");
                                if (!TextUtils.isEmpty(jsonErr)) {
                                    rawErr = jsonErr;
                                }
                            } catch (Exception e) {
                                if (BuildVars.LOGS_ENABLED) {
                                    FileLog.e(e);
                                }
                            }
                        }
                        PuregramReviewPolicy.releaseDailySlot(activeReservation);
                        dispatchError(flightKey, PuregramErrorSanitizer.sanitizeForRequest(rawErr));
                    }
                } catch (Exception e) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.e(e);
                    }
                    String raw = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    PuregramReviewPolicy.releaseDailySlot(activeReservation);
                    dispatchError(flightKey, PuregramErrorSanitizer.sanitizeForRequest(raw));
                } finally {
                    PuregramReviewPolicy.releaseDailySlot(activeReservation);
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            });
        } catch (Throwable t) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(t);
            }
            PuregramReviewPolicy.releaseDailySlot(activeReservation);
            String raw = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            dispatchError(flightKey, PuregramErrorSanitizer.sanitizeForRequest(raw));
        }
    }

    private static void dispatchSuccess(String flightKey, ReviewSubmissionOutcome outcome) {
        List<SubmissionCallback> callbacks;
        synchronized (inFlightRequests) {
            callbacks = inFlightRequests.remove(flightKey);
        }
        if (callbacks == null || callbacks.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (SubmissionCallback cb : callbacks) {
                cb.onSuccess(outcome);
            }
        });
    }

    private static void dispatchError(String flightKey, String sanitizedError) {
        List<SubmissionCallback> callbacks;
        synchronized (inFlightRequests) {
            callbacks = inFlightRequests.remove(flightKey);
        }
        if (callbacks == null || callbacks.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (SubmissionCallback cb : callbacks) {
                cb.onError(sanitizedError);
            }
        });
    }
}

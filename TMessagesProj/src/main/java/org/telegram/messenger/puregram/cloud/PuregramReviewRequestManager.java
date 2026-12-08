package org.telegram.messenger.puregram.cloud;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.ui.PuregramGateView;
import org.telegram.messenger.puregram.util.PuregramErrorSanitizer;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
 * Manages manual review requests for BLOCKED / REVIEW channels & bots.
 * Persists per-channel request state in SharedPreferences with a 7-day TTL,
 * deduplicates in-flight submissions, and executes network I/O on a dedicated ExecutorService.
 */
public final class PuregramReviewRequestManager {

    private static final String PREFS_NAME = "puregram_review_requests";
    private static final String KEY_PREFIX = "requested_ts_";
    private static final long REQUEST_TTL_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long REVIEW_LIVE_CHECK_THROTTLE_MS = 30_000L;

    private static final ExecutorService NETWORK_EXECUTOR = Executors.newFixedThreadPool(2);
    private static final ConcurrentHashMap<Long, Long> lastReviewLiveCheckMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, List<ReviewRequestCallback>> inFlightRequests = new ConcurrentHashMap<>();

    public interface FinishingChecker {
        boolean isFinishing();
    }

    public interface ReviewRequestCallback {
        void onSuccess(boolean alreadyAllowed);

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

    public static boolean isRequested(long canonicalId) {
        if (canonicalId == 0L) {
            return false;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return false;
        }
        long ts = prefs.getLong(KEY_PREFIX + canonicalId, 0L);
        if (ts <= 0L) {
            return false;
        }
        if (System.currentTimeMillis() - ts > REQUEST_TTL_MS) {
            prefs.edit().remove(KEY_PREFIX + canonicalId).apply();
            return false;
        }
        return true;
    }

    public static void markRequested(long canonicalId) {
        if (canonicalId == 0L) {
            return;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().putLong(KEY_PREFIX + canonicalId, System.currentTimeMillis()).apply();
        }
    }

    public static void clearRequested(long canonicalId) {
        if (canonicalId == 0L) {
            return;
        }
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit().remove(KEY_PREFIX + canonicalId).apply();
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
        if (fragment == null || gateView == null
                || (finishingChecker != null && finishingChecker.isFinishing())
                || fragment.getParentActivity() == null) {
            return;
        }
        String currentStatus = (currentVerdict == ChannelAccessGate.Verdict.REVIEW) ? "review" : "blocked";
        gateView.setReviewRequestSubmitting(true);
        submitReviewRequest(canonicalId, title, username, currentStatus, "", new ReviewRequestCallback() {
            @Override
            public void onSuccess(boolean alreadyAllowed) {
                if ((finishingChecker != null && finishingChecker.isFinishing())
                        || fragment.getParentActivity() == null) {
                    return;
                }
                if (alreadyAllowed) {
                    ContentGuardManager.getInstance().updateCacheAfterScan(canonicalId, username, true);
                } else {
                    gateView.markReviewRequestSubmitted();
                }
            }

            @Override
            public void onError(String userMessage) {
                if ((finishingChecker != null && finishingChecker.isFinishing())
                        || fragment.getParentActivity() == null) {
                    return;
                }
                gateView.setReviewRequestSubmitting(false);
                AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
                b.setTitle("طلب المراجعة");
                b.setMessage(userMessage);
                b.setPositiveButton(LocaleController.getString(R.string.OK), null);
                fragment.showDialog(b.create());
            }
        });
    }

    public static void submitReviewRequest(
            long canonicalId,
            String title,
            String username,
            String currentStatus,
            String reason,
            ReviewRequestCallback callback) {
        if (canonicalId == 0L) {
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() ->
                        callback.onError(PuregramErrorSanitizer.sanitizeForRequest(null)));
            }
            return;
        }

        final boolean shouldStartNetwork;
        synchronized (inFlightRequests) {
            List<ReviewRequestCallback> callbacks = inFlightRequests.get(canonicalId);
            if (callbacks != null) {
                if (callback != null) {
                    callbacks.add(callback);
                }
                shouldStartNetwork = false;
            } else {
                List<ReviewRequestCallback> list = new ArrayList<>();
                if (callback != null) {
                    list.add(callback);
                }
                inFlightRequests.put(canonicalId, list);
                shouldStartNetwork = true;
            }
        }

        if (!shouldStartNetwork) {
            return;
        }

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
                if (TextUtils.isEmpty(secret)) {
                    secret = BuildVars.PUREGRAM_SHARED_SECRET;
                }
                if (!TextUtils.isEmpty(secret)) {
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
                payload.put("reason", reason != null ? reason : "");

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
                        if (!alreadyAllowed) {
                            markRequested(canonicalId);
                        }
                        dispatchSuccess(canonicalId, alreadyAllowed);
                        return;
                    }
                    String err = json.optString("error", "HTTP " + code);
                    dispatchError(canonicalId, PuregramErrorSanitizer.sanitizeForRequest(err));
                } else {
                    String rawErr = "HTTP " + code;
                    if (resp.length() > 0) {
                        try {
                            JSONObject errJson = new JSONObject(resp.toString());
                            String jsonErr = errJson.optString("error", "");
                            if (!TextUtils.isEmpty(jsonErr)) {
                                rawErr = jsonErr;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    dispatchError(canonicalId, PuregramErrorSanitizer.sanitizeForRequest(rawErr));
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                String raw = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                dispatchError(canonicalId, PuregramErrorSanitizer.sanitizeForRequest(raw));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    private static void dispatchSuccess(long canonicalId, boolean alreadyAllowed) {
        List<ReviewRequestCallback> callbacks;
        synchronized (inFlightRequests) {
            callbacks = inFlightRequests.remove(canonicalId);
        }
        if (callbacks == null || callbacks.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (ReviewRequestCallback cb : callbacks) {
                cb.onSuccess(alreadyAllowed);
            }
        });
    }

    private static void dispatchError(long canonicalId, String sanitizedError) {
        List<ReviewRequestCallback> callbacks;
        synchronized (inFlightRequests) {
            callbacks = inFlightRequests.remove(canonicalId);
        }
        if (callbacks == null || callbacks.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (ReviewRequestCallback cb : callbacks) {
                cb.onError(sanitizedError);
            }
        });
    }
}

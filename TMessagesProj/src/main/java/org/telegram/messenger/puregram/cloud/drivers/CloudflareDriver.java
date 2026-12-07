package org.telegram.messenger.puregram.cloud.drivers;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.puregram.cloud.CloudBulkSyncCallback;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.cloud.CloudFetchCallback;
import org.telegram.messenger.puregram.cloud.CloudSaveCallback;
import org.telegram.messenger.puregram.cloud.ICloudStorageDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CloudflareDriver: محرك التخزين السحابي فائق السرعة عبر Cloudflare Workers + D1 Database.
 * يدعم الانتقال الاحتياطي التلقائي (Automatic Failover) إلى Supabase في حال تعذر الاتصال بـ Cloudflare.
 */
public class CloudflareDriver implements ICloudStorageDriver {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SupabaseDriver getFallbackDriver() {
        ICloudStorageDriver driver = CloudChannelSaver.getDriver(PuregramConstants.CLOUD_SUPABASE);
        if (driver instanceof SupabaseDriver) {
            return (SupabaseDriver) driver;
        }
        return null;
    }

    @Override
    public String getProviderName() {
        return PuregramConstants.CLOUD_CLOUDFLARE;
    }

    private String getWorkerBaseUrl() {
        String url = PuregramConfig.getInstance().getCloudflareUrl();
        if (TextUtils.isEmpty(url)) {
            url = PuregramConstants.DEFAULT_CLOUDFLARE_URL;
        }
        return url.replaceAll("/+$", "");
    }

    @Override
    public boolean isConfigured() {
        return !TextUtils.isEmpty(getWorkerBaseUrl());
    }

    @Override
    public void saveScanResult(TLRPC.Chat chat, ChannelScanResult result, CloudSaveCallback callback) {
        if (chat == null || result == null || result.hasError()) {
            if (callback != null) callback.onError("بيانات القناة أو الفحص غير صالحة.");
            return;
        }
        long channelId = ChannelAccessGate.canonicalIdForChat(chat);
        if (channelId == 0) {
            channelId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
        }
        String username = chat.username != null ? chat.username : "";
        saveScanResult(channelId, username, result, callback);
    }

    @Override
    public void saveScanResult(long channelId, String username, ChannelScanResult result, CloudSaveCallback callback) {
        if (result == null || result.hasError()) {
            if (callback != null) callback.onError("نتيجة الفحص غير صالحة.");
            return;
        }

        executor.execute(() -> {
            HttpURLConnection conn = null;
            boolean fallbackAttempted = false;
            try {
                String status = result.isBanned() ? "blocked" : (result.isFailClosedReview() ? "review" : "allowed");
                String uName = username != null ? username : "";

                String baseUrl = getWorkerBaseUrl();
                URL url = new URL(baseUrl + "/channels");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                String key = PuregramConfig.getInstance().getCloudKey();
                if (TextUtils.isEmpty(key)) {
                    key = PuregramConfig.getInstance().getSharedSecret();
                }
                if (!TextUtils.isEmpty(key)) {
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                }
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setDoOutput(true);

                JSONObject payload = new JSONObject();
                payload.put("channel_id", channelId);
                payload.put("username", uName);
                payload.put("status", status);
                payload.put("ban_reason", result.reason != null ? result.reason : "");
                payload.put("confidence_score", result.confidence);
                payload.put("evidence_summary", result.details != null ? result.details : "");
                payload.put("reviewed_by", result.provider != null ? result.provider : "AI");
                payload.put("updated_at", System.currentTimeMillis());

                PuregramLog.d("CLOUD_POST", "Sending POST to Cloudflare Worker (" + url + ") -> channel_id=" + channelId + ", status=" + status + ", confidence=" + result.confidence + ", reason=" + result.reason);
                byte[] postData = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(postData);
                }

                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    PuregramLog.d("CLOUD_SUCCESS", "Cloudflare D1 Worker response: HTTP " + code + " OK! channel_id=" + channelId + " saved with status=" + status);
                    if (callback != null) mainHandler.post(callback::onSuccess);
                } else {
                    fallbackAttempted = true;
                    SupabaseDriver fallback = getFallbackDriver();
                    if (fallback != null && fallback.isConfigured()) {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " for channel_id=" + channelId + ". Attempting fallback to Supabase...");
                        fallback.saveScanResult(channelId, uName, result, callback);
                    } else {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " for channel_id=" + channelId + ".");
                        if (callback != null) mainHandler.post(() -> callback.onError("Cloudflare HTTP " + code));
                    }
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                if (!fallbackAttempted) {
                    SupabaseDriver fallback = getFallbackDriver();
                    if (fallback != null && fallback.isConfigured()) {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare save exception for channel_id=" + channelId + ": " + e.getMessage() + ". Attempting fallback to Supabase...");
                        fallback.saveScanResult(channelId, username != null ? username : "", result, callback);
                        return;
                    } else {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare save exception for channel_id=" + channelId + ": " + e.getMessage() + ".");
                    }
                }
                if (callback != null) mainHandler.post(() -> callback.onError("خطأ في Cloudflare: " + e.getMessage()));
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    @Override
    public void queryChannel(long canonicalId, String username, CloudFetchCallback callback) {
        executor.execute(() -> {
            HttpURLConnection conn = null;
            boolean fallbackAttempted = false;
            try {
                String baseUrl = getWorkerBaseUrl();
                URL url = new URL(baseUrl + "/channels/" + canonicalId);
                PuregramLog.d("CLOUD_QUERY", "Querying Cloudflare D1 for canonicalId=" + canonicalId + " (" + url + ")");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                String key = PuregramConfig.getInstance().getCloudKey();
                if (TextUtils.isEmpty(key)) {
                    key = PuregramConfig.getInstance().getSharedSecret();
                }
                if (!TextUtils.isEmpty(key)) {
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                }
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);

                int code = conn.getResponseCode();
                if (code == 200) {
                    try (InputStream is = conn.getInputStream();
                         BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line);
                        }

                        JSONObject obj = new JSONObject(sb.toString());
                        String statusStr = obj.optString("status");
                        String reason = obj.optString("ban_reason");
                        ChannelStatus st;
                        if ("allowed".equalsIgnoreCase(statusStr)) {
                            st = ChannelStatus.ALLOWED;
                        } else if ("review".equalsIgnoreCase(statusStr)) {
                            st = ChannelStatus.REVIEW;
                        } else {
                            st = ChannelStatus.BLOCKED;
                        }
                        PuregramLog.d("CLOUD_QUERY_RESULT", "Cloudflare D1 query result: canonicalId=" + canonicalId + " -> status=" + statusStr + " (mapped: " + st + ")");
                        if (callback != null) mainHandler.post(() -> callback.onResult(st, reason));
                    }
                    return;
                }

                fallbackAttempted = true;
                SupabaseDriver fallback = getFallbackDriver();
                if (code == 404) {
                    if (fallback != null && fallback.isConfigured()) {
                        fallback.queryChannel(canonicalId, username, callback);
                        return;
                    }
                    if (callback != null) mainHandler.post(() -> callback.onResult(ChannelStatus.UNKNOWN, null));
                    return;
                }

                if (fallback != null && fallback.isConfigured()) {
                    PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " for channel_id=" + canonicalId + ". Attempting fallback to Supabase...");
                    fallback.queryChannel(canonicalId, username, callback);
                } else {
                    PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " for channel_id=" + canonicalId + ".");
                    if (callback != null) mainHandler.post(() -> callback.onResult(ChannelStatus.UNKNOWN, null));
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                if (!fallbackAttempted) {
                    SupabaseDriver fallback = getFallbackDriver();
                    if (fallback != null && fallback.isConfigured()) {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare query exception for channel_id=" + canonicalId + ": " + e.getMessage() + ". Attempting fallback to Supabase...");
                        fallback.queryChannel(canonicalId, username, callback);
                        return;
                    } else {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare query exception for channel_id=" + canonicalId + ": " + e.getMessage() + ".");
                    }
                }
                if (callback != null) mainHandler.post(() -> callback.onError(e.getMessage()));
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    @Override
    public void fetchAllRules(CloudBulkSyncCallback callback) {
        executor.execute(() -> {
            HttpURLConnection conn = null;
            boolean fallbackAttempted = false;
            try {
                String baseUrl = getWorkerBaseUrl();
                long lastCursor = PuregramConfig.getInstance().getLastChannelsSyncCursor();
                int cachedCount = org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance().getCachedRuleCount();
                boolean useDelta = lastCursor > 0L && cachedCount > 0;
                String requestUrl;
                if (useDelta) {
                    long sinceParam = Math.max(1L, lastCursor - 1000L);
                    requestUrl = baseUrl + "/channels?since=" + sinceParam;
                } else {
                    requestUrl = baseUrl + "/channels";
                }
                URL url = new URL(requestUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                String key = PuregramConfig.getInstance().getCloudKey();
                if (TextUtils.isEmpty(key)) {
                    key = PuregramConfig.getInstance().getSharedSecret();
                }
                if (!TextUtils.isEmpty(key)) {
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                }
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(12000);

                int code = conn.getResponseCode();
                if (code == 200) {
                    long serverCursor = 0L;
                    String cursorHeader = conn.getHeaderField("X-Sync-Cursor");
                    if (!TextUtils.isEmpty(cursorHeader)) {
                        try {
                            serverCursor = Long.parseLong(cursorHeader.trim());
                        } catch (NumberFormatException ignored) {}
                    }

                    JSONArray array;
                    try (InputStream is = conn.getInputStream();
                         BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line);
                        }
                        array = new JSONArray(sb.toString());
                    }

                    if (useDelta && array.length() == 0) {
                        if (serverCursor > lastCursor) {
                            PuregramConfig.getInstance().setLastChannelsSyncCursor(serverCursor);
                        }
                        PuregramLog.d("CLOUD_SYNC", "Cloudflare delta sync returned 0 changed rules (cursor=" + Math.max(lastCursor, serverCursor) + "). Skipping cache write.");
                        if (callback != null) mainHandler.post(() -> callback.onSyncSuccess(0));
                        return;
                    }

                    java.util.Map<Long, Boolean> idRules = new java.util.HashMap<>();
                    java.util.Map<String, Boolean> userRules = new java.util.HashMap<>();
                    java.util.Set<Long> reviewIds = new java.util.HashSet<>();
                    java.util.Set<String> reviewUsers = new java.util.HashSet<>();
                    long maxUpdatedAt = 0L;

                    for (int i = 0; i < array.length(); i++) {
                        try {
                            JSONObject obj = array.getJSONObject(i);
                            if (obj == null) continue;
                            long itemUpdatedAt = obj.optLong("updated_at", 0L);
                            if (itemUpdatedAt > maxUpdatedAt) {
                                maxUpdatedAt = itemUpdatedAt;
                            }
                            long id = obj.optLong("channel_id");
                            String username = obj.optString("username");
                            String statusStr = obj.optString("status");
                            boolean isReview = "review".equalsIgnoreCase(statusStr);
                            boolean allowed = "allowed".equalsIgnoreCase(statusStr);

                            if (id != 0) {
                                idRules.put(id, allowed);
                                if (isReview) {
                                    reviewIds.add(id);
                                }
                            }
                            if (!TextUtils.isEmpty(username)) {
                                String lower = username.toLowerCase();
                                userRules.put(lower, allowed);
                                if (isReview) {
                                    reviewUsers.add(lower);
                                }
                            }
                        } catch (Exception ignored) {}
                    }

                    org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance().updateBatchCache(idRules, userRules);
                    if (!reviewIds.isEmpty() || !reviewUsers.isEmpty()) {
                        org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance().updateBatchReviewCache(reviewIds, reviewUsers);
                    }
                    long nextCursor = Math.max(serverCursor, maxUpdatedAt);
                    if (nextCursor > 0L && (!idRules.isEmpty() || !userRules.isEmpty() || useDelta)) {
                        org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance()
                                .runAfterDiskFlush(() -> PuregramConfig.getInstance().setLastChannelsSyncCursor(nextCursor));
                    }
                    final int totalRules = array.length();
                    if (callback != null) mainHandler.post(() -> callback.onSyncSuccess(totalRules));
                } else {
                    fallbackAttempted = true;
                    SupabaseDriver fallback = getFallbackDriver();
                    if (fallback != null && fallback.isConfigured()) {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " during fetchAllRules. Attempting fallback to Supabase...");
                        fallback.fetchAllRules(callback);
                    } else {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare Worker returned HTTP " + code + " during fetchAllRules.");
                        if (callback != null) mainHandler.post(() -> callback.onSyncError("Cloudflare HTTP " + code));
                    }
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                if (!fallbackAttempted) {
                    SupabaseDriver fallback = getFallbackDriver();
                    if (fallback != null && fallback.isConfigured()) {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare fetchAllRules exception: " + e.getMessage() + ". Attempting fallback to Supabase...");
                        fallback.fetchAllRules(callback);
                        return;
                    } else {
                        PuregramLog.w("CLOUD_FAIL", "Cloudflare fetchAllRules exception: " + e.getMessage() + ".");
                    }
                }
                if (callback != null) mainHandler.post(() -> callback.onSyncError(e.getMessage()));
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {}
                }
            }
        });
    }
}

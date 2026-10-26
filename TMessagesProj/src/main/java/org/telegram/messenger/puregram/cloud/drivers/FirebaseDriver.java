package org.telegram.messenger.puregram.cloud.drivers;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.puregram.cloud.CloudBulkSyncCallback;
import org.telegram.messenger.puregram.cloud.CloudFetchCallback;
import org.telegram.messenger.puregram.cloud.CloudSaveCallback;
import org.telegram.messenger.puregram.cloud.ICloudStorageDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FirebaseDriver implements ICloudStorageDriver {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public String getProviderName() {
        return PuregramConstants.CLOUD_FIREBASE;
    }

    @Override
    public boolean isConfigured() {
        return !TextUtils.isEmpty(PuregramConfig.getInstance().getCloudUrl());
    }

    @Override
    public void saveScanResult(TLRPC.Chat chat, ChannelScanResult result, CloudSaveCallback callback) {
        if (chat == null || result == null || result.hasError()) {
            if (callback != null) callback.onError("بيانات القناة غير صالحة.");
            return;
        }
        long channelId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
        String username = chat.username != null ? chat.username : "";
        saveScanResult(channelId, username, result, callback);
    }

    @Override
    public void saveScanResult(long channelId, String username, ChannelScanResult result, CloudSaveCallback callback) {
        if (result == null || result.hasError()) {
            if (callback != null) callback.onError("نتيجة الفحص غير صالحة.");
            return;
        }

        if (!isConfigured()) {
            if (callback != null) callback.onError("رابط Firebase غير محدد في الإعدادات.");
            return;
        }

        executor.execute(() -> {
            try {
                String status = result.isBanned() ? "blocked" : (result.isFailClosedReview() ? "review" : "allowed");
                String uName = username != null ? username : "";

                String baseUrl = PuregramConfig.getInstance().getCloudUrl().replaceAll("/+$", "");
                String authKey = PuregramConfig.getInstance().getCloudKey();

                String targetUrl = baseUrl + "/channels/" + channelId + ".json";
                if (!TextUtils.isEmpty(authKey)) {
                    targetUrl += "?auth=" + authKey;
                }

                URL url = new URL(targetUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("PUT");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(15000);

                JSONObject payload = new JSONObject();
                payload.put("channel_id", channelId);
                payload.put("username", username);
                payload.put("status", status);
                payload.put("ban_reason", result.reason);
                payload.put("confidence_score", result.confidence);
                payload.put("evidence_summary", result.details);
                payload.put("updated_at", System.currentTimeMillis());

                byte[] postData = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(postData);
                }

                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    if (callback != null) mainHandler.post(callback::onSuccess);
                } else {
                    if (callback != null) mainHandler.post(() -> callback.onError("Firebase HTTP " + code));
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                if (callback != null) mainHandler.post(() -> callback.onError("خطأ في حفظ Firebase: " + e.getMessage()));
            }
        });
    }

    @Override
    public void queryChannel(long canonicalId, String username, CloudFetchCallback callback) {
        if (!isConfigured()) {
            if (callback != null) callback.onError("رابط Firebase غير محدد.");
            return;
        }

        executor.execute(() -> {
            try {
                String baseUrl = PuregramConfig.getInstance().getCloudUrl().replaceAll("/+$", "");
                String authKey = PuregramConfig.getInstance().getCloudKey();

                String targetUrl = baseUrl + "/channels/" + canonicalId + ".json";
                if (!TextUtils.isEmpty(authKey)) {
                    targetUrl += "?auth=" + authKey;
                }

                URL url = new URL(targetUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);

                int code = conn.getResponseCode();
                if (code == 200) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                    reader.close();

                    String resp = sb.toString().trim();
                    if (!resp.isEmpty() && !resp.equals("null")) {
                        JSONObject obj = new JSONObject(resp);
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
                        if (callback != null) mainHandler.post(() -> callback.onResult(st, reason));
                        return;
                    }
                }

                if (callback != null) mainHandler.post(() -> callback.onResult(ChannelStatus.UNKNOWN, null));
            } catch (Exception e) {
                if (callback != null) mainHandler.post(() -> callback.onError(e.getMessage()));
            }
        });
    }

    @Override
    public void fetchAllRules(CloudBulkSyncCallback callback) {
        if (!isConfigured()) {
            if (callback != null) callback.onSyncError("Firebase غير مهيأ");
            return;
        }

        executor.execute(() -> {
            try {
                String baseUrl = PuregramConfig.getInstance().getCloudUrl().replaceAll("/+$", "");
                String authKey = PuregramConfig.getInstance().getCloudKey();

                String targetUrl = baseUrl + "/channels.json";
                if (!TextUtils.isEmpty(authKey)) {
                    targetUrl += "?auth=" + authKey;
                }

                URL url = new URL(targetUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(20000);

                int code = conn.getResponseCode();
                if (code == 200) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                    reader.close();

                    String resp = sb.toString().trim();
                    if (!resp.isEmpty() && !resp.equals("null")) {
                        JSONObject root = new JSONObject(resp);
                        java.util.Map<Long, Boolean> idRules = new java.util.HashMap<>();
                        java.util.Map<String, Boolean> userRules = new java.util.HashMap<>();
                        java.util.Set<Long> reviewIds = new java.util.HashSet<>();
                        java.util.Set<String> reviewUsers = new java.util.HashSet<>();

                        java.util.Iterator<String> keys = root.keys();
                        int count = 0;
                        while (keys.hasNext()) {
                            String k = keys.next();
                            try {
                                JSONObject item = root.optJSONObject(k);
                                if (item != null) {
                                    count++;
                                    long id = item.optLong("channel_id");
                                    String username = item.optString("username");
                                    String status = item.optString("status");
                                    boolean isReview = "review".equalsIgnoreCase(status);
                                    boolean allowed = "allowed".equalsIgnoreCase(status);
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
                                }
                            } catch (Exception ignored) {
                                // Never crash on missing/malformed columns; skip the row.
                            }
                        }

                        org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance().updateBatchCache(idRules, userRules);
                        if (!reviewIds.isEmpty() || !reviewUsers.isEmpty()) {
                            org.telegram.messenger.puregram.guard.ContentGuardManager.getInstance().updateBatchReviewCache(reviewIds, reviewUsers);
                        }
                        final int finalCount = count;
                        if (callback != null) mainHandler.post(() -> callback.onSyncSuccess(finalCount));
                        return;
                    }
                    if (callback != null) mainHandler.post(() -> callback.onSyncSuccess(0));
                } else {
                    if (callback != null) mainHandler.post(() -> callback.onSyncError("Firebase HTTP " + code));
                }
            } catch (Exception e) {
                if (callback != null) mainHandler.post(() -> callback.onSyncError(e.getMessage()));
            }
        });
    }
}

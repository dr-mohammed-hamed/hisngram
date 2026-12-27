package org.telegram.messenger.puregram.ai;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelScanData;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.util.PuregramErrorSanitizer;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AIChannelAnalyzer {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final ExecutorService networkExecutor = Executors.newFixedThreadPool(4);

    public void analyzeChannel(TLRPC.Chat chat, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        if (chat == null) {
            callback.onError("معلومات القناة غير متوفرة.");
            return;
        }

        AIChannelFetcher.fetchChannelData(chat, progressCallback, new AIChannelFetcher.FetchCallback() {
            @Override
            public void onSuccess(ChannelScanData data) {
                int msgCount = data != null && data.textMessages != null ? data.textMessages.size() : 0;
                int photoCount = data != null && data.photoBytesList != null ? data.photoBytesList.size() : 0;
                boolean hasLogo = data != null && data.channelLogoBytes != null && data.channelLogoBytes.length > 0;
                PuregramLog.d("AI_SAMPLING", "Channel content sampled: " + msgCount + " messages, " + photoCount + " photos" + (hasLogo ? " (+ logo)" : "") + ". Dispatching to central AI Gateway.");
                dispatchToGateway(data, callback, progressCallback);
            }

            @Override
            public void onError(String error) {
                if ("CHANNEL_PRIVATE".equals(error)) {
                    mainHandler.post(() -> callback.onError("CHANNEL_PRIVATE"));
                } else {
                    mainHandler.post(() -> callback.onError("فشل جلب عينات القناة: " + error));
                }
            }
        });
    }

    public void analyzeBot(TLRPC.User bot, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        if (bot == null) {
            callback.onError("معلومات البوت غير متوفرة.");
            return;
        }

        AIBotFetcher.fetchBotData(bot, progressCallback, new AIBotFetcher.FetchCallback() {
            @Override
            public void onSuccess(ChannelScanData data) {
                int msgCount = data != null && data.textMessages != null ? data.textMessages.size() : 0;
                int photoCount = data != null && data.photoBytesList != null ? data.photoBytesList.size() : 0;
                boolean hasLogo = data != null && data.channelLogoBytes != null && data.channelLogoBytes.length > 0;
                PuregramLog.d("AI_SAMPLING", "Bot content sampled: " + msgCount + " messages, " + photoCount + " photos" + (hasLogo ? " (+ avatar)" : "") + ". Dispatching to central AI Gateway.");
                dispatchToGateway(data, callback, progressCallback);
            }

            @Override
            public void onError(String error) {
                mainHandler.post(() -> callback.onError("فشل جلب عينات البوت: " + error));
            }
        });
    }

    public int getConfiguredDriverCount() {
        return 5; // Groq -> Cerebras -> Gemini -> OpenRouter -> Nvidia NIM in Cloudflare Worker Gateway
    }

    private void dispatchToGateway(ChannelScanData data, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        if (progressCallback != null) {
            mainHandler.post(() -> progressCallback.onProgress(
                data.textMessages.size(), 20,
                data.photoBytesList.size(), data.photoBytesList.size(),
                "⚡ جاري الفحص عبر بوابة الذكاء الاصطناعي المركزية السريعة..."
            ));
        }

        networkExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String baseUrl = PuregramConfig.getInstance().getCloudflareUrl();
                if (TextUtils.isEmpty(baseUrl)) {
                    baseUrl = PuregramConstants.DEFAULT_CLOUDFLARE_URL;
                }
                baseUrl = baseUrl.replaceAll("/+$", "") + "/inspect";

                URL url = new URL(baseUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

                String sharedSecret = PuregramConfig.getInstance().getSharedSecret();
                if (!TextUtils.isEmpty(sharedSecret)) {
                    conn.setRequestProperty("Authorization", "Bearer " + sharedSecret);
                }

                conn.setConnectTimeout(15000);
                conn.setReadTimeout(60000);
                conn.setDoOutput(true);

                JSONObject payload = new JSONObject();
                payload.put("channelId", String.valueOf(data.channelId));
                payload.put("isBot", data.isBot);
                payload.put("forceRescan", data.forceRescan);
                payload.put("title", data.channelTitle != null ? data.channelTitle : "");
                payload.put("username", data.channelUsername != null ? data.channelUsername : "");
                payload.put("description", data.channelDescription != null ? data.channelDescription : "");

                String preferredProvider = PuregramConfig.getInstance().getAIProvider();
                String preferredModel = PuregramConfig.getInstance().getAIModelName();
                if (!TextUtils.isEmpty(preferredProvider)) {
                    payload.put("preferredProvider", preferredProvider);
                }
                if (!TextUtils.isEmpty(preferredModel)) {
                    payload.put("preferredModel", preferredModel);
                }

                JSONArray msgs = new JSONArray();
                if (data.textMessages != null) {
                    for (String msg : data.textMessages) {
                        if (msg != null && !msg.trim().isEmpty()) {
                            msgs.put(msg);
                        }
                    }
                }
                payload.put("messages", msgs);

                // Send sample image or logo if available (prefer latest post photo, fallback to logo)
                byte[] imageBytes = null;
                if (data.photoBytesList != null && !data.photoBytesList.isEmpty()) {
                    imageBytes = data.photoBytesList.get(0);
                } else if (data.channelLogoBytes != null && data.channelLogoBytes.length > 0) {
                    imageBytes = data.channelLogoBytes;
                }

                if (imageBytes != null && imageBytes.length > 0) {
                    payload.put("imageBase64", Base64.encodeToString(imageBytes, Base64.NO_WRAP));
                    payload.put("imageMimeType", "image/jpeg");
                }

                byte[] postBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(postBytes);
                }

                int code = conn.getResponseCode();
                java.io.InputStream stream = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
                if (stream == null) {
                    final String errMsg = PuregramErrorSanitizer.sanitizeForUser("HTTP " + code);
                    mainHandler.post(() -> callback.onError(errMsg));
                    return;
                }
                BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
                StringBuilder resp = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    resp.append(line);
                }
                reader.close();

                if (code == 401) {
                    mainHandler.post(() -> callback.onError("فشل المصادقة مع بوابة الفحص (رمز الحماية غير صالح)."));
                    return;
                }

                if (code >= 500) {
                    String rawErr = "HTTP " + code;
                    try {
                        JSONObject errJson = new JSONObject(resp.toString());
                        String jsonErr = errJson.optString("error", "");
                        if (!TextUtils.isEmpty(jsonErr)) {
                            rawErr = jsonErr;
                        }
                    } catch (Exception ignored) {
                    }
                    final String sanitized = PuregramErrorSanitizer.sanitizeForUser(rawErr);
                    mainHandler.post(() -> callback.onError(sanitized));
                    return;
                }

                JSONObject respJson = new JSONObject(resp.toString());
                boolean success = respJson.optBoolean("success", false);
                JSONObject v = respJson.optJSONObject("verdict");

                if (code >= 200 && code < 300 && success && v != null) {
                    ChannelScanResult result = new ChannelScanResult();
                    result.shouldBan = v.optBoolean("shouldBan", false);
                    result.reason = v.optString("reason", "لا يوجد سبب محدد");
                    result.confidence = v.optInt("confidence", 0);
                    result.details = v.optString("details", "");
                    result.provider = respJson.optString("providerUsed", "Gateway");
                    result.serverVerdictStatus = respJson.optString("verdictStatus", "");

                    JSONArray detected = v.optJSONArray("detectedContent");
                    if (detected != null) {
                        for (int i = 0; i < detected.length(); i++) {
                            result.detectedContent.add(detected.getString(i));
                        }
                    }

                    result.savedInCloudByGateway = true;

                    mainHandler.post(() -> callback.onSuccess(result));
                } else {
                    String rawErr = respJson.optString("error", "HTTP " + code);
                    final String sanitized = PuregramErrorSanitizer.sanitizeForUser(rawErr);
                    mainHandler.post(() -> callback.onError(sanitized));
                }

            } catch (java.net.SocketTimeoutException e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                final String sanitized = PuregramErrorSanitizer.sanitizeForUser(
                        e.getMessage() != null ? "SocketTimeoutException: " + e.getMessage() : "SocketTimeoutException");
                mainHandler.post(() -> callback.onError(sanitized));
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                final String sanitized = PuregramErrorSanitizer.sanitizeForUser(
                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                mainHandler.post(() -> callback.onError(sanitized));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }
}

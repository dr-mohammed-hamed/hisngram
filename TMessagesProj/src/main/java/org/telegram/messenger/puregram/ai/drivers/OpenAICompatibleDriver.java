package org.telegram.messenger.puregram.ai.drivers;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.puregram.ai.AIAnalysisCallback;
import org.telegram.messenger.puregram.ai.AIProgressCallback;
import org.telegram.messenger.puregram.ai.IAIProviderDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelScanData;
import org.telegram.messenger.puregram.model.ChannelScanResult;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class OpenAICompatibleDriver implements IAIProviderDriver {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public String getProviderName() {
        return PuregramConstants.PROVIDER_OPENAI_COMPATIBLE;
    }

    @Override
    public boolean isConfigured() {
        String key = PuregramConfig.getInstance().getAIApiKey();
        if (TextUtils.isEmpty(key)) return false;
        String baseUrl = PuregramConfig.getInstance().getAIBaseUrl();
        if (TextUtils.isEmpty(baseUrl) || baseUrl.contains("api.openai.com")) {
            if (key.startsWith("gsk_")) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void analyze(ChannelScanData data, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        String apiKey = PuregramConfig.getInstance().getAIApiKey();
        String baseUrl = PuregramConfig.getInstance().getAIBaseUrl();
        if (TextUtils.isEmpty(baseUrl)) {
            baseUrl = "https://api.openai.com/v1/chat/completions";
        }

        if (progressCallback != null) {
            mainHandler.post(() -> progressCallback.onProgress(
                data.textMessages.size(), 20,
                data.photoBytesList.size(), data.photoBytesList.size(),
                "🌐 جاري إرسال البيانات للمزود المتوافق مع OpenAI..."
            ));
        }

        final String targetUrl = baseUrl;
        executor.execute(() -> {
            try {
                String model = PuregramConfig.getInstance().getAIModelName();
                if (TextUtils.isEmpty(model)) {
                    model = "gpt-4o-mini";
                }

                URL url = new URL(targetUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                if (!TextUtils.isEmpty(apiKey)) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                }
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                conn.setConnectTimeout(25000);
                conn.setReadTimeout(35000);

                JSONObject root = new JSONObject();
                root.put("model", model);

                JSONArray messages = new JSONArray();

                JSONObject sysMsg = new JSONObject();
                sysMsg.put("role", "system");
                sysMsg.put("content", PuregramConstants.DEFAULT_SYSTEM_INSTRUCTION);
                messages.put(sysMsg);

                JSONObject userMsg = new JSONObject();
                userMsg.put("role", "user");
                JSONArray userContent = new JSONArray();

                JSONObject textItem = new JSONObject();
                textItem.put("type", "text");
                textItem.put("text", data.getFormattedSummaryText());
                userContent.put(textItem);

                if (data.channelLogoBytes != null && data.channelLogoBytes.length > 0) {
                    JSONObject logoItem = new JSONObject();
                    logoItem.put("type", "image_url");
                    JSONObject imgObj = new JSONObject();
                    imgObj.put("url", "data:image/jpeg;base64," + Base64.encodeToString(data.channelLogoBytes, Base64.NO_WRAP));
                    logoItem.put("image_url", imgObj);
                    userContent.put(logoItem);
                }

                for (byte[] bytes : data.photoBytesList) {
                    if (bytes != null && bytes.length > 0) {
                        JSONObject photoItem = new JSONObject();
                        photoItem.put("type", "image_url");
                        JSONObject imgObj = new JSONObject();
                        imgObj.put("url", "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP));
                        photoItem.put("image_url", imgObj);
                        userContent.put(photoItem);
                    }
                }

                userMsg.put("content", userContent);
                messages.put(userMsg);
                root.put("messages", messages);

                JSONObject respFormat = new JSONObject();
                respFormat.put("type", "json_object");
                root.put("response_format", respFormat);

                byte[] postData = root.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(postData);
                }

                int code = conn.getResponseCode();
                if (code != 200) {
                    BufferedReader errReader = new BufferedReader(new InputStreamReader(
                        conn.getErrorStream() != null ? conn.getErrorStream() : conn.getInputStream(),
                        StandardCharsets.UTF_8
                    ));
                    StringBuilder errBuilder = new StringBuilder();
                    String line;
                    while ((line = errReader.readLine()) != null) {
                        errBuilder.append(line);
                    }
                    errReader.close();
                    throw new RuntimeException("OpenAI HTTP " + code + ": " + errBuilder.toString());
                }

                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder respBuilder = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    respBuilder.append(line);
                }
                reader.close();

                ChannelScanResult result = parseResponse(respBuilder.toString());
                result.provider = getProviderName();
                if (result.hasError()) {
                    mainHandler.post(() -> callback.onError(result.errorMessage));
                } else {
                    mainHandler.post(() -> callback.onSuccess(result));
                }

            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
                mainHandler.post(() -> callback.onError("خطأ في المزود المتوافق: " + e.getMessage()));
            }
        });
    }

    private ChannelScanResult parseResponse(String jsonString) {
        ChannelScanResult result = new ChannelScanResult();
        try {
            JSONObject root = new JSONObject(jsonString);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                return ChannelScanResult.error("لم يتم استلام أي رد.");
            }

            JSONObject choice = choices.getJSONObject(0);
            JSONObject message = choice.optJSONObject("message");
            if (message == null) return ChannelScanResult.error("الاستجابة غير صالحة.");

            String content = message.optString("content", "{}").trim();
            if (content.contains("<think>")) {
                content = content.replaceAll("(?s)<think>.*?</think>", "").trim();
            }
            if (content.startsWith("```json")) {
                content = content.substring(7);
            } else if (content.startsWith("```")) {
                content = content.substring(3);
            }
            if (content.endsWith("```")) {
                content = content.substring(0, content.length() - 3);
            }
            content = content.trim();

            int firstBrace = content.indexOf('{');
            int lastBrace = content.lastIndexOf('}');
            if (firstBrace == -1 || lastBrace <= firstBrace) {
                return ChannelScanResult.error("استجابة المزود لم تتضمن كائن JSON صالح: " + (content.length() > 80 ? content.substring(0, 80) + "..." : content));
            }
            content = content.substring(firstBrace, lastBrace + 1).trim();
            JSONObject parsed = new JSONObject(content);

            result.shouldBan = parsed.optBoolean("shouldBan", false);
            result.reason = parsed.optString("reason", "لا يوجد سبب محدد");
            result.confidence = parsed.optInt("confidence", 0);
            result.details = parsed.optString("details", "");

            JSONArray detected = parsed.optJSONArray("detectedContent");
            if (detected != null) {
                for (int i = 0; i < detected.length(); i++) {
                    result.detectedContent.add(detected.getString(i));
                }
            }
        } catch (Exception e) {
            return ChannelScanResult.error("فشل معالجة JSON: " + e.getMessage());
        }
        return result;
    }
}

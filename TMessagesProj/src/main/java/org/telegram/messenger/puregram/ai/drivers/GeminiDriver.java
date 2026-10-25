package org.telegram.messenger.puregram.ai.drivers;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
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

public class GeminiDriver implements IAIProviderDriver {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public String getProviderName() {
        return PuregramConstants.PROVIDER_GEMINI;
    }

    @Override
    public boolean isConfigured() {
        return !TextUtils.isEmpty(PuregramConfig.getInstance().getGeminiApiKey());
    }

    @Override
    public void analyze(ChannelScanData data, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        String apiKey = PuregramConfig.getInstance().getGeminiApiKey();
        if (TextUtils.isEmpty(apiKey)) {
            mainHandler.post(() -> callback.onError("لم يتم ضبط مفتاح Gemini API Key في الإعدادات."));
            return;
        }

        if (progressCallback != null) {
            mainHandler.post(() -> progressCallback.onProgress(
                data.textMessages.size(), 20,
                data.photoBytesList.size(), data.photoBytesList.size(),
                "🤖 جاري إرسال البيانات إلى Google Gemini (Gemma 4)..."
            ));
        }

        executor.execute(() -> {
            try {
                String model = PuregramConfig.getInstance().getAIModelName();
                if (TextUtils.isEmpty(model) || (!model.toLowerCase().contains("gemini") && !model.toLowerCase().contains("gemma"))) {
                    model = PuregramConstants.DEFAULT_GEMINI_MODEL;
                }

                String urlString = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey;
                URL url = new URL(urlString);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                conn.setConnectTimeout(25000);
                conn.setReadTimeout(35000);

                JSONObject root = new JSONObject();

                // 1. System Instruction
                JSONObject sysInstruction = new JSONObject();
                JSONArray sysParts = new JSONArray();
                JSONObject sysPart = new JSONObject();
                sysPart.put("text", PuregramConstants.DEFAULT_SYSTEM_INSTRUCTION);
                sysParts.put(sysPart);
                sysInstruction.put("parts", sysParts);
                root.put("system_instruction", sysInstruction);

                // 2. Contents (Text + Photos)
                JSONArray contentsArray = new JSONArray();
                JSONObject contentObj = new JSONObject();
                contentObj.put("role", "user");
                JSONArray parts = new JSONArray();

                // Text part (inject instructions directly into prompt to ensure Gemma/open models observe it)
                JSONObject textPart = new JSONObject();
                String promptText = PuregramConstants.DEFAULT_SYSTEM_INSTRUCTION + "\n\n"
                    + data.getFormattedSummaryText() + "\n\n"
                    + "تنبيه حاسم وإلزامي: يجب أن تكون إجابتك حصراً وبشكل قطعي بصيغة JSON التالية بدون أي نص أو شرح أو مقدمة قبلها أو بعدها:\n"
                    + "{\"shouldBan\": boolean, \"reason\": string, \"confidence\": integer, \"details\": string, \"detectedContent\": [string]}\n"
                    + "ابدأ ردك مباشرة برمز { وأنهه برمز }.";
                textPart.put("text", promptText);
                parts.put(textPart);

                // Logo if available
                if (data.channelLogoBytes != null && data.channelLogoBytes.length > 0) {
                    JSONObject logoPart = new JSONObject();
                    JSONObject inlineData = new JSONObject();
                    inlineData.put("mime_type", "image/jpeg");
                    inlineData.put("data", Base64.encodeToString(data.channelLogoBytes, Base64.NO_WRAP));
                    logoPart.put("inline_data", inlineData);
                    parts.put(logoPart);
                }

                // Photos
                for (byte[] photoBytes : data.photoBytesList) {
                    if (photoBytes != null && photoBytes.length > 0) {
                        JSONObject photoPart = new JSONObject();
                        JSONObject inlineData = new JSONObject();
                        inlineData.put("mime_type", "image/jpeg");
                        inlineData.put("data", Base64.encodeToString(photoBytes, Base64.NO_WRAP));
                        photoPart.put("inline_data", inlineData);
                        parts.put(photoPart);
                    }
                }

                contentObj.put("parts", parts);
                contentsArray.put(contentObj);
                root.put("contents", contentsArray);

                // 3. Generation Config (Force JSON & responseSchema for constrained decoding)
                JSONObject genConfig = new JSONObject();
                genConfig.put("response_mime_type", "application/json");
                genConfig.put("responseMimeType", "application/json");

                JSONObject responseSchema = new JSONObject();
                responseSchema.put("type", "OBJECT");
                JSONObject properties = new JSONObject();

                JSONObject pShouldBan = new JSONObject();
                pShouldBan.put("type", "BOOLEAN");
                properties.put("shouldBan", pShouldBan);

                JSONObject pReason = new JSONObject();
                pReason.put("type", "STRING");
                properties.put("reason", pReason);

                JSONObject pConfidence = new JSONObject();
                pConfidence.put("type", "INTEGER");
                properties.put("confidence", pConfidence);

                JSONObject pDetails = new JSONObject();
                pDetails.put("type", "STRING");
                properties.put("details", pDetails);

                JSONObject pDetected = new JSONObject();
                pDetected.put("type", "ARRAY");
                JSONObject pItem = new JSONObject();
                pItem.put("type", "STRING");
                pDetected.put("items", pItem);
                properties.put("detectedContent", pDetected);

                responseSchema.put("properties", properties);

                JSONArray required = new JSONArray();
                required.put("shouldBan");
                required.put("reason");
                required.put("confidence");
                responseSchema.put("required", required);

                genConfig.put("response_schema", responseSchema);
                genConfig.put("responseSchema", responseSchema);
                root.put("generationConfig", genConfig);

                // 4. Safety Settings (BLOCK_NONE for complete inspection)
                JSONArray safetySettings = new JSONArray();
                String[] categories = {
                    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                    "HARM_CATEGORY_HATE_SPEECH",
                    "HARM_CATEGORY_HARASSMENT",
                    "HARM_CATEGORY_DANGEROUS_CONTENT"
                };
                for (String category : categories) {
                    JSONObject setting = new JSONObject();
                    setting.put("category", category);
                    setting.put("threshold", "BLOCK_NONE");
                    safetySettings.put(setting);
                }
                root.put("safetySettings", safetySettings);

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
                    throw new RuntimeException("Gemini HTTP " + code + ": " + errBuilder.toString());
                }

                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder respBuilder = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    respBuilder.append(line);
                }
                reader.close();

                ChannelScanResult result = parseGeminiResponse(respBuilder.toString());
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
                mainHandler.post(() -> callback.onError("خطأ في فحص Gemini: " + e.getMessage()));
            }
        });
    }

    private ChannelScanResult parseGeminiResponse(String jsonString) {
        ChannelScanResult result = new ChannelScanResult();
        try {
            JSONObject root = new JSONObject(jsonString);

            JSONObject promptFeedback = root.optJSONObject("promptFeedback");
            if (promptFeedback != null && "SAFETY".equalsIgnoreCase(promptFeedback.optString("blockReason"))) {
                result.shouldBan = true;
                result.confidence = 100;
                result.reason = "حجب أمني مباشر: اكتشفت خوارزميات الذكاء الاصطناعي محتوى غير لائق صريح.";
                result.details = "Google Gemini Safety Block: Prompt triggered direct safety filters.";
                result.detectedContent.add("محتوى غير لائق (Safety Block)");
                return result;
            }

            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return ChannelScanResult.error("لم يتم استلام مرشحين من Gemini.");
            }

            JSONObject first = candidates.getJSONObject(0);
            if ("SAFETY".equalsIgnoreCase(first.optString("finishReason"))) {
                result.shouldBan = true;
                result.confidence = 100;
                result.reason = "حجب أمني مباشر: اكتشفت خوارزميات الذكاء الاصطناعي محتوى غير لائق صريح.";
                result.details = "Google Gemini Safety Block: تم إيقاف توليد النص لاحتوائه على مواد محظورة.";
                result.detectedContent.add("محتوى فاضح / إباحي (Safety Block)");
                return result;
            }

            // PROHIBITED_CONTENT is Google's hard filter — unlike the four soft
            // HARM_CATEGORY_* thresholds it cannot be disabled via safetySettings,
            // so a porn channel can legitimately land here with no content part.
            if ("PROHIBITED_CONTENT".equalsIgnoreCase(first.optString("finishReason"))) {
                result.shouldBan = true;
                result.confidence = 100;
                result.reason = "حجب صلب من Google: فلتر المحتوى المحظور (PROHIBITED_CONTENT) أوقف التحليل، ما يدل على محتوى مخالف صارخ.";
                result.details = "Google Gemini hard filter PROHIBITED_CONTENT (not disableable via safetySettings) stopped generation.";
                result.detectedContent.add("محتوى محظور صارخ (PROHIBITED_CONTENT)");
                return result;
            }

            JSONObject content = first.optJSONObject("content");
            if (content == null) return ChannelScanResult.error("استجابة Gemini فارغة.");

            JSONArray parts = content.optJSONArray("parts");
            if (parts == null || parts.length() == 0) return ChannelScanResult.error("محتوى Gemini فارغ.");

            String text = parts.getJSONObject(0).optString("text", "{}").trim();
            if (text.contains("<think>")) {
                text = text.replaceAll("(?s)<think>.*?</think>", "").trim();
            }
            if (text.startsWith("```json")) {
                text = text.substring(7);
            } else if (text.startsWith("```")) {
                text = text.substring(3);
            }
            if (text.endsWith("```")) {
                text = text.substring(0, text.length() - 3);
            }
            text = text.trim();

            int firstBrace = text.indexOf('{');
            int lastBrace = text.lastIndexOf('}');
            if (firstBrace == -1 || lastBrace <= firstBrace) {
                return ChannelScanResult.error("استجابة Gemini لم تتضمن كائن JSON صالح: " + (text.length() > 80 ? text.substring(0, 80) + "..." : text));
            }
            text = text.substring(firstBrace, lastBrace + 1).trim();
            JSONObject parsed = new JSONObject(text);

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
            return ChannelScanResult.error("فشل معالجة JSON من Gemini: " + e.getMessage());
        }
        return result;
    }
}

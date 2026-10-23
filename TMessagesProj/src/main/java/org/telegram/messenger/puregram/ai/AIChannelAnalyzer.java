package org.telegram.messenger.puregram.ai;

import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.puregram.ai.drivers.GeminiDriver;
import org.telegram.messenger.puregram.ai.drivers.GroqDriver;
import org.telegram.messenger.puregram.ai.drivers.OpenAICompatibleDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelScanData;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;
import java.util.Map;

public class AIChannelAnalyzer {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final Map<String, IAIProviderDriver> drivers = new HashMap<>();

    static {
        drivers.put(PuregramConstants.PROVIDER_GEMINI, new GeminiDriver());
        drivers.put(PuregramConstants.PROVIDER_GROQ, new GroqDriver());
        drivers.put(PuregramConstants.PROVIDER_OPENAI_COMPATIBLE, new OpenAICompatibleDriver());
    }

    public static void registerDriver(String name, IAIProviderDriver driver) {
        if (name != null && driver != null) {
            drivers.put(name, driver);
        }
    }

    public static IAIProviderDriver getActiveDriver() {
        String active = PuregramConfig.getInstance().getAIProvider();
        IAIProviderDriver driver = drivers.get(active);
        if (driver == null) {
            driver = drivers.get(PuregramConstants.PROVIDER_GEMINI);
        }
        return driver;
    }

    public void analyzeChannel(TLRPC.Chat chat, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        if (chat == null) {
            callback.onError("معلومات القناة غير متوفرة.");
            return;
        }

        IAIProviderDriver driver = getActiveDriver();
        if (driver == null) {
            callback.onError("لم يتم العثور على مشغل ذكاء اصطناعي صالح.");
            return;
        }

        if (!driver.isConfigured()) {
            callback.onError("مشغل الذكاء الاصطناعي (" + driver.getProviderName() + ") غير مهيأ. يرجى إدخال مفتاح الـ API في الإعدادات.");
            return;
        }

        AIChannelFetcher.fetchChannelData(chat, progressCallback, new AIChannelFetcher.FetchCallback() {
            @Override
            public void onSuccess(ChannelScanData data) {
                int msgCount = data != null && data.textMessages != null ? data.textMessages.size() : 0;
                int photoCount = data != null && data.photoBytesList != null ? data.photoBytesList.size() : 0;
                PuregramLog.d("AI_SAMPLING", "Channel content sampled: " + msgCount + " messages, " + photoCount + " photos. Forwarding to AI driver: " + driver.getProviderName());
                driver.analyze(data, callback, progressCallback);
            }

            @Override
            public void onError(String error) {
                mainHandler.post(() -> callback.onError("فشل جلب عينات القناة: " + error));
            }
        });
    }
}

package org.telegram.messenger.puregram.ai;

import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.puregram.ai.drivers.GeminiDriver;
import org.telegram.messenger.puregram.ai.drivers.GroqDriver;
import org.telegram.messenger.puregram.ai.drivers.OpenAICompatibleDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelScanData;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
            driver = drivers.get(PuregramConstants.PROVIDER_GROQ);
        }
        return driver;
    }

    public void analyzeChannel(TLRPC.Chat chat, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        if (chat == null) {
            callback.onError("معلومات القناة غير متوفرة.");
            return;
        }

        List<IAIProviderDriver> chain = buildDriverChain();
        if (chain.isEmpty()) {
            callback.onError("لا يوجد مشغل ذكاء اصطناعي مهيأ. يرجى إدخال مفتاح الـ API في الإعدادات.");
            return;
        }

        AIChannelFetcher.fetchChannelData(chat, progressCallback, new AIChannelFetcher.FetchCallback() {
            @Override
            public void onSuccess(ChannelScanData data) {
                int msgCount = data != null && data.textMessages != null ? data.textMessages.size() : 0;
                int photoCount = data != null && data.photoBytesList != null ? data.photoBytesList.size() : 0;
                boolean hasLogo = data != null && data.channelLogoBytes != null && data.channelLogoBytes.length > 0;
                PuregramLog.d("AI_SAMPLING", "Channel content sampled: " + msgCount + " messages, " + photoCount + " photos" + (hasLogo ? " (+ logo)" : "") + ". Dispatching through " + chain.size() + " AI driver(s).");
                dispatchWithFallback(data, chain, 0, callback, progressCallback);
            }

            @Override
            public void onError(String error) {
                mainHandler.post(() -> callback.onError("فشل جلب عينات القناة: " + error));
            }
        });
    }

    /**
     * Size of the fallback chain {@link #analyzeChannel} would dispatch through right
     * now, so callers can budget watchdog timers for the full worst-case duration.
     */
    public int getConfiguredDriverCount() {
        return buildDriverChain().size();
    }

    /**
     * Ordered candidate chain: the user-configured active driver first, then every
     * other configured driver in a fixed order. Unconfigured drivers never enter the
     * chain, so exhaustion always ends in exactly one onError — no retry loops.
     */
    private List<IAIProviderDriver> buildDriverChain() {
        List<IAIProviderDriver> chain = new ArrayList<>();
        IAIProviderDriver active = getActiveDriver();
        if (active != null && active.isConfigured()) {
            chain.add(active);
        }
        String[] order = {
            PuregramConstants.PROVIDER_GROQ,
            PuregramConstants.PROVIDER_GEMINI,
            PuregramConstants.PROVIDER_OPENAI_COMPATIBLE
        };
        for (String name : order) {
            IAIProviderDriver candidate = drivers.get(name);
            if (candidate != null && candidate.isConfigured() && !chain.contains(candidate)) {
                chain.add(candidate);
            }
        }
        return chain;
    }

    /**
     * Fallback chain: samples are fetched once and handed down through the drivers;
     * a failing driver transparently hands the same {@link ChannelScanData} to the
     * next one instead of surfacing the error to the user. Each driver posts its
     * callbacks to the main handler, so this recursion runs on the UI thread and
     * each analyze() hops straight to its own executor.
     */
    private void dispatchWithFallback(ChannelScanData data, List<IAIProviderDriver> chain, int index, AIAnalysisCallback callback, AIProgressCallback progressCallback) {
        IAIProviderDriver driver = chain.get(index);
        PuregramLog.d(index == 0 ? "AI_SAMPLING" : "AI_FALLBACK", "Forwarding samples to AI driver: " + driver.getProviderName() + (index > 0 ? " (fallback " + index + "/" + (chain.size() - 1) + ")" : ""));
        driver.analyze(data, new AIAnalysisCallback() {
            @Override
            public void onSuccess(ChannelScanResult result) {
                callback.onSuccess(result);
            }

            @Override
            public void onError(String error) {
                if (index + 1 < chain.size()) {
                    PuregramLog.d("AI_FALLBACK", "Driver " + driver.getProviderName() + " failed (" + error + ") — falling back to " + chain.get(index + 1).getProviderName());
                    mainHandler.post(() -> dispatchWithFallback(data, chain, index + 1, callback, progressCallback));
                } else {
                    PuregramLog.d("AI_FALLBACK", "All " + chain.size() + " AI driver(s) exhausted — surfacing error.");
                    callback.onError(error);
                }
            }
        }, progressCallback);
    }
}

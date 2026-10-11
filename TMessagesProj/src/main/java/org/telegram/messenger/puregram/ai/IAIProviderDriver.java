package org.telegram.messenger.puregram.ai;

import org.telegram.messenger.puregram.model.ChannelScanData;

public interface IAIProviderDriver {
    String getProviderName();
    boolean isConfigured();
    void analyze(ChannelScanData data, AIAnalysisCallback callback, AIProgressCallback progressCallback);
}

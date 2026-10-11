package org.telegram.messenger.puregram.ai;

import org.telegram.messenger.puregram.model.ChannelScanResult;

public interface AIAnalysisCallback {
    void onSuccess(ChannelScanResult result);
    void onError(String error);
}

package org.telegram.messenger.puregram.cloud;

import org.telegram.messenger.puregram.model.ChannelStatus;

public interface CloudFetchCallback {
    void onResult(ChannelStatus status, String reason);
    void onError(String error);
}

package org.telegram.messenger.puregram.cloud;

import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.tgnet.TLRPC;

public interface ICloudStorageDriver {
    String getProviderName();
    boolean isConfigured();
    void saveScanResult(TLRPC.Chat chat, ChannelScanResult result, CloudSaveCallback callback);
    default void saveScanResult(long canonicalId, String username, ChannelScanResult result, CloudSaveCallback callback) {}
    void queryChannel(long canonicalId, String username, CloudFetchCallback callback);
    void fetchAllRules(CloudBulkSyncCallback callback);
}

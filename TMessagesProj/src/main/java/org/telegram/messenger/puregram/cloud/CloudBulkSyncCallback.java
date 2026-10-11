package org.telegram.messenger.puregram.cloud;

public interface CloudBulkSyncCallback {
    void onSyncSuccess(int totalRules);
    void onSyncError(String error);
}

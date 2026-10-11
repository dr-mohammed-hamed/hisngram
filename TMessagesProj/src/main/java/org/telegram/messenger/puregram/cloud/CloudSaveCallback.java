package org.telegram.messenger.puregram.cloud;

public interface CloudSaveCallback {
    void onSuccess();
    void onError(String error);
}

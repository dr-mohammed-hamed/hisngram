package org.telegram.messenger.puregram.ai;

public interface AIProgressCallback {
    void onProgress(int messagesDownloaded, int totalMessages, int photosDownloaded, int totalPhotos, String status);
}

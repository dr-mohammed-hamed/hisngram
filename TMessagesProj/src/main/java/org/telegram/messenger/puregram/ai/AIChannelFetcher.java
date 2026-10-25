package org.telegram.messenger.puregram.ai;

import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelScanData;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AIChannelFetcher {

    public interface FetchCallback {
        void onSuccess(ChannelScanData data);
        void onError(String error);
    }

    private static final int FETCH_LIMIT = 80;
    private static final int MAX_TEXT_MESSAGES = 20;
    private static final int MAX_PHOTOS = 5;
    private static final int MAX_WAIT_MS = 20000;
    private static final int CHECK_INTERVAL_MS = 400;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static void fetchChannelData(TLRPC.Chat chat, AIProgressCallback progressCallback, FetchCallback callback) {
        if (chat == null) {
            callback.onError("كائن القناة غير متوفر.");
            return;
        }

        // Dead-channel fast path: a forbidden shell (deleted/kicked/out-of-scope)
        // can never serve getHistory — fail with a leave hint instead of a
        // pointless network round-trip. Covers all layer subclasses via instanceof.
        if (chat instanceof TLRPC.TL_channelForbidden || chat instanceof TLRPC.TL_chatForbidden) {
            callback.onError("هذه القناة ميتة أو غير متاحة ولا يمكن فحصها. غادر القناة من صفحة معلومات القناة.");
            return;
        }

        long chatId = chat.id;
        long accessHash = 0;
        if (chat instanceof TLRPC.TL_channel) {
            accessHash = ((TLRPC.TL_channel) chat).access_hash;
        }

        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        boolean isChannel = ChatObject.isChannel(chat);

        if (isChannel) {
            req.peer = new TLRPC.TL_inputPeerChannel();
            req.peer.channel_id = chatId;
            req.peer.access_hash = accessHash;
        } else {
            req.peer = new TLRPC.TL_inputPeerChat();
            req.peer.chat_id = chatId;
        }

        req.limit = FETCH_LIMIT;
        req.offset_id = 0;
        req.offset_date = 0;
        req.add_offset = 0;
        req.max_id = 0;
        req.min_id = 0;
        req.hash = 0;

        if (progressCallback != null) {
            mainHandler.post(() -> progressCallback.onProgress(0, MAX_TEXT_MESSAGES, 0, MAX_PHOTOS, "📡 جاري طلب بيانات القناة من خوادم تيليجرام..."));
        }

        int currentAccount = UserConfig.selectedAccount;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, new RequestDelegate() {
            @Override
            public void run(TLObject response, TLRPC.TL_error error) {
                if (error != null) {
                    mainHandler.post(() -> callback.onError("خطأ في جلب الرسائل: " + error.text));
                    return;
                }

                if (response instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    executor.execute(() -> processRawMessages(chat, res, progressCallback, callback));
                } else {
                    mainHandler.post(() -> callback.onError("استجابة غير متوقعة من السيرفر."));
                }
            }
        });
    }

    private static void processRawMessages(TLRPC.Chat chat, TLRPC.messages_Messages res, AIProgressCallback progressCallback, FetchCallback callback) {
        try {
            ChannelScanData data = new ChannelScanData(chat.id);
            data.channelTitle = chat.title != null ? chat.title : "";
            data.channelUsername = chat.username != null ? chat.username : "";
            data.membersCount = chat.participants_count;

            MessagesController messagesController = MessagesController.getInstance(UserConfig.selectedAccount);
            TLRPC.ChatFull chatFull = messagesController.getChatFull(chat.id);
            if (chatFull != null && chatFull.about != null) {
                data.channelDescription = chatFull.about;
            }

            ArrayList<TLRPC.PhotoSize> photosToDownload = new ArrayList<>();
            TLRPC.PhotoSize logoPhotoSize = null;

            if (chatFull != null && chatFull.chat_photo != null && chatFull.chat_photo.sizes != null) {
                logoPhotoSize = FileLoader.getClosestPhotoSizeWithSize(chatFull.chat_photo.sizes, 1280);
                if (logoPhotoSize != null) {
                    photosToDownload.add(logoPhotoSize);
                }
            }

            if (res.messages != null) {
                for (TLRPC.Message msg : res.messages) {
                    if (msg == null) continue;

                    // Extract text
                    if (data.textMessages.size() < MAX_TEXT_MESSAGES) {
                        if (msg.message != null && !msg.message.trim().isEmpty()) {
                            String text = msg.message.trim();
                            // Defensive forum-topic tag: keeps per-topic context for the
                            // analyzer without ever throwing on schema differences.
                            try {
                                if (msg.reply_to != null && msg.reply_to.reply_to_top_id != 0) {
                                    text = "[موضوع " + msg.reply_to.reply_to_top_id + "] " + text;
                                }
                            } catch (Exception ignored) {}
                            data.textMessages.add(text);
                        }
                    }

                    // Extract photos (message photos + video/GIF document thumbnails):
                    // porn channels are video-heavy, so ignoring TL_messageMediaDocument
                    // left the AI with zero visual samples on those channels.
                    if (photosToDownload.size() < (MAX_PHOTOS + (logoPhotoSize != null ? 1 : 0))) {
                        if (msg.media instanceof TLRPC.TL_messageMediaPhoto && msg.media.photo != null) {
                            TLRPC.PhotoSize photoSize = FileLoader.getClosestPhotoSizeWithSize(msg.media.photo.sizes, 1280);
                            if (photoSize != null) {
                                photosToDownload.add(photoSize);
                            }
                        } else if (msg.media instanceof TLRPC.TL_messageMediaDocument && msg.media.document != null) {
                            TLRPC.Document doc = msg.media.document;
                            String mime = doc.mime_type != null ? doc.mime_type : "";
                            boolean visual = mime.startsWith("video/") || mime.equals("image/gif");
                            TLRPC.PhotoSize thumb = doc.thumbs != null
                                    ? FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 1280)
                                    : null;
                            // Location guard: stripped ("s"/"i") or unavailable thumbs
                            // cannot be downloaded through the attach-path flow.
                            if (visual && thumb != null && thumb.location != null
                                    && !(thumb.location instanceof TLRPC.TL_fileLocationUnavailable)) {
                                photosToDownload.add(thumb);
                            }
                        }
                    }
                }
            }

            if (progressCallback != null) {
                final int msgCount = data.textMessages.size();
                final int photoCount = photosToDownload.size();
                mainHandler.post(() -> progressCallback.onProgress(
                    msgCount, MAX_TEXT_MESSAGES, 0, photoCount,
                    "📥 تم استخراج " + msgCount + " رسالة و " + photoCount + " صورة، جاري التنزيل..."
                ));
            }

            // Download photos in bypass mode safely (scoped to THIS channel so no other
            // channel is unblocked while its media loads).
            long canonicalId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
            downloadPhotosSafely(canonicalId, photosToDownload, progressCallback);

            // Read downloaded files into byte arrays
            int account = UserConfig.selectedAccount;
            for (TLRPC.PhotoSize ps : photosToDownload) {
                File file = FileLoader.getInstance(account).getPathToAttach(ps, true);
                if (file != null && file.exists() && file.length() > 0) {
                    byte[] bytes = readFileToByteArray(file);
                    if (bytes != null) {
                        if (ps == logoPhotoSize) {
                            data.channelLogoBytes = bytes;
                        } else {
                            data.photoBytesList.add(bytes);
                        }
                    }
                }
            }

            mainHandler.post(() -> callback.onSuccess(data));

        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
            mainHandler.post(() -> callback.onError("فشل معالجة العينات: " + e.getMessage()));
        }
    }

    /**
     * Legacy global-bypass entry point. Kept for compatibility; prefer
     * {@link #downloadPhotosSafely(long, ArrayList, AIProgressCallback)} with the
     * channel's canonical id so the bypass never leaks to other channels.
     */
    private static void downloadPhotosSafely(ArrayList<TLRPC.PhotoSize> photos, AIProgressCallback progressCallback) {
        if (photos.isEmpty()) return;

        int account = UserConfig.selectedAccount;
        ContentGuardManager.setBypassMode(true);
        try {
            downloadPhotosInternal(photos, progressCallback, account);
        } finally {
            ContentGuardManager.setBypassMode(false);
        }
    }

    /** Channel-scoped bypass: only {@code canonicalId} is unblocked during the download wait. */
    private static void downloadPhotosSafely(long canonicalId, ArrayList<TLRPC.PhotoSize> photos, AIProgressCallback progressCallback) {
        if (photos.isEmpty()) return;

        int account = UserConfig.selectedAccount;
        ContentGuardManager.setBypassModeForChannel(canonicalId, true);
        try {
            downloadPhotosInternal(photos, progressCallback, account);
        } finally {
            ContentGuardManager.setBypassModeForChannel(canonicalId, false);
        }
    }

    private static void downloadPhotosInternal(ArrayList<TLRPC.PhotoSize> photos, AIProgressCallback progressCallback, int account) {
        for (TLRPC.PhotoSize ps : photos) {
            File file = FileLoader.getInstance(account).getPathToAttach(ps, true);
            if (file == null || !file.exists()) {
                FileLoader.getInstance(account).loadFile(
                    ImageLocation.getForPhoto(ps, null),
                    null,
                    null,
                    FileLoader.PRIORITY_HIGH,
                    1
                );
            }
        }

        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < MAX_WAIT_MS) {
            boolean allReady = true;
            int downloaded = 0;

            for (TLRPC.PhotoSize ps : photos) {
                File file = FileLoader.getInstance(account).getPathToAttach(ps, true);
                if (file != null && file.exists() && file.length() > 0) {
                    downloaded++;
                } else {
                    allReady = false;
                }
            }

            if (progressCallback != null) {
                final int count = downloaded;
                final int total = photos.size();
                mainHandler.post(() -> progressCallback.onProgress(-1, -1, count, total, "⏳ تنزيل الصور: " + count + "/" + total));
            }

            if (allReady) {
                break;
            }

            try {
                Thread.sleep(CHECK_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static byte[] readFileToByteArray(File file) {
        try (InputStream is = new FileInputStream(file); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = is.read(buffer)) != -1) {
                bos.write(buffer, 0, read);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}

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
    private static final int MAX_PHOTOS = 1;
    private static final int TARGET_IMAGE_SIZE = 512;
    private static final int MAX_WAIT_MS = 3500;
    private static final int CHECK_INTERVAL_MS = 200;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static class MediaDownloadTarget {
        final ImageLocation imageLocation;
        final boolean isLogo;
        File resolvedFile;

        MediaDownloadTarget(ImageLocation imageLocation, boolean isLogo) {
            this.imageLocation = imageLocation;
            this.isLogo = isLogo;
        }
    }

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

            int currentAccount = UserConfig.selectedAccount;
            MessagesController messagesController = MessagesController.getInstance(currentAccount);
            TLRPC.ChatFull chatFull = messagesController.getChatFull(chat.id);
            if (chatFull != null && chatFull.about != null) {
                data.channelDescription = chatFull.about;
            }

            // 1. Channel Logo target (Standard Telegram chat avatar resolution)
            MediaDownloadTarget logoTarget = null;
            if (chat != null && chat.photo != null) {
                ImageLocation logoLoc = ImageLocation.getForUserOrChat(currentAccount, chat, ImageLocation.TYPE_BIG);
                if (logoLoc == null) {
                    logoLoc = ImageLocation.getForUserOrChat(currentAccount, chat, ImageLocation.TYPE_SMALL);
                }
                if (logoLoc != null) {
                    logoTarget = new MediaDownloadTarget(logoLoc, true);
                }
            } else if (chatFull != null && chatFull.chat_photo != null && chatFull.chat_photo.sizes != null) {
                TLRPC.PhotoSize logoPhotoSize = FileLoader.getClosestPhotoSizeWithSize(chatFull.chat_photo.sizes, TARGET_IMAGE_SIZE);
                if (logoPhotoSize != null) {
                    ImageLocation logoLoc = ImageLocation.getForPhoto(logoPhotoSize, chatFull.chat_photo);
                    if (logoLoc != null) {
                        logoTarget = new MediaDownloadTarget(logoLoc, true);
                    }
                }
            }

            // 2. Sample text messages and identify ONLY the single latest photo/media in the channel
            MediaDownloadTarget latestMediaTarget = null;
            if (res.messages != null) {
                for (TLRPC.Message msg : res.messages) {
                    if (msg == null) continue;

                    // Extract text up to MAX_TEXT_MESSAGES
                    if (data.textMessages.size() < MAX_TEXT_MESSAGES) {
                        if (msg.message != null && !msg.message.trim().isEmpty()) {
                            String text = msg.message.trim();
                            if (text.length() > 400) {
                                text = text.substring(0, 400) + "...";
                            }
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

                    // Extract ONLY the latest photo/visual media (1 photo)
                    if (latestMediaTarget == null && msg.media != null) {
                        if (msg.media instanceof TLRPC.TL_messageMediaPhoto && msg.media.photo != null) {
                            TLRPC.Photo photo = msg.media.photo;
                            TLRPC.PhotoSize photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, TARGET_IMAGE_SIZE);
                            if (photoSize != null) {
                                ImageLocation photoLoc = ImageLocation.getForPhoto(photoSize, photo);
                                if (photoLoc != null) {
                                    latestMediaTarget = new MediaDownloadTarget(photoLoc, false);
                                }
                            }
                        } else if (msg.media instanceof TLRPC.TL_messageMediaDocument && msg.media.document != null) {
                            TLRPC.Document doc = msg.media.document;
                            String mime = doc.mime_type != null ? doc.mime_type : "";
                            boolean visual = mime.startsWith("video/") || mime.equals("image/gif");
                            if (visual && doc.thumbs != null) {
                                TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, TARGET_IMAGE_SIZE);
                                if (thumb != null && thumb.location != null
                                        && !(thumb.location instanceof TLRPC.TL_fileLocationUnavailable)) {
                                    ImageLocation docThumbLoc = ImageLocation.getForDocument(thumb, doc);
                                    if (docThumbLoc != null) {
                                        latestMediaTarget = new MediaDownloadTarget(docThumbLoc, false);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ArrayList<MediaDownloadTarget> targetsToDownload = new ArrayList<>();
            if (logoTarget != null) {
                targetsToDownload.add(logoTarget);
            }
            if (latestMediaTarget != null) {
                targetsToDownload.add(latestMediaTarget);
            }

            if (progressCallback != null) {
                final int msgCount = data.textMessages.size();
                final int photoCount = targetsToDownload.size();
                mainHandler.post(() -> progressCallback.onProgress(
                    msgCount, MAX_TEXT_MESSAGES, 0, photoCount,
                    "📥 تم استخراج " + msgCount + " رسالة و " + photoCount + " صورة، جاري التحميل..."
                ));
            }

            // Download media targets safely with channel bypass and standard FileLoader
            long canonicalId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
            downloadMediaTargetsSafely(canonicalId, targetsToDownload, progressCallback);

            // Read downloaded files into byte arrays
            for (MediaDownloadTarget target : targetsToDownload) {
                File file = resolveMediaFile(currentAccount, target);
                if (file != null) {
                    byte[] bytes = readFileToByteArray(file);
                    if (bytes != null && bytes.length > 0) {
                        if (target.isLogo) {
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
     * Resolves the on-disk file for a media target, checking both the RAM target cache,
     * the transient cache directory, and the persistent Telegram media directory.
     */
    private static File resolveMediaFile(int account, MediaDownloadTarget target) {
        if (target == null || target.imageLocation == null) {
            return null;
        }
        if (target.resolvedFile != null && target.resolvedFile.exists() && target.resolvedFile.length() > 0) {
            return target.resolvedFile;
        }
        File file = FileLoader.getInstance(account).getLocalFile(target.imageLocation);
        if (file == null && target.imageLocation.location != null) {
            file = FileLoader.getInstance(account).getPathToAttach(target.imageLocation.location, true);
        }
        if ((file == null || !file.exists() || file.length() == 0) && target.imageLocation.location != null) {
            File persistentFile = FileLoader.getInstance(account).getPathToAttach(target.imageLocation.location, false);
            if (persistentFile != null && persistentFile.exists() && persistentFile.length() > 0) {
                file = persistentFile;
            }
        }
        if (file != null && file.exists() && file.length() > 0) {
            target.resolvedFile = file;
            return file;
        }
        return null;
    }

    /** Channel-scoped bypass: only {@code canonicalId} is unblocked during the download wait. */
    private static void downloadMediaTargetsSafely(long canonicalId, ArrayList<MediaDownloadTarget> targets, AIProgressCallback progressCallback) {
        if (targets.isEmpty()) return;

        int account = UserConfig.selectedAccount;
        ContentGuardManager.setBypassModeForChannel(canonicalId, true);
        try {
            downloadMediaTargetsInternal(targets, progressCallback, account);
        } finally {
            ContentGuardManager.setBypassModeForChannel(canonicalId, false);
        }
    }

    private static void downloadMediaTargetsInternal(ArrayList<MediaDownloadTarget> targets, AIProgressCallback progressCallback, int account) {
        for (MediaDownloadTarget target : targets) {
            File file = resolveMediaFile(account, target);
            if (file == null) {
                FileLoader.getInstance(account).loadFile(
                    target.imageLocation,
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

            for (MediaDownloadTarget target : targets) {
                File file = resolveMediaFile(account, target);
                if (file != null) {
                    downloaded++;
                } else {
                    allReady = false;
                }
            }

            if (progressCallback != null) {
                final int count = downloaded;
                final int total = targets.size();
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

package org.telegram.messenger.puregram.ai;

import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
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

/**
 * AIBotFetcher: Dedicated extractor for Telegram Bots.
 * Samples bot metadata (about, bot_info description, available commands, avatar, and recent messages).
 */
public final class AIBotFetcher {

    public interface FetchCallback {
        void onSuccess(ChannelScanData data);
        void onError(String error);
    }

    private static final int FETCH_LIMIT = 20;
    private static final int TARGET_IMAGE_SIZE = 512;
    private static final int MAX_WAIT_MS = 3500;
    private static final int CHECK_INTERVAL_MS = 200;

    private static final ExecutorService executor = Executors.newFixedThreadPool(4);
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

    public static void fetchBotData(TLRPC.User bot, AIProgressCallback progressCallback, FetchCallback callback) {
        if (bot == null) {
            callback.onError("كائن البوت غير متوفر.");
            return;
        }

        if (progressCallback != null) {
            mainHandler.post(() -> progressCallback.onProgress(0, 5, 0, 1, "📡 جاري طلب بيانات ومعلومات البوت من خوادم تيليجرام..."));
        }

        int currentAccount = UserConfig.selectedAccount;
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.UserFull userFull = mc.getUserFull(bot.id);

        if (userFull == null) {
            TLRPC.TL_users_getFullUser req = new TLRPC.TL_users_getFullUser();
            req.id = mc.getInputUser(bot);
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                if (response instanceof TLRPC.TL_users_userFull) {
                    TLRPC.TL_users_userFull res = (TLRPC.TL_users_userFull) response;
                    AndroidUtilities.runOnUIThread(() -> mc.putUsers(res.users, false));
                    MessagesStorage.getInstance(currentAccount).updateUserInfo(res.full_user, false);
                    executor.execute(() -> fetchBotHistoryAndProcess(bot, res.full_user, progressCallback, callback));
                } else {
                    executor.execute(() -> fetchBotHistoryAndProcess(bot, null, progressCallback, callback));
                }
            });
        } else {
            executor.execute(() -> fetchBotHistoryAndProcess(bot, userFull, progressCallback, callback));
        }
    }

    private static void fetchBotHistoryAndProcess(TLRPC.User bot, TLRPC.UserFull userFull, AIProgressCallback progressCallback, FetchCallback callback) {
        int currentAccount = UserConfig.selectedAccount;
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = new TLRPC.TL_inputPeerUser();
        req.peer.user_id = bot.id;
        req.peer.access_hash = bot.access_hash;
        req.limit = FETCH_LIMIT;
        req.offset_id = 0;
        req.offset_date = 0;
        req.add_offset = 0;
        req.max_id = 0;
        req.min_id = 0;
        req.hash = 0;

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            TLRPC.messages_Messages resMessages = (response instanceof TLRPC.messages_Messages) ? (TLRPC.messages_Messages) response : null;
            executor.execute(() -> processRawBotData(bot, userFull, resMessages, progressCallback, callback));
        });
    }

    private static void processRawBotData(TLRPC.User bot, TLRPC.UserFull userFull, TLRPC.messages_Messages res, AIProgressCallback progressCallback, FetchCallback callback) {
        try {
            ChannelScanData data = new ChannelScanData(bot.id);
            data.isBot = true;
            data.forceRescan = true;
            data.channelTitle = ContactsController.formatName(bot.first_name, bot.last_name);
            data.channelUsername = bot.username != null ? bot.username : "";

            StringBuilder aboutBuilder = new StringBuilder();
            if (userFull != null) {
                if (userFull.about != null && !userFull.about.isEmpty()) {
                    aboutBuilder.append(userFull.about).append("\n");
                }
                if (userFull.bot_info != null) {
                    if (userFull.bot_info.description != null && !userFull.bot_info.description.isEmpty()) {
                        aboutBuilder.append("الوصف: ").append(userFull.bot_info.description).append("\n");
                    }
                    if (userFull.bot_info.commands != null && !userFull.bot_info.commands.isEmpty()) {
                        aboutBuilder.append("الأوامر المتاحة:\n");
                        for (TLRPC.BotCommand cmd : userFull.bot_info.commands) {
                            if (cmd != null) {
                                aboutBuilder.append("/").append(cmd.command).append(" - ").append(cmd.description).append("\n");
                            }
                        }
                    }
                }
            }
            data.channelDescription = aboutBuilder.toString().trim();

            int currentAccount = UserConfig.selectedAccount;

            MediaDownloadTarget avatarTarget = null;
            if (bot.photo != null) {
                ImageLocation avatarLoc = ImageLocation.getForUserOrChat(currentAccount, bot, ImageLocation.TYPE_BIG);
                if (avatarLoc == null) {
                    avatarLoc = ImageLocation.getForUserOrChat(currentAccount, bot, ImageLocation.TYPE_SMALL);
                }
                if (avatarLoc != null) {
                    avatarTarget = new MediaDownloadTarget(avatarLoc, true);
                }
            }

            MediaDownloadTarget latestMediaTarget = null;
            if (res != null && res.messages != null) {
                for (TLRPC.Message msg : res.messages) {
                    if (msg == null) continue;

                    if (data.textMessages.size() < 10) {
                        if (msg.message != null && !msg.message.trim().isEmpty()) {
                            String text = msg.message.trim();
                            if (text.length() > 300) {
                                text = text.substring(0, 300) + "...";
                            }
                            data.textMessages.add(text);
                        }
                    }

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
                        }
                    }
                }
            }

            ArrayList<MediaDownloadTarget> targetsToDownload = new ArrayList<>();
            if (avatarTarget != null) {
                targetsToDownload.add(avatarTarget);
            }
            if (latestMediaTarget != null) {
                targetsToDownload.add(latestMediaTarget);
            }

            if (progressCallback != null) {
                final int msgCount = data.textMessages.size();
                final int photoCount = targetsToDownload.size();
                mainHandler.post(() -> progressCallback.onProgress(
                        msgCount, 10, 0, photoCount,
                        "📥 تم استخراج بيانات البوت، جاري التحميل للفحص..."
                ));
            }

            downloadMediaTargetsAsync(targetsToDownload, progressCallback, () -> {
                try {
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
                    mainHandler.post(() -> callback.onError("خطأ في قراءة ملفات البوت: " + e.getMessage()));
                }
            });

        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
            mainHandler.post(() -> callback.onError("خطأ في معالجة عينات البوت: " + e.getMessage()));
        }
    }

    private static void downloadMediaTargetsAsync(ArrayList<MediaDownloadTarget> targets, AIProgressCallback progressCallback, Runnable onComplete) {
        if (targets.isEmpty()) {
            if (onComplete != null) {
                executor.execute(onComplete);
            }
            return;
        }

        int currentAccount = UserConfig.selectedAccount;
        FileLoader fileLoader = FileLoader.getInstance(currentAccount);

        for (MediaDownloadTarget target : targets) {
            File file = resolveMediaFile(currentAccount, target);
            if (file == null) {
                mainHandler.post(() -> fileLoader.loadFile(
                        target.imageLocation, null, null,
                        FileLoader.PRIORITY_HIGH, 1
                ));
            }
        }

        final long startWait = System.currentTimeMillis();
        final Runnable[] pollTask = new Runnable[1];

        pollTask[0] = new Runnable() {
            @Override
            public void run() {
                executor.execute(() -> {
                    boolean allReady = true;
                    int downloaded = 0;

                    for (MediaDownloadTarget target : targets) {
                        File file = resolveMediaFile(currentAccount, target);
                        if (file != null && file.exists() && file.length() > 0) {
                            target.resolvedFile = file;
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

                    if (allReady || (System.currentTimeMillis() - startWait >= MAX_WAIT_MS)) {
                        if (onComplete != null) {
                            executor.execute(onComplete);
                        }
                    } else {
                        mainHandler.postDelayed(pollTask[0], CHECK_INTERVAL_MS);
                    }
                });
            }
        };

        mainHandler.post(pollTask[0]);
    }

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

    private static byte[] readFileToByteArray(File file) {
        if (file == null || !file.exists() || file.length() == 0) return null;
        try (InputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
            return null;
        }
    }
}

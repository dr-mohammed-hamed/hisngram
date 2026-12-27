package org.telegram.messenger.puregram;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.puregram.cloud.PuregramReviewRequestManager;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.guard.PuregramSessionSentinel;
import org.telegram.messenger.puregram.guard.PuregramSessionWhitelist;
import org.telegram.messenger.puregram.guard.TelegramNativeGuardHelper;
import org.telegram.messenger.puregram.ui.PuregramScanUIHelper;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

/**
 * PuregramBridge: الواجهة الموحدة لجميع خطافات تيليجرام
 */
public final class PuregramBridge {

    /**
     * Canonical dialog id — now a thin forwarder to {@link org.telegram.messenger.puregram.guard.ChannelAccessGate#toCanonicalId},
     * the single source of truth for the pre-open gate. Kept for call-site compatibility.
     */
    public static long toCanonicalDialogId(long id, boolean isChannel) {
        return toCanonicalDialogId(UserConfig.selectedAccount, id, isChannel);
    }

    public static long toCanonicalDialogId(int account, long id, boolean isChannel) {
        if (id < 0) {
            long parentCanonical = org.telegram.messenger.puregram.guard.PuregramMonoforumGate.resolveParentCanonicalId(account, id);
            if (parentCanonical != org.telegram.messenger.puregram.guard.ChannelAccessGate.toCanonicalId(id, isChannel)) {
                return parentCanonical;
            }
        }
        return org.telegram.messenger.puregram.guard.ChannelAccessGate.toCanonicalId(id, isChannel);
    }

    private static long toCanonicalDialogIdNoDisk(int account, long id, boolean isChannel) {
        if (id < 0) {
            long parentCanonical = org.telegram.messenger.puregram.guard.PuregramMonoforumGate.resolveParentCanonicalIdNoDisk(account, id);
            if (parentCanonical != org.telegram.messenger.puregram.guard.ChannelAccessGate.toCanonicalId(id, isChannel)) {
                return parentCanonical;
            }
        }
        return org.telegram.messenger.puregram.guard.ChannelAccessGate.toCanonicalId(id, isChannel);
    }

    // 1. تصفية الرسائل ومنع محتوى القنوات والمجموعات والبوتات غير المعتمدة والرسائل المحولة
    public static void filterLoadedMessages(TLRPC.messages_Messages res, long dialogId) {
        if (res == null || res.messages == null) return;
        if (dialogId == 777000) {
            for (int i = 0; i < res.messages.size(); i++) {
                TLRPC.Message msg = res.messages.get(i);
                if (msg instanceof TLRPC.TL_message) {
                    sanitizeServiceMessage((TLRPC.TL_message) msg);
                }
            }
        }

        if (dialogId > 0) {
            // Direct chat: if it's a Bot, enforce strict fail-closed gating
            if (isBot(dialogId)) {
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(dialogId, null)) {
                    res.messages.clear();
                    return;
                }
            }
            // Regular user-to-user private chat: only sanitize forwards from blocked sources
            sanitizeForwardedFromBlocked(res);
            return;
        }

        boolean isChannel = (res instanceof TLRPC.TL_messages_channelMessages)
                || (dialogId <= -1000000000000L)
                || ChatObject.isChannel(-dialogId, UserConfig.selectedAccount);
        long canonicalId = toCanonicalDialogId(dialogId, isChannel);
        boolean allowed = ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);

        if (!allowed) {
            res.messages.clear();
            return;
        }

        sanitizeForwardedFromBlocked(res);

        if (dialogId < 0 && ChatObject.isMonoForum(UserConfig.selectedAccount, dialogId)) {
            for (int i = res.messages.size() - 1; i >= 0; i--) {
                TLRPC.Message msg = res.messages.get(i);
                if (msg == null) continue;
                long fromId = MessageObject.getFromChatId(msg);
                if (fromId != 0 && !org.telegram.messenger.puregram.guard.PuregramMonoforumGate.isSenderAllowed(UserConfig.selectedAccount, fromId)) {
                    res.messages.remove(i);
                }
            }
        }
    }

    /**
     * Shared forwarded-from-blocked sanitizer: replaces text/media of messages
     * forwarded from explicitly non-allowed channel-family sources. Used by both
     * the channel-family path (after the wipe check) and the basic-chat / 1-1 private paths.
     */
    public static void sanitizeForwardedFromBlocked(TLRPC.messages_Messages res) {
        if (res == null || res.messages == null) return;
        // تصفية الرسائل المحولة من قنوات محظورة أو مشبوهة فقط
        for (int i = 0; i < res.messages.size(); i++) {
            TLRPC.Message msg = res.messages.get(i);
            if (msg.fwd_from != null) {
                long channelId = 0;
                if (msg.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                    channelId = msg.fwd_from.from_id.channel_id;
                } else if (msg.fwd_from.saved_from_peer instanceof TLRPC.TL_peerChannel) {
                    channelId = msg.fwd_from.saved_from_peer.channel_id;
                }
                if (channelId != 0) {
                    long fwdChannelId = -1000000000000L - channelId;
                    long canonicalFwdId = toCanonicalDialogId(fwdChannelId, true);
                    org.telegram.messenger.puregram.model.ChannelStatus status =
                            ContentGuardManager.getInstance().getChannelStatus(canonicalFwdId, null);

                    if (status == org.telegram.messenger.puregram.model.ChannelStatus.ALLOWED) {
                        continue;
                    }

                    boolean isBlocked = (status == org.telegram.messenger.puregram.model.ChannelStatus.BLOCKED
                            || status == org.telegram.messenger.puregram.model.ChannelStatus.REVIEW);

                    if (!isBlocked) {
                        TLRPC.Chat fwdChat = findChatInMessagesRes(res, channelId);
                        if (fwdChat != null && TelegramNativeGuardHelper.isNativeViolation(fwdChat)) {
                            TelegramNativeGuardHelper.autoBanAndSyncCloud(fwdChat);
                            isBlocked = true;
                        }
                    }
                    if (isBlocked) {
                        msg.message = "هذه الرسالة محولة من قناة محظورة, اتق الله";
                        msg.media = new TLRPC.TL_messageMediaEmpty();
                        if (msg.entities != null) msg.entities.clear();
                        msg.reply_markup = null;
                        msg.reactions = null;
                        msg.fwd_from = null;
                    }
                }
            }
        }
    }

    private static TLRPC.Chat findChatInMessagesRes(TLRPC.messages_Messages res, long chatId) {
        if (res != null && res.chats != null) {
            for (int i = 0; i < res.chats.size(); i++) {
                TLRPC.Chat c = res.chats.get(i);
                if (c != null && c.id == chatId) {
                    return c;
                }
            }
        }
        try {
            int account = UserConfig.selectedAccount;
            return MessagesController.getInstance(account).getChat(chatId);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Checks if a message belongs to a blocked channel or was forwarded from a blocked/reviewed channel.
     */
    public static boolean isMessageFromBlockedSource(MessageObject mo) {
        int account = (mo != null && mo.currentAccount >= 0) ? mo.currentAccount : UserConfig.selectedAccount;
        return isMessageFromBlockedSource(account, mo, true, true);
    }

    public static boolean isMessageFromBlockedSource(int account, @Nullable MessageObject mo) {
        return isMessageFromBlockedSource(account, mo, true, true);
    }

    public static boolean isSenderOrForwardFromBlockedSource(int account, @Nullable MessageObject mo) {
        return isMessageFromBlockedSource(account, mo, false, false);
    }

    private static boolean isMessageFromBlockedSource(int account, @Nullable MessageObject mo, boolean allowDisk, boolean checkDialogId) {
        if (mo == null || mo.messageOwner == null) return false;
        if (checkDialogId) {
            long dialogId = mo.getDialogId();
            if (dialogId > 0 && isBot(account, dialogId)) {
                if (isExplicitlyLocked(dialogId, null)) {
                    return true;
                }
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(dialogId, null)) {
                    if (!ContentGuardManager.isBypassModeForChannel(dialogId) && !ContentGuardManager.getInstance().isScanning(dialogId)) {
                        return true;
                    }
                }
            } else if (dialogId < 0) {
                boolean isChannel = (dialogId <= -1000000000000L)
                        || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChannel)
                        || ChatObject.isChannel(-dialogId, account);
                long canonicalId = allowDisk
                        ? toCanonicalDialogId(account, dialogId, isChannel)
                        : toCanonicalDialogIdNoDisk(account, dialogId, isChannel);
                if (isExplicitlyLocked(canonicalId, null)) {
                    return true;
                }
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null)) {
                    if (!ContentGuardManager.isBypassModeForChannel(canonicalId) && !ContentGuardManager.getInstance().isScanning(canonicalId)) {
                        return true;
                    }
                }
            }
        }

        // Check if message was sent by an unapproved bot inside groups
        if (mo.messageOwner.from_id instanceof TLRPC.TL_peerUser) {
            long fromUserId = mo.messageOwner.from_id.user_id;
            if (isBot(account, fromUserId)) {
                if (isExplicitlyLocked(fromUserId, null)) {
                    return true;
                }
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(fromUserId, null)) {
                    if (!ContentGuardManager.isBypassModeForChannel(fromUserId) && !ContentGuardManager.getInstance().isScanning(fromUserId)) {
                        return true;
                    }
                }
            }
        }

        if (mo.messageOwner.fwd_from != null) {
            long channelId = 0;
            if (mo.messageOwner.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                channelId = mo.messageOwner.fwd_from.from_id.channel_id;
            } else if (mo.messageOwner.fwd_from.saved_from_peer instanceof TLRPC.TL_peerChannel) {
                channelId = mo.messageOwner.fwd_from.saved_from_peer.channel_id;
            }
            if (channelId != 0) {
                long canonicalFwdId = allowDisk
                        ? toCanonicalDialogId(account, channelId, true)
                        : toCanonicalDialogIdNoDisk(account, channelId, true);
                org.telegram.messenger.puregram.model.ChannelStatus fwdStatus =
                        ContentGuardManager.getInstance().getChannelStatus(canonicalFwdId, null);
                if (fwdStatus == org.telegram.messenger.puregram.model.ChannelStatus.ALLOWED) {
                    return false;
                }
                if (fwdStatus == org.telegram.messenger.puregram.model.ChannelStatus.BLOCKED
                        || fwdStatus == org.telegram.messenger.puregram.model.ChannelStatus.REVIEW) {
                    return true;
                }
                try {
                    TLRPC.Chat fwdChat = MessagesController.getInstance(account).getChat(channelId);
                    if (fwdChat != null && TelegramNativeGuardHelper.isNativeViolation(fwdChat)) {
                        return true;
                    }
                } catch (Exception e) {
                    org.telegram.messenger.FileLog.e(e);
                }
            }
        }
        return false;
    }

    public static boolean shouldSuppressNotification(int account, @Nullable MessageObject mo) {
        if (mo == null || mo.messageOwner == null) return false;
        long dialogId = mo.getDialogId();
        if (dialogId == 777000) {
            return false; // Keep Telegram service messages (redacted downstream)
        }
        if (dialogId < 0) {
            try {
                long commId = PuregramConfig.getInstance().getCommunityChannelId(account);
                long rawChatId = dialogId <= -1000000000000L ? (-dialogId - 1000000000000L) : -dialogId;
                TLRPC.Chat chat = MessagesController.getInstance(account).getChat(rawChatId);
                boolean isCommunityOrOutOfScope = (commId != 0 && rawChatId == commId)
                        || (chat != null && !org.telegram.messenger.puregram.guard.ChannelAccessGate.isChatInScope(account, chat));
                if (isCommunityOrOutOfScope) {
                    // Still suppress messages forwarded from blocked sources or sent by unapproved bots.
                    return isMessageFromBlockedSource(account, mo, false, false);
                }
            } catch (Exception e) {
                org.telegram.messenger.FileLog.e(e);
                return true; // fail-closed on unexpected error
            }
        }
        return isMessageFromBlockedSource(account, mo, false, true);
    }

    // 2. التحقق من أمان تنزيل الوسائط وبث الفيديو المباشر
    public static boolean shouldBlockDownload(Object parentObject) {
        if (!PuregramConfig.getInstance().isStoriesFeatureEnabled()) {
            if (parentObject instanceof TL_stories.StoryItem || parentObject instanceof TLRPC.TL_messageMediaStory) {
                return true;
            }
            if (parentObject instanceof MessageObject) {
                MessageObject mo = (MessageObject) parentObject;
                if (mo.isStory() || (mo.messageOwner != null && mo.messageOwner.media != null && mo.messageOwner.media.storyItem != null)) {
                    return true;
                }
            }
        }
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            // 1. Check if the message originates or is forwarded from a blocked/reviewed channel (regardless of destination chat)
            if (isMessageFromBlockedSource(mo)) {
                return true;
            }

            long dialogId = mo.getDialogId();
            if (dialogId > 0) {
                if (isBot(dialogId)) {
                    if (ContentGuardManager.isBypassModeForChannel(dialogId) || ContentGuardManager.getInstance().isScanning(dialogId)) return false;
                    return !ContentGuardManager.getInstance().isAccessAllowedBlocking(dialogId, null);
                }
            } else if (dialogId < 0) {
                int account = mo.currentAccount >= 0 ? mo.currentAccount : UserConfig.selectedAccount;
                if (ChatObject.isMonoForum(account, dialogId)) {
                    if (org.telegram.messenger.puregram.guard.PuregramMonoforumGate.shouldBlockMonoforumDownload(account, mo)) {
                        return true;
                    }
                }
                boolean isChannel = (dialogId <= -1000000000000L)
                        || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChannel)
                        || ChatObject.isChannel(-dialogId, account);
                long canonicalId = toCanonicalDialogId(dialogId, isChannel);
                if (ContentGuardManager.isBypassModeForChannel(canonicalId) || ContentGuardManager.getInstance().isScanning(canonicalId)) return false;
                return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);
            }
        } else if (parentObject instanceof TLRPC.Chat) {
            TLRPC.Chat chat = (TLRPC.Chat) parentObject;
            long canonicalId = toCanonicalDialogId(chat.id, ChatObject.isChannel(chat));
            if (ContentGuardManager.isBypassModeForChannel(canonicalId) || ContentGuardManager.getInstance().isScanning(canonicalId)) return false;
            return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, chat.username);
        } else if (parentObject instanceof TLRPC.User) {
            TLRPC.User user = (TLRPC.User) parentObject;
            if (user.bot) {
                long botId = user.id;
                if (ContentGuardManager.isBypassModeForChannel(botId) || ContentGuardManager.getInstance().isScanning(botId)) return false;
                return !ContentGuardManager.getInstance().isAccessAllowedBlocking(botId, user.username);
            }
        }
        // Channel id not knowable: legacy global fallback only.
        if (ContentGuardManager.isBypassMode()) return false;
        return false;
    }

    public static boolean shouldBlockInlineBot(long botId, String username) {
        if (areInlineBotsDisabled()) return true;
        if (botId <= 0) return true;
        if (ContentGuardManager.isBypassModeForChannel(botId) || ContentGuardManager.getInstance().isScanning(botId)) return false;
        return !ContentGuardManager.getInstance().isAccessAllowedBlocking(botId, username);
    }

    /**
     * Explicit-lock check: true only for a stored BLOCKED or REVIEW verdict.
     * UNKNOWN (no verdict yet) returns false so cold start never mass-locks basic chats;
     * the channel-family path keeps the strict fail-closed {@code isAccessAllowedBlocking} check instead.
     */
    public static boolean isExplicitlyLocked(long canonicalId, @Nullable String username) {
        try {
            ChannelStatus status = ContentGuardManager.getInstance().getChannelStatus(canonicalId, username);
            return status == ChannelStatus.BLOCKED || status == ChannelStatus.REVIEW;
        } catch (Exception ignored) {
            return false;
        }
    }

    // 3. فحص البوتات
    public static boolean isBot(int account, long userId) {
        if (userId <= 0) return false;
        TLRPC.User user = MessagesController.getInstance(account).getUser(userId);
        return user != null && user.bot;
    }

    public static boolean isBot(long userId) {
        return isBot(UserConfig.selectedAccount, userId);
    }

    public static void showBotUnblockError(BaseFragment fragment) {
        if (fragment == null || fragment.getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle("تنبيه أمني");
        builder.setMessage("هذه النسخة من تيليجرام تمنع إلغاء حظر البوتات للحفاظ على النقاء العائلي.");
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        fragment.showDialog(builder.create());
    }

    // 4. أزرار الفحص والإبلاغ في القائمة العلوية
    public static void addScanMenuItem(ActionBarMenuItem headerItem, TLRPC.Chat chat) {
        if (headerItem != null && chat != null) {
            TLRPC.Chat effective = ChannelAccessGate.resolveEffectiveChat(chat);
            boolean isBroadcastChannel = effective != null && ChatObject.isChannelAndNotMegaGroup(effective);
            headerItem.addSubItem(PuregramConstants.MENU_SCAN_CHANNEL_ID, R.drawable.msg_info,
                    isBroadcastChannel ? "فحص القناة بالذكاء الاصطناعي" : "فحص المجموعة بالذكاء الاصطناعي");
        }
    }

    public static void addPuregramMenuItems(ActionBarMenuItem headerItem, TLRPC.Chat chat, TLRPC.User user) {
        if (headerItem == null) {
            return;
        }
        if (chat != null) {
            addScanMenuItem(headerItem, chat);
            if (ChannelAccessGate.isChatInScope(chat)) {
                TLRPC.Chat effective = ChannelAccessGate.resolveEffectiveChat(chat);
                long canonicalId = ChannelAccessGate.canonicalIdForChat(chat);
                String effectiveUsername = effective != null ? effective.username : chat.username;
                if (canonicalId != 0 && ChannelAccessGate.decide(canonicalId, effectiveUsername, chat) == ChannelAccessGate.Verdict.ALLOWED) {
                    boolean isBroadcastChannel = effective != null && ChatObject.isChannelAndNotMegaGroup(effective);
                    headerItem.addSubItem(PuregramConstants.MENU_REPORT_CHANNEL_ID, R.drawable.msg_report,
                            isBroadcastChannel ? "إبلاغ عن قناة مخالفة" : "إبلاغ عن مجموعة مخالفة");
                }
            }
        } else if (user != null && ChannelAccessGate.isBotInScope(user)) {
            headerItem.addSubItem(PuregramConstants.MENU_SCAN_CHANNEL_ID, R.drawable.msg_info,
                    "فحص البوت بالذكاء الاصطناعي");
            long botId = ChannelAccessGate.canonicalIdForBot(user);
            if (botId != 0 && ChannelAccessGate.decideBot(botId, user.username, user) == ChannelAccessGate.Verdict.ALLOWED) {
                headerItem.addSubItem(PuregramConstants.MENU_REPORT_CHANNEL_ID, R.drawable.msg_report, "إبلاغ عن بوت مخالف");
            }
        }
    }

    public static boolean onMenuItemClick(int id, BaseFragment fragment, TLRPC.Chat chat) {
        return onMenuItemClick(id, fragment, chat, null);
    }

    public static boolean onMenuItemClick(int id, BaseFragment fragment, TLRPC.Chat chat, TLRPC.User user) {
        if (id == PuregramConstants.MENU_SCAN_CHANNEL_ID && fragment != null) {
            if (chat != null && ChannelAccessGate.isChatInScope(fragment.getCurrentAccount(), chat)) {
                PuregramScanUIHelper.startScan(fragment, chat);
                return true;
            } else if (user != null && ChannelAccessGate.isBotInScope(user)) {
                PuregramScanUIHelper.startScan(fragment, user);
                return true;
            }
        }
        if (id == PuregramConstants.MENU_REPORT_CHANNEL_ID && fragment != null) {
            if (chat != null && ChannelAccessGate.isChatInScope(chat)) {
                TLRPC.Chat effective = ChannelAccessGate.resolveEffectiveChat(chat);
                long canonicalId = ChannelAccessGate.canonicalIdForChat(chat);
                if (canonicalId != 0 && effective != null) {
                    String entityLabel = ChatObject.isChannelAndNotMegaGroup(effective) ? "القناة" : "المجموعة";
                    PuregramReviewRequestManager.handleReportButtonClick(
                            fragment, canonicalId, entityLabel, effective.title, effective.username);
                }
                return true;
            } else if (chat == null && user != null && ChannelAccessGate.isBotInScope(user)) {
                long botId = ChannelAccessGate.canonicalIdForBot(user);
                if (botId != 0) {
                    PuregramReviewRequestManager.handleReportButtonClick(
                            fragment, botId, "البوت", UserObject.getUserName(user), user.username);
                }
                return true;
            }
        }
        return false;
    }

    // 5. تصفية الإعلانات الممولة
    public static boolean shouldBlockAds(long dialogId) {
        if (dialogId >= 0) return false;
        boolean isChannel = (dialogId <= -1000000000000L) || ChatObject.isChannel(-dialogId, UserConfig.selectedAccount);
        if (!isChannel) {
            // Basic TL_chat: same explicit-only rule as media — BLOCKED/REVIEW lock
            // ads, UNKNOWN passes (cold-start safe). Choice commented in
            // {@link #isExplicitlyLocked(long, String)}.
            return isExplicitlyLocked(toCanonicalDialogId(dialogId, false), null);
        }
        long canonicalId = toCanonicalDialogId(dialogId, true);
        return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);
    }

    // 6. تحويل الملصقات لإيموجي نصي
    public static String convertStickerToEmojiText(TLRPC.Document document) {
        if (document != null && document.attributes != null) {
            for (int a = 0; a < document.attributes.size(); a++) {
                TLRPC.DocumentAttribute attr = document.attributes.get(a);
                if (attr instanceof TLRPC.TL_documentAttributeSticker && !TextUtils.isEmpty(attr.alt)) {
                    return attr.alt;
                }
            }
        }
        return "✨";
    }

    // 7. تعطيل مسارات الالتفاف
    public static boolean areInlineBotsDisabled() { return true; }
    public static boolean areMiniAppsDisabled() { return true; }
    public static boolean isGlobalSearchDisabled() { return true; }
    public static boolean isHashtagSearchDisabled() { return true; }
    public static boolean areStickersDisabled() { return true; }
    public static boolean areGifsDisabled() { return true; }
    public static boolean isInAppBrowserDisabled() { return true; }
    public static boolean isInternalYouTubeDisabled() { return true; }

    // 8. حارس الجلسات وإدارة القائمة البيضاء (Session Whitelist & Sentinel)
    public static void onTelegramServiceMessageReceived(int account, TLRPC.TL_message msg) {
        if (msg == null) return;

        // 1. تشغيل الحارس اللحظي فور وصول أي تحديث من 777000
        PuregramSessionSentinel.getInstance().triggerCheck(account, "ServiceMessage777000");

        sanitizeServiceMessage(msg);
    }

    public static void sanitizeServiceMessage(@Nullable TLRPC.TL_message msg) {
        if (msg == null) return;
        // 2. إذا كانت الرسالة إشعاراً بتسجيل دخول إلى الويب، نقوم بتعديل نصها الأمني
        if (isWebLoginAlert(msg.message)) {
            msg.message = "🛑 تنبيه أمني: تم رصد محاولة تسجيل دخول إلى Telegram Web، وقام HisnGram بإلغاء وطرد الجلسة فوراً لحمايتك.";
            if (msg.entities != null) msg.entities.clear();
        } 
        // 3. الحجب الذكي لرمز الـ OTP إذا كان مخصصاً لـ Web
        else if (shouldRedactLoginCode(msg.message)) {
            msg.message = "⚠️ تنبيه أمني: تم رصد طلب رمز تحقق لـ Telegram Web. تم حجب الرمز تلقائياً لمنع الالتفاف على الرقابة العائلية.";
            if (msg.entities != null) msg.entities.clear();
        }
    }

    public static boolean isWebLoginAlert(@Nullable String text) {
        if (TextUtils.isEmpty(text)) return false;
        String lower = text.toLowerCase();
        boolean hasLoginIndicator = lower.contains("login") || lower.contains("دخول") || lower.contains("session") || lower.contains("جلسة");
        boolean hasWebIndicator = lower.contains("web") || lower.contains("chrome") || lower.contains("firefox") || lower.contains("safari") || lower.contains("edge") || lower.contains("opera") || lower.contains("متصفح");
        return hasLoginIndicator && hasWebIndicator;
    }

    public static boolean shouldRedactLoginCode(@Nullable String text) {
        if (TextUtils.isEmpty(text)) return false;
        String lower = text.toLowerCase();
        // يفحص هل رسالة الكود تحتوي على إشارة لمتصفح أو ويب
        boolean isCodeMessage = lower.contains("login code") || lower.contains("رمز تسجيل الدخول") || lower.contains("رمز التحقق");
        boolean isWebDest = lower.contains("web") || lower.contains("chrome") || lower.contains("firefox") || lower.contains("safari") || lower.contains("edge") || lower.contains("opera") || lower.contains("browser") || lower.contains("متصفح");
        return isCodeMessage && isWebDest;
    }

    public static boolean handleQrAuthResult(int account, @Nullable TLRPC.TL_authorization auth) {
        if (auth == null) return false;
        PuregramSessionWhitelist whitelist = PuregramSessionWhitelist.getInstance();
        if (whitelist.isSessionAllowed(auth)) {
            return true;
        }
        // طرد فوري للجلسة غير المصرح بها قبل إتمام العرض
        PuregramSessionSentinel.getInstance().resetAuthorizationImmediate(account, auth);
        return false;
    }

    public static void triggerSessionCheck(int account, String reason) {
        PuregramSessionSentinel.getInstance().triggerCheck(account, reason);
    }
}

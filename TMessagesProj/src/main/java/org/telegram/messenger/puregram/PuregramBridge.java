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
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.ui.PuregramScanUIHelper;
import org.telegram.tgnet.TLRPC;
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
        return org.telegram.messenger.puregram.guard.ChannelAccessGate.toCanonicalId(id, isChannel);
    }

    // 1. تصفية الرسائل ومنع محتوى القنوات غير المعتمدة والرسائل المحولة
    public static void filterLoadedMessages(TLRPC.messages_Messages res, long dialogId) {
        if (res == null || res.messages == null || dialogId >= 0) return;
        if (dialogId > -1000000000000L) {
            // Basic TL_chat scope (light gate): NEVER wipe messages — only sanitize
            // forwards relayed from explicitly blocked/reviewed channel-family sources.
            sanitizeForwardedFromBlocked(res);
            return;
        }

        long canonicalId = toCanonicalDialogId(dialogId, true);
        boolean allowed = ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);

        if (!allowed) {
            res.messages.clear();
            return;
        }

        sanitizeForwardedFromBlocked(res);
    }

    /**
     * Shared forwarded-from-blocked sanitizer: replaces text/media of messages
     * forwarded from explicitly non-allowed channel-family sources. Used by both
     * the channel-family path (after the wipe check) and the basic-chat light path.
     */
    private static void sanitizeForwardedFromBlocked(TLRPC.messages_Messages res) {
        // تصفية الرسائل المحولة من قنوات محظورة
        for (int i = 0; i < res.messages.size(); i++) {
            TLRPC.Message msg = res.messages.get(i);
            if (msg.fwd_from != null && msg.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                long fwdChannelId = -1000000000000L - msg.fwd_from.from_id.channel_id;
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(fwdChannelId, null)) {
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

    // 2. التحقق من أمان تنزيل الوسائط وبث الفيديو المباشر
    public static boolean shouldBlockDownload(Object parentObject) {
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long dialogId = mo.getDialogId();
            if (dialogId < 0) {
                if (dialogId > -1000000000000L) {
                    // Basic TL_chat: block media ONLY on an explicit BLOCKED/REVIEW
                    // verdict. UNKNOWN must pass so a cold start (empty RAM cache)
                    // never locks media in every basic chat at once.
                    long basicCanonical = toCanonicalDialogId(dialogId, false);
                    return isExplicitlyLocked(basicCanonical, null);
                }
                long canonicalId = toCanonicalDialogId(dialogId, true);
                // Channel-scoped bypass first (scan of THIS channel), global fallback inside.
                if (ContentGuardManager.isBypassModeForChannel(canonicalId)) return false;
                return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);
            }
        } else if (parentObject instanceof TLRPC.Chat) {
            TLRPC.Chat chat = (TLRPC.Chat) parentObject;
            long canonicalId = toCanonicalDialogId(chat.id, ChatObject.isChannel(chat));
            if (ContentGuardManager.isBypassModeForChannel(canonicalId)) return false;
            if (!ChatObject.isChannel(chat)) {
                // Basic TL_chat object path: same explicit-only rule as above —
                // UNKNOWN passes (cold-start safe), BLOCKED/REVIEW lock media.
                return isExplicitlyLocked(canonicalId, chat.username);
            }
            return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, chat.username);
        }
        // Channel id not knowable: legacy global fallback only.
        if (ContentGuardManager.isBypassMode()) return false;
        return false;
    }

    /**
     * Explicit-lock check for the basic-chat light gate: true only for a stored
     * BLOCKED or REVIEW verdict. UNKNOWN (no verdict yet) returns false so cold
     * start never mass-locks basic chats; the channel-family path keeps the
     * strict fail-closed {@code isAccessAllowedBlocking} check instead.
     */
    private static boolean isExplicitlyLocked(long canonicalId, @Nullable String username) {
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

    // 4. زر الفحص في القائمة العلوية
    public static void addScanMenuItem(ActionBarMenuItem headerItem, TLRPC.Chat chat) {
        if (headerItem != null && chat != null) {
            boolean isChannel = ChatObject.isChannel(chat);
            headerItem.addSubItem(PuregramConstants.MENU_SCAN_CHANNEL_ID, R.drawable.msg_info,
                    isChannel ? "فحص القناة بالذكاء الاصطناعي" : "فحص الجروب بالذكاء الاصطناعي");
        }
    }

    public static boolean onMenuItemClick(int id, BaseFragment fragment, TLRPC.Chat chat) {
        if (id == PuregramConstants.MENU_SCAN_CHANNEL_ID && fragment != null && chat != null) {
            PuregramScanUIHelper.startScan(fragment, chat);
            return true;
        }
        return false;
    }

    // 5. تصفية الإعلانات الممولة
    public static boolean shouldBlockAds(long dialogId) {
        if (dialogId >= 0) return false;
        if (dialogId > -1000000000000L) {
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
    public static boolean areMiniAppsDisabled() { return true; }
    public static boolean isGlobalSearchDisabled() { return true; }
    public static boolean isHashtagSearchDisabled() { return true; }
    public static boolean areStickersDisabled() { return true; }
    public static boolean areGifsDisabled() { return true; }
    public static boolean isInAppBrowserDisabled() { return true; }
    public static boolean isInternalYouTubeDisabled() { return true; }
}

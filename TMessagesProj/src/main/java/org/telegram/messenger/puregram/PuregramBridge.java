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
import org.telegram.messenger.puregram.ui.PuregramScanUIHelper;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

/**
 * PuregramBridge: الواجهة الموحدة لجميع خطافات تيليجرام
 */
public final class PuregramBridge {

    public static long toCanonicalDialogId(long id, boolean isChannel) {
        if (id < 0) {
            String str = String.valueOf(id);
            if (str.startsWith("-100")) return id;
            return isChannel ? (-1000000000000L + id) : id;
        }
        return isChannel ? (-1000000000000L - id) : -id;
    }

    // 1. تصفية الرسائل ومنع محتوى القنوات غير المعتمدة والرسائل المحولة
    public static void filterLoadedMessages(TLRPC.messages_Messages res, long dialogId) {
        if (res == null || res.messages == null || dialogId >= 0) return;

        long canonicalId = toCanonicalDialogId(dialogId, true);
        boolean allowed = ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);

        if (!allowed) {
            res.messages.clear();
            return;
        }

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
        if (ContentGuardManager.isBypassMode()) return false;
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long dialogId = mo.getDialogId();
            if (dialogId < 0) {
                long canonicalId = toCanonicalDialogId(dialogId, true);
                return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);
            }
        } else if (parentObject instanceof TLRPC.Chat) {
            TLRPC.Chat chat = (TLRPC.Chat) parentObject;
            long canonicalId = toCanonicalDialogId(chat.id, ChatObject.isChannel(chat));
            return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, chat.username);
        }
        return false;
    }

    // 3. فحص البوتات
    public static boolean isBot(long userId) {
        TLRPC.User user = MessagesController.getInstance(UserConfig.selectedAccount).getUser(userId);
        return user != null && user.bot;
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
            headerItem.addSubItem(PuregramConstants.MENU_SCAN_CHANNEL_ID, R.drawable.msg_info, "فحص القناة بالذكاء الاصطناعي");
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

package org.telegram.messenger.puregram.guard;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.puregram.PuregramBridge;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PuregramMonoforumGate: Centralized security gate and policy engine for
 * Channel Direct Messages (Monoforums), Suggested Posts ($), and Topics/Tabs.
 *
 * <p>Enforces:
 * 1. Parent Channel Policy Inheritance (without requiring parent in RAM).
 * 2. Human vs. Bot sender gating inside allowed monoforums.
 * 3. Sanitization of monoforum topics and suggested posts before storage.
 * 4. Notification and search suppression for unauthorized monoforums.
 * 5. Strict context scoping: never affects regular Group Topics or Saved Messages.
 */
public final class PuregramMonoforumGate {

    private static final ConcurrentHashMap<Long, Long> monoforumToParentMap = new ConcurrentHashMap<>();

    private PuregramMonoforumGate() {
    }

    public static void registerMonoforumParent(long monoforumChatId, long parentChannelId) {
        if (monoforumChatId != 0 && parentChannelId != 0) {
            monoforumToParentMap.put(monoforumChatId, parentChannelId);
        }
    }

    /**
     * Extracts numeric parent channel id directly from chat without requiring
     * the parent chat object to exist in RAM.
     */
    public static long getParentChannelId(int account, TLRPC.Chat chat) {
        if (chat == null) {
            return 0;
        }
        if (chat.monoforum && chat.linked_monoforum_id != 0) {
            monoforumToParentMap.put(chat.id, chat.linked_monoforum_id);
            return chat.linked_monoforum_id;
        }
        if (chat.linked_monoforum_id != 0 && !chat.monoforum) {
            // chat is parent, linked_monoforum_id is child monoforum
            monoforumToParentMap.put(chat.linked_monoforum_id, chat.id);
            return chat.id;
        }
        return 0;
    }

    /**
     * Extracts numeric parent channel id for a dialogId (dialogId is -chatId).
     */
    public static long getParentChannelId(int account, long dialogId) {
        if (dialogId >= 0) {
            return 0;
        }
        long chatId = -dialogId;
        Long cachedParent = monoforumToParentMap.get(chatId);
        if (cachedParent != null && cachedParent != 0) {
            return cachedParent;
        }
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = mc != null ? mc.getChat(chatId) : null;
        if (chat != null) {
            long parentId = getParentChannelId(account, chat);
            if (parentId != 0) {
                return parentId;
            }
        }
        // Never block the main UI thread with synchronous SQLite queries
        if (AndroidUtilities.isMainThread()) {
            return 0;
        }
        try {
            MessagesStorage storage = MessagesStorage.getInstance(account);
            if (storage != null) {
                TLRPC.Chat diskChat = storage.getChatSync(chatId);
                if (diskChat != null) {
                    long parentId = getParentChannelId(account, diskChat);
                    if (parentId != 0) {
                        monoforumToParentMap.put(chatId, parentId);
                        return parentId;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    public static long getParentChannelIdNoDisk(int account, long dialogId) {
        if (dialogId >= 0) {
            return 0;
        }
        long chatId = -dialogId;
        Long cachedParent = monoforumToParentMap.get(chatId);
        if (cachedParent != null && cachedParent != 0) {
            return cachedParent;
        }
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = mc != null ? mc.getChat(chatId) : null;
        if (chat != null) {
            return getParentChannelId(account, chat);
        }
        return 0;
    }

    /**
     * Resolves the canonical ID for filtering: if dialogId represents a Monoforum,
     * returns the canonical ID of the parent channel. Otherwise returns the standard canonical ID.
     */
    public static long resolveParentCanonicalId(int account, long dialogId) {
        if (dialogId >= 0) {
            return dialogId;
        }
        long parentId = getParentChannelId(account, dialogId);
        if (parentId != 0) {
            return ChannelAccessGate.toCanonicalId(parentId, true);
        }
        return ChannelAccessGate.toCanonicalId(dialogId, true);
    }

    /**
     * RAM-only variant of {@link #resolveParentCanonicalId(int, long)} for shared
     * background queues (e.g. {@code notificationsQueue}) that must never block on SQLite.
     */
    public static long resolveParentCanonicalIdNoDisk(int account, long dialogId) {
        if (dialogId >= 0) {
            return dialogId;
        }
        long parentId = getParentChannelIdNoDisk(account, dialogId);
        if (parentId != 0) {
            return ChannelAccessGate.toCanonicalId(parentId, true);
        }
        return ChannelAccessGate.toCanonicalId(dialogId, true);
    }

    /**
     * Verifies if a Monoforum is allowed based strictly on the parent channel's policy.
     */
    public static boolean isMonoforumAllowed(int account, TLRPC.Chat chat) {
        if (chat == null) {
            return false;
        }
        if (!chat.monoforum) {
            return true;
        }
        long parentId = getParentChannelId(account, chat);
        if (parentId == 0) {
            MessagesController mc = MessagesController.getInstance(account);
            TLRPC.Chat linked = mc != null ? mc.getMonoForumLinkedChat(chat.id) : null;
            if (linked != null) {
                parentId = linked.id;
            }
        }
        if (parentId == 0) {
            // Fail-closed on unlinked monoforum
            return false;
        }
        long parentCanonicalId = ChannelAccessGate.toCanonicalId(parentId, true);
        String username = null;
        MessagesController mc = MessagesController.getInstance(account);
        if (mc != null) {
            TLRPC.Chat parentChat = mc.getChat(parentId);
            if (parentChat != null) {
                username = parentChat.username;
            }
        }
        return ContentGuardManager.getInstance().isAccessAllowedBlocking(parentCanonicalId, username);
    }

    /**
     * Verifies if a Monoforum is allowed by dialogId.
     */
    public static boolean isMonoforumAllowed(int account, long dialogId) {
        if (dialogId >= 0) {
            return true;
        }
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = mc != null ? mc.getChat(-dialogId) : null;
        if (chat != null && chat.monoforum) {
            return isMonoforumAllowed(account, chat);
        }
        long parentId = getParentChannelId(account, dialogId);
        if (parentId == 0) {
            return false;
        }
        long parentCanonicalId = ChannelAccessGate.toCanonicalId(parentId, true);
        return ContentGuardManager.getInstance().isAccessAllowedBlocking(parentCanonicalId, null);
    }

    /**
     * Checks whether the direct message button (BUTTON_DIRECT) in channel bottom bar
     * or header overflow menu should be shown.
     */
    public static boolean isDirectMessageButtonAllowed(int account, TLRPC.Chat channelChat) {
        if (channelChat == null || channelChat.linked_monoforum_id == 0) {
            return false;
        }
        long canonicalId = ChannelAccessGate.toCanonicalId(channelChat.id, true);
        return ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, channelChat.username);
    }

    /**
     * Checks whether the suggested post button ($) in composer should be visible.
     */
    public static boolean isSuggestedPostButtonAllowed(int account, TLRPC.Chat currentChat) {
        if (currentChat == null || !currentChat.monoforum) {
            return false;
        }
        return isMonoforumAllowed(account, currentChat);
    }

    /**
     * Evaluates a sender inside an allowed Monoforum:
     * - Regular human users (positive userId) are permitted by default unless explicitly locked.
     * - Bots must be explicitly whitelisted/allowed.
     * - Channels/groups (negative ID) must be whitelisted.
     */
    public static boolean isSenderAllowed(int account, long senderPeerId) {
        if (senderPeerId == 0) {
            return false;
        }
        if (senderPeerId > 0) {
            if (PuregramBridge.isBot(account, senderPeerId)) {
                return ContentGuardManager.getInstance().isAccessAllowedBlocking(senderPeerId, null);
            }
            return !PuregramBridge.isExplicitlyLocked(senderPeerId, null);
        } else {
            long canonical = ChannelAccessGate.toCanonicalId(senderPeerId, true);
            return ContentGuardManager.getInstance().isAccessAllowedBlocking(canonical, null);
        }
    }

    /**
     * Filters per-sender monoforum topic tabs before they are presented in TopicsTabsView
     * or stored into memory/disk. Unauthorized bots or explicitly blocked users are removed.
     */
    public static void filterLoadedMonoforumTopics(int account, ArrayList<TLRPC.savedDialog> dialogs) {
        if (dialogs == null || dialogs.isEmpty()) {
            return;
        }
        Iterator<TLRPC.savedDialog> it = dialogs.iterator();
        while (it.hasNext()) {
            TLRPC.savedDialog d = it.next();
            if (d instanceof TLRPC.TL_monoForumDialog) {
                long peerId = DialogObject.getPeerDialogId(d.peer);
                if (!isSenderAllowed(account, peerId)) {
                    it.remove();
                }
            }
        }
    }

    /**
     * Filters per-sender monoforum topic tabs loaded from SQLite cache before they
     * are presented in TopicsTabsView.
     */
    public static void filterLoadedMonoforumForumTopics(int account, ArrayList<TLRPC.TL_forumTopic> topics) {
        if (topics == null || topics.isEmpty()) {
            return;
        }
        Iterator<TLRPC.TL_forumTopic> it = topics.iterator();
        while (it.hasNext()) {
            TLRPC.TL_forumTopic topic = it.next();
            if (topic == null) {
                continue;
            }
            long peerId = DialogObject.getPeerDialogId(topic.from_id);
            if (!isSenderAllowed(account, peerId)) {
                it.remove();
            }
        }
    }

    /**
     * Filters monoforum messages and suggested posts before SQLite insertion.
     */
    public static void filterMonoforumMessagesBeforeStorage(int account, ArrayList<TLRPC.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        Iterator<TLRPC.Message> it = messages.iterator();
        while (it.hasNext()) {
            TLRPC.Message msg = it.next();
            if (msg == null) {
                continue;
            }
            long fromId = MessageObject.getFromChatId(msg);
            if (fromId != 0 && !isSenderAllowed(account, fromId)) {
                it.remove();
            }
        }
    }

    /**
     * Determines whether a background push notification originating from a Monoforum
     * should be suppressed.
     */
    public static boolean shouldSuppressMonoforumNotification(int account, TLRPC.Chat chat, TLRPC.Message message) {
        if (chat == null || !chat.monoforum) {
            return false;
        }
        if (!isMonoforumAllowed(account, chat)) {
            return true;
        }
        if (message != null) {
            long fromId = MessageObject.getFromChatId(message);
            if (fromId != 0 && !isSenderAllowed(account, fromId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Determines whether a background push notification originating from a Monoforum
     * should be suppressed, with synchronous SQLite disk fallback on cold start.
     */
    public static boolean shouldSuppressMonoforumNotification(int account, MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return false;
        }
        TLRPC.Peer peer = messageObject.messageOwner.peer_id;
        if (!(peer instanceof TLRPC.TL_peerChannel)) {
            return false;
        }
        long channelId = peer.channel_id;
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = mc != null ? mc.getChat(channelId) : null;
        if (chat == null) {
            try {
                MessagesStorage storage = MessagesStorage.getInstance(account);
                if (storage != null) {
                    chat = storage.getChatSync(channelId);
                }
            } catch (Exception ignored) {
            }
        }
        if (chat == null) {
            // Cold-start fail-closed for unknown channels: if not explicitly allowed, suppress notification
            long canonicalId = ChannelAccessGate.toCanonicalId(channelId, true);
            return !ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalId, null);
        }
        if (!chat.monoforum) {
            return false;
        }
        return shouldSuppressMonoforumNotification(account, chat, messageObject.messageOwner);
    }

    /**
     * Verifies media download inside a Monoforum:
     * - First enforces parent channel access policy (fail-closed).
     * - If parent channel is allowed, verifies the message sender (and forwarded sender if present).
     * Returns true if download must be blocked.
     */
    public static boolean shouldBlockMonoforumDownload(int account, MessageObject mo) {
        if (mo == null || mo.messageOwner == null) {
            return false;
        }
        long dialogId = mo.getDialogId();
        if (dialogId >= 0 || !ChatObject.isMonoForum(account, dialogId)) {
            return false;
        }
        // 1. Parent channel policy inheritance
        if (!isMonoforumAllowed(account, dialogId)) {
            return true;
        }
        // 2. Sender gating inside allowed monoforum
        long fromId = MessageObject.getFromChatId(mo.messageOwner);
        if (fromId != 0 && !isSenderAllowed(account, fromId)) {
            return true;
        }
        // 3. Forwarded source check if applicable
        if (mo.messageOwner.fwd_from != null) {
            long channelId = 0;
            if (mo.messageOwner.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                channelId = mo.messageOwner.fwd_from.from_id.channel_id;
            } else if (mo.messageOwner.fwd_from.saved_from_peer instanceof TLRPC.TL_peerChannel) {
                channelId = mo.messageOwner.fwd_from.saved_from_peer.channel_id;
            }
            if (channelId != 0) {
                long canonicalFwdId = resolveParentCanonicalId(account, -1000000000000L - channelId);
                if (!ContentGuardManager.getInstance().isAccessAllowedBlocking(canonicalFwdId, null)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Determines whether a message search result belonging to a Monoforum should be hidden.
     */
    public static boolean shouldFilterMessageFromSearch(int account, MessageObject mo) {
        if (mo == null || mo.messageOwner == null) {
            return false;
        }
        long dialogId = mo.getDialogId();
        if (dialogId >= 0 || !ChatObject.isMonoForum(account, dialogId)) {
            return false;
        }
        if (!isMonoforumAllowed(account, dialogId)) {
            return true;
        }
        long fromId = MessageObject.getFromChatId(mo.messageOwner);
        if (fromId != 0 && !isSenderAllowed(account, fromId)) {
            return true;
        }
        return false;
    }

    /**
     * Determines whether a search result belonging to a Monoforum should be hidden.
     */
    public static boolean shouldFilterFromSearch(int account, TLRPC.Chat chat) {
        if (chat != null && chat.monoforum) {
            return !isMonoforumAllowed(account, chat);
        }
        return false;
    }
}

package org.telegram.messenger.puregram.community;

import android.util.SparseArray;
import androidx.collection.LongSparseArray;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Puregram Community & Updates Channel Manager.
 * Handles the lifecycle, resolution, unread tracking, and safe default pinning
 * of the official @puregram_community channel across accounts.
 */
public final class PuregramCommunityManager {

    private static final String TAG = "PuregramCommunity";
    private static volatile PuregramCommunityManager[] Instance = new PuregramCommunityManager[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Object[] lockObjects = new Object[UserConfig.MAX_ACCOUNT_COUNT];

    static {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            lockObjects[i] = new Object();
        }
    }

    public static PuregramCommunityManager getInstance(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            account = 0;
        }
        PuregramCommunityManager localInstance = Instance[account];
        if (localInstance == null) {
            synchronized (lockObjects[account]) {
                localInstance = Instance[account];
                if (localInstance == null) {
                    Instance[account] = localInstance = new PuregramCommunityManager(account);
                }
            }
        }
        return localInstance;
    }

    private final int currentAccount;
    private volatile long communityDialogId;
    private volatile TLRPC.Dialog communityDialog;
    private volatile boolean isResolving;
    private volatile long lastFetchTime;

    private PuregramCommunityManager(int account) {
        this.currentAccount = account;
        long cachedChannelId = PuregramConfig.getInstance().getCommunityChannelId(currentAccount);
        if (cachedChannelId != 0) {
            this.communityDialogId = -cachedChannelId;
        }
    }

    /**
     * Initializes community channel check during MessagesController startup.
     */
    public void init() {
        if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastFetchTime < 1000 * 60 * 60 && communityDialogId != 0) {
            // Checked within the last hour
            return;
        }

        if (isResolving) {
            return;
        }
        isResolving = true;

        AndroidUtilities.runOnUIThread(() -> {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            if (mc == null) {
                isResolving = false;
                return;
            }

            mc.getUserNameResolver().resolve(PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME, peerId -> {
                isResolving = false;
                if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
                    return;
                }
                if (peerId == null || peerId >= 0) {
                    FileLog.e(TAG + " resolve returned invalid peerId: " + peerId);
                    return;
                }

                communityDialogId = peerId;
                long channelId = -peerId;
                PuregramConfig.getInstance().setCommunityChannelId(currentAccount, channelId);

                // Check if dialog is already loaded in messages controller
                TLRPC.Dialog existingDialog = mc.dialogs_dict.get(communityDialogId);
                if (existingDialog != null) {
                    lastFetchTime = System.currentTimeMillis();
                    communityDialog = existingDialog;
                    communityDialog.pinned = true;
                    applyUnreadCount(communityDialog);
                    mc.sortDialogs(null);
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload, true);
                } else {
                    fetchPeerDialog(communityDialogId);
                }
            });
        });
    }

    /**
     * Fetches the single peer dialog from Telegram MTProto to obtain latest message preview and date.
     */
    private void fetchPeerDialog(long did) {
        MessagesController mc = MessagesController.getInstance(currentAccount);
        if (mc == null) {
            return;
        }

        TLRPC.TL_messages_getPeerDialogs req = new TLRPC.TL_messages_getPeerDialogs();
        TLRPC.TL_inputDialogPeer inputPeer = new TLRPC.TL_inputDialogPeer();
        inputPeer.peer = mc.getInputPeer(did);
        if (inputPeer.peer == null || inputPeer.peer instanceof TLRPC.TL_inputPeerEmpty) {
            return;
        }
        req.peers.add(inputPeer);

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            if (error != null) {
                FileLog.e(TAG + " fetchPeerDialog error: " + error.text);
                return;
            }

            if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
                return;
            }

            if (response instanceof TLRPC.TL_messages_peerDialogs) {
                TLRPC.TL_messages_peerDialogs res = (TLRPC.TL_messages_peerDialogs) response;
                if (res.dialogs != null && !res.dialogs.isEmpty()) {
                    lastFetchTime = System.currentTimeMillis();
                    MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                    TLRPC.TL_messages_dialogs dialogsPayload = new TLRPC.TL_messages_dialogs();
                    dialogsPayload.chats = res.chats;
                    dialogsPayload.users = res.users;
                    dialogsPayload.dialogs = res.dialogs;
                    dialogsPayload.messages = res.messages;
                    MessagesStorage.getInstance(currentAccount).putDialogs(dialogsPayload, 2);

                    AndroidUtilities.runOnUIThread(() -> {
                        if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
                            return;
                        }

                        mc.putUsers(res.users, false);
                        mc.putChats(res.chats, false);

                        TLRPC.Dialog d = res.dialogs.get(0);
                        d.id = did;
                        d.folder_id = 0;
                        d.pinned = true;

                        communityDialog = d;
                        applyUnreadCount(communityDialog);

                        mc.dialogs_dict.put(did, communityDialog);

                        if (res.messages != null && !res.messages.isEmpty()) {
                            LongSparseArray<TLRPC.User> usersDict = new LongSparseArray<>();
                            LongSparseArray<TLRPC.Chat> chatsDict = new LongSparseArray<>();
                            if (res.users != null) {
                                for (int a = 0; a < res.users.size(); a++) {
                                    TLRPC.User u = res.users.get(a);
                                    if (u != null) {
                                        usersDict.put(u.id, u);
                                    }
                                }
                            }
                            if (res.chats != null) {
                                for (int a = 0; a < res.chats.size(); a++) {
                                    TLRPC.Chat c = res.chats.get(a);
                                    if (c != null) {
                                        chatsDict.put(c.id, c);
                                    }
                                }
                            }

                            MessageObject msgObj = new MessageObject(currentAccount, res.messages.get(0), usersDict, chatsDict, false, true);
                            ArrayList<MessageObject> msgList = new ArrayList<>(1);
                            msgList.add(msgObj);
                            mc.dialogMessage.put(did, msgList);
                        }

                        mc.sortDialogs(null);
                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload, true);
                    });
                }
            }
        });
    }

    private void applyUnreadCount(TLRPC.Dialog dialog) {
        if (dialog == null) {
            return;
        }
        int lastReadId = PuregramConfig.getInstance().getCommunityLastReadMessageId(currentAccount);
        if (lastReadId > 0 && dialog.top_message > lastReadId) {
            dialog.unread_count = Math.max(1, dialog.top_message - lastReadId);
        } else if (lastReadId == 0 && dialog.top_message > 0) {
            // First time seeing the channel: show 1 unread badge to notify user
            dialog.unread_count = 1;
        } else {
            dialog.unread_count = 0;
        }
    }

    /**
     * Injects the community channel into allDialogs and dialogsByFolder during MessagesController.sortDialogs.
     */
    public void onSortDialogs(ArrayList<TLRPC.Dialog> allDialogs, SparseArray<ArrayList<TLRPC.Dialog>> dialogsByFolder, long promoDialogId) {
        if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
            if (communityDialogId != 0 && allDialogs != null) {
                TLRPC.Chat c = MessagesController.getInstance(currentAccount).getChat(-communityDialogId);
                if (c == null || c.left) {
                    for (int i = 0; i < allDialogs.size(); i++) {
                        if (allDialogs.get(i).id == communityDialogId) {
                            allDialogs.remove(i);
                            break;
                        }
                    }
                    if (dialogsByFolder != null && dialogsByFolder.get(0) != null) {
                        ArrayList<TLRPC.Dialog> f = dialogsByFolder.get(0);
                        for (int i = 0; i < f.size(); i++) {
                            if (f.get(i).id == communityDialogId) {
                                f.remove(i);
                                break;
                            }
                        }
                    }
                }
            }
            return;
        }

        if (communityDialog == null && communityDialogId != 0) {
            communityDialog = MessagesController.getInstance(currentAccount).dialogs_dict.get(communityDialogId);
        }

        if (communityDialog == null || allDialogs == null) {
            return;
        }

        TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(-communityDialog.id);
        boolean isMember = (chat != null && !chat.left);

        if (!isMember) {
            // Non-member: Ensure it is positioned right at the top (under promoDialog if exists)
            for (int i = 0; i < allDialogs.size(); i++) {
                if (allDialogs.get(i).id == communityDialog.id) {
                    allDialogs.remove(i);
                    break;
                }
            }

            int insertIdx = 0;
            if (!allDialogs.isEmpty() && allDialogs.get(0) instanceof TLRPC.TL_dialogFolder) {
                insertIdx++;
            }
            if (insertIdx < allDialogs.size() && promoDialogId != 0 && allDialogs.get(insertIdx).id == promoDialogId) {
                insertIdx++;
            }
            if (insertIdx <= allDialogs.size()) {
                allDialogs.add(insertIdx, communityDialog);
            } else {
                allDialogs.add(communityDialog);
            }

            if (dialogsByFolder != null) {
                ArrayList<TLRPC.Dialog> folderDialogs = dialogsByFolder.get(0);
                if (folderDialogs != null) {
                    for (int i = 0; i < folderDialogs.size(); i++) {
                        if (folderDialogs.get(i).id == communityDialog.id) {
                            folderDialogs.remove(i);
                            break;
                        }
                    }
                    int folderInsertIdx = 0;
                    if (!folderDialogs.isEmpty() && folderDialogs.get(0) instanceof TLRPC.TL_dialogFolder) {
                        folderInsertIdx++;
                    }
                    if (folderInsertIdx < folderDialogs.size() && promoDialogId != 0 && folderDialogs.get(folderInsertIdx).id == promoDialogId) {
                        folderInsertIdx++;
                    }
                    if (folderInsertIdx <= folderDialogs.size()) {
                        folderDialogs.add(folderInsertIdx, communityDialog);
                    } else {
                        folderDialogs.add(communityDialog);
                    }
                }
            }
        }
    }

    /**
     * Checks if the given dialog ID belongs to the Puregram Community channel.
     */
    public boolean isCommunityDialog(long did) {
        return communityDialogId != 0 && did == communityDialogId;
    }

    public long getCommunityDialogId() {
        return communityDialogId;
    }

    /**
     * Called when the user explicitly unpins or deletes the community dialog.
     */
    public void onDialogUnpinned(long did) {
        if (!isCommunityDialog(did)) {
            return;
        }

        PuregramConfig.getInstance().setCommunityUnpinned(currentAccount, true);

        MessagesController mc = MessagesController.getInstance(currentAccount);
        if (mc != null) {
            TLRPC.Chat chat = mc.getChat(-did);
            boolean isMember = (chat != null && !chat.left);
            if (!isMember) {
                if (communityDialog != null) {
                    mc.dialogs_dict.remove(communityDialogId);
                    communityDialog = null;
                }
                mc.dialogMessage.remove(did);
                mc.dialogs_read_inbox_max.remove(did);
                MessagesStorage.getInstance(currentAccount).deleteDialog(did, 0);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogDeleted, did, 0);
            }
            mc.sortDialogs(null);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload, true);
        }
    }

    /**
     * Called when the user opens the community channel in ChatActivity.
     * Clears unread badge and updates last read message ID.
     */
    public void onChatOpened(long did) {
        if (!isCommunityDialog(did)) {
            return;
        }

        if (communityDialog == null && communityDialogId != 0) {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            if (mc != null) {
                communityDialog = mc.dialogs_dict.get(communityDialogId);
            }
        }

        if (communityDialog != null) {
            int currentUnread = communityDialog.unread_count;
            int lastReadId = PuregramConfig.getInstance().getCommunityLastReadMessageId(currentAccount);
            if (currentUnread > 0 || lastReadId < communityDialog.top_message) {
                PuregramConfig.getInstance().setCommunityLastReadMessageId(currentAccount, communityDialog.top_message);
                communityDialog.unread_count = 0;
                MessagesController mc = MessagesController.getInstance(currentAccount);
                if (mc != null) {
                    mc.dialogs_read_inbox_max.put(communityDialogId, communityDialog.top_message);
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload, true);
                }
            }
        }
    }
}

package org.telegram.messenger.puregram.guard;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.cloud.CloudFetchCallback;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ChannelAccessGate: single synchronous pre-open gate for channels + groups.
 *
 * <p>Scope: any {@link TLRPC.Chat} where {@link ChatObject#isChannel} is true
 * (covers broadcast channels AND megagroups). Private 1-1 / secret chats are
 * out of scope and always pass through untouched.
 *
 * <p>Verdict semantics (fail-closed, manual-scan-only):
 * <ul>
 *   <li>ALLOWED — RAM verdict says allowed AND {@link ContentGuardManager#isVerdictFresh} is true: open normally.</li>
 *   <li>BLOCKED — RAM verdict says blocked: refuse immediately, show locked dialog.</li>
 *   <li>REVIEW — grey-zone verdict (shouldBan with conf &lt; 80): fail-closed like
 *       BLOCKED but with a distinct dialog copy; never opens until re-scan.</li>
 *   <li>UNKNOWN — no verdict at all: refuse immediately (fail-closed), show locked dialog with manual-scan button.</li>
 *   <li>SYNCING — a scan or live cloud query is already in flight for this id: refuse for now;
 *       caller attaches a one-shot {@link CloudFetchCallback} via {@link #queryLive} which re-presents
 *       the chat automatically if the live result is ALLOWED.</li>
 * </ul>
 *
 * <p>Canonical id: unified here (migrated from {@code PuregramBridge.toCanonicalDialogId}).
 * Legacy call sites should delegate to {@link #toCanonicalId}; the old method is kept
 * as a thin forwarder for compatibility.
 *
 * <p>Threading: {@link #decide} is O(1) RAM-only and safe on the UI thread.
 * {@link #queryLive} never blocks: it fans out through {@link CloudChannelSaver#queryFromCloud}
 * (background executor + main-thread callback) and coalesces concurrent callers per canonical id.
 *
 * <p>verdictChanged broadcast: when a live query (or scan save) changes the cached verdict,
 * {@link ContentGuardManager} posts the new global event
 * {@link NotificationCenter#puregramVerdictChanged} with args
 * {@code (Long canonicalId, Boolean allowed)} via the global NotificationCenter instance,
 * so ChatActivity/TopicsFragment (Subagent 2) can auto-unlock without polling.
 * A dedicated event id was chosen over reusing {@code updateInterfaces} with a custom mask
 * so observers never confuse verdict flips with generic UI refreshes.
 */
public final class ChannelAccessGate {

    private ChannelAccessGate() {}

    public enum Verdict {
        ALLOWED,
        BLOCKED,
        UNKNOWN,
        SYNCING,
        REVIEW
    }

    /** In-flight live queries per canonical id; each entry fans out to all coalesced callbacks. */
    private static final ConcurrentHashMap<Long, List<CloudFetchCallback>> inFlight = new ConcurrentHashMap<>();

    /**
     * Unified canonical dialog id. Migrated verbatim from PuregramBridge:27-34.
     */
    public static long toCanonicalId(long id, boolean isChannel) {
        if (id < 0) {
            if (id <= -1000000000000L) {
                return id;
            }
            return isChannel ? (-1000000000000L + id) : id;
        }
        return isChannel ? (-1000000000000L - id) : -id;
    }

    /**
     * Gate scope: channels + groups of ALL types (megagroups, gigagroups, forums, AND basic TL_chat).
     * Never matches users / secret chats.
     */
    public static boolean isChatInScope(TLRPC.Chat chat) {
        return isChatInScope(org.telegram.messenger.UserConfig.selectedAccount, chat);
    }

    /**
     * Account-scoped variant of {@link #isChatInScope(TLRPC.Chat)} to prevent
     * cross-account races when called from background queues or non-selected account cells.
     */
    public static boolean isChatInScope(int account, TLRPC.Chat chat) {
        if (chat == null) {
            return false;
        }
        TLRPC.Chat effective = resolveEffectiveChat(account, chat);
        if (effective == null) {
            return false;
        }
        try {
            long commId = org.telegram.messenger.puregram.config.PuregramConfig.getInstance().getCommunityChannelId(account);
            if (commId != 0 && (effective.id == commId || chat.id == commId)) {
                return false;
            }
        } catch (Exception ignored) {
        }
        if (org.telegram.messenger.puregram.config.PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME.equalsIgnoreCase(effective.username)
                || org.telegram.messenger.puregram.config.PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME.equalsIgnoreCase(chat.username)
                || ChatObject.hasPublicLink(effective, org.telegram.messenger.puregram.config.PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME)
                || ChatObject.hasPublicLink(chat, org.telegram.messenger.puregram.config.PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME)) {
            return false;
        }
        return ChatObject.isChannel(effective) || effective instanceof TLRPC.TL_chat || effective instanceof TLRPC.TL_chatForbidden;
    }

    /**
     * Gate scope for Bots: true only when user is a non-null Bot.
     * Regular users (1-to-1 non-bot chats) always return false and pass through untouched.
     */
    public static boolean isBotInScope(TLRPC.User user) {
        return user != null && user.bot;
    }

    /**
     * Canonical ID for a bot. Bots use positive userId (consistent with Telegram's peer model).
     */
    public static long canonicalIdForBot(TLRPC.User user) {
        return user != null ? user.id : 0;
    }

    /**
     * O(1) RAM-only synchronous decision for a bot with Telegram Native fast-path.
     * Safe to call on the UI thread.
     */
    public static Verdict decideBot(long botId, String username, TLRPC.User user) {
        ContentGuardManager mgr = ContentGuardManager.getInstance();
        if (user != null && TelegramNativeGuardHelper.isNativeViolation(user)) {
            if (mgr.getChannelStatus(botId, username) != ChannelStatus.BLOCKED) {
                TelegramNativeGuardHelper.autoBanBotAndSyncCloud(user);
            }
            return Verdict.BLOCKED;
        }
        if (mgr.isScanning(botId) || isInFlight(botId)) {
            return Verdict.SYNCING;
        }
        ChannelStatus status = mgr.getChannelStatus(botId, username);
        if (status == ChannelStatus.BLOCKED) {
            return Verdict.BLOCKED;
        }
        if (status == ChannelStatus.REVIEW) {
            return Verdict.REVIEW;
        }
        if (status == ChannelStatus.ALLOWED) {
            return mgr.isVerdictFresh(botId, username) ? Verdict.ALLOWED : Verdict.SYNCING;
        }
        return Verdict.UNKNOWN;
    }

    /**
     * O(1) RAM-only synchronous decision. Safe to call on the UI thread.
     * REVIEW is fail-closed like BLOCKED but carries a distinct verdict so
     * callers can show the grey-zone copy (Subagent3) instead of the
     * blocked copy.
     */
    public static Verdict decide(long canonicalId, String username) {
        return decide(canonicalId, username, null);
    }

    /**
     * O(1) RAM-only synchronous decision with Telegram Native fast-path.
     * Safe to call on the UI thread.
     * If the chat exhibits a native violation (scam, fake, adult restriction),
     * it auto-bans and syncs to cloud if not already blocked, then returns BLOCKED immediately.
     */
    public static Verdict decide(long canonicalId, String username, TLRPC.Chat chat) {
        return decide(org.telegram.messenger.UserConfig.selectedAccount, canonicalId, username, chat);
    }

    /**
     * Account-scoped variant of {@link #decide(long, String, TLRPC.Chat)}.
     */
    public static Verdict decide(int account, long canonicalId, String username, TLRPC.Chat chat) {
        if (chat != null) {
            TLRPC.Chat effective = resolveEffectiveChat(account, chat);
            if (effective != null && effective != chat) {
                canonicalId = canonicalIdForChat(account, effective);
                username = effective.username;
                chat = effective;
            }
        }
        ContentGuardManager mgr = ContentGuardManager.getInstance();
        if (chat != null && TelegramNativeGuardHelper.isNativeViolation(chat)) {
            // Deliberately not atomic: a simultaneous second gate call can re-fire the
            // sync, but the cloud POST is idempotent and the window is sub-millisecond
            // (saveToCloud flips the cache to BLOCKED synchronously before returning).
            if (mgr.getChannelStatus(canonicalId, username) != ChannelStatus.BLOCKED) {
                TelegramNativeGuardHelper.autoBanAndSyncCloud(chat);
            }
            return Verdict.BLOCKED;
        }
        if (mgr.isScanning(canonicalId) || isInFlight(canonicalId)) {
            return Verdict.SYNCING;
        }
        ChannelStatus status = mgr.getChannelStatus(canonicalId, username);
        if (status == ChannelStatus.BLOCKED) {
            return Verdict.BLOCKED;
        }
        if (status == ChannelStatus.REVIEW) {
            return Verdict.REVIEW;
        }
        if (status == ChannelStatus.ALLOWED) {
            return mgr.isVerdictFresh(canonicalId, username) ? Verdict.ALLOWED : Verdict.SYNCING;
        }
        return Verdict.UNKNOWN;
    }

    /**
     * Migrated-chat resolution: a basic {@code TL_chat} upgraded via
     * {@code migrateChat} carries {@code migrated_to} pointing at the new
     * supergroup channel. The verdict lives on the NEW id, so prefer it.
     * Defensive: never throws, never returns null, never performs network I/O.
     * Reads the migrated target via MessagesController cache where available;
     * falls back to the raw {@code migrated_to.channel_id} otherwise.
     */
    public static TLRPC.Chat resolveEffectiveChat(TLRPC.Chat chat) {
        return resolveEffectiveChat(org.telegram.messenger.UserConfig.selectedAccount, chat);
    }

    /**
     * Account-scoped variant of {@link #resolveEffectiveChat(TLRPC.Chat)}.
     */
    public static TLRPC.Chat resolveEffectiveChat(int account, TLRPC.Chat chat) {
        if (chat == null) {
            return null;
        }
        try {
            if (chat.migrated_to != null && chat.migrated_to.channel_id != 0) {
                long newId = chat.migrated_to.channel_id;
                try {
                    org.telegram.messenger.MessagesController mc =
                            org.telegram.messenger.MessagesController.getInstance(account);
                    if (mc != null) {
                        TLRPC.Chat fresh = mc.getChat(newId);
                        if (fresh != null) {
                            return fresh;
                        }
                    }
                } catch (Exception ignored) {
                }
            } else if (ChatObject.isMonoForum(chat)) {
                try {
                    if (chat.linked_monoforum_id != 0) {
                        PuregramMonoforumGate.registerMonoforumParent(chat.id, chat.linked_monoforum_id);
                    }
                    org.telegram.messenger.MessagesController mc =
                            org.telegram.messenger.MessagesController.getInstance(account);
                    if (mc != null) {
                        TLRPC.Chat parent = mc.getMonoForumLinkedChat(chat.id);
                        if (parent != null) {
                            return parent;
                        }
                        if (chat.linked_monoforum_id != 0) {
                            TLRPC.Chat linked = mc.getChat(chat.linked_monoforum_id);
                            if (linked != null) {
                                return linked;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return chat;
    }

    /**
     * Canonical id for a chat object, migration-aware and monoforum-aware:
     * resolves effective parent/target chat before computing canonical id.
     * Single source of truth for the id formula itself remains
     * {@link #toCanonicalId(long, boolean)}. Never throws; returns 0 on null input.
     */
    public static long canonicalIdForChat(TLRPC.Chat chat) {
        return canonicalIdForChat(org.telegram.messenger.UserConfig.selectedAccount, chat);
    }

    /**
     * Account-scoped variant of {@link #canonicalIdForChat(TLRPC.Chat)}.
     */
    public static long canonicalIdForChat(int account, TLRPC.Chat chat) {
        if (chat == null) {
            return 0;
        }
        if (ChatObject.isMonoForum(chat) && chat.linked_monoforum_id != 0) {
            PuregramMonoforumGate.registerMonoforumParent(chat.id, chat.linked_monoforum_id);
            return toCanonicalId(chat.linked_monoforum_id, true);
        }
        TLRPC.Chat effective = resolveEffectiveChat(account, chat);
        if (effective == null) {
            return 0;
        }
        try {
            return toCanonicalId(effective.id, ChatObject.isChannel(effective));
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static boolean isInFlight(long canonicalId) {
        return inFlight.containsKey(canonicalId);
    }

    /**
     * Live cloud verdict with per-canonicalId in-flight dedup (double-tap / two-screen safe).
     * Concurrent callers for the same id are coalesced: only the first triggers a network
     * fetch, the rest are appended to the same fan-out list. Never blocks the calling thread.
     */
    public static void queryLive(long canonicalId, String username, CloudFetchCallback callback) {
        List<CloudFetchCallback> existing = inFlight.get(canonicalId);
        if (existing != null) {
            synchronized (existing) {
                existing.add(callback);
            }
            return;
        }
        List<CloudFetchCallback> bucket = new ArrayList<>(2);
        bucket.add(callback);
        List<CloudFetchCallback> raced = inFlight.putIfAbsent(canonicalId, bucket);
        if (raced != null) {
            synchronized (raced) {
                raced.add(callback);
            }
            return;
        }
        final List<CloudFetchCallback> mine = bucket;
        CloudChannelSaver.queryFromCloud(canonicalId, username, new CloudFetchCallback() {
            @Override
            public void onResult(ChannelStatus status, String reason) {
                if (status == ChannelStatus.REVIEW) {
                    // REVIEW keeps its distinct gold copy: dedicated review storage
                    // (fail-closed like BLOCKED, see ContentGuardManager.markReview).
                    ContentGuardManager.getInstance().markReview(canonicalId, username);
                } else if (status == ChannelStatus.ALLOWED || status == ChannelStatus.BLOCKED) {
                    ContentGuardManager.getInstance().updateCacheAfterScan(
                            canonicalId, username, status == ChannelStatus.ALLOWED);
                }
                drainSuccess(canonicalId, mine, status, reason);
            }

            @Override
            public void onError(String error) {
                drainError(canonicalId, mine, error);
            }
        });
    }

    private static void drainSuccess(long canonicalId, List<CloudFetchCallback> bucket,
                                     ChannelStatus status, String reason) {
        inFlight.remove(canonicalId);
        List<CloudFetchCallback> copy;
        synchronized (bucket) {
            copy = new ArrayList<>(bucket);
        }
        for (CloudFetchCallback cb : copy) {
            if (cb == null) continue;
            try {
                cb.onResult(status, reason);
            } catch (Exception ignored) {}
        }
    }

    private static void drainError(long canonicalId, List<CloudFetchCallback> bucket, String error) {
        inFlight.remove(canonicalId);
        List<CloudFetchCallback> copy;
        synchronized (bucket) {
            copy = new ArrayList<>(bucket);
        }
        for (CloudFetchCallback cb : copy) {
            if (cb == null) continue;
            try {
                cb.onError(error);
            } catch (Exception ignored) {}
        }
    }
}

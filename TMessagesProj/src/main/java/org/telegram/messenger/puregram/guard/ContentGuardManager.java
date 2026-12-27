package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.puregram.cloud.CloudBulkSyncCallback;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.util.PuregramLog;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public final class ContentGuardManager {

    private static volatile ContentGuardManager instance;
    private final ConcurrentHashMap<Long, Boolean> accessCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> usernameAccessCache = new ConcurrentHashMap<>();
    /** Grey-zone REVIEW flags per canonical id. REVIEW is fail-closed (blocked) with distinct copy. */
    private final ConcurrentHashMap<Long, Boolean> reviewFlags = new ConcurrentHashMap<>();
    /** Grey-zone REVIEW flags per lowercase username (bulk-sync path). */
    private final ConcurrentHashMap<String, Boolean> reviewUserFlags = new ConcurrentHashMap<>();
    /** RAM verdict timestamps (ms since epoch) per canonical id. Absent/expired => stale => UNKNOWN (fail-closed). */
    private final ConcurrentHashMap<Long, Long> verdictTimestamp = new ConcurrentHashMap<>();
    private final ExecutorService diskExecutor = Executors.newSingleThreadExecutor();

    /** Permanent verdict TTL: verdicts never expire automatically (re-scans happen only on manual demand). */
    public static final long VERDICT_TTL_MS = Long.MAX_VALUE;
    /** Bypass deadline window (per-channel and global fallback). */
    private static final long BYPASS_TTL_MS = 60_000;
    /** Minimum gap between cloud re-sync attempts (60 minutes). */
    private static final long PERIODIC_SYNC_INTERVAL_MS = 60 * 60 * 1000;

    private final AtomicLong lastSyncAttemptMs = new AtomicLong(0L);

    // Per-channel bypass deadlines (epoch ms). Replaces the old ThreadLocal bypassMode which
    // leaked across channels on shared threads: a scan of channel A must not unblock channel B.
    private static final ConcurrentHashMap<Long, Long> bypassExpiryMap = new ConcurrentHashMap<>();
    // Global fallback for call sites that don't know the channel id. Kept for signature compatibility.
    private static volatile long globalBypassExpiry = 0L;

    public static ContentGuardManager getInstance() {
        if (instance == null) {
            synchronized (ContentGuardManager.class) {
                if (instance == null) {
                    instance = new ContentGuardManager();
                }
            }
        }
        return instance;
    }

    private final ConcurrentHashMap<Long, Long> activeScanningChannels = new ConcurrentHashMap<>();

    private ContentGuardManager() {
        diskExecutor.execute(() -> {
            loadOfflineCache();
            schedulePeriodicSync();
        });
    }

    /**
     * Periodic cloud re-sync hook with a 60-minute guard. First call always runs
     * (lastSyncAttemptMs == 0); later calls are no-ops until the interval elapses.
     * Safe to call from any thread: the network fan-out runs on {@link #diskExecutor}.
     * Cloud-wins-on-success only (drivers push via {@link #updateBatchCache});
     * {@code onSyncError} only logs and NEVER clears the cache (fail-closed offline).
     */
    public void schedulePeriodicSync() {
        long now = System.currentTimeMillis();
        long prev = lastSyncAttemptMs.get();
        if (prev != 0 && now - prev < PERIODIC_SYNC_INTERVAL_MS) {
            return;
        }
        if (!lastSyncAttemptMs.compareAndSet(prev, now)) {
            return;
        }
        diskExecutor.execute(() -> {
            try {
                CloudChannelSaver.syncAllRules(new CloudBulkSyncCallback() {
                    @Override
                    public void onSyncSuccess(int totalRules) {
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d("ContentGuardManager: Synced " + totalRules + " rules from cloud.");
                        }
                    }

                    @Override
                    public void onSyncError(String error) {
                        // Fail-closed offline: keep serving stale-but-present RAM verdicts
                        // subject to isVerdictFresh TTL; never wipe the cache here.
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d("ContentGuardManager: Cloud sync notice: " + error);
                        }
                    }
                });
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
        });
    }

    /** Returns the number of channel ID rules currently loaded in RAM cache. */
    public int getCachedRuleCount() {
        return accessCache.size();
    }

    public void registerScanningChannel(long channelId) {
        activeScanningChannels.put(channelId, System.currentTimeMillis());
    }

    public void unregisterScanningChannel(long channelId) {
        activeScanningChannels.remove(channelId);
    }

    public boolean isScanning(long channelId) {
        Long startTime = activeScanningChannels.get(channelId);
        if (startTime == null) return false;
        if (System.currentTimeMillis() - startTime > 60000) { // 60s hard watchdog limit
            activeScanningChannels.remove(channelId);
            return false;
        }
        return true;
    }

    /**
     * Global bypass fallback. Kept signature-compatible for call sites that don't know
     * the channel id. Prefer {@link #setBypassModeForChannel(long, boolean)} wherever
     * the canonical id is knowable so one channel's scan never unblocks another.
     */
    public static void setBypassMode(boolean bypass) {
        globalBypassExpiry = bypass ? System.currentTimeMillis() + BYPASS_TTL_MS : 0L;
        if (!bypass) {
            evictExpiredBypasses();
        }
    }

    /** Global fallback check (unknown channel id). 60s hard watchdog limit. */
    public static boolean isBypassMode() {
        long expiry = globalBypassExpiry;
        if (expiry == 0L) {
            return false;
        }
        if (System.currentTimeMillis() > expiry) {
            globalBypassExpiry = 0L;
            return false;
        }
        return true;
    }

    /** Arm/clear a bypass deadline (60s) scoped to one canonical channel id. */
    public static void setBypassModeForChannel(long canonicalId, boolean bypass) {
        if (bypass) {
            bypassExpiryMap.put(canonicalId, System.currentTimeMillis() + BYPASS_TTL_MS);
        } else {
            bypassExpiryMap.remove(canonicalId);
        }
    }

    /**
     * Channel-scoped bypass check with global fallback: true while this channel's own
     * deadline is live, otherwise falls back to {@link #isBypassMode()} for call sites
     * that armed the legacy global bypass. Expired per-channel entries are evicted lazily.
     */
    public static boolean isBypassModeForChannel(long canonicalId) {
        Long expiry = bypassExpiryMap.get(canonicalId);
        if (expiry != null) {
            if (System.currentTimeMillis() <= expiry) {
                return true;
            }
            bypassExpiryMap.remove(canonicalId, expiry);
        }
        return isBypassMode();
    }

    private static void evictExpiredBypasses() {
        try {
            long now = System.currentTimeMillis();
            for (Map.Entry<Long, Long> e : bypassExpiryMap.entrySet()) {
                Long exp = e.getValue();
                if (exp == null || now > exp) {
                    bypassExpiryMap.remove(e.getKey(), exp);
                }
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    /**
     * O(1) RAM-only fast blocking check. Never blocks the calling thread (0ms).
     */
    public boolean isAccessAllowedBlocking(long chatId, String username) {
        if (isBypassModeForChannel(chatId) || isScanning(chatId)) {
            return true;
        }

        // REVIEW is fail-closed: never allowed, same as BLOCKED (distinct copy upstream).
        if (Boolean.TRUE.equals(reviewFlags.get(chatId))) {
            return false;
        }

        if (accessCache.containsKey(chatId)) {
            return Boolean.TRUE.equals(accessCache.get(chatId));
        }

        // Fallback for missing or extra -100 prefix (Native Telegram channels vs chats)
        if (chatId < 0 && chatId > -1000000000000L) {
            long potentialChannelId = -1000000000000L + chatId;
            if (Boolean.TRUE.equals(reviewFlags.get(potentialChannelId))) {
                return false;
            }
            if (accessCache.containsKey(potentialChannelId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialChannelId));
            }
        } else if (chatId <= -1000000000000L) {
            long potentialBasicChatId = chatId + 1000000000000L;
            if (Boolean.TRUE.equals(reviewFlags.get(potentialBasicChatId))) {
                return false;
            }
            if (accessCache.containsKey(potentialBasicChatId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialBasicChatId));
            }
        }

        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase(java.util.Locale.ROOT);
            if (Boolean.TRUE.equals(reviewUserFlags.get(lower))) {
                return false;
            }
            if (usernameAccessCache.containsKey(lower)) {
                return Boolean.TRUE.equals(usernameAccessCache.get(lower));
            }
        }

        // Whitelist security model: unknown = blocked immediately
        return false;
    }

    public ChannelStatus getChannelStatus(long chatId, String username) {
        if (Boolean.TRUE.equals(reviewFlags.get(chatId))) {
            return ChannelStatus.REVIEW;
        }
        if (accessCache.containsKey(chatId)) {
            return Boolean.TRUE.equals(accessCache.get(chatId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
        }

        if (chatId < 0 && chatId > -1000000000000L) {
            long potentialChannelId = -1000000000000L + chatId;
            if (Boolean.TRUE.equals(reviewFlags.get(potentialChannelId))) {
                return ChannelStatus.REVIEW;
            }
            if (accessCache.containsKey(potentialChannelId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialChannelId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        } else if (chatId <= -1000000000000L) {
            long potentialBasicChatId = chatId + 1000000000000L;
            if (Boolean.TRUE.equals(reviewFlags.get(potentialBasicChatId))) {
                return ChannelStatus.REVIEW;
            }
            if (accessCache.containsKey(potentialBasicChatId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialBasicChatId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        }

        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase(java.util.Locale.ROOT);
            if (Boolean.TRUE.equals(reviewUserFlags.get(lower))) {
                return ChannelStatus.REVIEW;
            }
            if (usernameAccessCache.containsKey(lower)) {
                return Boolean.TRUE.equals(usernameAccessCache.get(lower)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        }
        return ChannelStatus.UNKNOWN;
    }

    public void updateCacheAfterScan(long channelId, String username, boolean allowed) {
        verdictTimestamp.put(channelId, System.currentTimeMillis());
        accessCache.put(channelId, allowed);
        // Fresh non-review verdict wins over any prior REVIEW flag (cloud-wins).
        reviewFlags.remove(channelId);
        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase(java.util.Locale.ROOT);
            usernameAccessCache.put(lower, allowed);
            reviewUserFlags.remove(lower);
        }
        PuregramLog.d("CACHE_UPDATE", "Local RAM cache updated: canonicalId=" + channelId + " (username=" + username + ") -> allowed=" + allowed);
        diskExecutor.execute(this::saveOfflineCache);
        notifyVerdictChanged(channelId, allowed);
    }

    /**
     * Scan-cache write with explicit REVIEW routing. When {@code isReview} is true
     * this delegates to {@link #markReview(long, String)} (fail-closed REVIEW);
     * otherwise it behaves exactly like {@link #updateCacheAfterScan(long, String, boolean)}.
     */
    public void updateCacheAfterScan(long channelId, String username, boolean allowed, boolean isReview) {
        if (isReview) {
            markReview(channelId, username);
            return;
        }
        updateCacheAfterScan(channelId, username, allowed);
    }

    /**
     * Stamp a grey-zone REVIEW verdict: fail-closed (blocked) with a distinct flag so
     * {@link #getChannelStatus} returns {@link ChannelStatus#REVIEW} and
     * {@link #isAccessAllowedBlocking} returns false. Disk write stays on
     * {@link #diskExecutor} with {@code apply()} (see {@link #saveOfflineCache}).
     */
    public void markReview(long canonicalId, String username) {
        long now = System.currentTimeMillis();
        reviewFlags.put(canonicalId, true);
        accessCache.put(canonicalId, false);
        verdictTimestamp.put(canonicalId, now);
        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase(java.util.Locale.ROOT);
            reviewUserFlags.put(lower, true);
            usernameAccessCache.put(lower, false);
        }
        PuregramLog.d("CACHE_UPDATE", "Local RAM cache marked as REVIEW (fail-closed): canonicalId=" + canonicalId + " (username=" + username + ")");
        diskExecutor.execute(this::saveOfflineCache);
        notifyVerdictChanged(canonicalId, false);
    }

    public void updateBatchCache(Map<Long, Boolean> idRules, Map<String, Boolean> userRules) {
        // Cloud-wins-on-success only: every successful bulk sync overwrites the RAM verdicts
        // it carries (and re-stamps them). Failures never reach here, so the cache is kept.
        long now = System.currentTimeMillis();
        if (idRules != null && !idRules.isEmpty()) {
            // Incoming cloud verdicts supersede stale REVIEW flags; review rows re-arm
            // their flag via updateBatchReviewCache right after this call (drivers).
            for (Long id : idRules.keySet()) {
                if (id != null) {
                    reviewFlags.remove(id);
                    verdictTimestamp.put(id, now);
                }
            }
            accessCache.putAll(idRules);
        }
        if (userRules != null && !userRules.isEmpty()) {
            for (String u : userRules.keySet()) {
                if (u != null) {
                    reviewUserFlags.remove(u.toLowerCase(java.util.Locale.ROOT));
                }
            }
            usernameAccessCache.putAll(userRules);
        }
        diskExecutor.execute(this::saveOfflineCache);
        if (idRules != null && !idRules.isEmpty()) {
            // Emit a single batch sentinel to avoid flooding the UI thread with one runnable per rule.
            notifyVerdictChanged(0L, false);
        }
    }

    /**
     * Bulk REVIEW arm (fail-closed): called by cloud drivers AFTER {@link #updateBatchCache}
     * for rows whose {@code status=review}. Each id is stored as blocked + review flag +
     * fresh timestamp so {@link #getChannelStatus} returns REVIEW and the gate stays
     * fail-closed until a re-scan. Backward-compatible additive overload: the existing
     * {@link #updateBatchCache(Map, Map)} signature is untouched.
     */
    public void updateBatchReviewCache(java.util.Set<Long> reviewIds, java.util.Set<String> reviewUsernames) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        if (reviewIds != null && !reviewIds.isEmpty()) {
            for (Long id : reviewIds) {
                if (id == null || id == 0L) continue;
                reviewFlags.put(id, true);
                accessCache.put(id, false);
                verdictTimestamp.put(id, now);
                changed = true;
            }
        }
        if (reviewUsernames != null && !reviewUsernames.isEmpty()) {
            for (String u : reviewUsernames) {
                if (u == null || u.isEmpty()) continue;
                String lower = u.toLowerCase(java.util.Locale.ROOT);
                reviewUserFlags.put(lower, true);
                usernameAccessCache.put(lower, false);
                changed = true;
            }
        }
        if (changed) {
            diskExecutor.execute(this::saveOfflineCache);
            if (reviewIds != null && !reviewIds.isEmpty()) {
                notifyVerdictChanged(0L, false);
            }
        }
    }

    /**
     * Offline copy helper: "valid until X" date string for the fail-closed offline message.
     * Returns a yyyy-MM-dd date (verdict stamp + {@link #VERDICT_TTL_MS}) or "غير محدد"
     * when no stamp exists. Never throws.
     */
    public String verdictValidUntilStr(long canonicalId) {
        try {
            Long ts = verdictTimestamp.get(canonicalId);
            if (ts == null) {
                return "غير محدد";
            }
            if (VERDICT_TTL_MS == Long.MAX_VALUE || ts > Long.MAX_VALUE - VERDICT_TTL_MS) {
                return "دائم";
            }
            long validUntil = ts + VERDICT_TTL_MS;
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd", java.util.Locale.getDefault());
            return sdf.format(new java.util.Date(validUntil));
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
            return "غير محدد";
        }
    }

    /**
     * Freshness seam for {@link ChannelAccessGate#decide}: true only while the RAM verdict
     * carries a timestamp inside the {@link #VERDICT_TTL_MS} window. Missing timestamp
     * (e.g. legacy cache entries) or an expired one counts as stale: callers must treat
     * the channel as UNKNOWN / SYNCING (fail-closed), never as implicitly allowed.
     */
    public boolean isVerdictFresh(long canonicalId) {
        if (Boolean.TRUE.equals(reviewFlags.get(canonicalId)) || !Boolean.TRUE.equals(accessCache.get(canonicalId))) {
            return false;
        }
        Long ts = verdictTimestamp.get(canonicalId);
        if (ts == null) {
            return false;
        }
        return VERDICT_TTL_MS == Long.MAX_VALUE || (System.currentTimeMillis() - ts) <= VERDICT_TTL_MS;
    }

    /**
     * Username- and -100-fallback-aware freshness check matching
     * {@link #getChannelStatus(long, String)} lookup semantics.
     */
    public boolean isVerdictFresh(long canonicalId, @Nullable String username) {
        if (isVerdictFresh(canonicalId)) {
            return true;
        }
        if (canonicalId < 0 && canonicalId > -1000000000000L) {
            if (isVerdictFresh(-1000000000000L + canonicalId)) {
                return true;
            }
        } else if (canonicalId <= -1000000000000L) {
            if (isVerdictFresh(canonicalId + 1000000000000L)) {
                return true;
            }
        }
        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase(java.util.Locale.ROOT);
            if (!Boolean.TRUE.equals(reviewUserFlags.get(lower)) && Boolean.TRUE.equals(usernameAccessCache.get(lower))) {
                Long ts = verdictTimestamp.get(canonicalId);
                return ts != null && (VERDICT_TTL_MS == Long.MAX_VALUE || (System.currentTimeMillis() - ts) <= VERDICT_TTL_MS);
            }
        }
        return false;
    }

    private void notifyVerdictChanged(long canonicalId, boolean allowed) {
        try {
            PuregramLog.d("EVENT_BROADCAST", "Broadcasting NotificationCenter.puregramVerdictChanged: canonicalId=" + canonicalId + ", allowed=" + allowed);
            NotificationCenter.getGlobalInstance().postNotificationNameOnUIThread(
                    NotificationCenter.puregramVerdictChanged, canonicalId, allowed);
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    private void loadOfflineCache() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PuregramConstants.CACHE_PREFS_NAME, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            // First pass: collect verdict timestamps (ts_<id> longs).
            Map<Long, Long> tsMap = new java.util.HashMap<>();
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                if (key != null && key.startsWith("ts_") && entry.getValue() instanceof Number) {
                    try {
                        long id = Long.parseLong(key.substring(3));
                        tsMap.put(id, ((Number) entry.getValue()).longValue());
                    } catch (Exception ignored) {}
                }
            }
            long now = System.currentTimeMillis();
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                Object val = entry.getValue();
                if (val instanceof Boolean) {
                    boolean allowed = (Boolean) val;
                    if (key.startsWith("rv_user_")) {
                        try {
                            String u = key.substring(8).toLowerCase(java.util.Locale.ROOT);
                            if (!u.isEmpty() && (Boolean) val) {
                                reviewUserFlags.putIfAbsent(u, true);
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("rv_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            if ((Boolean) val) {
                                Long ts = tsMap.get(id);
                                if (ts != null && (VERDICT_TTL_MS == Long.MAX_VALUE || now - ts <= VERDICT_TTL_MS)) {
                                    // Never overwrite a newer in-memory verdict written before initial disk load completed.
                                    if (!verdictTimestamp.containsKey(id) && !accessCache.containsKey(id)) {
                                        reviewFlags.put(id, true);
                                        accessCache.put(id, false);
                                        verdictTimestamp.put(id, ts);
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("id_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            // Fail-closed offline: only restore verdicts stamped inside the TTL
                            // window. Missing timestamp (legacy entry) or expired one stays
                            // UNKNOWN so the gate re-queries instead of trusting stale data.
                            Long ts = tsMap.get(id);
                            if (ts != null && (VERDICT_TTL_MS == Long.MAX_VALUE || now - ts <= VERDICT_TTL_MS)) {
                                // Never overwrite a newer in-memory verdict (e.g. cold-start native auto-ban).
                                if (!verdictTimestamp.containsKey(id) && !accessCache.containsKey(id) && !Boolean.TRUE.equals(reviewFlags.get(id))) {
                                    accessCache.put(id, allowed);
                                    verdictTimestamp.put(id, ts);
                                }
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("user_")) {
                        usernameAccessCache.putIfAbsent(key.substring(5).toLowerCase(java.util.Locale.ROOT), allowed);
                    }
                }
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    /**
     * Runs {@code action} on {@link #diskExecutor} after flushing the offline cache synchronously
     * to disk, ensuring dependent state (such as sync cursors) is never persisted ahead of rules.
     */
    public void runAfterDiskFlush(Runnable action) {
        if (action == null) {
            return;
        }
        diskExecutor.execute(() -> {
            if (!saveOfflineCache(true)) {
                return;
            }
            try {
                action.run();
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
        });
    }

    private void saveOfflineCache() {
        saveOfflineCache(false);
    }

    private boolean saveOfflineCache(boolean syncCommit) {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return false;
            // Drop expired verdicts from RAM before persisting so stale data can never
            // be resurrected on the next cold start (stale -> UNKNOWN, fail-closed).
            try {
                long now = System.currentTimeMillis();
                for (Map.Entry<Long, Long> e : verdictTimestamp.entrySet()) {
                    Long ts = e.getValue();
                    if (ts == null || now - ts > VERDICT_TTL_MS) {
                        Long id = e.getKey();
                        verdictTimestamp.remove(id, ts);
                        accessCache.remove(id);
                        if (id != null) {
                            reviewFlags.remove(id);
                        }
                    }
                }
                // Legacy RAM entries that never got a stamp are stale by definition.
                for (Long id : accessCache.keySet()) {
                    if (!verdictTimestamp.containsKey(id)) {
                        accessCache.remove(id);
                        if (id != null) {
                            reviewFlags.remove(id);
                        }
                    }
                }
                // REVIEW flags without a stamp are stale by definition (same rule).
                for (Long id : reviewFlags.keySet()) {
                    if (id == null || !verdictTimestamp.containsKey(id)) {
                        reviewFlags.remove(id);
                    }
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
            SharedPreferences prefs = context.getSharedPreferences(PuregramConstants.CACHE_PREFS_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = prefs.edit();
            for (Map.Entry<Long, Boolean> entry : accessCache.entrySet()) {
                Long id = entry.getKey();
                if (id == null || entry.getValue() == null) continue;
                editor.putBoolean("id_" + id, entry.getValue());
                Long ts = verdictTimestamp.get(id);
                if (ts != null) {
                    editor.putLong("ts_" + id, ts);
                }
            }
            for (Map.Entry<Long, Boolean> entry : reviewFlags.entrySet()) {
                Long id = entry.getKey();
                if (id == null || !Boolean.TRUE.equals(entry.getValue())) continue;
                // Persist REVIEW alongside (prefix rv_); id_/ts_ pair above carries blocked+stamp.
                editor.putBoolean("rv_" + id, true);
            }
            for (Map.Entry<String, Boolean> entry : usernameAccessCache.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                editor.putBoolean("user_" + entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, Boolean> entry : reviewUserFlags.entrySet()) {
                if (entry.getKey() == null || !Boolean.TRUE.equals(entry.getValue())) continue;
                editor.putBoolean("rv_user_" + entry.getKey(), true);
            }
            // Remove disk keys for verdicts evicted above (expired/legacy) so a future
            // loadOfflineCache cannot pick them up again. This prefs file is owned
            // solely by ContentGuardManager (see PuregramConstants.CACHE_PREFS_NAME).
            try {
                for (String key : prefs.getAll().keySet()) {
                    if (key == null) continue;
                    if (key.startsWith("rv_user_")) {
                        try {
                            String u = key.substring(8).toLowerCase();
                            if (!reviewUserFlags.containsKey(u)) {
                                editor.remove(key);
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("rv_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            if (!reviewFlags.containsKey(id)) {
                                editor.remove(key);
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("id_") || key.startsWith("ts_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            if (!accessCache.containsKey(id)) {
                                editor.remove(key);
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("user_")) {
                        try {
                            String u = key.substring(5).toLowerCase();
                            if (!usernameAccessCache.containsKey(u)) {
                                editor.remove(key);
                            }
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e(e);
                }
            }
            // Async write by default; syncCommit is only used on diskExecutor before advancing sync cursors.
            if (syncCommit) {
                return editor.commit();
            } else {
                editor.apply();
                return true;
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
            return false;
        }
    }
}

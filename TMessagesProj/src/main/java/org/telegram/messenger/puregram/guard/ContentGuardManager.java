package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.puregram.cloud.CloudBulkSyncCallback;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.model.ChannelStatus;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ContentGuardManager {

    private static volatile ContentGuardManager instance;
    private final ConcurrentHashMap<Long, Boolean> accessCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> usernameAccessCache = new ConcurrentHashMap<>();
    /** RAM verdict timestamps (ms since epoch) per canonical id. Absent/expired => stale => UNKNOWN (fail-closed). */
    private final ConcurrentHashMap<Long, Long> verdictTimestamp = new ConcurrentHashMap<>();
    private final ExecutorService diskExecutor = Executors.newSingleThreadExecutor();

    /** 7-day verdict TTL: stamps older than this are stale and treated as UNKNOWN (fail-closed). */
    public static final long VERDICT_TTL_MS = 7L * 24 * 60 * 60 * 1000;
    /** Bypass deadline window (per-channel and global fallback). */
    private static final long BYPASS_TTL_MS = 60_000;
    /** Minimum gap between cloud re-sync attempts. */
    private static final long PERIODIC_SYNC_INTERVAL_MS = 15 * 60 * 1000;

    private volatile long lastSyncAttemptMs = 0L;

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
     * Periodic cloud re-sync hook with a 15-minute guard. First call always runs
     * (lastSyncAttemptMs == 0); later calls are no-ops until the interval elapses.
     * Safe to call from any thread: the network fan-out runs on {@link #diskExecutor}.
     * Cloud-wins-on-success only (drivers push via {@link #updateBatchCache});
     * {@code onSyncError} only logs and NEVER clears the cache (fail-closed offline).
     */
    public void schedulePeriodicSync() {
        long now = System.currentTimeMillis();
        if (lastSyncAttemptMs != 0 && now - lastSyncAttemptMs < PERIODIC_SYNC_INTERVAL_MS) {
            return;
        }
        lastSyncAttemptMs = now;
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

        if (accessCache.containsKey(chatId)) {
            return Boolean.TRUE.equals(accessCache.get(chatId));
        }

        // Fallback for missing or extra -100 prefix (Native Telegram channels vs chats)
        if (chatId < 0 && !String.valueOf(chatId).startsWith("-100")) {
            long potentialChannelId = -1000000000000L + chatId;
            if (accessCache.containsKey(potentialChannelId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialChannelId));
            }
        } else if (chatId < -1000000000000L) {
            long potentialBasicChatId = chatId + 1000000000000L;
            if (accessCache.containsKey(potentialBasicChatId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialBasicChatId));
            }
        }

        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase();
            if (usernameAccessCache.containsKey(lower)) {
                return Boolean.TRUE.equals(usernameAccessCache.get(lower));
            }
        }

        // Whitelist security model: unknown = blocked immediately
        return false;
    }

    public ChannelStatus getChannelStatus(long chatId, String username) {
        if (accessCache.containsKey(chatId)) {
            return Boolean.TRUE.equals(accessCache.get(chatId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
        }

        if (chatId < 0 && !String.valueOf(chatId).startsWith("-100")) {
            long potentialChannelId = -1000000000000L + chatId;
            if (accessCache.containsKey(potentialChannelId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialChannelId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        } else if (chatId < -1000000000000L) {
            long potentialBasicChatId = chatId + 1000000000000L;
            if (accessCache.containsKey(potentialBasicChatId)) {
                return Boolean.TRUE.equals(accessCache.get(potentialBasicChatId)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        }

        if (username != null && !username.isEmpty()) {
            String lower = username.toLowerCase();
            if (usernameAccessCache.containsKey(lower)) {
                return Boolean.TRUE.equals(usernameAccessCache.get(lower)) ? ChannelStatus.ALLOWED : ChannelStatus.BLOCKED;
            }
        }
        return ChannelStatus.UNKNOWN;
    }

    public void updateCacheAfterScan(long channelId, String username, boolean allowed) {
        accessCache.put(channelId, allowed);
        verdictTimestamp.put(channelId, System.currentTimeMillis());
        if (username != null && !username.isEmpty()) {
            usernameAccessCache.put(username.toLowerCase(), allowed);
        }
        diskExecutor.execute(this::saveOfflineCache);
        notifyVerdictChanged(channelId, allowed);
    }

    public void updateBatchCache(Map<Long, Boolean> idRules, Map<String, Boolean> userRules) {
        // Cloud-wins-on-success only: every successful bulk sync overwrites the RAM verdicts
        // it carries (and re-stamps them). Failures never reach here, so the cache is kept.
        long now = System.currentTimeMillis();
        if (idRules != null && !idRules.isEmpty()) {
            accessCache.putAll(idRules);
            for (Long id : idRules.keySet()) {
                if (id != null) {
                    verdictTimestamp.put(id, now);
                }
            }
        }
        if (userRules != null && !userRules.isEmpty()) {
            usernameAccessCache.putAll(userRules);
        }
        diskExecutor.execute(this::saveOfflineCache);
        if (idRules != null) {
            for (Map.Entry<Long, Boolean> e : idRules.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    notifyVerdictChanged(e.getKey(), e.getValue());
                }
            }
        }
    }

    /**
     * Freshness seam for {@link ChannelAccessGate#decide}: true only while the RAM verdict
     * carries a timestamp inside the {@link #VERDICT_TTL_MS} window. Missing timestamp
     * (e.g. legacy cache entries) or an expired one counts as stale: callers must treat
     * the channel as UNKNOWN / SYNCING (fail-closed), never as implicitly allowed.
     */
    public boolean isVerdictFresh(long canonicalId) {
        if (!accessCache.containsKey(canonicalId)) {
            return false;
        }
        Long ts = verdictTimestamp.get(canonicalId);
        if (ts == null) {
            return false;
        }
        return System.currentTimeMillis() - ts <= VERDICT_TTL_MS;
    }

    private void notifyVerdictChanged(long canonicalId, boolean allowed) {
        try {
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
                    if (key.startsWith("id_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            // Fail-closed offline: only restore verdicts stamped inside the TTL
                            // window. Missing timestamp (legacy entry) or expired one stays
                            // UNKNOWN so the gate re-queries instead of trusting stale data.
                            Long ts = tsMap.get(id);
                            if (ts != null && now - ts <= VERDICT_TTL_MS) {
                                accessCache.put(id, allowed);
                                verdictTimestamp.put(id, ts);
                            }
                        } catch (Exception ignored) {}
                    } else if (key.startsWith("user_")) {
                        usernameAccessCache.put(key.substring(5).toLowerCase(), allowed);
                    }
                }
            }
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }

    private void saveOfflineCache() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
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
                    }
                }
                // Legacy RAM entries that never got a stamp are stale by definition.
                for (Long id : accessCache.keySet()) {
                    if (!verdictTimestamp.containsKey(id)) {
                        accessCache.remove(id);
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
            for (Map.Entry<String, Boolean> entry : usernameAccessCache.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                editor.putBoolean("user_" + entry.getKey(), entry.getValue());
            }
            // Remove disk keys for verdicts evicted above (expired/legacy) so a future
            // loadOfflineCache cannot pick them up again. This prefs file is owned
            // solely by ContentGuardManager (see PuregramConstants.CACHE_PREFS_NAME).
            try {
                for (String key : prefs.getAll().keySet()) {
                    if (key == null) continue;
                    if (key.startsWith("id_") || key.startsWith("ts_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            if (!accessCache.containsKey(id)) {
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
            // Async write only; never commit() on the calling (potentially UI) thread.
            editor.apply();
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }
}

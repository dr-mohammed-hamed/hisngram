package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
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
    private final ExecutorService diskExecutor = Executors.newSingleThreadExecutor();

    private static final ThreadLocal<Boolean> bypassMode = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Long> bypassStartTime = ThreadLocal.withInitial(() -> 0L);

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
            CloudChannelSaver.syncAllRules(new CloudBulkSyncCallback() {
                @Override
                public void onSyncSuccess(int totalRules) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("ContentGuardManager: Synced " + totalRules + " rules from cloud.");
                    }
                }

                @Override
                public void onSyncError(String error) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("ContentGuardManager: Cloud sync notice: " + error);
                    }
                }
            });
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

    public static void setBypassMode(boolean bypass) {
        bypassMode.set(bypass);
        bypassStartTime.set(bypass ? System.currentTimeMillis() : 0L);
    }

    public static boolean isBypassMode() {
        Boolean value = bypassMode.get();
        boolean isActive = value != null && value;
        if (isActive) {
            long duration = System.currentTimeMillis() - bypassStartTime.get();
            if (duration > 60000) { // 60s hard watchdog limit
                setBypassMode(false);
                return false;
            }
        }
        return isActive;
    }

    /**
     * O(1) RAM-only fast blocking check. Never blocks the calling thread (0ms).
     */
    public boolean isAccessAllowedBlocking(long chatId, String username) {
        if (isBypassMode() || isScanning(chatId)) {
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
        if (username != null && !username.isEmpty()) {
            usernameAccessCache.put(username.toLowerCase(), allowed);
        }
        diskExecutor.execute(this::saveOfflineCache);
    }

    public void updateBatchCache(Map<Long, Boolean> idRules, Map<String, Boolean> userRules) {
        if (idRules != null && !idRules.isEmpty()) {
            accessCache.putAll(idRules);
        }
        if (userRules != null && !userRules.isEmpty()) {
            usernameAccessCache.putAll(userRules);
        }
        diskExecutor.execute(this::saveOfflineCache);
    }

    private void loadOfflineCache() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PuregramConstants.CACHE_PREFS_NAME, Context.MODE_PRIVATE);
            Map<String, ?> all = prefs.getAll();
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                Object val = entry.getValue();
                if (val instanceof Boolean) {
                    boolean allowed = (Boolean) val;
                    if (key.startsWith("id_")) {
                        try {
                            long id = Long.parseLong(key.substring(3));
                            accessCache.put(id, allowed);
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
            SharedPreferences.Editor editor = context.getSharedPreferences(PuregramConstants.CACHE_PREFS_NAME, Context.MODE_PRIVATE).edit();
            for (Map.Entry<Long, Boolean> entry : accessCache.entrySet()) {
                editor.putBoolean("id_" + entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, Boolean> entry : usernameAccessCache.entrySet()) {
                editor.putBoolean("user_" + entry.getKey(), entry.getValue());
            }
            editor.apply();
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }
}

package org.telegram.messenger.puregram.cloud;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.puregram.cloud.drivers.CloudflareDriver;
import org.telegram.messenger.puregram.cloud.drivers.FirebaseDriver;
import org.telegram.messenger.puregram.cloud.drivers.GenericHttpDriver;
import org.telegram.messenger.puregram.cloud.drivers.SupabaseDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;
import java.util.Map;

public class CloudChannelSaver {

    private static final Map<String, ICloudStorageDriver> drivers = new HashMap<>();

    static {
        drivers.put(PuregramConstants.CLOUD_CLOUDFLARE, new CloudflareDriver());
        drivers.put(PuregramConstants.CLOUD_SUPABASE, new SupabaseDriver());
        drivers.put(PuregramConstants.CLOUD_FIREBASE, new FirebaseDriver());
        drivers.put(PuregramConstants.CLOUD_CUSTOM_HTTP, new GenericHttpDriver());
    }

    public static void registerDriver(String name, ICloudStorageDriver driver) {
        if (name != null && driver != null) {
            drivers.put(name, driver);
        }
    }

    public static ICloudStorageDriver getDriver(String name) {
        return drivers.get(name);
    }

    public static ICloudStorageDriver getActiveDriver() {
        String active = PuregramConfig.getInstance().getCloudProvider();
        ICloudStorageDriver driver = drivers.get(active);
        if (driver == null) {
            driver = drivers.get(PuregramConstants.CLOUD_CLOUDFLARE);
        }
        return driver;
    }

    public static void saveToCloud(TLRPC.Chat chat, ChannelScanResult result, CloudSaveCallback callback) {
        if (chat == null || result == null || result.hasError()) {
            if (callback != null) {
                callback.onError("البيانات غير متوفرة أو نتيجة الفحص تحتوي على خطأ.");
            }
            return;
        }

        // Update local RAM cache immediately so user isn't blocked if allowed.
        // Grey-zone rules: (a) REVIEW = shouldBan + conf<80 (isReview); (b) UNVERIFIED
        // CLEAN = !shouldBan below MIN_CLEAN_CONFIDENCE or with an empty reason — a
        // failed/unsure scan must never be published as verified-clean (the 10-24 D1
        // poisoning class), so it is fail-closed REVIEW too. isBanned()
        // (shouldBan && conf>=80) stays for UI badges; the cache decision here is the
        // strict one: allowed = !shouldBan.
        long channelId = ChannelAccessGate.canonicalIdForChat(chat);
        if (channelId == 0) {
            channelId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
        }
        if (result.isFailClosedReview()) {
            ContentGuardManager.getInstance().markReview(channelId, chat.username);
        } else {
            boolean allowed = !result.isBanned() && !result.shouldBan;
            ContentGuardManager.getInstance().updateCacheAfterScan(channelId, chat.username, allowed);
        }

        if (result.savedInCloudByGateway) {
            PuregramLog.d("CLOUD_SAVE", "Scan result already persisted to Cloudflare D1 via AI gateway inspection (canonicalId=" + channelId + "). Skipping redundant HTTP POST.");
            if (callback != null) {
                callback.onSuccess();
            }
            return;
        }

        ICloudStorageDriver driver = getActiveDriver();
        String classification = result.isBanned() ? "blocked" : (result.isFailClosedReview() ? "review" : "allowed");
        PuregramLog.d("CLOUD_SAVE", "Dispatching scan result to cloud driver: " + (driver != null ? driver.getProviderName() : "none") + " (canonicalId=" + channelId + ", classification=" + classification + ", confidence=" + result.confidence + "%)");
        if (driver != null && driver.isConfigured()) {
            driver.saveScanResult(chat, result, callback);
        } else {
            if (callback != null) {
                callback.onSuccess(); // Local cache updated, cloud optional if not configured
            }
        }
    }

    public static void saveToCloud(TLRPC.User user, ChannelScanResult result, CloudSaveCallback callback) {
        if (user == null || result == null || result.hasError()) {
            if (callback != null) {
                callback.onError("بيانات البوت أو نتيجة الفحص غير متوفرة.");
            }
            return;
        }

        long botId = user.id;
        if (result.isFailClosedReview()) {
            ContentGuardManager.getInstance().markReview(botId, user.username);
        } else {
            boolean allowed = !result.isBanned() && !result.shouldBan;
            ContentGuardManager.getInstance().updateCacheAfterScan(botId, user.username, allowed);
        }

        if (result.savedInCloudByGateway) {
            PuregramLog.d("CLOUD_SAVE", "Bot scan result already persisted to Cloudflare D1 via AI gateway inspection (botId=" + botId + "). Skipping redundant HTTP POST.");
            if (callback != null) {
                callback.onSuccess();
            }
            return;
        }

        ICloudStorageDriver driver = getActiveDriver();
        String classification = result.isBanned() ? "blocked" : (result.isFailClosedReview() ? "review" : "allowed");
        PuregramLog.d("CLOUD_SAVE", "Dispatching bot scan result to cloud driver: " + (driver != null ? driver.getProviderName() : "none") + " (botId=" + botId + ", classification=" + classification + ", confidence=" + result.confidence + "%)");
        if (driver != null && driver.isConfigured()) {
            driver.saveScanResult(botId, user.username, result, callback);
        } else {
            if (callback != null) {
                callback.onSuccess();
            }
        }
    }

    public static void queryFromCloud(long canonicalId, String username, CloudFetchCallback callback) {
        ICloudStorageDriver driver = getActiveDriver();
        if (driver != null && driver.isConfigured()) {
            driver.queryChannel(canonicalId, username, callback);
        } else {
            if (callback != null) {
                callback.onError("المشغل السحابي غير مهيأ.");
            }
        }
    }

    /**
     * TTL-aware live query: serves fresh ALLOWED verdicts straight from RAM
     * (freshness delegated to {@link ContentGuardManager#isVerdictFresh}),
     * otherwise fans out through the gate's per-canonicalId in-flight coalescing.
     * Never blocks the calling thread. When the driver is not configured the
     * error is an explicit Arabic fail-closed message (no silent UNKNOWN).
     */
    public static void queryWithTtl(long canonicalId, String username, CloudFetchCallback callback) {
        ContentGuardManager mgr = ContentGuardManager.getInstance();
        if (mgr.isVerdictFresh(canonicalId)
                && mgr.getChannelStatus(canonicalId, username)
                        == org.telegram.messenger.puregram.model.ChannelStatus.ALLOWED) {
            if (callback != null) {
                callback.onResult(org.telegram.messenger.puregram.model.ChannelStatus.ALLOWED, null);
            }
            return;
        }
        ICloudStorageDriver driver = getActiveDriver();
        if (driver == null || !driver.isConfigured()) {
            if (callback != null) {
                callback.onError("السحابة غير مهيأة — تعذّر التحقق الحي؛ يُطبق الحجب الاحترازي (fail-closed).");
            }
            return;
        }
        org.telegram.messenger.puregram.guard.ChannelAccessGate.queryLive(canonicalId, username, callback);
    }

    public static void syncAllRules(CloudBulkSyncCallback callback) {
        ICloudStorageDriver driver = getActiveDriver();
        if (driver != null && driver.isConfigured()) {
            driver.fetchAllRules(callback);
        } else {
            if (callback != null) {
                callback.onSyncError("المشغل السحابي غير مهيأ.");
            }
        }
    }
}

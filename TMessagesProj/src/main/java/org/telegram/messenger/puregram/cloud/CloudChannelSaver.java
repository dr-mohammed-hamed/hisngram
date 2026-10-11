package org.telegram.messenger.puregram.cloud;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.puregram.cloud.drivers.FirebaseDriver;
import org.telegram.messenger.puregram.cloud.drivers.GenericHttpDriver;
import org.telegram.messenger.puregram.cloud.drivers.SupabaseDriver;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;
import java.util.Map;

public class CloudChannelSaver {

    private static final Map<String, ICloudStorageDriver> drivers = new HashMap<>();

    static {
        drivers.put(PuregramConstants.CLOUD_SUPABASE, new SupabaseDriver());
        drivers.put(PuregramConstants.CLOUD_FIREBASE, new FirebaseDriver());
        drivers.put(PuregramConstants.CLOUD_CUSTOM_HTTP, new GenericHttpDriver());
    }

    public static void registerDriver(String name, ICloudStorageDriver driver) {
        if (name != null && driver != null) {
            drivers.put(name, driver);
        }
    }

    public static ICloudStorageDriver getActiveDriver() {
        String active = PuregramConfig.getInstance().getCloudProvider();
        ICloudStorageDriver driver = drivers.get(active);
        if (driver == null) {
            driver = drivers.get(PuregramConstants.CLOUD_SUPABASE);
        }
        return driver;
    }

    public static void saveToCloud(TLRPC.Chat chat, ChannelScanResult result, CloudSaveCallback callback) {
        if (chat == null || result == null) {
            if (callback != null) callback.onError("البيانات غير متوفرة.");
            return;
        }

        // Update local RAM cache immediately so user isn't blocked if allowed
        long channelId = ChatObject.isChannel(chat) ? (-1000000000000L - chat.id) : -chat.id;
        ContentGuardManager.getInstance().updateCacheAfterScan(channelId, chat.username, result.isSafe());

        ICloudStorageDriver driver = getActiveDriver();
        if (driver != null && driver.isConfigured()) {
            driver.saveScanResult(chat, result, callback);
        } else {
            if (callback != null) {
                callback.onSuccess(); // Local cache updated, cloud optional if not configured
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

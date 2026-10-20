package org.telegram.messenger.puregram.cloud;

import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

public final class CloudSettingsSync {

    private static final String CONFIG_PREFIX = "#PuregramConfig";

    public interface SyncCallback {
        void onSyncLoaded(boolean found);
    }

    public static void fetchSettingsFromSavedMessages(int currentAccount, SyncCallback callback) {
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = new TLRPC.TL_inputPeerSelf();
        req.limit = 50;
        req.offset_id = 0;
        req.offset_date = 0;
        req.add_offset = 0;
        req.max_id = 0;
        req.min_id = 0;
        req.hash = 0;

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, new RequestDelegate() {
            @Override
            public void run(TLObject response, TLRPC.TL_error error) {
                if (error == null && response instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    boolean found = false;
                    if (res.messages != null) {
                        for (TLRPC.Message msg : res.messages) {
                            if (msg != null && msg.message != null && msg.message.startsWith(CONFIG_PREFIX)) {
                                try {
                                    String text = msg.message;
                                    int start = text.indexOf('{');
                                    int end = text.lastIndexOf('}');
                                    if (start >= 0 && end > start) {
                                        String jsonStr = text.substring(start, end + 1);
                                        JSONObject json = new JSONObject(jsonStr);

                                        PuregramConfig cfg = PuregramConfig.getInstance();
                                        if (json.has("ai_provider")) cfg.setAIProvider(json.getString("ai_provider"));
                                        if (json.has("ai_key")) cfg.setAIApiKey(json.getString("ai_key"));
                                        if (json.has("ai_base_url")) cfg.setAIBaseUrl(json.getString("ai_base_url"));
                                        if (json.has("ai_model")) cfg.setAIModelName(json.getString("ai_model"));

                                        String cloudUrl = json.optString("cloud_url", null);
                                        String cloudKey = json.optString("cloud_key", null);
                                        if (json.has("cloud_provider")) {
                                            String prov = json.getString("cloud_provider");
                                            if (PuregramConstants.CLOUD_SUPABASE.equalsIgnoreCase(prov)) {
                                                if (!TextUtils.isEmpty(cloudUrl)) cfg.setSupabaseUrl(cloudUrl);
                                                if (!TextUtils.isEmpty(cloudKey)) cfg.setSupabaseKey(cloudKey);
                                            } else {
                                                cfg.setCloudProvider(prov);
                                                if (!TextUtils.isEmpty(cloudUrl)) cfg.setCloudUrl(cloudUrl);
                                                if (!TextUtils.isEmpty(cloudKey)) cfg.setCloudKey(cloudKey);
                                            }
                                        } else if (!TextUtils.isEmpty(cloudUrl)) {
                                            if (cloudUrl.contains("supabase.co")) {
                                                cfg.setSupabaseUrl(cloudUrl);
                                                if (!TextUtils.isEmpty(cloudKey)) cfg.setSupabaseKey(cloudKey);
                                            } else {
                                                cfg.setCloudUrl(cloudUrl);
                                                if (!TextUtils.isEmpty(cloudKey)) cfg.setCloudKey(cloudKey);
                                            }
                                        }

                                        found = true;
                                        break;
                                    }
                                } catch (Exception e) {
                                    if (BuildVars.LOGS_ENABLED) {
                                        FileLog.e(e);
                                    }
                                }
                            }
                        }
                    }
                    final boolean f = found;
                    if (callback != null) {
                        AndroidUtilities.runOnUIThread(() -> callback.onSyncLoaded(f));
                    }
                } else {
                    if (callback != null) {
                        AndroidUtilities.runOnUIThread(() -> callback.onSyncLoaded(false));
                    }
                }
            }
        });
    }

    public static void saveSettingsToSavedMessages(int currentAccount) {
        try {
            PuregramConfig cfg = PuregramConfig.getInstance();
            JSONObject json = new JSONObject();
            json.put("ai_provider", cfg.getAIProvider());
            json.put("ai_key", cfg.getAIApiKey());
            json.put("ai_base_url", cfg.getAIBaseUrl());
            json.put("ai_model", cfg.getAIModelName());

            json.put("cloud_provider", cfg.getCloudProvider());
            json.put("cloud_url", cfg.getCloudUrl());
            json.put("cloud_key", cfg.getCloudKey());

            String text = CONFIG_PREFIX + " " + json.toString();
            long userId = UserConfig.getInstance(currentAccount).getClientUserId();

            SendMessagesHelper.getInstance(currentAccount).sendMessage(
                SendMessagesHelper.SendMessageParams.of(text, userId, null, null, null, true, null, null, null, true, 0, 0, null, false)
            );
        } catch (Exception e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e(e);
            }
        }
    }
}

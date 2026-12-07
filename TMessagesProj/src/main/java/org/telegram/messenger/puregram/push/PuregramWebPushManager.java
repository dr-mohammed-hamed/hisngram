package org.telegram.messenger.puregram.push;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.puregram.PuregramBridge;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.PuregramMonoforumGate;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Manages Puregram WebPush proxy registration and fail-closed push notification
 * security gating before notifications are rendered or previewed.
 */
public final class PuregramWebPushManager {

    public enum GateAction {
        ALLOW_PREVIEW,
        SILENT_WAKE_ONLY,
        DROP_BLOCKED
    }

    private static final String KEY_CACHED_FCM_TOKEN = "cached_fcm_token";
    private static final String KEY_CACHED_ENDPOINT = "cached_webpush_endpoint";
    private static final int HTTP_TIMEOUT_MS = 10_000;
    private static final Object REGISTER_LOCK = new Object();

    private PuregramWebPushManager() {
    }

    /**
     * Returns true if {@link BuildVars#PUSH_PROXY_URL} is configured (non-empty).
     */
    public static boolean isConfigured() {
        return !TextUtils.isEmpty(getProxyBaseUrl());
    }

    /**
     * Returns {@link BuildVars#PUSH_PROXY_URL} trimmed with no trailing slash, or empty string.
     */
    public static String getProxyBaseUrl() {
        String raw = BuildVars.PUSH_PROXY_URL;
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Returns the WebPush subscription JSON string
     * {@code {"endpoint":"...","keys":{"p256dh":"...","auth":"..."}}}
     * using a cached endpoint when {@code fcmToken} matches, or registers synchronously
     * against {@code <proxyBaseUrl>/register} on a background thread.
     *
     * @return WebPush subscription JSON string, or {@code null} on failure / misconfiguration.
     */
    public static String getOrRegisterWebPushTokenJson(String fcmToken) {
        if (TextUtils.isEmpty(fcmToken) || !isConfigured()) {
            return null;
        }
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return null;
        }

        if (AndroidUtilities.isMainThread()) {
            FileLog.e("PuregramWebPushManager: getOrRegisterWebPushTokenJson called on UI thread");
            return null;
        }

        String p256dh = WebPushCryptoManager.getP256dhBase64Url();
        String auth = WebPushCryptoManager.getAuthBase64Url();
        if (TextUtils.isEmpty(p256dh) || TextUtils.isEmpty(auth)) {
            return null;
        }

        SharedPreferences prefs = context.getSharedPreferences(WebPushCryptoManager.PREFS_NAME, Context.MODE_PRIVATE);

        synchronized (REGISTER_LOCK) {
            String cachedFcm = prefs.getString(KEY_CACHED_FCM_TOKEN, null);
            String cachedEndpoint = prefs.getString(KEY_CACHED_ENDPOINT, null);
            if (fcmToken.equals(cachedFcm) && !TextUtils.isEmpty(cachedEndpoint)) {
                return buildSubscriptionJson(cachedEndpoint, p256dh, auth);
            }

            String baseUrl = getProxyBaseUrl();
            if (!baseUrl.startsWith("https://")) {
                FileLog.e("PuregramWebPushManager: PUSH_PROXY_URL must use https://");
                return null;
            }
            String registerUrl = baseUrl + "/register";
            HttpURLConnection conn = null;
            try {
                URL url = new URL(registerUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);
                conn.setDoOutput(true);
                conn.setUseCaches(false);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

                String secret = BuildVars.PUSH_PROXY_REGISTER_SECRET;
                if (!TextUtils.isEmpty(secret)) {
                    conn.setRequestProperty("X-App-Secret", secret.trim());
                }

                JSONObject requestBody = new JSONObject();
                requestBody.put("fcmToken", fcmToken);
                byte[] bodyBytes = requestBody.toString().getBytes(StandardCharsets.UTF_8);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                    os.flush();
                }

                int statusCode = conn.getResponseCode();
                if (statusCode < 200 || statusCode >= 300) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.e("PuregramWebPushManager: /register HTTP " + statusCode);
                    }
                    return null;
                }

                String responseText;
                try (InputStream is = conn.getInputStream();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                    responseText = sb.toString();
                }

                JSONObject respJson = new JSONObject(responseText);
                String endpoint = respJson.optString("endpoint", "").trim();
                if (TextUtils.isEmpty(endpoint) || !endpoint.startsWith("https://")) {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.e("PuregramWebPushManager: /register response missing or non-HTTPS endpoint");
                    }
                    return null;
                }

                prefs.edit()
                        .putString(KEY_CACHED_FCM_TOKEN, fcmToken)
                        .putString(KEY_CACHED_ENDPOINT, endpoint)
                        .commit();

                return buildSubscriptionJson(endpoint, p256dh, auth);
            } catch (Throwable t) {
                FileLog.e("PuregramWebPushManager: /register failed", t);
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }

    /**
     * Clears the cached FCM token and WebPush endpoint.
     */
    public static void clearCachedEndpoint() {
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return;
        }
        synchronized (REGISTER_LOCK) {
            try {
                context.getSharedPreferences(WebPushCryptoManager.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .remove(KEY_CACHED_FCM_TOKEN)
                        .remove(KEY_CACHED_ENDPOINT)
                        .commit();
            } catch (Throwable t) {
                FileLog.e("PuregramWebPushManager: clearCachedEndpoint failed", t);
            }
        }
    }

    /**
     * Evaluates a decrypted Telegram push JSON payload against Puregram's fail-closed
     * channel, monoforum, bot, and user security gates.
     */
    public static GateAction evaluatePushSecurityGate(JSONObject json) {
        if (json == null) {
            return GateAction.SILENT_WAKE_ONLY;
        }

        try {
            String locKey = json.optString("loc_key", "");
            JSONObject custom = json.optJSONObject("custom");
            if (custom == null) {
                return GateAction.SILENT_WAKE_ONLY;
            }

            long channelId = custom.optLong("channel_id", 0L);
            long chatId = custom.optLong("chat_id", 0L);
            long fromId = custom.optLong("from_id", 0L);
            long chatFromId = custom.optLong("chat_from_id", 0L);
            long chatFromBroadcastId = custom.optLong("chat_from_broadcast_id", 0L);
            long chatFromGroupId = custom.optLong("chat_from_group_id", 0L);

            int account = resolveTargetAccount(json);
            MessagesController mc = MessagesController.getInstance(account);

            if (channelId != 0) {
                return evaluateChannelPush(account, mc, channelId, fromId, chatFromId, chatFromBroadcastId, chatFromGroupId);
            }

            if (chatId != 0) {
                return evaluateBasicGroupPush(account, mc, chatId, fromId, chatFromId);
            }

            if ("ENCRYPTED_MESSAGE".equals(locKey) && fromId == 0) {
                return GateAction.ALLOW_PREVIEW;
            }

            if (fromId > 0) {
                return evaluateUserOrBotPush(account, mc, fromId);
            }

            return GateAction.SILENT_WAKE_ONLY;
        } catch (Throwable t) {
            FileLog.e("PuregramWebPushManager: evaluatePushSecurityGate error", t);
            return GateAction.SILENT_WAKE_ONLY;
        }
    }

    private static int resolveTargetAccount(JSONObject json) {
        if (json != null && json.has("user_id")) {
            Object userIdObj = json.opt("user_id");
            long accountUserId = 0L;
            if (userIdObj instanceof Number) {
                accountUserId = ((Number) userIdObj).longValue();
            } else if (userIdObj instanceof String) {
                try {
                    accountUserId = Long.parseLong((String) userIdObj);
                } catch (NumberFormatException ignored) {
                }
            }
            if (accountUserId != 0L) {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (UserConfig.getInstance(a).getClientUserId() == accountUserId) {
                        return a;
                    }
                }
            }
        }
        return UserConfig.selectedAccount;
    }

    private static GateAction evaluateChannelPush(
            int account,
            MessagesController mc,
            long channelId,
            long fromId,
            long chatFromId,
            long chatFromBroadcastId,
            long chatFromGroupId
    ) {
        TLRPC.Chat chat = mc != null ? mc.getChat(channelId) : null;
        long monoforumParentId = chat != null && chat.monoforum
                ? PuregramMonoforumGate.getParentChannelId(account, chat)
                : PuregramMonoforumGate.getParentChannelId(account, -channelId);

        if ((chat != null && chat.monoforum) || monoforumParentId != 0) {
            if (monoforumParentId == 0) {
                return GateAction.SILENT_WAKE_ONLY;
            }
            TLRPC.Chat parentChat = mc != null ? mc.getChat(monoforumParentId) : null;
            long parentCanonicalId = ChannelAccessGate.toCanonicalId(monoforumParentId, true);
            String parentUsername = parentChat != null ? parentChat.username : null;
            ChannelAccessGate.Verdict parentVerdict = ChannelAccessGate.decide(parentCanonicalId, parentUsername, parentChat);

            if (parentVerdict == ChannelAccessGate.Verdict.BLOCKED) {
                return GateAction.DROP_BLOCKED;
            }
            if (parentVerdict != ChannelAccessGate.Verdict.ALLOWED) {
                return GateAction.SILENT_WAKE_ONLY;
            }

            long senderPeer = resolveSenderPeer(fromId, chatFromId, chatFromBroadcastId, chatFromGroupId);
            if (senderPeer != 0) {
                if (senderPeer < 0) {
                    boolean isChannelSender = chatFromBroadcastId != 0;
                    TLRPC.Chat senderChat = mc != null ? mc.getChat(-senderPeer) : null;
                    ChannelAccessGate.Verdict senderVerdict = ChannelAccessGate.decide(
                            ChannelAccessGate.toCanonicalId(senderPeer, isChannelSender),
                            senderChat != null ? senderChat.username : null, senderChat);
                    if (senderVerdict == ChannelAccessGate.Verdict.BLOCKED) {
                        return GateAction.DROP_BLOCKED;
                    }
                    if (senderVerdict != ChannelAccessGate.Verdict.ALLOWED) {
                        return GateAction.SILENT_WAKE_ONLY;
                    }
                } else {
                    GateAction senderAction = evaluateUserOrBotPush(account, mc, senderPeer);
                    if (senderAction != GateAction.ALLOW_PREVIEW) {
                        return senderAction;
                    }
                }
            }
            return GateAction.ALLOW_PREVIEW;
        }

        if (chat != null && !ChannelAccessGate.isChatInScope(chat)) {
            return GateAction.ALLOW_PREVIEW;
        }

        long canonicalId = chat != null
                ? ChannelAccessGate.canonicalIdForChat(chat)
                : ChannelAccessGate.toCanonicalId(channelId, true);
        String username = chat != null ? chat.username : null;
        ChannelAccessGate.Verdict verdict = ChannelAccessGate.decide(canonicalId, username, chat);

        if (verdict == ChannelAccessGate.Verdict.BLOCKED) {
            return GateAction.DROP_BLOCKED;
        }
        if (verdict != ChannelAccessGate.Verdict.ALLOWED) {
            return GateAction.SILENT_WAKE_ONLY;
        }

        if (chatFromBroadcastId != 0) {
            TLRPC.Chat broadcastChat = mc != null ? mc.getChat(chatFromBroadcastId) : null;
            long broadcastCanonical = broadcastChat != null
                    ? ChannelAccessGate.canonicalIdForChat(broadcastChat)
                    : ChannelAccessGate.toCanonicalId(chatFromBroadcastId, true);
            ChannelAccessGate.Verdict broadcastVerdict = ChannelAccessGate.decide(
                    broadcastCanonical, broadcastChat != null ? broadcastChat.username : null, broadcastChat);
            if (broadcastVerdict == ChannelAccessGate.Verdict.BLOCKED) {
                return GateAction.DROP_BLOCKED;
            }
            if (broadcastVerdict != ChannelAccessGate.Verdict.ALLOWED) {
                return GateAction.SILENT_WAKE_ONLY;
            }
        }

        if (chatFromGroupId != 0) {
            TLRPC.Chat groupChat = mc != null ? mc.getChat(chatFromGroupId) : null;
            long groupCanonical = groupChat != null
                    ? ChannelAccessGate.canonicalIdForChat(groupChat)
                    : ChannelAccessGate.toCanonicalId(chatFromGroupId, false);
            ChannelAccessGate.Verdict groupVerdict = ChannelAccessGate.decide(
                    groupCanonical, groupChat != null ? groupChat.username : null, groupChat);
            if (groupVerdict == ChannelAccessGate.Verdict.BLOCKED) {
                return GateAction.DROP_BLOCKED;
            }
            if (groupVerdict != ChannelAccessGate.Verdict.ALLOWED) {
                return GateAction.SILENT_WAKE_ONLY;
            }
        }

        long effectiveUserId = chatFromId > 0 ? chatFromId : fromId;
        if (effectiveUserId > 0) {
            GateAction senderAction = evaluateUserOrBotPush(account, mc, effectiveUserId);
            if (senderAction != GateAction.ALLOW_PREVIEW) {
                return senderAction;
            }
        }

        return GateAction.ALLOW_PREVIEW;
    }

    private static GateAction evaluateBasicGroupPush(int account, MessagesController mc, long chatId, long fromId, long chatFromId) {
        TLRPC.Chat chat = mc != null ? mc.getChat(chatId) : null;
        if (chat != null && !ChannelAccessGate.isChatInScope(chat)) {
            return GateAction.ALLOW_PREVIEW;
        }
        long canonicalId = chat != null
                ? ChannelAccessGate.canonicalIdForChat(chat)
                : ChannelAccessGate.toCanonicalId(chatId, false);
        String username = chat != null ? chat.username : null;
        ChannelAccessGate.Verdict verdict = ChannelAccessGate.decide(canonicalId, username, chat);

        if (verdict == ChannelAccessGate.Verdict.BLOCKED) {
            return GateAction.DROP_BLOCKED;
        }
        if (verdict == ChannelAccessGate.Verdict.ALLOWED) {
            long effectiveUserId = chatFromId > 0 ? chatFromId : fromId;
            if (effectiveUserId > 0) {
                GateAction senderAction = evaluateUserOrBotPush(account, mc, effectiveUserId);
                if (senderAction != GateAction.ALLOW_PREVIEW) {
                    return senderAction;
                }
            }
            return GateAction.ALLOW_PREVIEW;
        }
        return GateAction.SILENT_WAKE_ONLY;
    }

    private static GateAction evaluateUserOrBotPush(int account, MessagesController mc, long userId) {
        TLRPC.User user = mc != null ? mc.getUser(userId) : null;
        if (user == null && !AndroidUtilities.isMainThread()) {
            try {
                MessagesStorage storage = MessagesStorage.getInstance(account);
                if (storage != null) {
                    user = storage.getUserSync(userId);
                }
            } catch (Exception ignored) {
            }
        }
        if ((user != null && user.bot) || PuregramBridge.isBot(account, userId)) {
            String username = user != null ? user.username : null;
            ChannelAccessGate.Verdict verdict = ChannelAccessGate.decideBot(userId, username, user);
            if (verdict == ChannelAccessGate.Verdict.BLOCKED) {
                return GateAction.DROP_BLOCKED;
            }
            if (verdict == ChannelAccessGate.Verdict.ALLOWED) {
                return GateAction.ALLOW_PREVIEW;
            }
            return GateAction.SILENT_WAKE_ONLY;
        }
        if (PuregramBridge.isExplicitlyLocked(userId, null)) {
            return GateAction.DROP_BLOCKED;
        }
        return GateAction.ALLOW_PREVIEW;
    }

    private static long resolveSenderPeer(long fromId, long chatFromId, long chatFromBroadcastId, long chatFromGroupId) {
        if (chatFromBroadcastId != 0) {
            return -chatFromBroadcastId;
        }
        if (chatFromGroupId != 0) {
            return -chatFromGroupId;
        }
        if (chatFromId != 0) {
            return chatFromId;
        }
        return fromId;
    }

    private static String buildSubscriptionJson(String endpoint, String p256dh, String auth) {
        try {
            JSONObject keys = new JSONObject();
            keys.put("p256dh", p256dh);
            keys.put("auth", auth);

            JSONObject subscription = new JSONObject();
            subscription.put("endpoint", endpoint);
            subscription.put("keys", keys);
            return subscription.toString();
        } catch (Throwable t) {
            FileLog.e("PuregramWebPushManager: buildSubscriptionJson failed", t);
            return null;
        }
    }
}

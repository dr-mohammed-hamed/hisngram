package org.telegram.messenger.puregram.config;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;

public final class PuregramConfig {
    private static volatile PuregramConfig instance;
    private final SharedPreferences prefs;

    public static PuregramConfig getInstance() {
        if (instance == null) {
            synchronized (PuregramConfig.class) {
                if (instance == null) {
                    instance = new PuregramConfig();
                }
            }
        }
        return instance;
    }

    private static final String KEY_CLOUDFLARE_MIGRATED = "cf_migrated_v1";
    private static final String KEY_GROQ_MIGRATED = "groq_migrated_v1";
    private static final String KEY_LAST_CHANNELS_SYNC_CURSOR = "last_channels_sync_cursor";

    private PuregramConfig() {
        Context context = ApplicationLoader.applicationContext;
        prefs = context.getSharedPreferences(PuregramConstants.PREFS_NAME, Context.MODE_PRIVATE);
        // Automatic one-time migration to Cloudflare D1 for existing installs
        if (!prefs.getBoolean(KEY_CLOUDFLARE_MIGRATED, false)) {
            SharedPreferences.Editor editor = prefs.edit()
                .putString(PuregramConstants.KEY_CLOUD_PROVIDER, PuregramConstants.CLOUD_CLOUDFLARE)
                .putBoolean(KEY_CLOUDFLARE_MIGRATED, true);
            String legacyUrl = prefs.getString(PuregramConstants.KEY_CLOUD_URL, null);
            if (!TextUtils.isEmpty(legacyUrl) && TextUtils.isEmpty(prefs.getString("supabase_url", null))) {
                editor.putString("supabase_url", legacyUrl);
            }
            String legacyKey = prefs.getString(PuregramConstants.KEY_CLOUD_KEY, null);
            if (!TextUtils.isEmpty(legacyKey) && TextUtils.isEmpty(prefs.getString("supabase_key", null))) {
                editor.putString("supabase_key", legacyKey);
            }
            editor.apply();
        }

        // Automatic one-time migration for existing installs
        if (!prefs.getBoolean(KEY_GROQ_MIGRATED, false)) {
            prefs.edit()
                .putBoolean(KEY_GROQ_MIGRATED, true)
                .apply();
        }
    }

    public String getAIProvider() {
        String provider = prefs.getString(PuregramConstants.KEY_AI_PROVIDER, PuregramConstants.PROVIDER_AUTO_GATEWAY);
        if (TextUtils.isEmpty(provider)) {
            return PuregramConstants.PROVIDER_AUTO_GATEWAY;
        }
        return provider;
    }

    public void setAIProvider(String provider) {
        prefs.edit().putString(PuregramConstants.KEY_AI_PROVIDER, !TextUtils.isEmpty(provider) ? provider.trim() : PuregramConstants.PROVIDER_AUTO_GATEWAY).apply();
    }

    public String getSharedSecret() {
        String secret = prefs.getString("puregram_shared_secret", "");
        if (TextUtils.isEmpty(secret)) {
            return !TextUtils.isEmpty(BuildVars.PUREGRAM_SHARED_SECRET) ? BuildVars.PUREGRAM_SHARED_SECRET : "";
        }
        return secret;
    }

    public void setSharedSecret(String secret) {
        prefs.edit().putString("puregram_shared_secret", secret != null ? secret.trim() : "").apply();
    }

    public String getGeminiApiKey() {
        return prefs.getString(PuregramConstants.KEY_AI_API_KEY, "");
    }

    public String getAIApiKey() {
        String provider = getAIProvider();
        if (PuregramConstants.PROVIDER_GROQ.equals(provider)) {
            return getGroqApiKey();
        }
        return getGeminiApiKey();
    }

    public void setAIApiKey(String key) {
        if (PuregramConstants.PROVIDER_GROQ.equals(getAIProvider())) {
            setGroqApiKey(key);
        } else {
            prefs.edit().putString(PuregramConstants.KEY_AI_API_KEY, key != null ? key.trim() : "").apply();
        }
    }

    public String getGroqApiKey() {
        return prefs.getString("groq_api_key", "");
    }

    public void setGroqApiKey(String key) {
        prefs.edit().putString("groq_api_key", key != null ? key.trim() : "").apply();
    }

    public String getAIBaseUrl() {
        return prefs.getString(PuregramConstants.KEY_AI_BASE_URL, "");
    }

    public void setAIBaseUrl(String url) {
        prefs.edit().putString(PuregramConstants.KEY_AI_BASE_URL, url != null ? url.trim() : "").apply();
    }

    public String getAIModelName() {
        String model = prefs.getString(PuregramConstants.KEY_AI_MODEL_NAME, "");
        if (TextUtils.isEmpty(model)) {
            String provider = getAIProvider();
            if (PuregramConstants.PROVIDER_GEMINI.equals(provider)) {
                return PuregramConstants.DEFAULT_GEMINI_MODEL;
            } else if (PuregramConstants.PROVIDER_CEREBRAS.equals(provider)) {
                return PuregramConstants.DEFAULT_CEREBRAS_MODEL;
            } else if (PuregramConstants.PROVIDER_OPENROUTER.equals(provider)) {
                return PuregramConstants.DEFAULT_OPENROUTER_MODEL;
            } else if (PuregramConstants.PROVIDER_NVIDIA_NIM.equals(provider)) {
                return PuregramConstants.DEFAULT_NVIDIA_MODEL;
            } else if (PuregramConstants.PROVIDER_GROQ.equals(provider)) {
                return PuregramConstants.DEFAULT_GROQ_MODEL;
            } else if (PuregramConstants.PROVIDER_OPENAI_COMPATIBLE.equals(provider)) {
                return "gpt-4o-mini";
            } else if (PuregramConstants.PROVIDER_AUTO_GATEWAY.equals(provider)) {
                return "";
            }
            return "";
        }
        return model;
    }

    public void setAIModelName(String model) {
        prefs.edit().putString(PuregramConstants.KEY_AI_MODEL_NAME, model != null ? model.trim() : "").apply();
    }

    public String getCloudProvider() {
        return prefs.getString(PuregramConstants.KEY_CLOUD_PROVIDER, PuregramConstants.CLOUD_CLOUDFLARE);
    }

    public void setCloudProvider(String provider) {
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_PROVIDER, provider).apply();
    }

    public String getCloudflareUrl() {
        String url = prefs.getString("cloudflare_worker_url", "");
        if (TextUtils.isEmpty(url)) {
            if (!TextUtils.isEmpty(org.telegram.messenger.BuildVars.CLOUDFLARE_URL)) {
                return org.telegram.messenger.BuildVars.CLOUDFLARE_URL;
            }
            return PuregramConstants.DEFAULT_CLOUDFLARE_URL;
        }
        return url;
    }

    public void setCloudflareUrl(String url) {
        prefs.edit().putString("cloudflare_worker_url", url != null ? url.trim() : "").apply();
    }

    public String getSupabaseUrl() {
        return prefs.getString("supabase_url", "");
    }

    public void setSupabaseUrl(String url) {
        prefs.edit().putString("supabase_url", url != null ? url.trim() : "").apply();
    }

    public String getSupabaseKey() {
        return prefs.getString("supabase_key", "");
    }

    public void setSupabaseKey(String key) {
        prefs.edit().putString("supabase_key", key != null ? key.trim() : "").apply();
    }

    public String getCloudUrl() {
        String provider = getCloudProvider();
        if (PuregramConstants.CLOUD_CLOUDFLARE.equals(provider)) {
            return getCloudflareUrl();
        } else if (PuregramConstants.CLOUD_SUPABASE.equals(provider)) {
            return getSupabaseUrl();
        }
        return prefs.getString(PuregramConstants.KEY_CLOUD_URL, "");
    }

    public void setCloudUrl(String url) {
        String provider = getCloudProvider();
        if (PuregramConstants.CLOUD_CLOUDFLARE.equals(provider)) {
            setCloudflareUrl(url);
        } else if (PuregramConstants.CLOUD_SUPABASE.equals(provider)) {
            setSupabaseUrl(url);
        }
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_URL, url != null ? url.trim() : "").apply();
    }

    public String getCloudKey() {
        String provider = getCloudProvider();
        if (PuregramConstants.CLOUD_SUPABASE.equals(provider)) {
            return getSupabaseKey();
        }
        String key = prefs.getString(PuregramConstants.KEY_CLOUD_KEY, "");
        if (TextUtils.isEmpty(key) && PuregramConstants.CLOUD_CLOUDFLARE.equals(provider)) {
            return getSharedSecret();
        }
        return key;
    }

    public void setCloudKey(String key) {
        String provider = getCloudProvider();
        if (PuregramConstants.CLOUD_SUPABASE.equals(provider)) {
            setSupabaseKey(key);
        }
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_KEY, key != null ? key.trim() : "").apply();
    }

    public boolean isStoriesFeatureEnabled() {
        return prefs.getBoolean(PuregramConstants.KEY_STORIES_FEATURE_ENABLED, PuregramConstants.DEFAULT_STORIES_FEATURE_ENABLED);
    }

    public void setStoriesFeatureEnabled(boolean enabled) {
        prefs.edit().putBoolean(PuregramConstants.KEY_STORIES_FEATURE_ENABLED, enabled).apply();
    }

    public boolean isCommunityUnpinned(int account) {
        return prefs.getBoolean(PuregramConstants.KEY_COMMUNITY_UNPINNED_PREFIX + account, false);
    }

    public void setCommunityUnpinned(int account, boolean unpinned) {
        prefs.edit().putBoolean(PuregramConstants.KEY_COMMUNITY_UNPINNED_PREFIX + account, unpinned).apply();
    }

    public long getCommunityChannelId(int account) {
        return prefs.getLong(PuregramConstants.KEY_COMMUNITY_CHANNEL_ID_PREFIX + account, 0);
    }

    public void setCommunityChannelId(int account, long channelId) {
        prefs.edit().putLong(PuregramConstants.KEY_COMMUNITY_CHANNEL_ID_PREFIX + account, channelId).apply();
    }

    public int getCommunityLastReadMessageId(int account) {
        return prefs.getInt(PuregramConstants.KEY_COMMUNITY_LAST_READ_MSG_ID_PREFIX + account, 0);
    }

    public void setCommunityLastReadMessageId(int account, int msgId) {
        prefs.edit().putInt(PuregramConstants.KEY_COMMUNITY_LAST_READ_MSG_ID_PREFIX + account, msgId).apply();
    }

    public String getCommunityTargetUsername(int account) {
        return prefs.getString(PuregramConstants.KEY_COMMUNITY_TARGET_USERNAME + account, null);
    }

    public void setCommunityTargetUsername(int account, String username) {
        prefs.edit().putString(PuregramConstants.KEY_COMMUNITY_TARGET_USERNAME + account, username).apply();
    }

    public boolean checkAndMigrateCommunityChannel(int account, String newUsername) {
        String saved = prefs.getString(PuregramConstants.KEY_COMMUNITY_TARGET_USERNAME + account, null);
        if (saved == null || !saved.equalsIgnoreCase(newUsername)) {
            prefs.edit()
                .putString(PuregramConstants.KEY_COMMUNITY_TARGET_USERNAME + account, newUsername)
                .remove(PuregramConstants.KEY_COMMUNITY_CHANNEL_ID_PREFIX + account)
                .putBoolean(PuregramConstants.KEY_COMMUNITY_UNPINNED_PREFIX + account, false)
                .apply();
            return true;
        }
        return false;
    }

    public long getLastChannelsSyncCursor() {
        return prefs.getLong(KEY_LAST_CHANNELS_SYNC_CURSOR, 0L);
    }

    public void setLastChannelsSyncCursor(long cursorMs) {
        if (cursorMs >= 0L) {
            prefs.edit().putLong(KEY_LAST_CHANNELS_SYNC_CURSOR, cursorMs).apply();
        }
    }
}

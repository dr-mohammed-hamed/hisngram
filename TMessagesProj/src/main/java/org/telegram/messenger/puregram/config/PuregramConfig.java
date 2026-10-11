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

    private PuregramConfig() {
        Context context = ApplicationLoader.applicationContext;
        prefs = context.getSharedPreferences(PuregramConstants.PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getAIProvider() {
        return prefs.getString(PuregramConstants.KEY_AI_PROVIDER, PuregramConstants.PROVIDER_GEMINI);
    }

    public void setAIProvider(String provider) {
        prefs.edit().putString(PuregramConstants.KEY_AI_PROVIDER, provider).apply();
    }

    public String getAIApiKey() {
        String key = prefs.getString(PuregramConstants.KEY_AI_API_KEY, "");
        if (TextUtils.isEmpty(key)) {
            return !TextUtils.isEmpty(BuildVars.GEMINI_API_KEY) ? BuildVars.GEMINI_API_KEY : "";
        }
        return key;
    }

    public void setAIApiKey(String key) {
        prefs.edit().putString(PuregramConstants.KEY_AI_API_KEY, key != null ? key.trim() : "").apply();
    }

    public String getAIBaseUrl() {
        return prefs.getString(PuregramConstants.KEY_AI_BASE_URL, "");
    }

    public void setAIBaseUrl(String url) {
        prefs.edit().putString(PuregramConstants.KEY_AI_BASE_URL, url != null ? url.trim() : "").apply();
    }

    public String getAIModelName() {
        return prefs.getString(PuregramConstants.KEY_AI_MODEL_NAME, "");
    }

    public void setAIModelName(String model) {
        prefs.edit().putString(PuregramConstants.KEY_AI_MODEL_NAME, model != null ? model.trim() : "").apply();
    }

    public String getCloudProvider() {
        return prefs.getString(PuregramConstants.KEY_CLOUD_PROVIDER, PuregramConstants.CLOUD_SUPABASE);
    }

    public void setCloudProvider(String provider) {
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_PROVIDER, provider).apply();
    }

    public String getCloudUrl() {
        String url = prefs.getString(PuregramConstants.KEY_CLOUD_URL, "");
        if (TextUtils.isEmpty(url)) {
            return !TextUtils.isEmpty(BuildVars.SUPABASE_URL) ? BuildVars.SUPABASE_URL : "";
        }
        return url;
    }

    public void setCloudUrl(String url) {
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_URL, url != null ? url.trim() : "").apply();
    }

    public String getCloudKey() {
        String key = prefs.getString(PuregramConstants.KEY_CLOUD_KEY, "");
        if (TextUtils.isEmpty(key)) {
            return !TextUtils.isEmpty(BuildVars.SUPABASE_KEY) ? BuildVars.SUPABASE_KEY : "";
        }
        return key;
    }

    public void setCloudKey(String key) {
        prefs.edit().putString(PuregramConstants.KEY_CLOUD_KEY, key != null ? key.trim() : "").apply();
    }
}

package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLRPC;
import org.telegram.messenger.puregram.config.PuregramConstants;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * PuregramSessionWhitelist: محرك القائمة البيضاء الموحد لإدارة وتوثيق الجلسات المصرح بها.
 * يمنع أي جلسة غير معتمدة (مثل Telegram Web أو العملاء الرسميين غير المحميين)،
 * مع توفير واجهة معيارية نظيفة لإضافة استثناءات مستقبلية مثل (Puregram Windows) بسهولة.
 */
public final class PuregramSessionWhitelist {

    private static final String TAG = "PuregramSessionWhitelist";
    private static final String PREFS_NAME = "puregram_session_whitelist_prefs";
    private static final String KEY_BASELINE_HASHES = "baseline_session_hashes";
    private static final String KEY_BASELINE_INITIALIZED = "baseline_initialized";

    private static volatile PuregramSessionWhitelist instance;

    // محرك القواعد المرن (Rule Engine)
    private final List<SessionRule> rules = new CopyOnWriteArrayList<>();
    private final Set<String> allowedAppNames = Collections.synchronizedSet(new HashSet<>());
    private final Set<Integer> allowedApiIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Long> baselineSessionHashes = Collections.synchronizedSet(new HashSet<>());

    private volatile boolean baselineInitialized = false;

    /**
     * واجهة القواعد المرنة لتقييم الجلسات
     */
    public interface SessionRule {
        boolean isAllowed(@NonNull TLRPC.TL_authorization auth);

        @NonNull
        String getRuleName();
    }

    private PuregramSessionWhitelist() {
        loadBaseline();
        registerDefaultRules();
    }

    public static PuregramSessionWhitelist getInstance() {
        if (instance == null) {
            synchronized (PuregramSessionWhitelist.class) {
                if (instance == null) {
                    instance = new PuregramSessionWhitelist();
                }
            }
        }
        return instance;
    }

    /**
     * تسجيل القواعد الافتراضية الصارمة
     */
    private void registerDefaultRules() {
        // التطبيقات المعتمدة افتراضياً من عائلة Puregram
        addAllowedAppName("HisnGram Windows");
        addAllowedAppName("HisnGram Desktop");
        addAllowedAppName("HisnGram macOS");
        addAllowedAppName("HisnGram Linux");
        addAllowedAppName("HisnGram");
        addAllowedAppName("Hisngram");
        addAllowedAppName("Puregram Windows");
        addAllowedAppName("Puregram Desktop");
        addAllowedAppName("Puregram macOS");
        addAllowedAppName("Puregram Linux");
        addAllowedAppName("PureGram");
        addAllowedAppName("Puregram");
        addAllowedAppName("Unigram");

        // اعتماد معرف API ID الرسمي لنسخة PureGram Desktop (Unigram)
        addAllowedApiId(PuregramConstants.PUREGRAM_DESKTOP_UNIGRAM_API_ID);

        // 1. قاعدة الجلسة الحالية: الجلسة النشطة على هذا الهاتف مصرح بها دائماً
        addRule(new SessionRule() {
            @Override
            public boolean isAllowed(@NonNull TLRPC.TL_authorization auth) {
                return auth.current || (auth.flags & 1) != 0;
            }

            @NonNull
            @Override
            public String getRuleName() {
                return "CurrentDeviceRule";
            }
        });

        // 2. قاعدة الجلسات المسبقة (Baseline Snapshot): الجلسات المفتوحة مسبقاً قبل التفعيل (عدا الويب)
        addRule(new SessionRule() {
            @Override
            public boolean isAllowed(@NonNull TLRPC.TL_authorization auth) {
                return isBaselineSession(auth.hash);
            }

            @NonNull
            @Override
            public String getRuleName() {
                return "PreExistingBaselineRule";
            }
        });

        // 3. قاعدة اسم التطبيق المعتمد: التحقق من الانتماء لعائلة Puregram
        addRule(new SessionRule() {
            @Override
            public boolean isAllowed(@NonNull TLRPC.TL_authorization auth) {
                if (TextUtils.isEmpty(auth.app_name)) {
                    return false;
                }
                String normalizedName = auth.app_name.trim().toLowerCase();
                synchronized (allowedAppNames) {
                    for (String allowed : allowedAppNames) {
                        if (normalizedName.contains(allowed.toLowerCase())) {
                            return true;
                        }
                    }
                }
                return false;
            }

            @NonNull
            @Override
            public String getRuleName() {
                return "AllowedAppNameRule";
            }
        });

        // 4. قاعدة معرّف التطبيق الرقمي (API ID Rule)
        addRule(new SessionRule() {
            @Override
            public boolean isAllowed(@NonNull TLRPC.TL_authorization auth) {
                if (auth.api_id != 0 && allowedApiIds.contains(auth.api_id)) {
                    return true;
                }
                return false;
            }

            @NonNull
            @Override
            public String getRuleName() {
                return "AllowedApiIdRule";
            }
        });
    }

    /**
     * فحص شامل: هل الجلسة مصرح بها وفقاً للقائمة البيضاء؟
     */
    public boolean isSessionAllowed(@Nullable TLRPC.TL_authorization auth) {
        if (auth == null) {
            return false;
        }

        // الجلسة الحالية لا يجوز لمسها إطلاقاً
        if (auth.current || (auth.flags & 1) != 0) {
            return true;
        }

        // حظر صريح وقاطع لأي متصفح أو منصة ويب - لا استثناء للويب أبداً حتى لو كانت قديمة!
        if (isWebSession(auth)) {
            return false;
        }

        // التحقق عبر سلسلة القواعد المعتمدة
        for (SessionRule rule : rules) {
            try {
                if (rule.isAllowed(auth)) {
                    return true;
                }
            } catch (Exception e) {
                FileLog.e(TAG, e);
            }
        }

        // غير موجود بالقائمة البيضاء -> محظور
        return false;
    }

    /**
     * التحقق هل الجلسة صادرة من متصفح أو منصة ويب
     */
    public boolean isWebSession(@Nullable TLRPC.TL_authorization auth) {
        if (auth == null) return false;

        String platform = auth.platform != null ? auth.platform.toLowerCase() : "";
        String appName = auth.app_name != null ? auth.app_name.toLowerCase() : "";
        String deviceModel = auth.device_model != null ? auth.device_model.toLowerCase() : "";

        if (platform.contains("web")) return true;
        if (appName.contains("web") || appName.contains("telegram web")) return true;
        if (deviceModel.contains("chrome") || deviceModel.contains("firefox") ||
            deviceModel.contains("safari") || deviceModel.contains("edge") ||
            deviceModel.contains("opera") || deviceModel.contains("browser") ||
            deviceModel.contains("brave") || deviceModel.contains("vivaldi") ||
            deviceModel.contains("arc") || deviceModel.contains("chromium") ||
            deviceModel.contains("okhttp") || deviceModel.contains("headless")) {
            return true;
        }

        return false;
    }

    public void addRule(@NonNull SessionRule rule) {
        rules.add(rule);
    }

    public void addAllowedAppName(@NonNull String appName) {
        if (!TextUtils.isEmpty(appName)) {
            allowedAppNames.add(appName.trim());
        }
    }

    public void addAllowedApiId(int apiId) {
        if (apiId != 0) {
            allowedApiIds.add(apiId);
        }
    }

    public boolean isBaselineSession(long hash) {
        return baselineSessionHashes.contains(hash);
    }

    public boolean isBaselineInitialized() {
        return baselineInitialized;
    }

    /**
     * تسجيل وتثبيت الجلسات الحالية كـ Baseline عدا جلسات الويب التي تُطرد دوماً
     */
    public synchronized void recordBaselineSessions(@NonNull List<TLRPC.TL_authorization> sessions) {
        if (baselineInitialized && !baselineSessionHashes.isEmpty()) {
            return;
        }
        for (TLRPC.TL_authorization auth : sessions) {
            if (auth != null && auth.hash != 0) {
                // جلسات الويب ممنوعة من الحماية في الـ Baseline
                if (!isWebSession(auth)) {
                    baselineSessionHashes.add(auth.hash);
                }
            }
        }
        baselineInitialized = true;
        saveBaseline();
    }

    private void loadBaseline() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            baselineInitialized = prefs.getBoolean(KEY_BASELINE_INITIALIZED, false);
            Set<String> saved = prefs.getStringSet(KEY_BASELINE_HASHES, null);
            if (saved != null) {
                for (String s : saved) {
                    try {
                        baselineSessionHashes.add(Long.parseLong(s));
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            FileLog.e(TAG, e);
        }
    }

    private void saveBaseline() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            Set<String> toSave = new HashSet<>();
            for (Long h : baselineSessionHashes) {
                toSave.add(String.valueOf(h));
            }
            prefs.edit()
                    .putBoolean(KEY_BASELINE_INITIALIZED, baselineInitialized)
                    .putStringSet(KEY_BASELINE_HASHES, toSave)
                    .apply();
        } catch (Exception e) {
            FileLog.e(TAG, e);
        }
    }
}

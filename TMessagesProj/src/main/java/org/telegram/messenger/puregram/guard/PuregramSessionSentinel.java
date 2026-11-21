package org.telegram.messenger.puregram.guard;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PuregramSessionSentinel: الحارس اللحظي لطرد الجلسات غير المصرح بها (Telegram Web / العملاء غير المعتمدين).
 * مصمم معمارياً بمعايير تجارية عالمية (Enterprise / Production-Ready):
 * 1. الحفاظ التام على البطارية وترشيد الاستعلامات عبر (onResume Throttling).
 * 2. قاطع دائرة ذكي (Circuit Breaker & 24h Cooldown) للتعامل مع قيود سيرفرات تيليجرام (FRESH_RESET_AUTHORISATION_FORBIDDEN).
 * 3. دقة الإشعارات والتنبيه لمرة واحدة بشفافية تامة للمستخدم دون إزعاج متكرر.
 */
public final class PuregramSessionSentinel {

    private static final String TAG = "PuregramSessionSentinel";
    private static final String CHANNEL_ID = "puregram_security_alerts";
    private static final int NOTIFICATION_ID = 887711;

    private static final String PREFS_NAME = "puregram_session_sentinel_prefs";
    private static final String KEY_FRESH_WARNING_SHOWN = "fresh_warning_shown_time";
    private static final String KEY_COOLDOWN_PREFIX = "cooldown_hash_";

    // ثوابت الترشيد والأمان
    private static final long RESUME_THROTTLE_INTERVAL_MS = 15 * 60 * 1000L; // 15 دقيقة كحد أدنى بين فحوصات onResume العادية
    private static final long FRESH_SESSION_COOLDOWN_MS = 6 * 3600 * 1000L;  // 6 ساعات كحد أدنى للتهدئة إذا تعذر جلب تاريخ الجلسة
    private static final long WARNING_NOTIFICATION_COOLDOWN_MS = 24 * 3600 * 1000L; // تنبيه المستخدم مرة واحدة كل 24 ساعة
    private static final long DEBOUNCE_INTERVAL_MS = 1500; // 1.5 ثانية بين كل فحص والآخر
    private static final long WATCHDOG_TIMEOUT_MS = 30000;  // 30 ثانية كحد أقصى للعملية لتفادي التعليق

    private static volatile PuregramSessionSentinel instance;

    // صمام أمان لمنع التكرار وضغط الطلبات (Debounce Lock)
    private final AtomicBoolean isPurging = new AtomicBoolean(false);
    private long lastPurgeTimestamp = 0;
    private long lastResumeCheckTimestamp = 0;
    private long lastWarningShownTimestamp = 0;

    // سجل الجلسات الخاضعة للتهدئة (In-Memory Circuit Breaker)
    private final ConcurrentHashMap<Long, Long> cooldownHashes = new ConcurrentHashMap<>();

    private PuregramSessionSentinel() {
        createNotificationChannel();
        loadState();
    }

    public static PuregramSessionSentinel getInstance() {
        if (instance == null) {
            synchronized (PuregramSessionSentinel.class) {
                if (instance == null) {
                    instance = new PuregramSessionSentinel();
                }
            }
        }
        return instance;
    }

    /**
     * استرجاع الحالة المحفوظة وفترات التهدئة عبر SharedPreferences
     */
    private void loadState() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            lastWarningShownTimestamp = prefs.getLong(KEY_FRESH_WARNING_SHOWN, 0);
            Map<String, ?> all = prefs.getAll();
            if (all != null) {
                for (Map.Entry<String, ?> entry : all.entrySet()) {
                    if (entry.getKey().startsWith(KEY_COOLDOWN_PREFIX) && entry.getValue() instanceof Long) {
                        try {
                            long hash = Long.parseLong(entry.getKey().substring(KEY_COOLDOWN_PREFIX.length()));
                            cooldownHashes.put(hash, (Long) entry.getValue());
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception e) {
            FileLog.e(TAG, e);
        }
    }

    private void recordCooldown(long hash, long currentSessionCreatedAt) {
        long now = System.currentTimeMillis();
        cooldownHashes.put(hash, now);
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putLong(KEY_COOLDOWN_PREFIX + hash, now).apply();
        } catch (Exception e) {
            FileLog.e(TAG, e);
        }
    }

    private void removeCooldown(long hash) {
        cooldownHashes.remove(hash);
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().remove(KEY_COOLDOWN_PREFIX + hash).apply();
        } catch (Exception e) {
            FileLog.e(TAG, e);
        }
    }

    /**
     * فحص ما إذا كانت الجلسة تخضع للتهدئة وحظر الإغلاق من تيليجرام (24 ساعة)
     */
    public boolean isSessionCoolingDown(long hash, long currentSessionCreatedAt) {
        Long failedTime = cooldownHashes.get(hash);
        if (failedTime == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        // إذا كنا نعلم وقت إنشاء الجلسة الحالية، نحسب بدقة متى تنقضي الـ 24 ساعة المطلوبة من تيليجرام
        if (currentSessionCreatedAt > 0) {
            long twentyFourHoursLater = currentSessionCreatedAt + (24 * 3600 * 1000L);
            if (now >= twentyFourHoursLater) {
                // انقضت الـ 24 ساعة، نرفع التهدئة لمحاولة الطرد من جديد
                removeCooldown(hash);
                return false;
            }
            return true;
        }
        // في حال عدم توفر وقت الإنشاء، نعتمد مهلة التهدئة الذكية (6 ساعات)
        if (now - failedTime >= FRESH_SESSION_COOLDOWN_MS) {
            removeCooldown(hash);
            return false;
        }
        return true;
    }

    /**
     * تشغيل الفحص والطرد اللحظي عند وقوع حدث (Event-Driven):
     * 1. رسالة من 777000 (لحظي فوري)
     * 2. عودة التطبيق للواجهة onResume (مرشد كل 15 دقيقة)
     * 3. مسح كود QR (لحظي فوري)
     */
    public void triggerCheck(int account, @Nullable String reason) {
        if (!UserConfig.isValidAccount(account)) {
            account = UserConfig.selectedAccount;
        }

        long now = System.currentTimeMillis();
        boolean isResumeEvent = "LaunchActivity.onResume".equals(reason);

        // 1. ترشيد فحص onResume الدوري ليعمل كل 15 دقيقة كحد أقصى لحماية البطارية
        if (isResumeEvent && (now - lastResumeCheckTimestamp < RESUME_THROTTLE_INTERVAL_MS)) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d(TAG + ": تم تخطي فحص onResume لعدم انقضاء 15 دقيقة على آخر فحص دوري.");
            }
            return;
        }

        // صمام الأمان الزمني (Watchdog): فك التعليق إذا استغرقت العملية السابقة وقتاً طويلاً
        if (isPurging.get() && (now - lastPurgeTimestamp > WATCHDOG_TIMEOUT_MS)) {
            isPurging.set(false);
        }

        if (now - lastPurgeTimestamp < DEBOUNCE_INTERVAL_MS && isPurging.get()) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d(TAG + ": فحص تم تخطيه لمنع الضغط (Debounced). السبب: " + reason);
            }
            return;
        }

        if (!isPurging.compareAndSet(false, true)) {
            return;
        }

        lastPurgeTimestamp = now;
        if (isResumeEvent) {
            lastResumeCheckTimestamp = now;
        }
        final int targetAccount = account;

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d(TAG + ": انطلاق حارس الجلسات اللحظي. الزناد: " + reason);
        }

        try {
            // الاستعلام عن الجلسات العادية وجلسات المتصفح في الخلفية
            queryAndPurgeAuthorizations(targetAccount);
            queryAndPurgeWebAuthorizations(targetAccount);
        } catch (Exception e) {
            FileLog.e(TAG, e);
            isPurging.set(false);
        }
    }

    /**
     * فحص وطرد الجلسات من قائمة TL_account.authorizations
     */
    private void queryAndPurgeAuthorizations(int account) {
        TL_account.getAuthorizations req = new TL_account.getAuthorizations();
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            try {
                if (error == null && response instanceof TL_account.authorizations) {
                    TL_account.authorizations res = (TL_account.authorizations) response;
                    if (res.authorizations == null || res.authorizations.isEmpty()) {
                        return;
                    }

                    // إذا كان التشغيل الأول، نسجل الجلسات السابقة كـ Baseline بأمر المستخدم
                    PuregramSessionWhitelist whitelist = PuregramSessionWhitelist.getInstance();
                    if (!whitelist.isBaselineInitialized()) {
                        whitelist.recordBaselineSessions(res.authorizations);
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d(TAG + ": تم تسجيل " + res.authorizations.size() + " جلسة كـ Baseline مسبق.");
                        }
                    }

                    // استخراج وقت إنشاء الجلسة الحالية على هذا الجهاز
                    long currentSessionCreatedAt = 0;
                    for (int i = 0; i < res.authorizations.size(); i++) {
                        TLRPC.TL_authorization auth = res.authorizations.get(i);
                        if (auth != null && (auth.current || (auth.flags & 1) != 0)) {
                            currentSessionCreatedAt = (long) auth.date_created * 1000L;
                            break;
                        }
                    }

                    for (int i = 0; i < res.authorizations.size(); i++) {
                        TLRPC.TL_authorization auth = res.authorizations.get(i);
                        if (auth == null || auth.hash == 0) continue;

                        // فحص مطابقة القائمة البيضاء
                        if (!whitelist.isSessionAllowed(auth)) {
                            // فحص ما إذا كانت الجلسة تخضع لتهدئة شرط الـ 24 ساعة لخوادم تيليجرام
                            if (isSessionCoolingDown(auth.hash, currentSessionCreatedAt)) {
                                if (BuildVars.LOGS_ENABLED) {
                                    FileLog.d(TAG + ": تم تخطي محاولة طرد الجلسة (Hash: " + auth.hash + ") لوجودها في فترة التهدئة الأمنية (24h Cooldown).");
                                }
                                continue;
                            }

                            // طرد فوري للجلسة غير المصرح بها
                            resetAuthorizationImmediate(account, auth, currentSessionCreatedAt);
                        }
                    }
                } else if (error != null) {
                    FileLog.e(TAG + ": خطأ أثناء جلب الجلسات: " + error.text);
                }
            } catch (Exception e) {
                FileLog.e(TAG, e);
            } finally {
                isPurging.set(false);
            }
        });
    }

    /**
     * فحص وطرد أي جلسات ويب مسجلة في TL_account.webAuthorizations
     */
    private void queryAndPurgeWebAuthorizations(int account) {
        TL_account.getWebAuthorizations req = new TL_account.getWebAuthorizations();
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            try {
                if (error == null && response instanceof TL_account.webAuthorizations) {
                    TL_account.webAuthorizations res = (TL_account.webAuthorizations) response;
                    if (res.authorizations != null && !res.authorizations.isEmpty()) {
                        for (int i = 0; i < res.authorizations.size(); i++) {
                            TLRPC.TL_webAuthorization webAuth = res.authorizations.get(i);
                            if (webAuth == null || webAuth.hash == 0) continue;

                            // طرد فوري ودائم لأي جلسة ويب مسجلة في webAuthorizations
                            TL_account.resetWebAuthorization resetReq = new TL_account.resetWebAuthorization();
                            resetReq.hash = webAuth.hash;
                            ConnectionsManager.getInstance(account).sendRequest(resetReq, (r, e) -> {
                                if (BuildVars.LOGS_ENABLED) {
                                    FileLog.d(TAG + ": تم إنهاء جلسة ويب (WebAuth) بنجاح.");
                                }
                            });
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(TAG, e);
            }
        });
    }

    public void resetAuthorizationImmediate(int account, @NonNull TLRPC.TL_authorization auth) {
        resetAuthorizationImmediate(account, auth, 0);
    }

    /**
     * تنفيذ أمر إنهاء الجلسة الفوري (Kill Session) عبر بروتوكول MTProto
     */
    public void resetAuthorizationImmediate(int account, @NonNull TLRPC.TL_authorization auth, long currentSessionCreatedAt) {
        if (auth.current || (auth.flags & 1) != 0) {
            FileLog.w(TAG + ": حماية الجلسة الحالية من الطرد بالخطأ!");
            return;
        }

        TL_account.resetAuthorization req = new TL_account.resetAuthorization();
        req.hash = auth.hash;

        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error == null) {
                removeCooldown(auth.hash);
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d(TAG + ": [نجاح مؤكد] تم طرد الجلسة غير المصرح بها: " + auth.app_name + " / " + auth.device_model + " (Hash: " + auth.hash + ")");
                }
                showPurgedSecurityNotification(auth);
            } else {
                FileLog.e(TAG + ": فشل طرد الجلسة: " + error.text);
                if (error.text != null && error.text.contains("FRESH_RESET_AUTHORISATION_FORBIDDEN")) {
                    recordCooldown(auth.hash, currentSessionCreatedAt);
                    showFreshSessionWarningNotificationOnce();
                }
            }
        });
    }

    /**
     * إظهار إشعار أمني مؤكد بنجاح طرد الجلسة
     */
    private void showPurgedSecurityNotification(@NonNull TLRPC.TL_authorization auth) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Context context = ApplicationLoader.applicationContext;
                if (context == null) return;

                String title = "🛑 تنبيه أمني من HisnGram";
                String appName = !TextUtils.isEmpty(auth.app_name) ? auth.app_name : "غير معروف";
                String message = "تم رصد وطرد جلسة غير مصرح بها بنجاح لحماية حسابك: (" + appName + ").";

                NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.notification)
                        .setContentTitle(title)
                        .setContentText(message)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setAutoCancel(true);

                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build());
            } catch (Exception e) {
                FileLog.e(TAG, e);
            }
        });
    }

    /**
     * إظهار تنبيه توضيحي لمرة واحدة كل 24 ساعة إذا كان السيرفر يشترط اكتمال 24h
     */
    private void showFreshSessionWarningNotificationOnce() {
        long now = System.currentTimeMillis();
        if (now - lastWarningShownTimestamp < WARNING_NOTIFICATION_COOLDOWN_MS) {
            return;
        }
        lastWarningShownTimestamp = now;
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context != null) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit().putLong(KEY_FRESH_WARNING_SHOWN, now).apply();
            }
        } catch (Exception ignored) {
        }

        AndroidUtilities.runOnUIThread(() -> {
            try {
                Context context = ApplicationLoader.applicationContext;
                if (context == null) return;

                String title = "⚠️ تنبيه أمني من HisnGram";
                String message = "توجد جلسة ويب نشطة قيد المراقبة. تشترط خوادم تيليجرام مرور 24 ساعة على تسجيل الدخول من هذا الجهاز لطردها تلقائياً. يمكنك إنهاؤها الآن من جهازك القديم أو الانتظار.";

                NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.notification)
                        .setContentTitle(title)
                        .setContentText(message)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setAutoCancel(true);

                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build());
            } catch (Exception e) {
                FileLog.e(TAG, e);
            }
        });
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Context context = ApplicationLoader.applicationContext;
                if (context == null) return;
                NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) {
                    NotificationChannel channel = new NotificationChannel(
                            CHANNEL_ID,
                            "تنبيهات أمان HisnGram للجلسات",
                            NotificationManager.IMPORTANCE_HIGH
                    );
                    channel.setDescription("إشعارات فورية عند طرد محاولات تسجيل الدخول غير المصرح بها لـ Telegram Web.");
                    manager.createNotificationChannel(channel);
                }
            } catch (Exception e) {
                FileLog.e(TAG, e);
            }
        }
    }
}

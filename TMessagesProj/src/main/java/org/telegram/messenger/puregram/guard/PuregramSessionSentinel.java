package org.telegram.messenger.puregram.guard;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PuregramSessionSentinel: الحارس اللحظي لطرد الجلسات غير المصرح بها (Telegram Web / العملاء غير المعتمدين).
 * مصمم معمارياً للحفاظ التام على البطارية (Event-Driven بنسبة 100%، دون أي Timers بالخلفية)،
 * ويعمل بسرعة فائقة لطرد الجلسة في أقل من ثانية واحدة فور استلام إشعار السيرفر.
 */
public final class PuregramSessionSentinel {

    private static final String TAG = "PuregramSessionSentinel";
    private static final String CHANNEL_ID = "puregram_security_alerts";
    private static final int NOTIFICATION_ID = 887711;

    private static volatile PuregramSessionSentinel instance;

    // صمام أمان لمنع التكرار وضغط الطلبات (Debounce Lock)
    private final AtomicBoolean isPurging = new AtomicBoolean(false);
    private long lastPurgeTimestamp = 0;
    private static final long DEBOUNCE_INTERVAL_MS = 1500; // 1.5 ثانية بين كل فحص والآخر
    private static final long WATCHDOG_TIMEOUT_MS = 30000;  // 30 ثانية كحد أقصى للعملية لتفادي التعليق

    private PuregramSessionSentinel() {
        createNotificationChannel();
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
     * تشغيل الفحص والطرد اللحظي عند وقوع حدث (Event-Driven):
     * 1. رسالة من 777000
     * 2. عودة التطبيق للواجهة (onResume)
     * 3. مسح كود QR
     */
    public void triggerCheck(int account, @Nullable String reason) {
        if (!UserConfig.isValidAccount(account)) {
            account = UserConfig.selectedAccount;
        }

        long now = System.currentTimeMillis();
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

                    int purgedCount = 0;
                    for (int i = 0; i < res.authorizations.size(); i++) {
                        TLRPC.TL_authorization auth = res.authorizations.get(i);
                        if (auth == null || auth.hash == 0) continue;

                        // فحص مطابقة القائمة البيضاء
                        if (!whitelist.isSessionAllowed(auth)) {
                            // طرد فوري للجلسة غير المصرح بها في أقل من ثانية
                            resetAuthorizationImmediate(account, auth);
                            purgedCount++;
                        }
                    }

                    if (purgedCount > 0) {
                        showPurgedSecurityNotification(purgedCount);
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
                        PuregramSessionWhitelist whitelist = PuregramSessionWhitelist.getInstance();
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

    /**
     * تنفيذ أمر إنهاء الجلسة الفوري (Kill Session) عبر بروتوكول MTProto
     */
    public void resetAuthorizationImmediate(int account, @NonNull TLRPC.TL_authorization auth) {
        if (auth.current || (auth.flags & 1) != 0) {
            FileLog.w(TAG + ": حماية الجلسة الحالية من الطرد بالخطأ!");
            return;
        }

        TL_account.resetAuthorization req = new TL_account.resetAuthorization();
        req.hash = auth.hash;

        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error == null) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d(TAG + ": [نجاح] تم طرد الجلسة غير المصرح بها: " + auth.app_name + " / " + auth.device_model + " (Hash: " + auth.hash + ")");
                }
            } else {
                FileLog.e(TAG + ": فشل طرد الجلسة: " + error.text);
            }
        });
    }

    /**
     * إظهار إشعار أمني رسمي للمستخدم يوضح طرد الجلسة بنجاح
     */
    private void showPurgedSecurityNotification(int count) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Context context = ApplicationLoader.applicationContext;
                if (context == null) return;

                String title = "🛑 تنبيه أمني من Puregram";
                String message = count == 1
                        ? "تم رصد ومسح جلسة ويب غير مصرح بها فوراً لحماية حسابك."
                        : "تم رصد ومسح " + count + " جلسات غير مصرح بها فوراً لحماية حسابك.";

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
                            "تنبيهات أمان Puregram للجلسات",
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

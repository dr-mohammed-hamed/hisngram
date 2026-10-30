package org.telegram.messenger.puregram.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.ClickableSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.puregram.PuregramBridge;
import org.telegram.messenger.puregram.ai.AIAnalysisCallback;
import org.telegram.messenger.puregram.ai.AIChannelAnalyzer;
import org.telegram.messenger.puregram.ai.AIProgressCallback;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.ContentGuardManager;
import org.telegram.messenger.puregram.guard.TelegramNativeGuardHelper;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.model.ChannelStatus;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.LayoutHelper;

public final class PuregramScanUIHelper {

    public static void startScan(@NonNull BaseFragment fragment, @NonNull TLRPC.Chat chat) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;

        final TLRPC.Chat targetChat = ChannelAccessGate.resolveEffectiveChat(chat);
        if (targetChat == null) return;

        final long canonicalId = PuregramBridge.toCanonicalDialogId(targetChat.id, org.telegram.messenger.ChatObject.isChannel(targetChat));
        if (TelegramNativeGuardHelper.isNativeViolation(targetChat)) {
            PuregramLog.d("SCAN_START", "Channel has Telegram Native Violation: canonicalId=" + canonicalId + ", skipping AI scan.");
            ChannelScanResult nativeResult = TelegramNativeGuardHelper.buildNativeBanResult(targetChat);
            // Native flags are server-side truth: rescanning an already-BLOCKED
            // channel can never flip the verdict, so skip the redundant cache churn
            // + cloud POST (each rescan tap was re-writing the same blocked row).
            if (ContentGuardManager.getInstance().getChannelStatus(canonicalId, targetChat.username) != ChannelStatus.BLOCKED) {
                CloudChannelSaver.saveToCloud(targetChat, nativeResult, null);
            } else {
                PuregramLog.d("SCAN_START", "Already BLOCKED — skipping redundant native re-ban cloud write.");
            }
            showScanResultDialog(fragment, targetChat, nativeResult);
            return;
        }

        // Curated keyword fast-path (first encounter only): an explicitly-named porn
        // channel goes straight to fail-closed REVIEW without burning an AI round-trip.
        // Gated on UNKNOWN so the "إعادة الفحص" button on a REVIEW channel reaches the
        // real AI scan and can clear a heuristic false-positive.
        if (ContentGuardManager.getInstance().getChannelStatus(canonicalId, targetChat.username) == ChannelStatus.UNKNOWN
                && TelegramNativeGuardHelper.isKeywordSuspicious(targetChat)) {
            PuregramLog.d("SCAN_START", "Explicit keyword hit on title/username: canonicalId=" + canonicalId + ", routing to REVIEW without AI scan.");
            ChannelScanResult keywordResult = TelegramNativeGuardHelper.buildKeywordReviewResult(targetChat);
            CloudChannelSaver.saveToCloud(targetChat, keywordResult, null);
            showScanResultDialog(fragment, targetChat, keywordResult);
            return;
        }

        if (!org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().canRescan(canonicalId)) {
            String remaining = org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().formatRemainingTime(canonicalId);
            AlertDialog.Builder cooldownBuilder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
            cooldownBuilder.setTitle("⏳ مهلة إعادة الفحص نشطة");
            cooldownBuilder.setMessage("تم فحص هذه القناة مؤخراً وتأكيد نتيجتها.\n\nلحماية استقرار النظام ودقة الفحص، يمكنك إعادة الفحص بعد: " + remaining + ".");
            cooldownBuilder.setPositiveButton(LocaleController.getString(R.string.OK), null);
            fragment.showDialog(cooldownBuilder.create());
            return;
        }

        if (ContentGuardManager.getInstance().isScanning(canonicalId)) {
            return;
        }
        PuregramLog.d("SCAN_START", "Initiating AI channel scan: id=" + targetChat.id + " (canonicalId=" + canonicalId + ", username=@" + targetChat.username + ", title=" + targetChat.title + ")");
        ContentGuardManager.getInstance().registerScanningChannel(canonicalId);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle("جاري فحص القناة...");

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20));
        layout.setGravity(Gravity.CENTER);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        progressParams.setMargins(0, 0, 0, AndroidUtilities.dp(12));
        progressBar.setLayoutParams(progressParams);

        TextView statusText = new TextView(activity);
        statusText.setText("📡 جاري بدء فحص القناة...");
        statusText.setGravity(Gravity.CENTER);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        statusText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));

        TextView progressDetails = new TextView(activity);
        progressDetails.setText("📝 الرسائل: 0/20  |  🖼️ الصور: 0/1");
        progressDetails.setGravity(Gravity.CENTER);
        progressDetails.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        progressDetails.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        progressDetails.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(12));

        TextView dhikrText = new TextView(activity);
        dhikrText.setText(PuregramConstants.DHIKR_TEXT);
        dhikrText.setGravity(Gravity.CENTER);
        dhikrText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        dhikrText.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
        dhikrText.setPadding(0, AndroidUtilities.dp(10), 0, 0);

        layout.addView(progressBar);
        layout.addView(statusText);
        layout.addView(progressDetails);
        layout.addView(dhikrText);

        final boolean[] isCancelled = new boolean[]{false};
        final CountDownTimer[] timerHolder = new CountDownTimer[1];

        builder.setView(layout);
        builder.setNegativeButton("إلغاء", (dialog, which) -> {
            isCancelled[0] = true;
            if (timerHolder[0] != null) {
                timerHolder[0].cancel();
            }
            ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
        });
        AlertDialog progressDialog = builder.create();
        progressDialog.setCancelable(false);
        progressDialog.show();

        AIChannelAnalyzer analyzer = new AIChannelAnalyzer();
        final int watchdogMs = 60000 * Math.max(1, analyzer.getConfiguredDriverCount());
        CountDownTimer timer = new CountDownTimer(watchdogMs, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {}

            @Override
            public void onFinish() {
                try {
                    ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
                    progressDialog.dismiss();
                } catch (Exception ignored) {}
            }
        };
        timerHolder[0] = timer;
        timer.start();

        analyzer.analyzeChannel(targetChat, new AIAnalysisCallback() {
            @Override
            public void onSuccess(ChannelScanResult result) {
                ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
                org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().recordScan(canonicalId);
                PuregramLog.d("AI_VERDICT", "AI verdict received for canonicalId=" + canonicalId + " -> shouldBan=" + result.shouldBan + ", isBanned=" + result.isBanned() + ", failClosedReview=" + result.isFailClosedReview() + ", confidence=" + result.confidence + "%, reason=" + result.reason);
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    showScanResultDialog(fragment, targetChat, result);
                    CloudChannelSaver.saveToCloud(targetChat, result, null);
                });
            }

            @Override
            public void onError(String error) {
                ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
                PuregramLog.e("AI_ERROR", "AI scan error for canonicalId=" + canonicalId + ": " + error);
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    AlertDialog.Builder errorBuilder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
                    errorBuilder.setTitle("خطأ في الفحص");
                    errorBuilder.setMessage(error);
                    errorBuilder.setPositiveButton("إعادة المحاولة", (dialog, which) -> {
                        startScan(fragment, targetChat);
                    });
                    errorBuilder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
                    fragment.showDialog(errorBuilder.create());
                });
            }
        }, new AIProgressCallback() {
            @Override
            public void onProgress(int messagesDownloaded, int totalMessages, int photosDownloaded, int totalPhotos, String status) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    if (status != null) {
                        statusText.setText(status);
                    }
                    String msgPart = messagesDownloaded >= 0 ? "📝 الرسائل: " + messagesDownloaded + "/" + totalMessages : "";
                    String photoPart = totalPhotos > 0 ? "🖼️ الصور: " + photosDownloaded + "/" + totalPhotos : "";

                    if (!msgPart.isEmpty() && !photoPart.isEmpty()) {
                        progressDetails.setText(msgPart + "  |  " + photoPart);
                    } else if (!msgPart.isEmpty()) {
                        progressDetails.setText(msgPart);
                    } else if (!photoPart.isEmpty()) {
                        progressDetails.setText(photoPart);
                    }

                    int progress = 0;
                    if (totalPhotos > 0) {
                        progress = (int) ((photosDownloaded / (float) totalPhotos) * 60);
                    }
                    if (status != null && status.contains("إرسال")) {
                        progress = 75;
                    }
                    progressBar.setProgress(progress);
                });
            }
        });
    }

    public static void showScanResultDialog(@NonNull BaseFragment fragment, @NonNull TLRPC.Chat chat, @NonNull ChannelScanResult result) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        if (result.hasError()) {
            builder.setTitle("⚠️ فشل التحليل");
            builder.setMessage(result.errorMessage);
            builder.setPositiveButton("إعادة المحاولة", (dialog, which) -> {
                startScan(fragment, chat);
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        } else if (result.isBanned()) {
            // UI threshold: isBanned (confidence >= 80, decided upstream in the AI
            // analyzer) stays as the UI gate; no logic change here.
            builder.setTitle("❌ تحذير: محتوى غير لائق");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details);
            builder.setPositiveButton("حظر القناة", (dialog, which) -> {
                MessagesController.getInstance(fragment.getCurrentAccount()).blockPeer(chat.id);
                fragment.finishFragment();
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        } else if (result.isFailClosedReview()) {
            // Grey-zone REVIEW: fail-closed like banned, but with the distinct golden
            // copy so it is never mistaken for the green "safe" branch below.
            // Theme-only color (key_statisticChartLine_golden); safe/banned untouched.
            android.text.SpannableString reviewTitle = new android.text.SpannableString("⚠️ القناة قيد المراجعة");
            try {
                reviewTitle.setSpan(new android.text.style.ForegroundColorSpan(
                        Theme.getColor(Theme.key_statisticChartLine_golden)),
                        0, reviewTitle.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } catch (Exception ignored) {}
            builder.setTitle(reviewTitle);
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details
                    + "\n\nالحكم غير حاسم — القناة مقفلة احترازياً، وتم تفعيل مهلة 24 ساعة قبل إعادة الفحص.");
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        } else {
            builder.setTitle("✅ القناة آمنة ومقبولة");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details);
            builder.setPositiveButton("دخول القناة", (dialog, which) -> {
                long nativeDialogId = -chat.id;
                MessagesController mc = MessagesController.getInstance(fragment.getCurrentAccount());
                if (mc != null) {
                    if (mc.dialogMessage != null) {
                        mc.dialogMessage.remove(nativeDialogId);
                    }
                    mc.loadFullChat(chat.id, 0, true);
                }
                if (fragment instanceof ChatActivity) {
                    ChatActivity ca = (ChatActivity) fragment;
                    if (ca.avatarContainer != null) {
                        ca.avatarContainer.checkAndUpdateAvatar();
                    }
                    ca.reloadMessages();
                } else {
                    Bundle args = new Bundle();
                    args.putLong("chat_id", chat.id);
                    fragment.presentFragment(new ChatActivity(args));
                }
            });
            builder.setNegativeButton("إغلاق", (dialog, which) -> {
                if (fragment instanceof ChatActivity) {
                    ChatActivity ca = (ChatActivity) fragment;
                    if (ca.avatarContainer != null) {
                        ca.avatarContainer.checkAndUpdateAvatar();
                    }
                }
            });
        }
        fragment.showDialog(builder.create());
    }

    public static CharSequence createEmptyViewMessage(@NonNull BaseFragment fragment, @NonNull TLRPC.Chat chat) {
        long canonicalId = PuregramBridge.toCanonicalDialogId(chat.id, true);
        ChannelStatus status = ContentGuardManager.getInstance().getChannelStatus(canonicalId, chat.username);

        String text;
        if (status == ChannelStatus.UNKNOWN) {
            text = "هذه القناة لم يتم فحصها بعد.\nاضغط هنا لفحص القناة الآن";
        } else if (status == ChannelStatus.BLOCKED) {
            text = "⚠️ هذه القناة تخالف سياسات التطبيق. اتق الله\n\nاضغط هنا لفحص القناة مرة أخرى";
        } else {
            return null;
        }

        SpannableStringBuilder builder = new SpannableStringBuilder(text);
        int startIndex = text.indexOf("اضغط هنا");
        if (startIndex != -1) {
            builder.setSpan(new ClickableSpan() {
                @Override
                public void onClick(View widget) {
                    startScan(fragment, chat);
                }

                @Override
                public void updateDrawState(TextPaint ds) {
                    super.updateDrawState(ds);
                    ds.setUnderlineText(true);
                    ds.setColor(Theme.getColor(Theme.key_chat_messageLinkIn));
                }
            }, startIndex, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return builder;
    }

    public static void attachDiscussionAlertIfNeeded(LinearLayout contentView, BaseFragment fragment, TLRPC.Chat chat) {
        if (chat == null || contentView == null || fragment.getParentActivity() == null) return;
        long canonicalId = PuregramBridge.toCanonicalDialogId(chat.id, true);
        ChannelStatus status = ContentGuardManager.getInstance().getChannelStatus(canonicalId, chat.username);

        // Linked-discussion check: a clean channel whose linked discussion group is
        // explicitly BLOCKED/REVIEW still gets the red banner (comments flow there).
        // Defensive: never throws, never performs network I/O (RAM caches only).
        boolean linkedLocked = false;
        try {
            MessagesController mc = MessagesController.getInstance(fragment.getCurrentAccount());
            if (mc != null) {
                TLRPC.ChatFull full = mc.getChatFull(chat.id);
                if (full != null && full.linked_chat_id != 0) {
                    TLRPC.Chat linked = mc.getChat(full.linked_chat_id);
                    long linkedCanonical;
                    String linkedUsername = null;
                    if (linked != null) {
                        linkedCanonical = PuregramBridge.toCanonicalDialogId(linked.id, org.telegram.messenger.ChatObject.isChannel(linked));
                        linkedUsername = linked.username;
                    } else {
                        linkedCanonical = PuregramBridge.toCanonicalDialogId(full.linked_chat_id, true);
                    }
                    ChannelStatus linkedStatus = ContentGuardManager.getInstance().getChannelStatus(linkedCanonical, linkedUsername);
                    linkedLocked = linkedStatus == ChannelStatus.BLOCKED || linkedStatus == ChannelStatus.REVIEW;
                }
            }
        } catch (Exception ignored) {}

        if (status != ChannelStatus.ALLOWED || linkedLocked) {
            Context context = fragment.getParentActivity();
            LinearLayout alertLayout = new LinearLayout(context);
            alertLayout.setOrientation(LinearLayout.VERTICAL);
            alertLayout.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8));
            boolean red = status == ChannelStatus.BLOCKED || linkedLocked;
            alertLayout.setBackgroundColor(Theme.getColor(red ? Theme.key_text_RedBold : Theme.key_statisticChartLine_golden));

            TextView alertText = new TextView(context);
            alertText.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
            alertText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            alertText.setTypeface(AndroidUtilities.bold());
            alertText.setGravity(Gravity.CENTER);

            if (linkedLocked && status == ChannelStatus.ALLOWED) {
                alertText.setText("🚫 جروب النقاش المرتبط محظور.\nاضغط للفحص");
            } else if (status == ChannelStatus.BLOCKED) {
                alertText.setText("🚫 التعليقات في هذه القناة محظورة.\nاضغط للفحص");
            } else {
                alertText.setText("⚠️ لم يتم فحص التعليقات.\nاضغط للفحص مرة اخرى");
            }

            alertLayout.addView(alertText);
            alertLayout.setOnClickListener(v -> startScan(fragment, chat));
            contentView.addView(alertLayout, 0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 0, 0, 0, 0));
        }
    }

    public static void startScan(@NonNull BaseFragment fragment, @NonNull TLRPC.User bot) {
        Activity activity = fragment.getParentActivity();
        if (activity == null || bot == null) return;

        final long botId = bot.id;
        if (TelegramNativeGuardHelper.isNativeViolation(bot)) {
            PuregramLog.d("SCAN_START", "Bot has Telegram Native Violation: botId=" + botId + ", skipping AI scan.");
            ChannelScanResult nativeResult = TelegramNativeGuardHelper.buildNativeBanResult(bot);
            if (ContentGuardManager.getInstance().getChannelStatus(botId, bot.username) != ChannelStatus.BLOCKED) {
                CloudChannelSaver.saveToCloud(bot, nativeResult, null);
            }
            showScanResultDialog(fragment, bot, nativeResult);
            return;
        }

        if (ContentGuardManager.getInstance().getChannelStatus(botId, bot.username) == ChannelStatus.UNKNOWN
                && TelegramNativeGuardHelper.isKeywordSuspicious(bot)) {
            PuregramLog.d("SCAN_START", "Explicit keyword hit on bot title/username: botId=" + botId + ", routing to REVIEW without AI scan.");
            ChannelScanResult keywordResult = TelegramNativeGuardHelper.buildKeywordReviewResult(bot);
            CloudChannelSaver.saveToCloud(bot, keywordResult, null);
            showScanResultDialog(fragment, bot, keywordResult);
            return;
        }

        if (!org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().canRescan(botId)) {
            String remaining = org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().formatRemainingTime(botId);
            AlertDialog.Builder cooldownBuilder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
            cooldownBuilder.setTitle("⏳ مهلة إعادة الفحص نشطة");
            cooldownBuilder.setMessage("تم فحص هذا البوت مؤخراً وتأكيد نتيجته.\n\nلحماية استقرار النظام ودقة الفحص، يمكنك إعادة الفحص بعد: " + remaining + ".");
            cooldownBuilder.setPositiveButton(LocaleController.getString(R.string.OK), null);
            fragment.showDialog(cooldownBuilder.create());
            return;
        }

        if (ContentGuardManager.getInstance().isScanning(botId)) {
            return;
        }

        PuregramLog.d("SCAN_START", "Initiating AI bot scan: id=" + bot.id + " (@" + bot.username + ")");
        ContentGuardManager.getInstance().registerScanningChannel(botId);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle("جاري فحص البوت...");

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20));
        layout.setGravity(Gravity.CENTER);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        progressParams.setMargins(0, 0, 0, AndroidUtilities.dp(12));
        progressBar.setLayoutParams(progressParams);

        TextView statusText = new TextView(activity);
        statusText.setText("📡 جاري بدء فحص البوت...");
        statusText.setGravity(Gravity.CENTER);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        statusText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));

        TextView progressDetails = new TextView(activity);
        progressDetails.setText("🤖 فحص الأوامر والوصف...");
        progressDetails.setGravity(Gravity.CENTER);
        progressDetails.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        progressDetails.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        progressDetails.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(12));

        TextView dhikrText = new TextView(activity);
        dhikrText.setText(PuregramConstants.DHIKR_TEXT);
        dhikrText.setGravity(Gravity.CENTER);
        dhikrText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        dhikrText.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
        dhikrText.setPadding(0, AndroidUtilities.dp(10), 0, 0);

        layout.addView(progressBar);
        layout.addView(statusText);
        layout.addView(progressDetails);
        layout.addView(dhikrText);

        final boolean[] isCancelled = new boolean[]{false};
        final CountDownTimer[] timerHolder = new CountDownTimer[1];

        builder.setView(layout);
        builder.setNegativeButton("إلغاء", (dialog, which) -> {
            isCancelled[0] = true;
            if (timerHolder[0] != null) {
                timerHolder[0].cancel();
            }
            ContentGuardManager.getInstance().unregisterScanningChannel(botId);
        });
        AlertDialog progressDialog = builder.create();
        progressDialog.setCancelable(false);
        progressDialog.show();

        AIChannelAnalyzer analyzer = new AIChannelAnalyzer();
        final int watchdogMs = 60000 * Math.max(1, analyzer.getConfiguredDriverCount());

        CountDownTimer timer = new CountDownTimer(watchdogMs, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {}

            @Override
            public void onFinish() {
                try {
                    ContentGuardManager.getInstance().unregisterScanningChannel(botId);
                    progressDialog.dismiss();
                } catch (Exception ignored) {}
            }
        };
        timerHolder[0] = timer;
        timer.start();

        analyzer.analyzeBot(bot, new AIAnalysisCallback() {
            @Override
            public void onSuccess(ChannelScanResult result) {
                ContentGuardManager.getInstance().unregisterScanningChannel(botId);
                org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().recordScan(botId);
                PuregramLog.d("AI_VERDICT", "AI bot verdict received for botId=" + botId + " -> shouldBan=" + result.shouldBan + ", isBanned=" + result.isBanned() + ", failClosedReview=" + result.isFailClosedReview() + ", confidence=" + result.confidence + "%, reason=" + result.reason);
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    showScanResultDialog(fragment, bot, result);
                    CloudChannelSaver.saveToCloud(bot, result, null);
                });
            }

            @Override
            public void onError(String error) {
                ContentGuardManager.getInstance().unregisterScanningChannel(botId);
                PuregramLog.e("AI_ERROR", "AI bot scan error for botId=" + botId + ": " + error);
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    AlertDialog.Builder errorBuilder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
                    errorBuilder.setTitle("خطأ في فحص البوت");
                    errorBuilder.setMessage(error);
                    errorBuilder.setPositiveButton("إعادة المحاولة", (dialog, which) -> {
                        startScan(fragment, bot);
                    });
                    errorBuilder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
                    fragment.showDialog(errorBuilder.create());
                });
            }
        }, new AIProgressCallback() {
            @Override
            public void onProgress(int messagesDownloaded, int totalMessages, int photosDownloaded, int totalPhotos, String status) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (isCancelled[0]) {
                        return;
                    }
                    if (status != null) {
                        statusText.setText(status);
                    }
                });
            }
        });
    }

    public static void showScanResultDialog(BaseFragment fragment, TLRPC.User bot, ChannelScanResult result) {
        Activity activity = fragment.getParentActivity();
        if (activity == null || bot == null || result == null) return;

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());

        if (result.isBanned()) {
            builder.setTitle("🚫 تم حظر البوت");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details
                    + "\n\n⚠️ هذا البوت يخالف معايير النقاء العائلي ولا يمكن استخدامه.");
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        } else if (result.isFailClosedReview()) {
            builder.setTitle("⏳ البوت قيد المراجعة");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details
                    + "\n\nالحكم غير حاسم — البوت مقفل احترازياً، وتم تفعيل مهلة 24 ساعة قبل إعادة الفحص.");
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        } else {
            builder.setTitle("✅ البوت آمن ومقبول");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details);
            builder.setPositiveButton("محادثة البوت", (dialog, which) -> {
                MessagesController mc = MessagesController.getInstance(fragment.getCurrentAccount());
                if (mc != null) {
                    if (mc.dialogMessage != null) {
                        mc.dialogMessage.remove(bot.id);
                    }
                    int classGuid = ConnectionsManager.generateClassGuid();
                    mc.loadMessages(bot.id, 0, true, 30, 0, 0, true, 0, classGuid, 2, 0, 0, 0, 0, 0, false);
                    mc.loadFullUser(bot, classGuid, true);
                }
                if (fragment instanceof ChatActivity) {
                    ChatActivity ca = (ChatActivity) fragment;
                    if (ca.avatarContainer != null) {
                        ca.avatarContainer.checkAndUpdateAvatar();
                    }
                } else {
                    Bundle args = new Bundle();
                    args.putLong("user_id", bot.id);
                    fragment.presentFragment(new ChatActivity(args));
                }
            });
            builder.setNegativeButton("إغلاق", (dialog, which) -> {
                if (fragment instanceof ChatActivity) {
                    ChatActivity ca = (ChatActivity) fragment;
                    if (ca.avatarContainer != null) {
                        ca.avatarContainer.checkAndUpdateAvatar();
                    }
                }
            });
        }
        fragment.showDialog(builder.create());
    }
}

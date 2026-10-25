package org.telegram.messenger.puregram.ui;

import android.app.Activity;
import android.content.Context;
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
import org.telegram.ui.Components.LayoutHelper;

public final class PuregramScanUIHelper {

    public static void startScan(@NonNull BaseFragment fragment, @NonNull TLRPC.Chat chat) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;

        final long canonicalId = PuregramBridge.toCanonicalDialogId(chat.id, org.telegram.messenger.ChatObject.isChannel(chat));
        if (TelegramNativeGuardHelper.isNativeViolation(chat)) {
            PuregramLog.d("SCAN_START", "Channel has Telegram Native Violation: canonicalId=" + canonicalId + ", skipping AI scan.");
            ChannelScanResult nativeResult = TelegramNativeGuardHelper.buildNativeBanResult(chat);
            // Native flags are server-side truth: rescanning an already-BLOCKED
            // channel can never flip the verdict, so skip the redundant cache churn
            // + cloud POST (each rescan tap was re-writing the same blocked row).
            if (ContentGuardManager.getInstance().getChannelStatus(canonicalId, chat.username) != ChannelStatus.BLOCKED) {
                CloudChannelSaver.saveToCloud(chat, nativeResult, null);
            } else {
                PuregramLog.d("SCAN_START", "Already BLOCKED — skipping redundant native re-ban cloud write.");
            }
            showScanResultDialog(fragment, chat, nativeResult);
            return;
        }

        // Curated keyword fast-path (first encounter only): an explicitly-named porn
        // channel goes straight to fail-closed REVIEW without burning an AI round-trip.
        // Gated on UNKNOWN so the "إعادة الفحص" button on a REVIEW channel reaches the
        // real AI scan and can clear a heuristic false-positive.
        if (ContentGuardManager.getInstance().getChannelStatus(canonicalId, chat.username) == ChannelStatus.UNKNOWN
                && TelegramNativeGuardHelper.isKeywordSuspicious(chat)) {
            PuregramLog.d("SCAN_START", "Explicit keyword hit on title/username: canonicalId=" + canonicalId + ", routing to REVIEW without AI scan.");
            ChannelScanResult keywordResult = TelegramNativeGuardHelper.buildKeywordReviewResult(chat);
            CloudChannelSaver.saveToCloud(chat, keywordResult, null);
            showScanResultDialog(fragment, chat, keywordResult);
            return;
        }

        if (ContentGuardManager.getInstance().isScanning(canonicalId)) {
            return;
        }
        PuregramLog.d("SCAN_START", "Initiating AI channel scan: id=" + chat.id + " (canonicalId=" + canonicalId + ", username=@" + chat.username + ", title=" + chat.title + ")");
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
        progressDetails.setText("📝 الرسائل: 0/20  |  🖼️ الصور: 0/5");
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

        builder.setView(layout);
        builder.setNegativeButton("إلغاء", (dialog, which) -> {
            ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
        });
        AlertDialog progressDialog = builder.create();
        progressDialog.setCancelable(false);
        progressDialog.show();

        AIChannelAnalyzer analyzer = new AIChannelAnalyzer();
        // Watchdog must cover the whole fallback chain: 3 configured drivers' worst-case
        // connect+read timeouts (~170s) exceed a fixed 60s, which released isScanning
        // mid-flight and allowed duplicate scans before the verdict arrived.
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
        timer.start();

        analyzer.analyzeChannel(chat, new AIAnalysisCallback() {
            @Override
            public void onSuccess(ChannelScanResult result) {
                ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
                PuregramLog.d("AI_VERDICT", "AI verdict received for canonicalId=" + canonicalId + " -> shouldBan=" + result.shouldBan + ", isBanned=" + result.isBanned() + ", failClosedReview=" + result.isFailClosedReview() + ", confidence=" + result.confidence + "%, reason=" + result.reason);
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    showScanResultDialog(fragment, chat, result);
                    CloudChannelSaver.saveToCloud(chat, result, null);
                });
            }

            @Override
            public void onError(String error) {
                ContentGuardManager.getInstance().unregisterScanningChannel(canonicalId);
                PuregramLog.e("AI_ERROR", "AI scan error for canonicalId=" + canonicalId + ": " + error);
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        timer.cancel();
                        progressDialog.dismiss();
                    } catch (Exception ignored) {}
                    AlertDialog.Builder errorBuilder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
                    errorBuilder.setTitle("خطأ في الفحص");
                    errorBuilder.setMessage(error);
                    errorBuilder.setPositiveButton("إعادة المحاولة", (dialog, which) -> {
                        startScan(fragment, chat);
                    });
                    errorBuilder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
                    fragment.showDialog(errorBuilder.create());
                });
            }
        }, new AIProgressCallback() {
            @Override
            public void onProgress(int messagesDownloaded, int totalMessages, int photosDownloaded, int totalPhotos, String status) {
                AndroidUtilities.runOnUIThread(() -> {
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
                    + "\n\nالحكم غير حاسم — القناة تبقى مقفلة حتى إعادة الفحص.");
            builder.setPositiveButton("إعادة الفحص", (dialog, which) -> {
                startScan(fragment, chat);
            });
            builder.setNegativeButton("رجوع", null);
        } else {
            builder.setTitle("✅ القناة آمنة ومقبولة");
            builder.setMessage("السبب: " + result.reason + "\nالثقة: " + result.confidence + "%\n\n" + result.details);
            builder.setPositiveButton("إعادة تحميل القناة", (dialog, which) -> {
                // REAL reload: drop the stale cached dialog message, then force a
                // fresh server load for the canonical id + full chat info, so the
                // newly-ALLOWED verdict renders without reopening the chat.
                // finishFragment is intentionally NOT called here (allowed path);
                // it stays only on the blockPeer (banned) path above.
                long canonicalId = PuregramBridge.toCanonicalDialogId(chat.id, org.telegram.messenger.ChatObject.isChannel(chat));
                MessagesController mc = MessagesController.getInstance(fragment.getCurrentAccount());
                if (mc != null) {
                    if (mc.dialogMessage != null) {
                        mc.dialogMessage.remove(canonicalId);
                        mc.dialogMessage.remove(-chat.id);
                    }
                    int classGuid = ConnectionsManager.generateClassGuid();
                    mc.loadMessages(canonicalId, 0, true, 30, 0, 0, true, 0, classGuid, 2, 0, 0, 0, 0, 0, false);
                    mc.loadFullChat(chat.id, 0, true);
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
}

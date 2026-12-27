package org.telegram.messenger.puregram.ui;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.puregram.cloud.PuregramReviewRequestManager;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.messenger.puregram.guard.PuregramReviewPolicy;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

/**
 * PuregramGateView: fullscreen fail-closed lock overlay for ChatActivity / TopicsFragment.
 *
 * Shown when {@link org.telegram.messenger.puregram.guard.ChannelAccessGate#decide}
 * returns anything other than ALLOWED for an in-scope chat. Manual scan only —
 * this view never auto-starts an AI scan; the scan button is the only entry point.
 *
 * Theme-only colors, RTL-safe (inherits layout direction, centered gravity).
 */
public class PuregramGateView extends FrameLayout {

    public interface OnScanClickListener {
        void onScanClicked(View v);
    }

    public interface OnReviewRequestClickListener {
        void onReviewRequestClicked(View v);
    }

    private final TextView titleView;
    private final TextView subtitleView;
    private final TextView scanButton;
    private final TextView reviewRequestButton;
    private final TextView hintView;
    private OnScanClickListener scanListener;
    private OnReviewRequestClickListener reviewRequestListener;
    private boolean scanning;
    private boolean isNativeViolation;
    private boolean isForbidden;
    private ChannelAccessGate.Verdict currentVerdict = ChannelAccessGate.Verdict.UNKNOWN;
    private int titleColorKey = Theme.key_windowBackgroundWhiteBlackText;
    private long currentCanonicalId = 0L;

    public PuregramGateView(Context context) {
        super(context);
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        // Block touches to the chat list underneath while locked.
        setClickable(true);
        setFocusable(true);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER);
        // RTL-safe: centered content, symmetric padding, inherits layout direction.
        container.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);
        container.setPadding(AndroidUtilities.dp(32), AndroidUtilities.dp(24), AndroidUtilities.dp(32), AndroidUtilities.dp(24));
        addView(container, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER));

        titleView = new TextView(context);
        titleView.setGravity(Gravity.CENTER);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setText("🔒 غير مفحوصة");
        titleView.setContentDescription("🔒 غير مفحوصة");
        container.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 0, 0, 8));

        subtitleView = new TextView(context);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        subtitleView.setText("لم يتم التحقق من هذه القناة بعد.\nاضغط زر الفحص اليدوي للمتابعة.");
        subtitleView.setContentDescription("لم يتم التحقق من هذه القناة بعد");
        container.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 0, 0, 20));

        scanButton = new TextView(context);
        scanButton.setGravity(Gravity.CENTER);
        scanButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        scanButton.setTypeface(AndroidUtilities.bold());
        scanButton.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
        scanButton.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10), Theme.getColor(Theme.key_featuredStickers_addButton)));
        scanButton.setPadding(AndroidUtilities.dp(28), AndroidUtilities.dp(12), AndroidUtilities.dp(28), AndroidUtilities.dp(12));
        scanButton.setText("فحص القناة يدويًا");
        scanButton.setContentDescription("فحص القناة يدويًا — يبدأ فحص الذكاء الاصطناعي يدويًا");
        scanButton.setOnClickListener(v -> {
            if (scanning) {
                return;
            }
            if (scanListener != null) {
                scanListener.onScanClicked(v);
            }
        });
        container.addView(scanButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 0, 0, 12));

        reviewRequestButton = new TextView(context);
        reviewRequestButton.setGravity(Gravity.CENTER);
        reviewRequestButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        reviewRequestButton.setTypeface(AndroidUtilities.bold());
        reviewRequestButton.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
        reviewRequestButton.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10),
                Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton), 0.12f)));
        reviewRequestButton.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(10), AndroidUtilities.dp(22), AndroidUtilities.dp(10));
        reviewRequestButton.setText("طلب مراجعة يدوية");
        reviewRequestButton.setContentDescription("طلب مراجعة يدوية");
        reviewRequestButton.setVisibility(View.GONE);
        reviewRequestButton.setOnClickListener(v -> {
            if (!reviewRequestButton.isEnabled()) {
                return;
            }
            if (reviewRequestListener != null) {
                reviewRequestListener.onReviewRequestClicked(v);
            }
        });
        container.addView(reviewRequestButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 0, 0, 12));

        hintView = new TextView(context);
        hintView.setGravity(Gravity.CENTER);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hintView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        hintView.setText("لن يتم تحميل أي رسائل حتى يسمح الفحص.\nزر الرجوع يعمل بشكل طبيعي.");
        container.addView(hintView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
    }

    public void setOnScanClickListener(OnScanClickListener listener) {
        this.scanListener = listener;
    }

    public void setOnReviewRequestClickListener(OnReviewRequestClickListener listener) {
        this.reviewRequestListener = listener;
    }

    public void setNativeViolation(boolean nativeViolation) {
        this.isNativeViolation = nativeViolation;
        refreshReviewButtonState();
    }

    public void refreshReviewButtonState() {
        boolean shouldShow = (currentVerdict == ChannelAccessGate.Verdict.BLOCKED
                || currentVerdict == ChannelAccessGate.Verdict.REVIEW)
                && !isNativeViolation
                && !isForbidden
                && currentCanonicalId != 0L;
        if (!shouldShow) {
            reviewRequestButton.setVisibility(View.GONE);
            return;
        }
        reviewRequestButton.setVisibility(View.VISIBLE);
        if (PuregramReviewRequestManager.isRequested(currentCanonicalId)) {
            reviewRequestButton.setText("تم إرسال طلب المراجعة ✓");
            reviewRequestButton.setContentDescription("تم إرسال طلب المراجعة");
            reviewRequestButton.setAlpha(0.65f);
            reviewRequestButton.setEnabled(false);
        } else if (!PuregramReviewPolicy.canSubmitToday()) {
            reviewRequestButton.setText("طلب مراجعة يدوية");
            reviewRequestButton.setContentDescription("طلب مراجعة يدوية — استنفدت الحد اليومي");
            reviewRequestButton.setAlpha(0.85f);
            reviewRequestButton.setEnabled(true);
        } else {
            reviewRequestButton.setText("طلب مراجعة يدوية");
            reviewRequestButton.setContentDescription("طلب مراجعة يدوية");
            reviewRequestButton.setAlpha(1f);
            reviewRequestButton.setEnabled(true);
        }
    }

    public void setReviewRequestSubmitting(boolean submitting) {
        if (submitting) {
            reviewRequestButton.setText("جاري إرسال الطلب...");
            reviewRequestButton.setAlpha(0.6f);
            reviewRequestButton.setEnabled(false);
        } else {
            refreshReviewButtonState();
        }
    }

    public void markReviewRequestSubmitted() {
        if (currentCanonicalId != 0L) {
            PuregramReviewRequestManager.markRequested(currentCanonicalId);
        }
        refreshReviewButtonState();
    }

    public void setVerdictText(boolean blocked) {
        setVerdict(blocked ? ChannelAccessGate.Verdict.BLOCKED : ChannelAccessGate.Verdict.UNKNOWN);
    }

    public long getCanonicalId() {
        return currentCanonicalId;
    }

    public void setCanonicalId(long canonicalId) {
        this.currentCanonicalId = canonicalId;
        refreshReviewButtonState();
    }

    public void setVerdict(ChannelAccessGate.Verdict verdict, long canonicalId) {
        this.currentCanonicalId = canonicalId;
        setVerdict(verdict);
    }

    /** Decide-based setter: maps ChannelAccessGate.decide() verdicts to the lock copies (incl. REVIEW grey-zone). */
    public void setVerdict(ChannelAccessGate.Verdict verdict) {
        if (verdict == null) {
            setUnknown();
            return;
        }
        switch (verdict) {
            case BLOCKED:
                setBlocked();
                break;
            case REVIEW:
                setReview();
                break;
            case SYNCING:
                // Stale TTL / in-flight live query: keep fail-closed copy, show progress.
                setOfflineStale();
                setScanning(true);
                break;
            case ALLOWED:
            case UNKNOWN:
            default:
                setUnknown();
                break;
        }
    }

    public void setUnknown() {
        isForbidden = false;
        currentVerdict = ChannelAccessGate.Verdict.UNKNOWN;
        titleColorKey = Theme.key_windowBackgroundWhiteBlackText;
        titleView.setText("🔒 غير مفحوصة");
        titleView.setContentDescription("🔒 غير مفحوصة");
        titleView.setTextColor(Theme.getColor(titleColorKey));
        subtitleView.setText("لم يتم التحقق من هذه القناة بعد.\nاضغط زر الفحص اليدوي للمتابعة.");
        subtitleView.setContentDescription("لم يتم التحقق من هذه القناة بعد");
        scanButton.setText("فحص القناة يدويًا");
        scanButton.setAlpha(1f);
        refreshReviewButtonState();
    }

    public void setBlocked() {
        isForbidden = false;
        currentVerdict = ChannelAccessGate.Verdict.BLOCKED;
        titleColorKey = Theme.key_text_RedBold;
        titleView.setText("🚫 محظورة");
        titleView.setContentDescription("🚫 محظورة");
        titleView.setTextColor(Theme.getColor(titleColorKey));
        if (currentCanonicalId != 0 && !org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().canRescan(currentCanonicalId)) {
            String remaining = org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().formatRemainingTime(currentCanonicalId);
            subtitleView.setText("هذه القناة تخالف سياسات التطبيق.\nتم الفحص مؤخراً. مهلة إعادة الفحص: " + remaining + ".");
            scanButton.setText("إعادة الفحص (" + remaining + ")");
            scanButton.setAlpha(0.7f);
        } else {
            subtitleView.setText("هذه القناة تخالف سياسات التطبيق.\nيمكنك إعادة الفحص يدويًا.");
            scanButton.setText("فحص القناة يدويًا");
            scanButton.setAlpha(1f);
        }
        subtitleView.setContentDescription("هذه القناة تخالف سياسات التطبيق");
        refreshReviewButtonState();
    }

    /**
     * Grey-zone REVIEW lock: fail-closed like BLOCKED but with the distinct
     * golden copy so users never mistake it for a clean bill of health.
     * Theme-only color ({@link Theme#key_statisticChartLine_golden}), RTL-safe.
     */
    public void setReview() {
        isForbidden = false;
        currentVerdict = ChannelAccessGate.Verdict.REVIEW;
        titleColorKey = Theme.key_statisticChartLine_golden;
        titleView.setText("⚠️ قيد المراجعة");
        titleView.setContentDescription("⚠️ قيد المراجعة");
        titleView.setTextColor(Theme.getColor(titleColorKey));
        if (currentCanonicalId != 0 && !org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().canRescan(currentCanonicalId)) {
            String remaining = org.telegram.messenger.puregram.guard.PuregramCooldownManager.getInstance().formatRemainingTime(currentCanonicalId);
            subtitleView.setText("نتيجة الفحص غير حاسمة وهذه القناة مقفلة مؤقتًا.\nتم الفحص مؤخراً. مهلة إعادة الفحص: " + remaining + ".");
            scanButton.setText("إعادة الفحص (" + remaining + ")");
            scanButton.setAlpha(0.7f);
        } else {
            subtitleView.setText("نتيجة الفحص غير حاسمة وهذه القناة مقفلة مؤقتًا.\nأعد الفحص اليدوي لاحقًا لاتخاذ قرار نهائي.");
            scanButton.setText("فحص القناة يدويًا");
            scanButton.setAlpha(1f);
        }
        subtitleView.setContentDescription("نتيجة الفحص غير حاسمة والقناة مقفلة مؤقتا");
        refreshReviewButtonState();
    }

    /**
     * Dead-channel copy: the chat object is a forbidden shell (deleted/kicked),
     * so no scan can ever succeed — hint the user to leave instead.
     * Header stays visible per user decision; only the body is locked.
     */
    public void setForbidden() {
        isForbidden = true;
        currentVerdict = ChannelAccessGate.Verdict.BLOCKED;
        titleColorKey = Theme.key_windowBackgroundWhiteBlackText;
        titleView.setText("⚠️ القناة غير متاحة");
        titleView.setContentDescription("⚠️ القناة غير متاحة");
        titleView.setTextColor(Theme.getColor(titleColorKey));
        subtitleView.setText("هذه القناة ميتة أو لم تعد متاحة.\nغادر القناة من صفحة معلومات القناة.");
        subtitleView.setContentDescription("هذه القناة ميتة أو لم تعد متاحة");
        reviewRequestButton.setVisibility(View.GONE);
    }

    public void setOfflineStale() {
        isForbidden = false;
        currentVerdict = ChannelAccessGate.Verdict.SYNCING;
        titleColorKey = Theme.key_statisticChartLine_golden;
        titleView.setText("📡 لا اتصال — الحكم السابق منتهي");
        titleView.setContentDescription("📡 لا اتصال — الحكم السابق منتهي");
        titleView.setTextColor(Theme.getColor(titleColorKey));
        subtitleView.setText("تعذّر الوصول إلى السحابة والحكم المحفوظ منتهي الصلاحية.\nأعد المحاولة عند توفر الاتصال أو افحص يدويًا.");
        subtitleView.setContentDescription("تعذر الوصول إلى السحابة والحكم المحفوظ منتهي الصلاحية");
        refreshReviewButtonState();
    }

    public void setScanning(boolean scanning) {
        this.scanning = scanning;
        if (scanning) {
            scanButton.setText("جاري الفحص...");
            scanButton.setAlpha(0.6f);
            scanButton.setContentDescription("جاري الفحص... يرجى الانتظار");
        } else {
            if (currentVerdict == ChannelAccessGate.Verdict.BLOCKED) {
                setBlocked();
            } else if (currentVerdict == ChannelAccessGate.Verdict.REVIEW) {
                setReview();
            } else if (currentVerdict == ChannelAccessGate.Verdict.SYNCING) {
                setOfflineStale();
                scanButton.setText("فحص القناة يدويًا");
                scanButton.setAlpha(1f);
            } else {
                setUnknown();
            }
        }
    }

    public boolean isScanning() {
        return scanning;
    }

    /** Refresh colors on theme change; call from parent updateColors if needed. */
    public void updateColors() {
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        titleView.setTextColor(Theme.getColor(titleColorKey));
        subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        hintView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        scanButton.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
        // Simple flat shape only (no shadows/bitmaps) for 60fps.
        scanButton.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10), Theme.getColor(Theme.key_featuredStickers_addButton)));
        reviewRequestButton.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
        reviewRequestButton.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10),
                Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton), 0.12f)));
    }
}

package org.telegram.messenger.puregram.ui;

import android.content.Context;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.puregram.guard.PuregramReviewPolicy;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CheckBoxSquare;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * Native Telegram BottomSheet for submitting manual unblock appeals and violation reports.
 * Uses Theme.getColor(...) and AndroidUtilities.dp(...) exclusively, with RTL-safe layout
 * and keyboard-safe scrolling.
 */
public class PuregramReviewRequestSheet extends BottomSheet {

    public interface OnSubmitListener {
        void onSubmit(String category, String userReason, PuregramReviewRequestSheet sheet);
    }

    private final PuregramReviewPolicy.RequestType requestType;
    private final String entityLabel;
    private final String entityDisplayName;
    private final OnSubmitListener submitListener;

    private final List<TextView> chipViews = new ArrayList<>();
    private final List<String> chipCategories = new ArrayList<>();

    private String selectedCategory = "";
    private EditText reasonEditText;
    private TextView counterView;
    private TextView validationHintView;
    private CheckBoxSquare pledgeCheckBox;
    private LinearLayout pledgeRow;
    private TextView submitButton;
    private boolean submitting = false;

    public PuregramReviewRequestSheet(
            Context context,
            Theme.ResourcesProvider resourcesProvider,
            PuregramReviewPolicy.RequestType requestType,
            String entityLabel,
            String entityTitle,
            String entityUsername,
            OnSubmitListener submitListener) {
        super(context, true, resourcesProvider);
        this.requestType = requestType != null ? requestType : PuregramReviewPolicy.RequestType.UNBLOCK_APPEAL;
        this.entityLabel = !TextUtils.isEmpty(entityLabel) ? entityLabel : "القناة";
        this.entityDisplayName = buildEntityDisplayName(entityTitle, entityUsername);
        this.submitListener = submitListener;

        setApplyTopPadding(false);
        setApplyBottomPadding(false);
        fixNavigationBar(getSheetColor(Theme.key_dialogBackground));

        buildContent(context);
    }

    private int getSheetColor(int key) {
        return resourcesProvider != null ? Theme.getColor(key, resourcesProvider) : Theme.getColor(key);
    }

    private String buildEntityDisplayName(String title, String username) {
        String cleanTitle = title != null ? title.trim() : "";
        String cleanUser = username != null ? username.trim() : "";
        if (!cleanUser.isEmpty() && !cleanUser.startsWith("@")) {
            cleanUser = "@" + cleanUser;
        }
        if (!cleanTitle.isEmpty() && !cleanUser.isEmpty()) {
            return cleanTitle + " (" + cleanUser + ")";
        }
        if (!cleanTitle.isEmpty()) {
            return cleanTitle;
        }
        if (!cleanUser.isEmpty()) {
            return cleanUser;
        }
        return entityLabel;
    }

    private String getHeaderTitle() {
        if (requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT) {
            if ("المجموعة".equals(entityLabel) || "الجروب".equals(entityLabel)) {
                return "إبلاغ عن مجموعة مخالفة";
            }
            if ("البوت".equals(entityLabel)) {
                return "إبلاغ عن بوت مخالف";
            }
            return "إبلاغ عن قناة مخالفة";
        }
        return "طلب مراجعة يدوية";
    }

    private String getPledgeText() {
        if (requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT) {
            return "أقرّ بأن هذا البلاغ صادق ويهدف لحماية المستخدمين.";
        }
        if ("المجموعة".equals(entityLabel) || "الجروب".equals(entityLabel)) {
            return "أقرّ بأن هذه المجموعة نافعة ولا تحتوي على محتوى مخالف.";
        }
        if ("البوت".equals(entityLabel)) {
            return "أقرّ بأن هذا البوت نافع ولا يحتوي على محتوى مخالف.";
        }
        return "أقرّ بأن هذه القناة نافعة ولا تحتوي على محتوى مخالف.";
    }

    private void buildContent(Context context) {
        ScrollView scrollView = new ScrollView(context);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);
        root.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(10), AndroidUtilities.dp(20), AndroidUtilities.dp(20));
        scrollView.addView(root, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        // Handle indicator pill
        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(2),
                Theme.multAlpha(getSheetColor(Theme.key_windowBackgroundWhiteGrayText), 0.35f)));
        root.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        // Header title
        TextView titleView = new TextView(context);
        titleView.setText(getHeaderTitle());
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
        titleView.setGravity(Gravity.START);
        titleView.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        root.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 4));

        // Entity subtitle
        TextView subtitleView = new TextView(context);
        subtitleView.setText(entityDisplayName);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        subtitleView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        subtitleView.setGravity(Gravity.START);
        subtitleView.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        subtitleView.setMaxLines(2);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 12));

        // Quota badge pill
        int remaining = PuregramReviewPolicy.getRemainingDailyQuota();
        TextView quotaBadge = new TextView(context);
        quotaBadge.setText("المتبقي لك اليوم: " + remaining + " من " + PuregramReviewPolicy.MAX_DAILY_REQUESTS);
        quotaBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        quotaBadge.setTypeface(AndroidUtilities.bold());
        int badgeAccentKey = remaining > 0 ? Theme.key_windowBackgroundWhiteBlueText : Theme.key_text_RedBold;
        quotaBadge.setTextColor(getSheetColor(badgeAccentKey));
        quotaBadge.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(12),
                Theme.multAlpha(getSheetColor(badgeAccentKey), 0.12f)));
        quotaBadge.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));
        quotaBadge.setGravity(Gravity.CENTER);
        root.addView(quotaBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 16));

        // Exhausted daily quota state
        if (remaining <= 0) {
            TextView exhaustedNotice = new TextView(context);
            exhaustedNotice.setText("استنفدت الحد اليومي للطلبات ("
                    + PuregramReviewPolicy.MAX_DAILY_REQUESTS + " من " + PuregramReviewPolicy.MAX_DAILY_REQUESTS
                    + "). يمكنك الإرسال مجدداً غداً.");
            exhaustedNotice.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            exhaustedNotice.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
            exhaustedNotice.setBackground(Theme.createRoundRectDrawable(
                    AndroidUtilities.dp(12),
                    Theme.multAlpha(getSheetColor(Theme.key_windowBackgroundWhiteGrayText), 0.12f)));
            exhaustedNotice.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(14), AndroidUtilities.dp(14), AndroidUtilities.dp(14));
            exhaustedNotice.setGravity(Gravity.START);
            exhaustedNotice.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
            root.addView(exhaustedNotice, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 18));

            TextView closeButton = new TextView(context);
            closeButton.setText("حسناً");
            closeButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            closeButton.setTypeface(AndroidUtilities.bold());
            closeButton.setTextColor(getSheetColor(Theme.key_featuredStickers_buttonText));
            closeButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(12),
                    getSheetColor(Theme.key_featuredStickers_addButton),
                    getSheetColor(Theme.key_featuredStickers_addButtonPressed)));
            closeButton.setGravity(Gravity.CENTER);
            closeButton.setMinHeight(AndroidUtilities.dp(48));
            closeButton.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(13), AndroidUtilities.dp(20), AndroidUtilities.dp(13));
            closeButton.setOnClickListener(v -> dismiss());
            root.addView(closeButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            setCustomView(scrollView);
            return;
        }

        // Category label
        TextView categoryLabel = new TextView(context);
        categoryLabel.setText(requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT
                ? "نوع المخالفة:"
                : "تصنيف " + entityLabel + ":");
        categoryLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        categoryLabel.setTypeface(AndroidUtilities.bold());
        categoryLabel.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
        categoryLabel.setGravity(Gravity.START);
        categoryLabel.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        root.addView(categoryLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 8));

        // 2-column chip grid
        String[] categories = PuregramReviewPolicy.getCategories(requestType);
        LinearLayout chipsContainer = new LinearLayout(context);
        chipsContainer.setOrientation(LinearLayout.VERTICAL);
        chipsContainer.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);

        for (int i = 0; i < categories.length; i += 2) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);

            TextView firstChip = createCategoryChip(context, categories[i]);
            LinearLayout.LayoutParams firstLp = LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 0, 0);
            firstLp.setMarginEnd(AndroidUtilities.dp(4));
            row.addView(firstChip, firstLp);

            if (i + 1 < categories.length) {
                TextView secondChip = createCategoryChip(context, categories[i + 1]);
                LinearLayout.LayoutParams secondLp = LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 0, 0);
                secondLp.setMarginStart(AndroidUtilities.dp(4));
                row.addView(secondChip, secondLp);
            } else {
                View spacer = new View(context);
                LinearLayout.LayoutParams spacerLp = LayoutHelper.createLinear(0, 1, 1f, Gravity.CENTER_VERTICAL, 0, 0, 0, 0);
                spacerLp.setMarginStart(AndroidUtilities.dp(4));
                row.addView(spacer, spacerLp);
            }

            chipsContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }
        root.addView(chipsContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Reason label
        TextView reasonLabel = new TextView(context);
        reasonLabel.setText(requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT
                ? "اشرح المخالفة باختصار:"
                : "لماذا تعتقد أن الحظر غير صحيح؟");
        reasonLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        reasonLabel.setTypeface(AndroidUtilities.bold());
        reasonLabel.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
        reasonLabel.setGravity(Gravity.START);
        reasonLabel.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        root.addView(reasonLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 0, 0, 8));

        // Multiline EditText
        reasonEditText = new EditText(context);
        reasonEditText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonEditText.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        reasonEditText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PuregramReviewPolicy.MAX_REASON_LENGTH)});
        reasonEditText.setMinLines(3);
        reasonEditText.setMaxLines(5);
        reasonEditText.setGravity(Gravity.START | Gravity.TOP);
        reasonEditText.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        reasonEditText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        reasonEditText.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
        reasonEditText.setHintTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        reasonEditText.setHint(requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT
                ? "اكتب وصفاً واضحاً للمخالفة (15 حرفاً على الأقل)..."
                : "اكتب سبباً واضحاً ومختصراً لطلب المراجعة (15 حرفاً على الأقل)...");
        reasonEditText.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(10),
                Theme.multAlpha(getSheetColor(Theme.key_windowBackgroundWhiteGrayText), 0.12f)));
        reasonEditText.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        reasonEditText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateValidationState();
            }
        });
        root.addView(reasonEditText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        // Counter & inline feedback row
        LinearLayout feedbackRow = new LinearLayout(context);
        feedbackRow.setOrientation(LinearLayout.HORIZONTAL);
        feedbackRow.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);
        feedbackRow.setGravity(Gravity.CENTER_VERTICAL);

        validationHintView = new TextView(context);
        validationHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        validationHintView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        validationHintView.setGravity(Gravity.START);
        validationHintView.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        LinearLayout.LayoutParams hintLp = LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 0, 0);
        hintLp.setMarginEnd(AndroidUtilities.dp(8));
        feedbackRow.addView(validationHintView, hintLp);

        counterView = new TextView(context);
        counterView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        counterView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        counterView.setGravity(Gravity.END);
        counterView.setTextDirection(View.TEXT_DIRECTION_LTR);
        feedbackRow.addView(counterView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        root.addView(feedbackRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Pledge checkbox row
        pledgeRow = new LinearLayout(context);
        pledgeRow.setOrientation(LinearLayout.HORIZONTAL);
        pledgeRow.setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);
        pledgeRow.setGravity(Gravity.CENTER_VERTICAL);
        pledgeRow.setMinimumHeight(AndroidUtilities.dp(48));
        pledgeRow.setBackground(Theme.getSelectorDrawable(false));
        pledgeRow.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10));

        pledgeCheckBox = new CheckBoxSquare(context, true, resourcesProvider);
        pledgeCheckBox.setColors(
                Theme.key_dialogCheckboxSquareUnchecked,
                Theme.key_dialogCheckboxSquareBackground,
                Theme.key_dialogCheckboxSquareCheck);
        LinearLayout.LayoutParams checkLp = LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 0, 0);
        checkLp.setMarginEnd(AndroidUtilities.dp(10));
        pledgeRow.addView(pledgeCheckBox, checkLp);

        TextView pledgeLabel = new TextView(context);
        pledgeLabel.setText(getPledgeText());
        pledgeLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        pledgeLabel.setTextColor(getSheetColor(Theme.key_dialogTextBlack));
        pledgeLabel.setGravity(Gravity.START);
        pledgeLabel.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        pledgeRow.addView(pledgeLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        pledgeRow.setOnClickListener(v -> {
            if (submitting) {
                return;
            }
            pledgeCheckBox.setChecked(!pledgeCheckBox.isChecked(), true);
            updateValidationState();
        });
        root.addView(pledgeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 16));

        // Primary submit button
        submitButton = new TextView(context);
        submitButton.setText(getSubmitButtonIdleText());
        submitButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        submitButton.setTypeface(AndroidUtilities.bold());
        submitButton.setTextColor(getSheetColor(Theme.key_featuredStickers_buttonText));
        submitButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                AndroidUtilities.dp(12),
                getSheetColor(Theme.key_featuredStickers_addButton),
                getSheetColor(Theme.key_featuredStickers_addButtonPressed)));
        submitButton.setGravity(Gravity.CENTER);
        submitButton.setMinHeight(AndroidUtilities.dp(48));
        submitButton.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(13), AndroidUtilities.dp(20), AndroidUtilities.dp(13));
        submitButton.setOnClickListener(v -> {
            if (submitting) {
                return;
            }
            String reason = reasonEditText != null ? reasonEditText.getText().toString() : "";
            boolean pledged = pledgeCheckBox != null && pledgeCheckBox.isChecked();
            PuregramReviewPolicy.ValidationResult validation =
                    PuregramReviewPolicy.validate(requestType, selectedCategory, reason, pledged);
            if (!validation.valid) {
                updateValidationState();
                return;
            }
            if (submitListener != null) {
                setSubmitting(true);
                submitListener.onSubmit(selectedCategory, PuregramReviewPolicy.normalizeReason(reason), this);
            }
        });
        root.addView(submitButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        updateChipStyles();
        updateValidationState();
        setCustomView(scrollView);
    }

    private TextView createCategoryChip(Context context, String category) {
        TextView chip = new TextView(context);
        chip.setText(category);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setGravity(Gravity.CENTER);
        chip.setMaxLines(2);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMinHeight(AndroidUtilities.dp(48));
        chip.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(10), AndroidUtilities.dp(10), AndroidUtilities.dp(10));
        chip.setOnClickListener(v -> {
            if (submitting) {
                return;
            }
            selectedCategory = category;
            updateChipStyles();
            updateValidationState();
        });
        chipViews.add(chip);
        chipCategories.add(category);
        return chip;
    }

    private void updateChipStyles() {
        int activeBg = getSheetColor(Theme.key_featuredStickers_addButton);
        int activePressed = getSheetColor(Theme.key_featuredStickers_addButtonPressed);
        int activeText = getSheetColor(Theme.key_featuredStickers_buttonText);
        int inactiveBg = Theme.multAlpha(getSheetColor(Theme.key_windowBackgroundWhiteGrayText), 0.14f);
        int inactivePressed = Theme.multAlpha(getSheetColor(Theme.key_windowBackgroundWhiteGrayText), 0.24f);
        int inactiveText = getSheetColor(Theme.key_windowBackgroundWhiteBlackText);

        for (int i = 0; i < chipViews.size(); i++) {
            TextView chip = chipViews.get(i);
            String category = chipCategories.get(i);
            boolean selected = !TextUtils.isEmpty(selectedCategory) && selectedCategory.equals(category);
            chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(10),
                    selected ? activeBg : inactiveBg,
                    selected ? activePressed : inactivePressed));
            chip.setTextColor(selected ? activeText : inactiveText);
        }
    }

    private String getSubmitButtonIdleText() {
        return requestType == PuregramReviewPolicy.RequestType.VIOLATION_REPORT
                ? "إرسال البلاغ"
                : "إرسال الطلب";
    }

    private void updateValidationState() {
        if (reasonEditText == null || counterView == null || validationHintView == null || submitButton == null) {
            return;
        }
        String rawReason = reasonEditText.getText() != null ? reasonEditText.getText().toString() : "";
        int meaningfulLen = PuregramReviewPolicy.countMeaningfulChars(rawReason);
        boolean pledged = pledgeCheckBox != null && pledgeCheckBox.isChecked();

        counterView.setText(meaningfulLen + " / " + PuregramReviewPolicy.MAX_REASON_LENGTH);

        PuregramReviewPolicy.ValidationResult result =
                PuregramReviewPolicy.validate(requestType, selectedCategory, rawReason, pledged);
        if (meaningfulLen == 0) {
            validationHintView.setText("0 / " + PuregramReviewPolicy.MIN_REASON_LENGTH + " حرفاً على الأقل");
            validationHintView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        } else if (meaningfulLen < PuregramReviewPolicy.MIN_REASON_LENGTH) {
            validationHintView.setText(meaningfulLen + " / " + PuregramReviewPolicy.MIN_REASON_LENGTH + " حرفاً على الأقل");
            validationHintView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteGrayText));
        } else if (!result.valid && result.errorKind == PuregramReviewPolicy.ValidationErrorKind.PLEDGE) {
            validationHintView.setText(result.errorMessage);
            validationHintView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteBlueText));
        } else if (!result.valid) {
            validationHintView.setText(result.errorMessage);
            validationHintView.setTextColor(getSheetColor(Theme.key_text_RedBold));
        } else {
            validationHintView.setText("البيانات جاهزة للإرسال ✓");
            validationHintView.setTextColor(getSheetColor(Theme.key_windowBackgroundWhiteBlueText));
        }

        if (!submitting) {
            submitButton.setEnabled(result.valid);
            submitButton.setAlpha(result.valid ? 1f : 0.45f);
            submitButton.setText(getSubmitButtonIdleText());
        }
    }

    public void setSubmitting(boolean submitting) {
        this.submitting = submitting;
        setCancelable(!submitting);
        if (reasonEditText != null) {
            reasonEditText.setEnabled(!submitting);
        }
        if (pledgeRow != null) {
            pledgeRow.setEnabled(!submitting);
        }
        if (pledgeCheckBox != null) {
            pledgeCheckBox.setDisabled(submitting);
        }
        for (TextView chip : chipViews) {
            chip.setEnabled(!submitting);
        }
        if (submitButton != null) {
            if (submitting) {
                submitButton.setEnabled(false);
                submitButton.setAlpha(0.6f);
                submitButton.setText("جاري الإرسال...");
            } else {
                updateValidationState();
            }
        }
    }

    @Override
    protected boolean canDismissWithSwipe() {
        return !submitting;
    }
}

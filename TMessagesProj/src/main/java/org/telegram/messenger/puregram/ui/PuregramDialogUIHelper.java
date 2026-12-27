package org.telegram.messenger.puregram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.UpdateAppearance;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.puregram.guard.ChannelAccessGate;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ForegroundColorSpanThemable;

/**
 * PuregramDialogUIHelper: lightweight, O(1) RAM-only helper for dialog list
 * status masking and avatar shielding.
 *
 * <p>Contracts:
 * <ul>
 *   <li>Strictly RAM-only: uses {@link ChannelAccessGate#decide} and
 *       {@link ChannelAccessGate#decideBot}; never performs disk or network I/O.</li>
 *   <li>Single-source-of-truth theming: exclusively uses {@code Theme.getColor(Theme.key_...)}.</li>
 *   <li>Zero allocations inside {@link ShieldAvatarDrawable#draw(Canvas)}.</li>
 *   <li>RTL-safe Arabic copy.</li>
 * </ul>
 */
public final class PuregramDialogUIHelper {

    private static final float ICON_SIZE_RATIO = 0.52f;

    private PuregramDialogUIHelper() {
    }

    /**
     * Resolves the non-ALLOWED Puregram verdict for a dialog row in O(1) from RAM.
     * Returns {@code null} when the dialog is out of scope (1-to-1 human chats,
     * secret chats, community channel) or currently {@link ChannelAccessGate.Verdict#ALLOWED}.
     */
    @Nullable
    public static ChannelAccessGate.Verdict resolveDialogVerdict(@Nullable TLRPC.Chat chat,
                                                                 @Nullable TLRPC.User user) {
        return resolveDialogVerdict(UserConfig.selectedAccount, chat, user);
    }

    /**
     * Account-scoped variant of {@link #resolveDialogVerdict(TLRPC.Chat, TLRPC.User)}.
     */
    @Nullable
    public static ChannelAccessGate.Verdict resolveDialogVerdict(int account,
                                                                 @Nullable TLRPC.Chat chat,
                                                                 @Nullable TLRPC.User user) {
        if (chat != null && ChannelAccessGate.isChatInScope(account, chat)) {
            long canonicalId = ChannelAccessGate.canonicalIdForChat(account, chat);
            ChannelAccessGate.Verdict verdict = ChannelAccessGate.decide(account, canonicalId, chat.username, chat);
            return verdict == ChannelAccessGate.Verdict.ALLOWED ? null : verdict;
        }
        if (user != null && ChannelAccessGate.isBotInScope(user)) {
            long botId = ChannelAccessGate.canonicalIdForBot(user);
            ChannelAccessGate.Verdict verdict = ChannelAccessGate.decideBot(botId, user.username, user);
            return verdict == ChannelAccessGate.Verdict.ALLOWED ? null : verdict;
        }
        return null;
    }

    /**
     * Returns a themed localized status preview line replacing message/draft/typing text
     * for non-ALLOWED dialogs.
     */
    public static CharSequence getStatusPreviewText(@NonNull ChannelAccessGate.Verdict verdict,
                                                    @Nullable Theme.ResourcesProvider resourcesProvider) {
        final String text;
        final int colorKey;
        final boolean ensureLightContrast;
        switch (verdict) {
            case BLOCKED:
                text = LocaleController.getString(R.string.PuregramDialogStatusBlocked);
                colorKey = Theme.key_text_RedBold;
                ensureLightContrast = false;
                break;
            case REVIEW:
                text = LocaleController.getString(R.string.PuregramDialogStatusReview);
                colorKey = Theme.key_statisticChartLine_golden;
                ensureLightContrast = true;
                break;
            case SYNCING:
                text = LocaleController.getString(R.string.PuregramDialogStatusSyncing);
                colorKey = Theme.key_windowBackgroundWhiteGrayText;
                ensureLightContrast = false;
                break;
            case UNKNOWN:
            default:
                text = LocaleController.getString(R.string.PuregramDialogStatusUnknown);
                colorKey = Theme.key_windowBackgroundWhiteBlueText;
                ensureLightContrast = false;
                break;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        Object span = ensureLightContrast
                ? new ContrastAdjustedColorSpan(colorKey, resourcesProvider)
                : new ForegroundColorSpanThemable(colorKey, resourcesProvider);
        sb.setSpan(span, 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    /**
     * Creates a lightweight circular shield avatar drawable for non-ALLOWED dialogs.
     * Passing this as the placeholder with {@code null} {@code ImageLocation} ensures
     * zero remote avatar bytes are fetched or rendered.
     */
    public static Drawable createShieldAvatarDrawable(@NonNull Context context,
                                                      @NonNull ChannelAccessGate.Verdict verdict,
                                                      @Nullable Theme.ResourcesProvider resourcesProvider) {
        final int bgColorKey;
        final @DrawableRes int iconRes;
        switch (verdict) {
            case BLOCKED:
                bgColorKey = Theme.key_text_RedBold;
                iconRes = R.drawable.msg_block;
                break;
            case REVIEW:
                bgColorKey = Theme.key_statisticChartLine_golden;
                iconRes = R.drawable.msg_info;
                break;
            case SYNCING:
            case UNKNOWN:
            default:
                bgColorKey = Theme.key_avatar_backgroundBlue;
                iconRes = R.drawable.msg_secret;
                break;
        }
        return new ShieldAvatarDrawable(context, bgColorKey, iconRes, resourcesProvider);
    }

    /**
     * Lightweight circular shield drawable with pre-allocated Paint/icon and
     * zero object allocations during steady-state {@link #draw(Canvas)}.
     */
    private static final class ShieldAvatarDrawable extends Drawable {

        private final int bgColorKey;
        private final @Nullable Theme.ResourcesProvider resourcesProvider;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final @Nullable Drawable icon;

        private int lastBgColor;
        private int lastIconColor;
        private int alpha = 255;
        private @Nullable ColorFilter externalColorFilter;
        private float cx;
        private float cy;
        private float radius;

        ShieldAvatarDrawable(@NonNull Context context,
                             int bgColorKey,
                             @DrawableRes int iconRes,
                             @Nullable Theme.ResourcesProvider resourcesProvider) {
            this.bgColorKey = bgColorKey;
            this.resourcesProvider = resourcesProvider;
            Drawable loaded = ContextCompat.getDrawable(context, iconRes);
            this.icon = loaded != null ? loaded.mutate() : null;
            refreshColors(true);
        }

        private void refreshColors(boolean force) {
            int bgColor = Theme.getColor(bgColorKey, resourcesProvider);
            int iconColor = AndroidUtilities.computePerceivedBrightness(bgColor) > 0.65f
                    ? Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider)
                    : Theme.getColor(Theme.key_featuredStickers_buttonText, resourcesProvider);
            if (force || bgColor != lastBgColor) {
                lastBgColor = bgColor;
                bgPaint.setColor(bgColor);
                bgPaint.setAlpha((bgColor >>> 24) * alpha / 255);
            }
            if (icon != null && (force || iconColor != lastIconColor)) {
                lastIconColor = iconColor;
                if (externalColorFilter != null) {
                    icon.setColorFilter(externalColorFilter);
                } else {
                    icon.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN));
                }
            }
        }

        @Override
        protected void onBoundsChange(@NonNull Rect bounds) {
            super.onBoundsChange(bounds);
            int w = bounds.width();
            int h = bounds.height();
            cx = bounds.exactCenterX();
            cy = bounds.exactCenterY();
            float minDim = Math.min(w, h);
            radius = minDim * 0.5f;
            if (icon != null) {
                int iconSize = Math.round(minDim * ICON_SIZE_RATIO);
                int left = Math.round(cx - iconSize * 0.5f);
                int top = Math.round(cy - iconSize * 0.5f);
                icon.setBounds(left, top, left + iconSize, top + iconSize);
            }
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            if (getBounds().isEmpty() || radius <= 0f) {
                return;
            }
            refreshColors(false);
            canvas.drawCircle(cx, cy, radius, bgPaint);
            if (icon != null) {
                icon.draw(canvas);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            if (this.alpha == alpha) {
                return;
            }
            this.alpha = alpha;
            bgPaint.setAlpha(alpha);
            if (icon != null) {
                icon.setAlpha(alpha);
            }
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            externalColorFilter = colorFilter;
            bgPaint.setColorFilter(colorFilter);
            if (icon != null) {
                if (colorFilter != null) {
                    icon.setColorFilter(colorFilter);
                } else {
                    refreshColors(true);
                }
            }
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return AndroidUtilities.dp(56);
        }

        @Override
        public int getIntrinsicHeight() {
            return AndroidUtilities.dp(56);
        }
    }

    /**
     * Theme-aware text span that darkens bright accent tokens (e.g. golden REVIEW text)
     * against light dialog backgrounds without hardcoding hex colors.
     */
    private static final class ContrastAdjustedColorSpan extends CharacterStyle implements UpdateAppearance {

        private final int colorKey;
        private final @Nullable Theme.ResourcesProvider resourcesProvider;

        ContrastAdjustedColorSpan(int colorKey, @Nullable Theme.ResourcesProvider resourcesProvider) {
            this.colorKey = colorKey;
            this.resourcesProvider = resourcesProvider;
        }

        @Override
        public void updateDrawState(@NonNull TextPaint textPaint) {
            int baseColor = Theme.getColor(colorKey, resourcesProvider);
            int surfaceColor = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider);
            if (AndroidUtilities.computePerceivedBrightness(surfaceColor) > 0.65f) {
                int darkText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider);
                baseColor = ColorUtils.blendARGB(baseColor, darkText, 0.48f);
            }
            float paintAlpha = textPaint.getAlpha() / 255f;
            int color = Theme.multAlpha(baseColor, paintAlpha);
            if (textPaint.getColor() != color) {
                textPaint.setColor(color);
            }
        }
    }
}

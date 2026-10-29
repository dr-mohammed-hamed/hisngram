package org.telegram.messenger.puregram.guard;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;

import java.util.regex.Pattern;

/**
 * Helper for fast-path Telegram Native violation detection and automated enforcement.
 *
 * Checks native flags (scam, fake) and restriction reasons (sensitive, porn, adult, etc.)
 * across any platform, while excluding non-adult reasons (copyright, local-laws).
 */
public final class TelegramNativeGuardHelper {

    private TelegramNativeGuardHelper() {
    }

    /**
     * Inspects a {@link TLRPC.Chat} for native violations.
     *
     * @param chat the chat to inspect
     * @return true if the chat is flagged by Telegram as scam, fake, or has an adult/sensitive restriction reason
     */
    public static boolean isNativeViolation(TLRPC.Chat chat) {
        if (chat == null) {
            return false;
        }
        if (chat.scam || chat.fake) {
            return true;
        }
        if (chat.restriction_reason != null && !chat.restriction_reason.isEmpty()) {
            for (int i = 0; i < chat.restriction_reason.size(); i++) {
                TLRPC.RestrictionReason r = chat.restriction_reason.get(i);
                if (r == null || r.reason == null) {
                    continue;
                }
                String reasonLower = r.reason.toLowerCase();
                // Exclude non-adult reasons (copyright, local-laws)
                if (reasonLower.contains("copyright") || reasonLower.contains("local-laws")) {
                    continue;
                }
                if (reasonLower.contains("sensitive") ||
                    reasonLower.contains("porn") ||
                    reasonLower.contains("porno") ||
                    reasonLower.contains("nsfw") ||
                    reasonLower.contains("adult")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Builds a {@link ChannelScanResult} representing a native ban with 100% confidence.
     *
     * @param chat the chat that violated native policies
     * @return populated ChannelScanResult with provider="Telegram-Native"
     */
    public static ChannelScanResult buildNativeBanResult(TLRPC.Chat chat) {
        ChannelScanResult result = new ChannelScanResult();
        result.shouldBan = true;
        result.confidence = 100;
        result.provider = "Telegram-Native";

        if (chat == null) {
            result.reason = "محتوى مقيد من قبل تيليجرام";
            return result;
        }

        String detailsText = "";
        String matchedAdultReason = null;
        if (chat.restriction_reason != null && !chat.restriction_reason.isEmpty()) {
            for (int i = 0; i < chat.restriction_reason.size(); i++) {
                TLRPC.RestrictionReason r = chat.restriction_reason.get(i);
                if (r == null) {
                    continue;
                }
                String reasonLower = r.reason != null ? r.reason.toLowerCase() : "";
                if (reasonLower.contains("copyright") || reasonLower.contains("local-laws")) {
                    continue;
                }
                if (reasonLower.contains("sensitive") ||
                    reasonLower.contains("porn") ||
                    reasonLower.contains("porno") ||
                    reasonLower.contains("nsfw") ||
                    reasonLower.contains("adult")) {
                    matchedAdultReason = r.reason;
                    if (r.text != null && !r.text.isEmpty()) {
                        detailsText = r.text;
                    }
                    break;
                }
            }
            if (detailsText.isEmpty() && matchedAdultReason != null) {
                for (int i = 0; i < chat.restriction_reason.size(); i++) {
                    TLRPC.RestrictionReason r = chat.restriction_reason.get(i);
                    if (r == null || r.reason == null) continue;
                    String rLower = r.reason.toLowerCase();
                    if (rLower.contains("copyright") || rLower.contains("local-laws")) continue;
                    if (r.text != null && !r.text.isEmpty()) {
                        detailsText = r.text;
                        break;
                    }
                }
            }
        }

        if (chat.scam) {
            result.reason = "تم تصنيف القناة كاحتيال من قبل تيليجرام (Scam)";
            result.detectedContent.add("scam");
        } else if (chat.fake) {
            result.reason = "تم تصنيف القناة كحساب مزيف أو منتحل من قبل تيليجرام (Fake)";
            result.detectedContent.add("fake");
        } else if (matchedAdultReason != null) {
            result.reason = "محتوى غير لائق / حساس للبالغين (+18) مقيد من قبل تيليجرام";
            result.detectedContent.add(matchedAdultReason);
        } else {
            result.reason = "محتوى مقيد من قبل تيليجرام";
            result.detectedContent.add("native_restriction");
        }

        result.details = detailsText;
        return result;
    }

    /**
     * Resolves the canonical id, logs the violation, and triggers auto-ban locally and on the cloud.
     *
     * @param chat the chat to ban
     */
    public static void autoBanAndSyncCloud(TLRPC.Chat chat) {
        if (chat == null) {
            return;
        }
        long canonicalId = ChannelAccessGate.toCanonicalId(chat.id, ChatObject.isChannel(chat));
        PuregramLog.d("NATIVE_GUARD", "Auto-banning channel due to native Telegram violation: canonicalId=" + canonicalId
                + ", username=" + chat.username + ", title=" + chat.title + ", scam=" + chat.scam + ", fake=" + chat.fake);
        ChannelScanResult banResult = buildNativeBanResult(chat);
        CloudChannelSaver.saveToCloud(chat, banResult, null);
    }

    // Curated unambiguous tokens only — "sex"/"adult" are deliberately excluded
    // (Sussex / sex-education / adult-education false positives). Latin tokens are
    // word-boundary matched so substring hits like "xxxxl" never fire.
    private static final Pattern LATIN_EXPLICIT_PATTERN =
            Pattern.compile("\\b(porn|porno|pornhub|xxx|nsfw|hentai)\\b");
    private static final String[] ARABIC_EXPLICIT_TOKENS = {"اباحي", "إباحي", "أباحي", "سكس"};

    // Dedicated bot fast-path tokens (Gambling, Dating, Video platform scrapers, Adult) with word boundaries
    private static final Pattern LATIN_BOT_SUSPICIOUS_PATTERN =
            Pattern.compile("\\b(porn|porno|pornhub|xxx|nsfw|hentai|casino|bet|betting|roulette|chatroulette|dating|ytdl|tiktokdl|youtubedl)\\b");
    private static final String[] ARABIC_BOT_SUSPICIOUS_TOKENS = {
            "اباحي", "إباحي", "أباحي", "سكس",
            "كازينو", "روليت", "مراهنات", "قمار",
            "دردشة_عشوائية", "شات_عشوائي", "تعارف",
            "تنزيل_يوتيوب", "تحميل_تيك_توك"
    };

    /**
     * Heuristic on username/title only (never message content). NOT a ban signal:
     * callers route hits to fail-closed REVIEW, where a real AI rescan can clear a
     * heuristic false-positive.
     */
    public static boolean isKeywordSuspicious(TLRPC.Chat chat) {
        if (chat == null) {
            return false;
        }
        String title = chat.title != null ? chat.title.toLowerCase() : "";
        String username = chat.username != null ? chat.username.toLowerCase() : "";
        String combined = title + " " + username;
        if (LATIN_EXPLICIT_PATTERN.matcher(combined).find()) {
            return true;
        }
        for (String token : ARABIC_EXPLICIT_TOKENS) {
            if (combined.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds a REVIEW-tier result for a keyword hit: shouldBan + conf&lt;80 keeps the
     * channel fail-closed while marking it rescanable rather than globally banned.
     */
    public static ChannelScanResult buildKeywordReviewResult(TLRPC.Chat chat) {
        ChannelScanResult result = new ChannelScanResult();
        result.shouldBan = true;
        result.confidence = 60;
        result.provider = "Puregram-Heuristic";
        result.reason = "اسم أو معرف القناة يتضمن مصطلحات إباحية صريحة — قيد المراجعة";
        result.details = "Keyword heuristic (curated word-boundary list) matched the channel title/username.";
        if (chat != null && chat.username != null && !chat.username.isEmpty()) {
            result.detectedContent.add("@" + chat.username);
        }
        return result;
    }

    public static boolean isNativeViolation(TLRPC.User user) {
        if (user == null) {
            return false;
        }
        if (user.scam || user.fake) {
            return true;
        }
        if (user.restriction_reason != null && !user.restriction_reason.isEmpty()) {
            for (int i = 0; i < user.restriction_reason.size(); i++) {
                TLRPC.RestrictionReason r = user.restriction_reason.get(i);
                if (r == null || r.reason == null) {
                    continue;
                }
                String reasonLower = r.reason.toLowerCase();
                if (reasonLower.contains("copyright") || reasonLower.contains("local-laws")) {
                    continue;
                }
                if (reasonLower.contains("sensitive") ||
                    reasonLower.contains("porn") ||
                    reasonLower.contains("porno") ||
                    reasonLower.contains("nsfw") ||
                    reasonLower.contains("adult")) {
                    return true;
                }
            }
        }
        return false;
    }

    public static ChannelScanResult buildNativeBanResult(TLRPC.User user) {
        ChannelScanResult result = new ChannelScanResult();
        result.shouldBan = true;
        result.confidence = 100;
        result.provider = "Telegram-Native";

        if (user == null) {
            result.reason = "محتوى مقيد من قبل تيليجرام";
            return result;
        }

        String detailsText = "";
        String matchedAdultReason = null;
        if (user.restriction_reason != null && !user.restriction_reason.isEmpty()) {
            for (int i = 0; i < user.restriction_reason.size(); i++) {
                TLRPC.RestrictionReason r = user.restriction_reason.get(i);
                if (r == null || r.reason == null) continue;
                String reasonLower = r.reason.toLowerCase();
                if (reasonLower.contains("copyright") || reasonLower.contains("local-laws")) continue;
                if (reasonLower.contains("sensitive") ||
                    reasonLower.contains("porn") ||
                    reasonLower.contains("porno") ||
                    reasonLower.contains("nsfw") ||
                    reasonLower.contains("adult")) {
                    matchedAdultReason = r.reason;
                    if (r.text != null && !r.text.isEmpty()) {
                        detailsText = r.text;
                    }
                    break;
                }
            }
        }

        if (user.scam) {
            result.reason = "تم تصنيف الحساب كاحتيال من قبل تيليجرام (Scam)";
            result.detectedContent.add("scam");
        } else if (user.fake) {
            result.reason = "تم تصنيف الحساب كحساب مزيف أو منتحل من قبل تيليجرام (Fake)";
            result.detectedContent.add("fake");
        } else if (matchedAdultReason != null) {
            result.reason = "محتوى غير لائق / حساس للبالغين (+18) مقيد من قبل تيليجرام";
            result.detectedContent.add(matchedAdultReason);
        } else {
            result.reason = "محتوى مقيد من قبل تيليجرام";
            result.detectedContent.add("native_restriction");
        }

        result.details = detailsText;
        return result;
    }

    public static void autoBanBotAndSyncCloud(TLRPC.User user) {
        if (user == null) {
            return;
        }
        long botId = user.id;
        PuregramLog.d("NATIVE_GUARD", "Auto-banning bot due to native Telegram violation: botId=" + botId
                + ", username=" + user.username + ", scam=" + user.scam + ", fake=" + user.fake);
        ChannelScanResult banResult = buildNativeBanResult(user);
        CloudChannelSaver.saveToCloud(user, banResult, null);
    }

    public static boolean isKeywordSuspicious(TLRPC.User user) {
        if (user == null) {
            return false;
        }
        String firstName = user.first_name != null ? user.first_name.toLowerCase() : "";
        String lastName = user.last_name != null ? user.last_name.toLowerCase() : "";
        String username = user.username != null ? user.username.toLowerCase() : "";
        String combined = firstName + " " + lastName + " " + username;
        String combinedSpaces = combined.replace('_', ' ').replace('-', ' ');
        if (LATIN_BOT_SUSPICIOUS_PATTERN.matcher(combined).find() || LATIN_BOT_SUSPICIOUS_PATTERN.matcher(combinedSpaces).find()) {
            return true;
        }
        for (String token : ARABIC_BOT_SUSPICIOUS_TOKENS) {
            if (combined.contains(token) || combinedSpaces.contains(token.replace('_', ' '))) {
                return true;
            }
        }
        return false;
    }

    public static ChannelScanResult buildKeywordReviewResult(TLRPC.User user) {
        ChannelScanResult result = new ChannelScanResult();
        result.shouldBan = true;
        result.confidence = 60;
        result.provider = "Puregram-Heuristic";
        result.reason = "اسم أو معرف البوت يتضمن مصطلحات محظورة (إباحية / قمار / تعارف / سحب فيديو) — قيد المراجعة";
        result.details = "Keyword heuristic (curated word-boundary list) matched the bot title/username.";
        if (user != null && user.username != null && !user.username.isEmpty()) {
            result.detectedContent.add("@" + user.username);
        }
        return result;
    }
}

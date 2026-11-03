package org.telegram.messenger.puregram.guard;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.puregram.cloud.CloudChannelSaver;
import org.telegram.messenger.puregram.model.ChannelScanResult;
import org.telegram.messenger.puregram.util.PuregramLog;
import org.telegram.tgnet.TLRPC;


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
}

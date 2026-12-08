import { ScanPayload } from "../types";

const MAX_DESCRIPTION_LENGTH = 600;
const MAX_MESSAGES_COUNT = 18;
const MAX_MESSAGE_LENGTH = 300;

function truncateText(text: string, maxLength: number): string {
  if (text.length <= maxLength) {
    return text;
  }
  return `${text.slice(0, maxLength)}...`;
}

export function formatScanSummary(payload: ScanPayload): string {
  const isBot = Boolean(payload.isBot);
  const entityHeader = isBot
    ? "نوع الكيان: بوت (Telegram Bot)\nتنبيه فحص أمني: هذا الكيان عبارة عن بوت تيليجرام. يجب فحص وصفه وأوامره وسلوكه والتحقق بدقة من خلوه من مخالفات البوتات: القمار والمراهنات (Gambling/Betting)، وبوتات التعارف والمواعدة والدردشة العشوائية (Dating/Anonymous Chat)، وبوتات البحث والتنزيل وسحب الفيديو من منصات المقاطع (YouTube, TikTok, Instagram Video Downloaders)."
    : "نوع الكيان: قناة / مجموعة (Channel / Group)";

  const lines: string[] = [
    "=== بيانات الكيان المراد فحصه ===",
    entityHeader,
    `المعرف: ${payload.channelId}`,
    `الاسم / العنوان: ${payload.title}`
  ];

  if (payload.username) {
    lines.push(`اسم المستخدم: @${payload.username}`);
  }

  if (payload.description) {
    const trimmedDesc = payload.description.trim();
    if (trimmedDesc.length > 0) {
      lines.push(`الوصف: ${truncateText(trimmedDesc, MAX_DESCRIPTION_LENGTH)}`);
    }
  }

  lines.push("\n=== عينات الرسائل والأوامر المنشورة حديثاً ===");

  const messages = Array.isArray(payload.messages) ? payload.messages : [];
  if (messages.length > 0) {
    messages.slice(0, MAX_MESSAGES_COUNT).forEach((msg, idx) => {
      const normalized = typeof msg === "string" ? msg.trim() : String(msg ?? "").trim();
      lines.push(`[${idx + 1}] ${truncateText(normalized, MAX_MESSAGE_LENGTH)}`);
    });
  } else {
    lines.push("(لا توجد رسائل نصية متاحة)");
  }

  return lines.join("\n");
}

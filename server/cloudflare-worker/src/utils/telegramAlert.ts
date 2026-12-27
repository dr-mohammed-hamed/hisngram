import { Env, ReviewRequestType } from "../types";

const ALERT_TTL_MS = 1_800_000; // 30 minutes
const ALERT_TTL_SECONDS = 1800;
const REVIEW_ALERT_TTL_MS = 21_600_000; // 6 hours
const REVIEW_ALERT_TTL_SECONDS = 21_600;
const TELEGRAM_TIMEOUT_MS = 6000;
const MAX_ERROR_SNIPPET_LENGTH = 250;
const MAX_REVIEW_REASON_LENGTH = 300;
const MAX_THROTTLE_ENTRIES = 2000;
const REVIEW_MILESTONE_COOLDOWN_MS = 5 * 60 * 1000; // 5 minutes minimum cooldown even on milestones
const REVIEW_MILESTONE_COOLDOWN_SECONDS = 300;
const DEFAULT_DASHBOARD_URL = "https://admin.hisn.uk";
const USERNAME_PATTERN = /^[A-Za-z0-9_]{3,64}$/;

const memoryAlertThrottle = new Map<string, number>();
const memoryReviewAlertThrottle = new Map<string, number>();

export interface ReviewRequestNotificationData {
  channelId: string;
  numericId?: number;
  title: string;
  username: string;
  currentStatus: string;
  requestType: ReviewRequestType;
  category: string;
  userReason: string;
  aiReason: string;
  requestCount: number;
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

function truncateText(value: string, maxLength: number): string {
  const normalized = value.replace(/\s+/g, " ").trim();
  if (normalized.length <= maxLength) {
    return normalized;
  }
  return `${normalized.slice(0, maxLength - 1)}…`;
}

function translateStatus(status: string): string {
  const normalized = status.trim().toLowerCase();
  if (normalized === "blocked") {
    return "محظورة";
  }
  if (normalized === "allowed") {
    return "مسموحة";
  }
  return "قيد المراجعة";
}

function redactBotToken(message: string): string {
  return message.replace(/bot[^/\s]+/gi, "bot[REDACTED]");
}

function extractStatusCode(errorMsg: string): string {
  const match =
    errorMsg.match(/\bHTTP\s+([45]\d{2})\b/i) ??
    errorMsg.match(/\b(401|402|403|404|429|5\d{2})\b/);

  if (!match) {
    return "ERR";
  }

  const code = match[1];
  return code.startsWith("5") ? "5xx" : code;
}

function pruneExpiredMemoryEntries(map: Map<string, number>, now: number, ttlMs: number): void {
  for (const [key, timestamp] of map.entries()) {
    if (now - timestamp >= ttlMs) {
      map.delete(key);
    }
  }
  while (map.size > MAX_THROTTLE_ENTRIES) {
    const oldestKey = map.keys().next().value;
    if (oldestKey === undefined) {
      break;
    }
    map.delete(oldestKey);
  }
}

export async function notifyProviderFailure(
  env: Env,
  providerName: string,
  errorMsg: string,
  channelId: string
): Promise<void> {
  const token = env.ALERT_BOT_TOKEN?.trim();
  const chatId = env.ALERT_CHAT_ID?.trim();
  if (!token || !chatId) {
    return;
  }

  const now = Date.now();
  pruneExpiredMemoryEntries(memoryAlertThrottle, now, ALERT_TTL_MS);

  const code = extractStatusCode(errorMsg);
  const throttleKey = `alert_sent:${providerName}:${code}`;

  const lastAlertAt = memoryAlertThrottle.get(throttleKey);
  if (lastAlertAt !== undefined && now - lastAlertAt < ALERT_TTL_MS) {
    return;
  }

  if (env.CHANNELS_CACHE_KV) {
    try {
      const kvValue = await env.CHANNELS_CACHE_KV.get(throttleKey);
      if (kvValue !== null) {
        memoryAlertThrottle.set(throttleKey, now);
        return;
      }
    } catch (kvErr: unknown) {
      const kvMsg = kvErr instanceof Error ? kvErr.message : String(kvErr);
      console.warn(`[TelegramAlert] KV read failed for ${throttleKey}: ${kvMsg}`);
    }
  }

  // Reserve in-memory slot during in-flight fetch to prevent same-isolate stampede
  memoryAlertThrottle.set(throttleKey, now);

  const errorSnippet = errorMsg.replace(/\s+/g, " ").trim().slice(0, MAX_ERROR_SNIPPET_LENGTH);
  const timestamp = new Date(now).toISOString();
  const text = [
    "تنبيه فشل مزود الفحص - Puregram Guard",
    `المزود: ${providerName}`,
    `الرمز: ${code}`,
    `القناة: ${channelId}`,
    `الوقت: ${timestamp}`,
    `الخطأ: ${errorSnippet}`
  ].join("\n");

  try {
    const response = await fetch(`https://api.telegram.org/bot${token}/sendMessage`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json; charset=utf-8"
      },
      body: JSON.stringify({
        chat_id: chatId,
        text
      }),
      signal: AbortSignal.timeout(TELEGRAM_TIMEOUT_MS)
    });

    if (!response.ok) {
      memoryAlertThrottle.delete(throttleKey);
      const errBody = await response.text().catch(() => "");
      console.warn(`[TelegramAlert] Telegram API HTTP ${response.status}: ${redactBotToken(errBody).slice(0, 200)}`);
      return;
    }

    if (env.CHANNELS_CACHE_KV) {
      try {
        await env.CHANNELS_CACHE_KV.put(throttleKey, "1", {
          expirationTtl: ALERT_TTL_SECONDS
        });
      } catch (kvErr: unknown) {
        const kvMsg = kvErr instanceof Error ? kvErr.message : String(kvErr);
        console.warn(`[TelegramAlert] KV write failed for ${throttleKey}: ${kvMsg}`);
      }
    }
  } catch (fetchErr: unknown) {
    memoryAlertThrottle.delete(throttleKey);
    const rawMsg = fetchErr instanceof Error ? fetchErr.message : String(fetchErr);
    const safeMsg = redactBotToken(rawMsg);
    console.warn(`[TelegramAlert] Failed to send alert: ${safeMsg}`);
  }
}

export async function notifyReviewRequest(
  env: Env,
  data: ReviewRequestNotificationData
): Promise<void> {
  const reviewToken = env.REVIEW_BOT_TOKEN?.trim();
  const reviewChatId = env.REVIEW_CHAT_ID?.trim();
  const useReviewBot = Boolean(reviewToken && reviewChatId);
  const token = useReviewBot ? reviewToken : env.ALERT_BOT_TOKEN?.trim();
  const chatId = useReviewBot ? reviewChatId : env.ALERT_CHAT_ID?.trim();
  if (!token || !chatId) {
    return;
  }

  const now = Date.now();
  pruneExpiredMemoryEntries(memoryReviewAlertThrottle, now, REVIEW_ALERT_TTL_MS);

  const throttleKey = `review_alert:${data.requestType}:${data.channelId}`;
  const isMilestone =
    data.requestCount <= 1 ||
    data.requestCount === 3 ||
    data.requestCount === 5 ||
    data.requestCount % 10 === 0;
  const milestoneBucket = data.requestCount <= 1 ? "1" : String(data.requestCount);
  const milestoneKey = `review_alert_ms:${data.requestType}:${data.channelId}:${milestoneBucket}`;

  if (isMilestone) {
    const lastMsAt = memoryReviewAlertThrottle.get(milestoneKey);
    if (lastMsAt !== undefined && now - lastMsAt < REVIEW_MILESTONE_COOLDOWN_MS) {
      return;
    }
    if (env.CHANNELS_CACHE_KV) {
      try {
        const kvMsValue = await env.CHANNELS_CACHE_KV.get(milestoneKey);
        if (kvMsValue !== null) {
          memoryReviewAlertThrottle.set(milestoneKey, now);
          return;
        }
      } catch (kvErr: unknown) {
        const kvMsg = kvErr instanceof Error ? kvErr.message : String(kvErr);
        console.warn(`[ReviewAlert] KV read failed for ${milestoneKey}: ${kvMsg}`);
      }
    }
  } else {
    const lastAlertAt = memoryReviewAlertThrottle.get(throttleKey);
    if (lastAlertAt !== undefined && now - lastAlertAt < REVIEW_ALERT_TTL_MS) {
      return;
    }

    if (env.CHANNELS_CACHE_KV) {
      try {
        const kvValue = await env.CHANNELS_CACHE_KV.get(throttleKey);
        if (kvValue !== null) {
          memoryReviewAlertThrottle.set(throttleKey, now);
          return;
        }
      } catch (kvErr: unknown) {
        const kvMsg = kvErr instanceof Error ? kvErr.message : String(kvErr);
        console.warn(`[ReviewAlert] KV read failed for ${throttleKey}: ${kvMsg}`);
      }
    }
  }

  // Reserve in-memory slot during in-flight fetch to avoid duplicate sends within one isolate
  memoryReviewAlertThrottle.set(throttleKey, now);
  if (isMilestone) {
    memoryReviewAlertThrottle.set(milestoneKey, now);
  }

  const header =
    data.requestType === "violation_report"
      ? "🚨 <b>بلاغ عن محتوى مخالف - حصن جرام</b>"
      : "🔓 <b>طلب مراجعة يدوية - حصن جرام</b>";

  const isBot = (data.numericId ?? Number(data.channelId)) > 0;
  const entityWord = isBot ? "البوت" : "القناة / المجموعة";
  const idLabel = isBot ? "رقم البوت" : "المعرّف الرقمي";

  const cleanUsername = data.username.trim().replace(/^@+/, "");
  const cleanTitle = data.title.trim();
  const cleanCategory = data.category.trim();
  const cleanUserReason = truncateText(data.userReason, MAX_REVIEW_REASON_LENGTH);
  const cleanAiReason = truncateText(data.aiReason, MAX_REVIEW_REASON_LENGTH);
  const statusLabel = translateStatus(data.currentStatus);

  const lines: string[] = [header, ""];
  if (cleanTitle) {
    lines.push(`<b>${entityWord}:</b> ${escapeHtml(cleanTitle)}`);
  }
  if (cleanUsername) {
    lines.push(`<b>المعرّف:</b> @${escapeHtml(cleanUsername)}`);
  }
  lines.push(`<b>${idLabel}:</b> <code>${escapeHtml(data.channelId)}</code>`);
  lines.push(`<b>الحالة الحالية:</b> ${escapeHtml(statusLabel)}`);
  lines.push(`<b>عدد الطلبات:</b> ${data.requestCount}`);
  if (cleanCategory) {
    lines.push(`<b>التصنيف:</b> ${escapeHtml(cleanCategory)}`);
  }
  if (cleanUserReason) {
    lines.push(`<b>سبب المستخدم:</b> ${escapeHtml(cleanUserReason)}`);
  }
  if (cleanAiReason) {
    lines.push(`<b>سبب الفحص الآلي:</b> ${escapeHtml(cleanAiReason)}`);
  }

  const rawDashboardUrl = (env.ADMIN_DASHBOARD_URL ?? "").trim().replace(/\/+$/, "");
  const dashboardBaseUrl = rawDashboardUrl.startsWith("https://")
    ? rawDashboardUrl
    : DEFAULT_DASHBOARD_URL;

  const inlineKeyboard: Array<Array<{ text: string; url: string }>> = [
    [
      {
        text: "فتح طلبات المراجعة في لوحة الإدارة",
        url: `${dashboardBaseUrl}/?tab=reviews`
      }
    ]
  ];

  if (USERNAME_PATTERN.test(cleanUsername)) {
    inlineKeyboard.push([
      {
        text: "معاينة في تيليجرام",
        url: `https://t.me/${cleanUsername}`
      }
    ]);
  }

  try {
    const response = await fetch(`https://api.telegram.org/bot${token}/sendMessage`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json; charset=utf-8"
      },
      body: JSON.stringify({
        chat_id: chatId,
        text: lines.join("\n"),
        parse_mode: "HTML",
        disable_web_page_preview: true,
        reply_markup: {
          inline_keyboard: inlineKeyboard
        }
      }),
      signal: AbortSignal.timeout(TELEGRAM_TIMEOUT_MS)
    });

    if (!response.ok) {
      memoryReviewAlertThrottle.delete(throttleKey);
      if (isMilestone) {
        memoryReviewAlertThrottle.delete(milestoneKey);
      }
      const errBody = await response.text().catch(() => "");
      console.warn(
        `[ReviewAlert] Telegram API HTTP ${response.status}: ${redactBotToken(errBody).slice(0, 200)}`
      );
      return;
    }

    if (env.CHANNELS_CACHE_KV) {
      try {
        if (isMilestone) {
          await env.CHANNELS_CACHE_KV.put(milestoneKey, String(now), {
            expirationTtl: REVIEW_MILESTONE_COOLDOWN_SECONDS
          });
        } else {
          await env.CHANNELS_CACHE_KV.put(throttleKey, String(now), {
            expirationTtl: REVIEW_ALERT_TTL_SECONDS
          });
        }
      } catch (kvErr: unknown) {
        const kvMsg = kvErr instanceof Error ? kvErr.message : String(kvErr);
        console.warn(`[ReviewAlert] KV write failed: ${kvMsg}`);
      }
    }
  } catch (fetchErr: unknown) {
    memoryReviewAlertThrottle.delete(throttleKey);
    if (isMilestone) {
      memoryReviewAlertThrottle.delete(milestoneKey);
    }
    const rawMsg = fetchErr instanceof Error ? fetchErr.message : String(fetchErr);
    console.warn(`[ReviewAlert] Failed to send review alert: ${redactBotToken(rawMsg)}`);
  }
}

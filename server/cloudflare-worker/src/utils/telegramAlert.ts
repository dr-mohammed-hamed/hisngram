import { Env } from "../types";

const ALERT_TTL_MS = 1_800_000; // 30 minutes
const ALERT_TTL_SECONDS = 1800;
const TELEGRAM_TIMEOUT_MS = 6000;
const MAX_ERROR_SNIPPET_LENGTH = 250;

const memoryAlertThrottle = new Map<string, number>();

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

function pruneExpiredMemoryEntries(now: number): void {
  for (const [key, timestamp] of memoryAlertThrottle.entries()) {
    if (now - timestamp >= ALERT_TTL_MS) {
      memoryAlertThrottle.delete(key);
    }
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
  pruneExpiredMemoryEntries(now);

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

  memoryAlertThrottle.set(throttleKey, now);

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
      const errBody = await response.text().catch(() => "");
      console.warn(`[TelegramAlert] Telegram API HTTP ${response.status}: ${errBody.slice(0, 200)}`);
    }
  } catch (fetchErr: unknown) {
    const rawMsg = fetchErr instanceof Error ? fetchErr.message : String(fetchErr);
    const safeMsg = rawMsg.replace(/bot[^/\s]+/gi, "bot[REDACTED]");
    console.warn(`[TelegramAlert] Failed to send alert: ${safeMsg}`);
  }
}

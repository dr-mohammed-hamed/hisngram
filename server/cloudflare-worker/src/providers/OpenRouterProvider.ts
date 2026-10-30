import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";
import { SYSTEM_INSTRUCTION } from "../constants";

export class OpenRouterProvider implements ILLMProvider {
  name = "OpenRouter";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.OPENROUTER_API_KEY;
    if (!apiKey) {
      throw new Error("OPENROUTER_API_KEY is not configured in worker environment");
    }

    const hasImage = Boolean(payload.imageBase64 && payload.imageBase64.length > 0);
    const defaultModel = hasImage ? "google/gemini-2.0-flash-001" : "openrouter/free";
    const model = (env as any).OPENROUTER_MODEL || defaultModel;
    const summaryText = this.formatSummary(payload);

    const userContent: Array<{ type: string; text?: string; image_url?: { url: string } }> = [
      {
        type: "text",
        text: summaryText
      }
    ];

    if (hasImage && !model.includes("llama-3.3") && !model.includes("llama-3.1") && model !== "openrouter/free") {
      const mime = payload.imageMimeType || "image/jpeg";
      userContent.push({
        type: "image_url",
        image_url: {
          url: `data:${mime};base64,${payload.imageBase64}`
        }
      });
    }

    const requestBody = {
      model,
      messages: [
        { role: "system", content: SYSTEM_INSTRUCTION },
        { role: "user", content: userContent }
      ],
      response_format: { type: "json_object" },
      temperature: 0.1,
      max_tokens: 1024
    };

    const response = await fetch("https://openrouter.ai/api/v1/chat/completions", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${apiKey}`,
        "Content-Type": "application/json; charset=utf-8",
        "HTTP-Referer": "https://puregram.app",
        "X-Title": "Puregram Content Guard"
      },
      body: JSON.stringify(requestBody),
      signal: AbortSignal.timeout(10000)
    });

    if (!response.ok) {
      const err = await response.text();
      throw new Error(`OpenRouter HTTP ${response.status}: ${err}`);
    }

    const data = (await response.json()) as any;
    const content = data?.choices?.[0]?.message?.content;
    if (!content) {
      throw new Error("OpenRouter returned empty response");
    }

    return this.parseVerdict(content);
  }

  private formatSummary(payload: ScanPayload): string {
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
    if (payload.username) lines.push(`اسم المستخدم: @${payload.username}`);
    if (payload.description) lines.push(`الوصف: ${payload.description}`);
    lines.push("\n=== عينات الرسائل والأوامر المنشورة حديثاً ===");
    if (payload.messages && payload.messages.length > 0) {
      payload.messages.slice(0, 25).forEach((msg, idx) => {
        lines.push(`[${idx + 1}] ${msg}`);
      });
    } else {
      lines.push("(لا توجد رسائل نصية متاحة)");
    }
    return lines.join("\n");
  }

  private parseVerdict(rawContent: string): ScanVerdict {
    let clean = rawContent.trim();
    if (clean.includes("<think>")) {
      clean = clean.replace(/<think>[\s\S]*?(?:<\/think>|$)/gi, "").trim();
    }
    clean = clean.replace(/```(?:json)?/gi, "").replace(/```/g, "").trim();

    const start = clean.indexOf("{");
    const end = clean.lastIndexOf("}");
    if (start === -1 || end <= start) {
      throw new Error(`Failed to locate JSON object in OpenRouter response: ${clean.substring(0, 100)}`);
    }

    const parsed = JSON.parse(clean.substring(start, end + 1));
    return {
      shouldBan: Boolean(parsed.shouldBan),
      reason: String(parsed.reason || "لا يوجد سبب محدد"),
      confidence: typeof parsed.confidence === "number" ? parsed.confidence : 0,
      details: String(parsed.details || ""),
      detectedContent: Array.isArray(parsed.detectedContent) ? parsed.detectedContent.map(String) : []
    };
  }
}

import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";

const SYSTEM_INSTRUCTION =
  "أنت نظام ذكاء اصطناعي أمني لفحص وتصنيف قنوات ومجموعات تيليجرام لحماية الأسرة.\n" +
  "افحص المحتوى بدقة لكشف أي مواد محظورة:\n" +
  "1. المحتوى الإباحي الصريح أو العري.\n" +
  "2. الإثارة والإيحاءات الجنسية.\n" +
  "3. الرقص الفاضح.\n" +
  "4. ترويج الدعارة والاحتيال.\n" +
  "أجب حصراً بصيغة JSON:\n" +
  '{"shouldBan": boolean, "reason": string, "confidence": integer, "details": string, "detectedContent": [string]}';

export class OpenRouterProvider implements ILLMProvider {
  name = "OpenRouter";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.OPENROUTER_API_KEY;
    if (!apiKey) {
      throw new Error("OPENROUTER_API_KEY is not configured in worker environment");
    }

    const hasImage = Boolean(payload.imageBase64 && payload.imageBase64.length > 0);
    const defaultModel = hasImage ? "google/gemini-2.0-flash-001" : "meta-llama/llama-3.3-70b-instruct";
    const model = (env as any).OPENROUTER_MODEL || defaultModel;
    const summaryText = this.formatSummary(payload);

    const userContent: Array<{ type: string; text?: string; image_url?: { url: string } }> = [
      {
        type: "text",
        text: summaryText
      }
    ];

    if (hasImage && !model.includes("llama-3.3") && !model.includes("llama-3.1")) {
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
      body: JSON.stringify(requestBody)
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
    const lines: string[] = [
      "=== بيانات القناة ===",
      `معرف القناة: ${payload.channelId}`,
      `اسم القناة: ${payload.title}`
    ];
    if (payload.username) lines.push(`المعرف: @${payload.username}`);
    if (payload.description) lines.push(`الوصف: ${payload.description}`);
    lines.push("\n=== عينات الرسائل الحديثة ===");
    if (payload.messages && payload.messages.length > 0) {
      payload.messages.slice(0, 25).forEach((msg, idx) => {
        lines.push(`[${idx + 1}] ${msg}`);
      });
    }
    return lines.join("\n");
  }

  private parseVerdict(rawContent: string): ScanVerdict {
    let clean = rawContent.trim();
    if (clean.includes("<think>")) {
      clean = clean.replace(/<think>[\s\S]*?<\/think>/g, "").trim();
    }
    if (clean.startsWith("```json")) {
      clean = clean.substring(7);
    } else if (clean.startsWith("```")) {
      clean = clean.substring(3);
    }
    if (clean.endsWith("```")) {
      clean = clean.substring(0, clean.length - 3);
    }
    clean = clean.trim();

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

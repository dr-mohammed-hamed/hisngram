import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";

const SYSTEM_INSTRUCTION =
  "أنت نظام ذكاء اصطناعي متخصص في تحليل قنوات ومجموعات وبوتات تيليجرام وتصنيفها بدقة لحماية الأطفال والأسرة.\n" +
  "مهمتك فحص المحتوى وكشف أي مواد محظورة:\n" +
  "1. المحتوى الإباحي الصريح أو العري.\n" +
  "2. المحتوى الإيحائي أو المثير أو إبراز المفاتن.\n" +
  "3. مقاطع أو تعليم الرقص الفاضح.\n" +
  "4. الترويج للدعارة أو الاحتيال.\n" +
  "أجب حصراً بصيغة JSON التالية:\n" +
  '{"shouldBan": boolean, "reason": string, "confidence": integer, "details": string, "detectedContent": [string]}';

export class GroqProvider implements ILLMProvider {
  name = "Groq";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.GROQ_API_KEY;
    if (!apiKey) {
      throw new Error("GROQ_API_KEY is not configured in worker environment");
    }

    const model = (env as any).GROQ_MODEL || "qwen/qwen3.8-27b";
    const summaryText = this.formatSummary(payload);

    const requestBody = {
      model,
      messages: [
        { role: "system", content: SYSTEM_INSTRUCTION },
        { role: "user", content: summaryText }
      ],
      response_format: { type: "json_object" },
      temperature: 0.1,
      max_tokens: 1024
    };

    const response = await fetch("https://api.groq.com/openai/v1/chat/completions", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${apiKey}`,
        "Content-Type": "application/json; charset=utf-8",
        "User-Agent": "PuregramGuard/2.0"
      },
      body: JSON.stringify(requestBody)
    });

    if (!response.ok) {
      const errorText = await response.text();
      throw new Error(`Groq HTTP ${response.status}: ${errorText}`);
    }

    const data = (await response.json()) as any;
    const content = data?.choices?.[0]?.message?.content;
    if (!content) {
      throw new Error("Groq returned empty response");
    }

    return this.parseVerdict(content);
  }

  private formatSummary(payload: ScanPayload): string {
    const lines: string[] = [
      "=== بيانات القناة المراد فحصها ===",
      `معرف القناة: ${payload.channelId}`,
      `عنوان القناة: ${payload.title}`
    ];
    if (payload.username) lines.push(`المعرف: @${payload.username}`);
    if (payload.description) lines.push(`الوصف: ${payload.description}`);
    lines.push("\n=== عينات الرسائل المنشورة حديثاً ===");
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
      throw new Error(`Failed to locate JSON object in Groq response: ${clean.substring(0, 100)}`);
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

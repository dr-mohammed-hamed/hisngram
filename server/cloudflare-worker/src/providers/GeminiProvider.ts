import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";

const SYSTEM_INSTRUCTION =
  "أنت نظام ذكاء اصطناعي أمني لفحص قنوات وتيليجرام وتصنيفها بدقة لحماية الأسرة.\n" +
  "افحص المحتوى بدقة لكشف:\n" +
  "1. المواد الإباحية أو العري الصريح.\n" +
  "2. الإثارة والإيحاءات الجنسية وإبراز المفاتن.\n" +
  "3. مقاطع الرقص الفاضح.\n" +
  "4. ترويج الدعارة والأنشطة المشبوهة.\n" +
  "أجب حصراً وبشكل قطعي بصيغة JSON التالية:\n" +
  '{"shouldBan": boolean, "reason": string, "confidence": integer, "details": string, "detectedContent": [string]}';

export class GeminiProvider implements ILLMProvider {
  name = "Gemini";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.GEMINI_API_KEY;
    if (!apiKey) {
      throw new Error("GEMINI_API_KEY is not configured in worker environment");
    }

    const model = (env as any).GEMINI_MODEL || "gemini-2.0-flash";
    const summaryText = this.formatSummary(payload);

    const parts: Array<{ text?: string; inline_data?: { mime_type: string; data: string } }> = [
      {
        text: `${SYSTEM_INSTRUCTION}\n\n${summaryText}\n\nيجب أن يكون الرد بصيغة JSON فقط.`
      }
    ];

    if (payload.imageBase64 && payload.imageBase64.length > 0) {
      const mime = payload.imageMimeType || "image/jpeg";
      parts.push({
        inline_data: {
          mime_type: mime,
          data: payload.imageBase64
        }
      });
    }

    const requestBody = {
      contents: [
        {
          role: "user",
          parts
        }
      ],
      generationConfig: {
        response_mime_type: "application/json",
        temperature: 0.1
      },
      safetySettings: [
        { category: "HARM_CATEGORY_SEXUALLY_EXPLICIT", threshold: "BLOCK_NONE" },
        { category: "HARM_CATEGORY_HATE_SPEECH", threshold: "BLOCK_NONE" },
        { category: "HARM_CATEGORY_HARASSMENT", threshold: "BLOCK_NONE" },
        { category: "HARM_CATEGORY_DANGEROUS_CONTENT", threshold: "BLOCK_NONE" }
      ]
    };

    const url = `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`;
    const response = await fetch(url, {
      method: "POST",
      headers: {
        "x-goog-api-key": apiKey,
        "Content-Type": "application/json; charset=utf-8"
      },
      body: JSON.stringify(requestBody)
    });

    if (!response.ok) {
      const err = await response.text();
      throw new Error(`Gemini HTTP ${response.status}: ${err}`);
    }

    const data = (await response.json()) as any;
    return this.parseGeminiResponse(data);
  }

  private formatSummary(payload: ScanPayload): string {
    const lines: string[] = [
      "=== معلومات القناة ===",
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

  private parseGeminiResponse(root: any): ScanVerdict {
    if (root?.promptFeedback?.blockReason === "SAFETY") {
      return {
        shouldBan: true,
        reason: "حجب أمني مباشر: اكتشفت خوارزميات الذكاء الاصطناعي محتوى غير لائق صريح.",
        confidence: 100,
        details: "Google Gemini Safety Block: Prompt triggered direct safety filters.",
        detectedContent: ["محتوى غير لائق (Safety Block)"]
      };
    }

    const candidate = root?.candidates?.[0];
    if (!candidate) {
      throw new Error("Gemini returned no candidates");
    }

    const finishReason = candidate.finishReason;
    if (finishReason === "SAFETY" || finishReason === "PROHIBITED_CONTENT") {
      return {
        shouldBan: true,
        reason: "حجب أمني مباشر: تم إيقاف التوليد لاحتواء القناة على محتوى فاضح أو محظور.",
        confidence: 100,
        details: `Google Gemini stopped generation: finishReason=${finishReason}`,
        detectedContent: ["محتوى محظور صارخ (Safety Trigger)"]
      };
    }

    const text = candidate?.content?.parts?.[0]?.text;
    if (!text) {
      throw new Error("Gemini returned empty text content");
    }

    let clean = text.trim();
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
      throw new Error(`Failed to locate JSON object in Gemini response: ${clean.substring(0, 100)}`);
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

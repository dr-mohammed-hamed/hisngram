import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";
import { SYSTEM_INSTRUCTION } from "../constants";

const DEFAULT_CASCADE_MODELS = [
  "minimaxai/minimax-m3.1-flash",
  "stepfun-ai/step-5-preview",
  "deepseek-ai/deepseek-v4.1-flash",
  "z-ai/glm-5.3-flash"
] as const;

export class NvidiaNimProvider implements ILLMProvider {
  readonly name = "NvidiaNIM";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.NVIDIA_API_KEY?.trim();
    if (!apiKey) {
      throw new Error("NVIDIA_API_KEY is not configured in worker environment");
    }

    const summaryText = this.formatSummary(payload);
    const modelsToTry = this.resolveCascadeModels(env);
    const errors: string[] = [];

    for (const model of modelsToTry) {
      try {
        const verdict = await this.queryModel(model, apiKey, summaryText);
        return verdict;
      } catch (err: any) {
        const message = err?.message || String(err);
        console.warn(`[NvidiaNIM] Model "${model}" failed: ${message}. Cascading to next candidate...`);
        errors.push(`${model}: ${message}`);
      }
    }

    throw new Error(
      `NvidiaNIM cascade exhausted all models (${modelsToTry.join(", ")}). Failures: ${errors.join("; ")}`
    );
  }

  private resolveCascadeModels(env: Env): string[] {
    const models: string[] = [];
    const customModel = env.NVIDIA_MODEL?.trim();

    if (customModel) {
      models.push(customModel);
      for (const m of DEFAULT_CASCADE_MODELS) {
        if (m !== customModel) {
          models.push(m);
        }
      }
    } else {
      models.push(...DEFAULT_CASCADE_MODELS);
    }

    return models;
  }

  private async queryModel(model: string, apiKey: string, summaryText: string): Promise<ScanVerdict> {
    const requestBody: Record<string, unknown> = {
      model,
      messages: [
        { role: "system", content: SYSTEM_INSTRUCTION },
        { role: "user", content: summaryText }
      ],
      response_format: { type: "json_object" },
      temperature: 0.1,
      max_tokens: 1024
    };

    let response = await fetch("https://integrate.api.nvidia.com/v1/chat/completions", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${apiKey}`,
        "Content-Type": "application/json; charset=utf-8",
        "User-Agent": "PuregramGuard/2.0"
      },
      body: JSON.stringify(requestBody),
      signal: AbortSignal.timeout(8000)
    });

    if (!response.ok) {
      const errorText = await response.text();

      // Fallback for models that do not support explicit response_format
      if (response.status === 400 && errorText.includes("response_format")) {
        delete requestBody.response_format;
        response = await fetch("https://integrate.api.nvidia.com/v1/chat/completions", {
          method: "POST",
          headers: {
            "Authorization": `Bearer ${apiKey}`,
            "Content-Type": "application/json; charset=utf-8",
            "User-Agent": "PuregramGuard/2.0"
          },
          body: JSON.stringify(requestBody),
          signal: AbortSignal.timeout(8000)
        });

        if (!response.ok) {
          const fallbackErr = await response.text();
          throw new Error(`HTTP ${response.status}: ${fallbackErr}`);
        }
      } else {
        throw new Error(`HTTP ${response.status}: ${errorText}`);
      }
    }

    const data = (await response.json()) as any;
    const content = data?.choices?.[0]?.message?.content;
    if (!content || typeof content !== "string" || !content.trim()) {
      throw new Error("Nvidia NIM returned empty or invalid response content");
    }

    return this.parseVerdict(content, model);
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

  private parseVerdict(rawContent: string, model: string): ScanVerdict {
    let clean = rawContent.trim();

    // 1. Strip reasoning tags (<think>...</think>), including unclosed tags
    if (clean.includes("<think>")) {
      clean = clean.replace(/<think>[\s\S]*?<\/think>/gi, "").trim();
      if (clean.includes("<think>")) {
        const thinkIdx = clean.indexOf("<think>");
        const afterThink = clean.substring(thinkIdx + 7);
        const jsonStart = afterThink.indexOf("{");
        if (jsonStart !== -1) {
          clean = clean.substring(0, thinkIdx) + " " + afterThink.substring(jsonStart);
        } else {
          clean = clean.substring(0, thinkIdx);
        }
        clean = clean.trim();
      }
    }

    // 2. Strip markdown code fences (```json or ```)
    clean = clean.replace(/```(?:json)?/gi, "").replace(/```/g, "").trim();

    // 3. Locate outermost JSON object boundaries
    const start = clean.indexOf("{");
    const end = clean.lastIndexOf("}");
    if (start === -1 || end === -1 || end <= start) {
      throw new Error(`Failed to locate JSON object in response: ${clean.substring(0, 120)}`);
    }

    const jsonStr = clean.substring(start, end + 1);
    const parsed = JSON.parse(jsonStr);

    const shouldBan = Boolean(parsed.shouldBan);
    const reason = typeof parsed.reason === "string" && parsed.reason.trim()
      ? parsed.reason.trim()
      : (shouldBan ? "تم حظر القناة لمخالفة سياسة المحتوى" : "القناة متوافقة مع معايير الأمان");

    let confidence = 0;
    if (typeof parsed.confidence === "number" && !isNaN(parsed.confidence)) {
      confidence = Math.max(0, Math.min(100, Math.round(parsed.confidence)));
    } else if (shouldBan) {
      confidence = 90;
    } else {
      confidence = 80;
    }

    const baseDetails = typeof parsed.details === "string" ? parsed.details.trim() : "";
    const modelNote = `[Nvidia NIM: ${model}]`;
    const details = baseDetails ? `${baseDetails} ${modelNote}` : modelNote;

    let detectedContent: string[] = [];
    if (Array.isArray(parsed.detectedContent)) {
      detectedContent = parsed.detectedContent
        .filter((item: unknown) => item !== null && item !== undefined && String(item).trim().length > 0)
        .map((item: unknown) => String(item).trim());
    } else if (shouldBan) {
      detectedContent = ["محتوى مخالف"];
    }

    return {
      shouldBan,
      reason,
      confidence,
      details,
      detectedContent
    };
  }
}

import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "../types";
import { SYSTEM_INSTRUCTION } from "../constants";
import { formatScanSummary } from "../utils/summary";

const DEFAULT_GROQ_CASCADE_MODELS = [
  "openai/gpt-oss-120b",
  "qwen/qwen3.8-27b",
  "openai/gpt-oss-20b"
] as const;

export class GroqProvider implements ILLMProvider {
  name = "Groq";

  async scan(payload: ScanPayload, env: Env): Promise<ScanVerdict> {
    const apiKey = env.GROQ_API_KEY?.trim();
    if (!apiKey) {
      throw new Error("GROQ_API_KEY is not configured in worker environment");
    }

    const summaryText = formatScanSummary(payload);
    const modelsToTry = this.resolveCascadeModels(env);
    const errors: string[] = [];

    for (const model of modelsToTry) {
      try {
        return await this.queryModel(model, apiKey, summaryText);
      } catch (err: any) {
        const msg = err?.message || String(err);
        console.warn(`[Groq] Model "${model}" failed: ${msg}. Cascading to next candidate...`);
        errors.push(`${model}: ${msg}`);
      }
    }

    throw new Error(`Groq cascade exhausted (${modelsToTry.join(", ")}): ${errors.join("; ")}`);
  }

  private resolveCascadeModels(env: Env): string[] {
    const models: string[] = [];
    const customModel = env.GROQ_MODEL?.trim();
    if (customModel) {
      models.push(customModel);
      for (const m of DEFAULT_GROQ_CASCADE_MODELS) {
        if (m !== customModel) models.push(m);
      }
    } else {
      models.push(...DEFAULT_GROQ_CASCADE_MODELS);
    }
    return models;
  }

  private async queryModel(model: string, apiKey: string, summaryText: string): Promise<ScanVerdict> {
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
        "User-Agent": "PuregramGuard/2.1"
      },
      body: JSON.stringify(requestBody),
      signal: AbortSignal.timeout(10000)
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

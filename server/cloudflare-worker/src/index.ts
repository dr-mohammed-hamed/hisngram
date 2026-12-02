/**
 * Puregram Guard API — Production Cloudflare Worker + D1 Database
 * Centralized LLM inspection pipeline, rate-limit resilience, and 7-day persistent cache.
 */

import { Env, ILLMProvider, ScanPayload, ScanVerdict } from "./types";
import { GroqProvider } from "./providers/GroqProvider";
import { CerebrasProvider } from "./providers/CerebrasProvider";
import { GeminiProvider } from "./providers/GeminiProvider";
import { OpenRouterProvider } from "./providers/OpenRouterProvider";
import { NvidiaNimProvider } from "./providers/NvidiaNimProvider";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
  "Content-Type": "application/json; charset=utf-8"
};

const SEVEN_DAYS_MS = 7 * 24 * 60 * 60 * 1000;
let schemaInitialized = false;

function jsonResponse(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: CORS_HEADERS
  });
}

function verifyAuth(request: Request, env: Env): boolean {
  if (!env.APP_SHARED_SECRET) {
    // If no secret configured in worker env, allow request in development
    return true;
  }
  const authHeader = request.headers.get("Authorization") || "";
  const token = authHeader.replace(/^Bearer\s+/i, "").trim();
  if (!token) {
    return false;
  }
  // Support comma-separated secrets for seamless migration and zero-downtime backwards compatibility
  const allowedSecrets = env.APP_SHARED_SECRET.split(",").map((s) => s.trim()).filter(Boolean);
  return allowedSecrets.includes(token);
}

async function ensureSchema(env: Env): Promise<void> {
  if (schemaInitialized) return;
  try {
    await env.DB.exec(`
      CREATE TABLE IF NOT EXISTS ChannelVerdicts (
          channel_id TEXT PRIMARY KEY,
          username TEXT,
          verdict TEXT NOT NULL,
          reason TEXT,
          confidence INTEGER,
          details TEXT,
          scanned_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_verdicts_username ON ChannelVerdicts(username);

      CREATE TABLE IF NOT EXISTS channels (
          channel_id INTEGER PRIMARY KEY,
          username TEXT,
          status TEXT NOT NULL,
          ban_reason TEXT,
          confidence_score REAL DEFAULT 0.0,
          evidence_summary TEXT,
          reviewed_by TEXT,
          updated_at INTEGER
      );
      CREATE INDEX IF NOT EXISTS idx_channels_username ON channels(username);
    `);
    schemaInitialized = true;
  } catch (err: any) {
    console.error(`[D1 Schema] Init check warning: ${err?.message}`);
  }
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const pathname = url.pathname.replace(/\/+$/, "") || "/";

    try {
      await ensureSchema(env);

      // 1. Health check endpoint
      if (pathname === "/" && request.method === "GET") {
        return jsonResponse({
          service: "Puregram Guard API",
          status: "online",
          engine: "Cloudflare Workers + D1",
          version: "2.0.0",
          features: ["inspect", "cache", "multi-provider-pipeline", "5-provider-cascade"],
          providers: ["Groq", "Cerebras", "Gemini", "OpenRouter", "NvidiaNIM"]
        });
      }

      // ========================================================
      // 2. POST /inspect — Core Centralized LLM Inspection Route
      // ========================================================
      if (pathname === "/inspect" && request.method === "POST") {
        if (!verifyAuth(request, env)) {
          return jsonResponse({ error: "Unauthorized: Invalid or missing Bearer token" }, 401);
        }

        const payload = (await request.json()) as ScanPayload;
        if (!payload || !payload.channelId) {
          return jsonResponse({ error: "Missing required parameter: channelId" }, 400);
        }

        const channelIdStr = String(payload.channelId).trim();
        const numericChannelId = Number(channelIdStr);
        if (!/^-?\d+$/.test(channelIdStr) || !Number.isSafeInteger(numericChannelId)) {
          return jsonResponse({ error: "Invalid parameter: channelId must be a safe integer" }, 400);
        }

        // 2a. Check D1 Centralized Cache (Permanent Cache unless forceRescan is requested)
        type CachedVerdictRow = {
          verdict: string;
          reason: string;
          confidence: number;
          details: string;
          scanned_at: number;
        };
        const cachedRow = await env.DB.prepare(
          "SELECT verdict, reason, confidence, details, scanned_at FROM ChannelVerdicts WHERE channel_id = ?"
        ).bind(channelIdStr).first<CachedVerdictRow>();

        if (cachedRow && !payload.forceRescan) {
          const verdictLower = cachedRow.verdict.toLowerCase();
          const isBanned = verdictLower === "blocked" || verdictLower === "review";
          const cachedVerdict: ScanVerdict = {
            shouldBan: isBanned,
            reason: cachedRow.reason || "",
            confidence: cachedRow.confidence || (isBanned ? 100 : 90),
            details: cachedRow.details || "Restored from Cloudflare D1 central cache.",
            detectedContent: isBanned ? ["محتوى محظور (سجل D1 المحفوظ)"] : []
          };

          return jsonResponse({
            success: true,
            verdict: cachedVerdict,
            providerUsed: "D1_CACHE",
            cacheHit: true
          });
        }

        // 2b. Dispatch through Modular Multi-Provider Array Pipeline
        let providers: ILLMProvider[] = [
          new GroqProvider(),
          new CerebrasProvider(),
          new GeminiProvider(),
          new OpenRouterProvider(),
          new NvidiaNimProvider()
        ];

        let matchedProvider: ILLMProvider | undefined;

        if (payload.preferredProvider && payload.preferredProvider.trim().toLowerCase() !== "auto-gateway") {
          const pref = payload.preferredProvider.trim().toLowerCase();
          const matched = providers.find(p => {
            const pName = p.name.toLowerCase();
            return pName === pref || 
                   (pref.includes("nvidia") && pName.includes("nvidia")) ||
                   (pref.includes("openrouter") && pName.includes("openrouter")) ||
                   (pref.includes("cerebras") && pName.includes("cerebras")) ||
                   (pref.includes("groq") && pName.includes("groq")) ||
                   (pref.includes("gemini") && pName.includes("gemini"));
          });

          if (matched) {
            matchedProvider = matched;
            console.log(`[Inspection Pipeline] Prioritizing preferred provider requested by client: ${matched.name}`);
            providers = [matched, ...providers.filter(p => p !== matched)];
          }
        }

        if (payload.preferredModel && payload.preferredModel.trim()) {
          const modelName = payload.preferredModel.trim();
          const targetName = (matchedProvider ? matchedProvider.name : (payload.preferredProvider || "")).toLowerCase();

          if (targetName.includes("cerebras")) {
            (env as any).CEREBRAS_MODEL = modelName;
          } else if (targetName.includes("gemini")) {
            (env as any).GEMINI_MODEL = modelName;
          } else if (targetName.includes("openrouter")) {
            (env as any).OPENROUTER_MODEL = modelName;
          } else if (targetName.includes("nvidia")) {
            (env as any).NVIDIA_MODEL = modelName;
          } else if (targetName.includes("groq")) {
            (env as any).GROQ_MODEL = modelName;
          } else {
            (env as any).CEREBRAS_MODEL = modelName;
            (env as any).GROQ_MODEL = modelName;
            (env as any).OPENROUTER_MODEL = modelName;
          }
          console.log(`[Inspection Pipeline] Dynamic model override set to "${modelName}" for provider "${targetName || "default"}"`);
        }

        let finalVerdict: ScanVerdict | null = null;
        let providerUsed = "";
        let lastError: Error | null = null;
        const providerErrors: Record<string, string> = {};

        for (const provider of providers) {
          try {
            console.log(`[Inspection Pipeline] Invoking provider: ${provider.name} for channel: ${channelIdStr}`);
            finalVerdict = await provider.scan(payload, env);
            providerUsed = provider.name;
            console.log(`[Inspection Pipeline] Provider ${provider.name} succeeded with shouldBan=${finalVerdict.shouldBan}`);
            break;
          } catch (err: any) {
            const msg = err?.message || String(err);
            console.warn(`[Inspection Pipeline] Provider ${provider.name} failed: ${msg}`);
            lastError = err;
            providerErrors[provider.name] = msg;
          }
        }

        // 2c. Save to D1 on Success
        if (finalVerdict) {
          const now = Date.now();
          const verdictStatus = finalVerdict.shouldBan
            ? (finalVerdict.confidence >= 80 ? "blocked" : "review")
            : (finalVerdict.confidence < 70 || !finalVerdict.reason?.trim() ? "review" : "allowed");

          await env.DB.prepare(`
            INSERT INTO ChannelVerdicts (
              channel_id, username, verdict, reason, confidence, details, scanned_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(channel_id) DO UPDATE SET
              username = excluded.username,
              verdict = excluded.verdict,
              reason = excluded.reason,
              confidence = excluded.confidence,
              details = excluded.details,
              scanned_at = excluded.scanned_at
          `).bind(
            channelIdStr,
            payload.username || "",
            verdictStatus,
            finalVerdict.reason || "",
            finalVerdict.confidence,
            finalVerdict.details || "",
            now
          ).run();

          // Sync with legacy channels table for backward compatibility
          try {
            await env.DB.prepare(`
              INSERT INTO channels (
                channel_id, username, status, ban_reason, confidence_score, evidence_summary, reviewed_by, updated_at
              ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
              ON CONFLICT(channel_id) DO UPDATE SET
                username = excluded.username,
                status = excluded.status,
                ban_reason = excluded.ban_reason,
                confidence_score = excluded.confidence_score,
                evidence_summary = excluded.evidence_summary,
                reviewed_by = excluded.reviewed_by,
                updated_at = excluded.updated_at
            `).bind(
              numericChannelId,
              payload.username || "",
              verdictStatus,
              finalVerdict.reason || "",
              finalVerdict.confidence,
              finalVerdict.details || "",
              providerUsed,
              now
            ).run();
          } catch (syncErr: any) {
            console.error(`[D1 Sync Warning] Failed to sync channels table for ${channelIdStr}: ${syncErr?.message || syncErr}`);
          }

          return jsonResponse({
            success: true,
            verdict: finalVerdict,
            providerUsed,
            cacheHit: false
          });
        }

        // 2d. Fail-Closed Fallback if all providers fail
        const fallbackVerdict: ScanVerdict = {
          shouldBan: true,
          reason: "فشل فحص القناة لتعذر استجابة مشغلات الذكاء الاصطناعي — أحيلت للمراجعة الاحترازية.",
          confidence: 50,
          details: `All providers failed: ${JSON.stringify(providerErrors)}`,
          detectedContent: ["قيد المراجعة (AI Fallback Exhaustion)"]
        };

        return jsonResponse({
          success: false,
          error: lastError?.message || "All AI providers exhausted",
          providerErrors,
          verdict: fallbackVerdict,
          providerUsed: "NONE",
          cacheHit: false
        }, 503);
      }

      // ========================================================
      // 3. Backward Compatibility Endpoints (Legacy Clients)
      // ========================================================

      // 3a. GET /channels/:id
      const singleMatch = pathname.match(/^\/channels\/(-?\d+)$/);
      if (singleMatch && request.method === "GET") {
        const canonicalId = singleMatch[1];
        const numericCanonical = Number(canonicalId);
        const row = await env.DB.prepare(
          "SELECT status, ban_reason FROM channels WHERE channel_id = ?"
        ).bind(Number.isSafeInteger(numericCanonical) ? numericCanonical : canonicalId).first<{ status: string; ban_reason: string }>();

        if (row) {
          return jsonResponse({
            status: row.status,
            ban_reason: row.ban_reason || ""
          });
        }
        return jsonResponse({ status: "unknown" }, 404);
      }

      // 3b. GET /channels — Bulk rules sync
      if (pathname === "/channels" && request.method === "GET") {
        const { results } = await env.DB.prepare(
          "SELECT channel_id, username, status FROM channels ORDER BY updated_at ASC"
        ).all();

        return jsonResponse(results || []);
      }

      // 3c. POST /channels — Legacy rule write
      if (pathname === "/channels" && request.method === "POST") {
        if (!verifyAuth(request, env)) {
          return jsonResponse({ error: "Unauthorized" }, 401);
        }

        const body = (await request.json()) as any;
        const channelId = body.channel_id;
        if (channelId === undefined || channelId === null || channelId === "") {
          return jsonResponse({ error: "channel_id is required" }, 400);
        }

        const username = body.username || "";
        const status = body.status || "allowed";
        const banReason = body.ban_reason || "";
        const confidence = typeof body.confidence_score === "number" ? body.confidence_score : 0.0;
        const evidence = body.evidence_summary || "";
        const reviewedBy = body.reviewed_by || "AI";
        const updatedAt = body.updated_at || Date.now();

        await env.DB.prepare(`
          INSERT INTO channels (
            channel_id, username, status, ban_reason, confidence_score, evidence_summary, reviewed_by, updated_at
          ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(channel_id) DO UPDATE SET
            username = excluded.username,
            status = excluded.status,
            ban_reason = excluded.ban_reason,
            confidence_score = excluded.confidence_score,
            evidence_summary = excluded.evidence_summary,
            reviewed_by = excluded.reviewed_by,
            updated_at = excluded.updated_at
        `).bind(
          channelId,
          username,
          status,
          banReason,
          confidence,
          evidence,
          reviewedBy,
          updatedAt
        ).run();

        // Keep ChannelVerdicts synchronized so /inspect cache reflects manual/legacy updates
        const mappedVerdict = status === "allowed" ? "allowed" : (status === "review" ? "review" : "blocked");
        await env.DB.prepare(`
          INSERT INTO ChannelVerdicts (
            channel_id, username, verdict, reason, confidence, details, scanned_at
          ) VALUES (?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(channel_id) DO UPDATE SET
            username = excluded.username,
            verdict = excluded.verdict,
            reason = excluded.reason,
            confidence = excluded.confidence,
            details = excluded.details,
            scanned_at = excluded.scanned_at
        `).bind(
          String(channelId),
          username,
          mappedVerdict,
          banReason,
          Math.round(confidence),
          evidence,
          updatedAt
        ).run();

        return jsonResponse({ success: true, channel_id: channelId, status });
      }

      return jsonResponse({ error: "Not Found" }, 404);
    } catch (err: any) {
      console.error(`[Worker Top-Level Error] ${err?.message || err}`);
      return jsonResponse({ error: err?.message || "Internal Server Error" }, 500);
    }
  }
};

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
const CHANNELS_CACHE_TTL_MS = 30 * 60 * 1000;
const CHANNELS_KV_KEY = "channels_snapshot_v1";
const CHANNELS_KV_TTL_SECONDS = 1800;

let channelsListCache: { body: string; cursor: number; expiresAt: number } | null = null;
let inFlightChannelsFetch: Promise<{ body: string; cursor: number }> | null = null;
let channelsCacheEpoch = 0;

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

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const pathname = url.pathname.replace(/\/+$/, "") || "/";

    try {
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

          const verdictStmt = env.DB.prepare(`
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
          );

          const channelStmt = env.DB.prepare(`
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
          );

          await env.DB.batch([verdictStmt, channelStmt]);
          channelsCacheEpoch++;
          channelsListCache = null;
          inFlightChannelsFetch = null;
          if (env.CHANNELS_CACHE_KV) {
            ctx.waitUntil(
              env.CHANNELS_CACHE_KV.delete(CHANNELS_KV_KEY).catch((kvErr: any) => {
                console.warn(`[KV Delete Warning] Failed to delete ${CHANNELS_KV_KEY}: ${kvErr?.message || kvErr}`);
              })
            );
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

      // 3b. GET /channels — Delta & Full rules sync (KV + Isolate cache to protect D1 read quota)
      if (pathname === "/channels" && request.method === "GET") {
        const sinceParam = url.searchParams.get("since");
        const sinceMs = sinceParam && /^\d+$/.test(sinceParam.trim()) ? Number(sinceParam.trim()) : 0;

        // Delta Mode: returns only rows updated at or after sinceMs via covering index
        if (sinceMs > 0 && Number.isSafeInteger(sinceMs)) {
          const { results } = await env.DB.prepare(
            "SELECT channel_id, username, status, updated_at FROM channels WHERE updated_at >= ? ORDER BY updated_at ASC"
          ).bind(sinceMs).all<{ channel_id: number; username: string; status: string; updated_at: number | null }>();

          const rows = results || [];
          let maxRowUpdatedAt = 0;
          for (const row of rows) {
            if (typeof row.updated_at === "number" && row.updated_at > maxRowUpdatedAt) {
              maxRowUpdatedAt = row.updated_at;
            }
          }
          const cursor = rows.length > 0 && maxRowUpdatedAt > 0
            ? Math.max(sinceMs, maxRowUpdatedAt)
            : sinceMs;

          return new Response(JSON.stringify(rows), {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Cache-Control": "no-store",
              "X-Sync-Mode": "delta",
              "X-Sync-Cursor": String(cursor)
            }
          });
        }

        // Full Sync Mode (100% backward compatible with existing APKs & fresh installs)
        if (channelsListCache && Date.now() < channelsListCache.expiresAt) {
          return new Response(channelsListCache.body, {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Cache-Control": "public, max-age=1800",
              "X-Cache": "HIT-MEMORY",
              "X-Sync-Mode": "full",
              "X-Sync-Cursor": String(channelsListCache.cursor)
            }
          });
        }

        if (env.CHANNELS_CACHE_KV) {
          try {
            const kvEntry = await env.CHANNELS_CACHE_KV.getWithMetadata<{ cursor?: number }>(
              CHANNELS_KV_KEY,
              "text"
            );
            if (kvEntry && typeof kvEntry.value === "string") {
              const cursor =
                kvEntry.metadata && typeof kvEntry.metadata.cursor === "number" && kvEntry.metadata.cursor > 0
                  ? kvEntry.metadata.cursor
                  : 0;
              channelsListCache = {
                body: kvEntry.value,
                cursor,
                expiresAt: Date.now() + CHANNELS_CACHE_TTL_MS
              };
              return new Response(kvEntry.value, {
                status: 200,
                headers: {
                  ...CORS_HEADERS,
                  "Cache-Control": "public, max-age=1800",
                  "X-Cache": "HIT-KV",
                  "X-Sync-Mode": "full",
                  "X-Sync-Cursor": String(cursor)
                }
              });
            }
          } catch (kvErr: any) {
            console.warn(`[KV Read Warning] Failed to read ${CHANNELS_KV_KEY}: ${kvErr?.message || kvErr}`);
          }
        }

        if (!inFlightChannelsFetch) {
          const fetchEpoch = channelsCacheEpoch;
          inFlightChannelsFetch = (async () => {
            const { results } = await env.DB.prepare(
              "SELECT channel_id, username, status, updated_at FROM channels ORDER BY updated_at ASC"
            ).all<{ channel_id: number; username: string; status: string; updated_at: number | null }>();

            const rows = results || [];
            let maxUpdatedAt = 0;
            for (const row of rows) {
              if (typeof row.updated_at === "number" && row.updated_at > maxUpdatedAt) {
                maxUpdatedAt = row.updated_at;
              }
            }
            const cursor = maxUpdatedAt > 0 ? maxUpdatedAt : Date.now();
            const body = JSON.stringify(rows);

            if (fetchEpoch === channelsCacheEpoch) {
              channelsListCache = {
                body,
                cursor,
                expiresAt: Date.now() + CHANNELS_CACHE_TTL_MS
              };

              if (env.CHANNELS_CACHE_KV) {
                ctx.waitUntil(
                  env.CHANNELS_CACHE_KV.put(CHANNELS_KV_KEY, body, {
                    expirationTtl: CHANNELS_KV_TTL_SECONDS,
                    metadata: { cursor }
                  }).catch((kvErr: any) => {
                    console.warn(`[KV Write Warning] Failed to write ${CHANNELS_KV_KEY}: ${kvErr?.message || kvErr}`);
                  })
                );
              }
            }

            return { body, cursor };
          })().finally(() => {
            if (fetchEpoch === channelsCacheEpoch) {
              inFlightChannelsFetch = null;
            }
          });
        }

        const { body, cursor } = await inFlightChannelsFetch;

        return new Response(body, {
          status: 200,
          headers: {
            ...CORS_HEADERS,
            "Cache-Control": "public, max-age=1800",
            "X-Cache": "MISS",
            "X-Sync-Mode": "full",
            "X-Sync-Cursor": String(cursor)
          }
        });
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
        const updatedAt = Date.now();

        const channelStmt = env.DB.prepare(`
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
        );

        // Keep ChannelVerdicts synchronized so /inspect cache reflects manual/legacy updates
        const mappedVerdict = status === "allowed" ? "allowed" : (status === "review" ? "review" : "blocked");
        const verdictStmt = env.DB.prepare(`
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
        );

        await env.DB.batch([channelStmt, verdictStmt]);
        channelsCacheEpoch++;
        channelsListCache = null;
        inFlightChannelsFetch = null;
        if (env.CHANNELS_CACHE_KV) {
          ctx.waitUntil(
            env.CHANNELS_CACHE_KV.delete(CHANNELS_KV_KEY).catch((kvErr: any) => {
              console.warn(`[KV Delete Warning] Failed to delete ${CHANNELS_KV_KEY}: ${kvErr?.message || kvErr}`);
            })
          );
        }

        return jsonResponse({ success: true, channel_id: channelId, status });
      }

      return jsonResponse({ error: "Not Found" }, 404);
    } catch (err: any) {
      console.error(`[Worker Top-Level Error] ${err?.message || err}`);
      return jsonResponse({ error: err?.message || "Internal Server Error" }, 500);
    }
  }
};

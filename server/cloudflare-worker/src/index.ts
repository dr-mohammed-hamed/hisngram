/**
 * Puregram Guard API — Production Cloudflare Worker + D1 Database
 * Centralized LLM inspection pipeline, rate-limit resilience, and 7-day persistent cache.
 */

import { D1Database, Env, ILLMProvider, ReviewRequestPayload, ScanPayload, ScanVerdict } from "./types";
import { GroqProvider } from "./providers/GroqProvider";
import { GeminiProvider } from "./providers/GeminiProvider";
import { OpenRouterProvider } from "./providers/OpenRouterProvider";
import { notifyProviderFailure } from "./utils/telegramAlert";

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
let reviewRequestsSchemaPromise: Promise<void> | null = null;

function ensureReviewRequestsSchema(db: D1Database): Promise<void> {
  if (!reviewRequestsSchemaPromise) {
    reviewRequestsSchemaPromise = db
      .batch([
        db.prepare(`
          CREATE TABLE IF NOT EXISTS ReviewRequests (
            channel_id TEXT PRIMARY KEY,
            numeric_id INTEGER NOT NULL,
            title TEXT,
            username TEXT,
            current_status TEXT NOT NULL DEFAULT 'review',
            ai_reason TEXT,
            request_count INTEGER NOT NULL DEFAULT 1,
            status TEXT NOT NULL DEFAULT 'pending',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
          )
        `),
        db.prepare(`
          CREATE INDEX IF NOT EXISTS idx_review_requests_status_count
            ON ReviewRequests(status, request_count DESC, updated_at DESC)
        `)
      ])
      .then(() => undefined)
      .catch((err) => {
        reviewRequestsSchemaPromise = null;
        throw err;
      });
  }
  return reviewRequestsSchemaPromise;
}

function jsonResponse(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: CORS_HEADERS
  });
}

function verifyAuth(request: Request, env: Env): boolean {
  const secretConfig = env.APP_SHARED_SECRET?.trim();
  if (!secretConfig) {
    console.error("[Auth] APP_SHARED_SECRET is not configured; denying request.");
    return false;
  }
  const authHeader = request.headers.get("Authorization") || "";
  const token = authHeader.replace(/^Bearer\s+/i, "").trim();
  if (!token) {
    return false;
  }
  // Support comma-separated secrets for seamless migration and zero-downtime backwards compatibility
  const allowedSecrets = secretConfig.split(",").map((s) => s.trim()).filter(Boolean);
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
          version: "2.2.0",
          features: ["inspect", "cache", "multi-provider-pipeline", "3-provider-cascade", "review-request"],
          providers: ["Groq", "Gemini", "OpenRouter"]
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
          new GeminiProvider(),
          new OpenRouterProvider()
        ];

        const requestEnv: Env = { ...env };
        let matchedProvider: ILLMProvider | undefined;

        if (payload.preferredProvider && payload.preferredProvider.trim().toLowerCase() !== "auto-gateway") {
          const pref = payload.preferredProvider.trim().toLowerCase();
          const matched = providers.find(p => {
            const pName = p.name.toLowerCase();
            return pName === pref ||
                   (pref.includes("openrouter") && pName.includes("openrouter")) ||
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

          if (targetName.includes("gemini")) {
            requestEnv.GEMINI_MODEL = modelName;
          } else if (targetName.includes("openrouter")) {
            requestEnv.OPENROUTER_MODEL = modelName;
          } else if (targetName.includes("groq")) {
            requestEnv.GROQ_MODEL = modelName;
          } else {
            requestEnv.GROQ_MODEL = modelName;
            requestEnv.GEMINI_MODEL = modelName;
            requestEnv.OPENROUTER_MODEL = modelName;
          }
          console.log(`[Inspection Pipeline] Dynamic model override set to "${modelName}" for provider "${targetName || "default"}"`);
        }

        let finalVerdict: ScanVerdict | null = null;
        let providerUsed = "";
        const providerErrors: Record<string, string> = {};
        const CASCADE_DEADLINE_MS = Date.now() + 45_000;

        for (const provider of providers) {
          if (Date.now() >= CASCADE_DEADLINE_MS) {
            providerErrors[provider.name] = "Skipped: inspection deadline exceeded";
            break;
          }
          try {
            console.log(`[Inspection Pipeline] Invoking provider: ${provider.name} for channel: ${channelIdStr}`);
            finalVerdict = await provider.scan(payload, requestEnv);
            providerUsed = provider.name;
            console.log(`[Inspection Pipeline] Provider ${provider.name} succeeded with shouldBan=${finalVerdict.shouldBan}`);
            break;
          } catch (err: any) {
            const msg = err?.message || String(err);
            console.warn(`[Inspection Pipeline] Provider ${provider.name} failed: ${msg}`);
            providerErrors[provider.name] = msg;
            ctx.waitUntil(notifyProviderFailure(env, provider.name, msg, channelIdStr));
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

        // 2d. Transient 503 error if all providers fail.
        // Intentionally omit `verdict` so clients treat provider exhaustion as a retryable
        // error instead of caching a false REVIEW verdict with a 24-hour local cooldown.
        console.error(
          `[Inspection Pipeline] All providers exhausted for channel=${channelIdStr}: ${JSON.stringify(providerErrors)}`
        );

        return jsonResponse({
          success: false,
          error: "خوادم الفحص مشغولة مؤقتاً بسبب الضغط. يرجى إعادة المحاولة بعد قليل.",
          providerUsed: "NONE",
          cacheHit: false
        }, 503);
      }

      // ========================================================
      // 2e. POST /review-request — Manual Review Escalation Route
      // ========================================================
      if (pathname === "/review-request" && request.method === "POST") {
        if (!verifyAuth(request, env)) {
          return jsonResponse({ error: "Unauthorized: Invalid or missing Bearer token" }, 401);
        }

        let payload: ReviewRequestPayload;
        try {
          payload = (await request.json()) as ReviewRequestPayload;
        } catch {
          return jsonResponse({ error: "Invalid JSON body" }, 400);
        }
        if (!payload || !payload.channelId) {
          return jsonResponse({ error: "Missing required parameter: channelId" }, 400);
        }

        const channelIdStr = String(payload.channelId).trim();
        const numericChannelId = Number(channelIdStr);
        if (!/^-?\d+$/.test(channelIdStr) || !Number.isSafeInteger(numericChannelId)) {
          return jsonResponse({ error: "Invalid parameter: channelId must be a safe integer" }, 400);
        }

        const existingChannel = await env.DB.prepare(
          "SELECT status FROM channels WHERE channel_id = ?"
        ).bind(numericChannelId).first<{ status: string }>();

        if (existingChannel?.status === "allowed") {
          return jsonResponse({
            success: true,
            alreadyAllowed: true,
            message: "هذه القناة مسموحة بالفعل."
          });
        }

        await ensureReviewRequestsSchema(env.DB);

        const title = (payload.title ?? "").trim().slice(0, 150);
        const username = (payload.username ?? "").trim().replace(/^@+/, "").slice(0, 100);
        const reason = (payload.reason ?? "").trim().slice(0, 300);
        const rawStatus = (payload.currentStatus ?? "").trim().toLowerCase();
        const currentStatus = rawStatus === "blocked" ? "blocked" : "review";
        const now = Date.now();

        await env.DB.prepare(`
          INSERT INTO ReviewRequests (
            channel_id, numeric_id, title, username, current_status, ai_reason, request_count, status, created_at, updated_at
          ) VALUES (?, ?, ?, ?, ?, ?, 1, 'pending', ?, ?)
          ON CONFLICT(channel_id) DO UPDATE SET
            title = COALESCE(NULLIF(excluded.title, ''), ReviewRequests.title),
            username = COALESCE(NULLIF(excluded.username, ''), ReviewRequests.username),
            current_status = excluded.current_status,
            ai_reason = COALESCE(NULLIF(excluded.ai_reason, ''), ReviewRequests.ai_reason),
            request_count = CASE WHEN ReviewRequests.status = 'resolved' THEN 1 ELSE ReviewRequests.request_count + 1 END,
            status = 'pending',
            updated_at = excluded.updated_at
        `).bind(
          channelIdStr,
          numericChannelId,
          title,
          username,
          currentStatus,
          reason,
          now,
          now
        ).run();

        return jsonResponse({
          success: true,
          message: "تم استلام طلب المراجعة اليدوية بنجاح."
        });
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
      return jsonResponse({ error: "Internal Server Error" }, 500);
    }
  }
};

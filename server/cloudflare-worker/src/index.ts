/**
 * Puregram Guard API — Production Cloudflare Worker + D1 Database
 * Centralized LLM inspection pipeline, rate-limit resilience, and 7-day persistent cache.
 */

import {
  D1Database,
  Env,
  ILLMProvider,
  ReviewRequestPayload,
  ReviewRequestType,
  ScanPayload,
  ScanVerdict
} from "./types";
import { GroqProvider } from "./providers/GroqProvider";
import { GeminiProvider } from "./providers/GeminiProvider";
import { OpenRouterProvider } from "./providers/OpenRouterProvider";
import { notifyProviderFailure, notifyReviewRequest } from "./utils/telegramAlert";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
  "Content-Type": "application/json; charset=utf-8"
};

const SEVEN_DAYS_MS = 7 * 24 * 60 * 60 * 1000;
const CHANNELS_CACHE_TTL_MS = 5 * 60 * 1000;
const CHANNELS_KV_KEY = "channels_snapshot_v1";
const CHANNELS_KV_TTL_SECONDS = 1800;

let channelsListCache: { body: string; cursor: number; expiresAt: number } | null = null;
let inFlightChannelsFetch: Promise<{ body: string; cursor: number }> | null = null;
let channelsCacheEpoch = 0;
let reviewRequestsSchemaPromise: Promise<void> | null = null;

const ALLOWED_REVIEW_CATEGORIES: Record<ReviewRequestType, ReadonlySet<string>> = {
  unblock_appeal: new Set([
    "تعليمية",
    "دينية / شرعية",
    "تقنية / برمجة",
    "أخبار عامة",
    "عمل / تجارة",
    "أخرى"
  ]),
  violation_report: new Set([
    "محتوى غير لائق / إباحي",
    "محتوى إيحائي / مثير",
    "رقص / تبرج",
    "احتيال / نصب",
    "أخرى"
  ])
};

const MAX_REVIEW_REASON_LENGTH = 300;
const MIN_CLEAN_CONFIDENCE = 70;

function isAdminReviewed(reviewedBy: string | null | undefined): boolean {
  return (reviewedBy || "").trim().toUpperCase().startsWith("ADMIN");
}

function normalizeReviewReason(raw: string): string {
  return raw
    .replace(/[\p{Cc}\p{Cf}]/gu, "")
    .replace(/[\p{Z}\s]+/gu, " ")
    .trim()
    .slice(0, MAX_REVIEW_REASON_LENGTH);
}

function isRetryableSqliteLockError(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err);
  return /locked|busy/i.test(msg);
}

async function runWithBusyRetry<T>(fn: () => Promise<T>, maxAttempts = 3): Promise<T> {
  let lastErr: unknown;
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    try {
      return await fn();
    } catch (err: unknown) {
      lastErr = err;
      if (!isRetryableSqliteLockError(err) || attempt + 1 >= maxAttempts) {
        throw err;
      }
      await new Promise((resolve) => setTimeout(resolve, 100 * (attempt + 1)));
    }
  }
  throw lastErr;
}

function ensureReviewRequestsSchema(db: D1Database): Promise<void> {
  if (!reviewRequestsSchemaPromise) {
    reviewRequestsSchemaPromise = runWithBusyRetry(async () => {
      await db
        .prepare(`
          CREATE TABLE IF NOT EXISTS ReviewRequests (
            channel_id TEXT NOT NULL,
            numeric_id INTEGER NOT NULL,
            title TEXT,
            username TEXT,
            current_status TEXT NOT NULL DEFAULT 'review',
            ai_reason TEXT,
            request_type TEXT NOT NULL DEFAULT 'unblock_appeal',
            user_category TEXT DEFAULT '',
            user_reason TEXT DEFAULT '',
            request_count INTEGER NOT NULL DEFAULT 1,
            status TEXT NOT NULL DEFAULT 'pending',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (channel_id, request_type)
          )
        `)
        .run();

      const tableInfo = await db
        .prepare("PRAGMA table_info(ReviewRequests)")
        .all<{ name: string; pk: number }>();
      const columns = tableInfo.results || [];
      const existingColumns = new Set(columns.map((col) => col.name.toLowerCase()));
      const pkCount = columns.filter((col) => col.pk > 0).length;

      if (pkCount < 2) {
        const requestTypeExpr = existingColumns.has("request_type")
          ? "COALESCE(NULLIF(request_type, ''), 'unblock_appeal')"
          : "'unblock_appeal'";
        const userCategoryExpr = existingColumns.has("user_category")
          ? "COALESCE(user_category, '')"
          : "''";
        const userReasonExpr = existingColumns.has("user_reason")
          ? "COALESCE(user_reason, '')"
          : "''";

        await db.batch([
          db.prepare("DROP TABLE IF EXISTS ReviewRequests_new"),
          db.prepare(`
            CREATE TABLE ReviewRequests_new (
              channel_id TEXT NOT NULL,
              numeric_id INTEGER NOT NULL,
              title TEXT,
              username TEXT,
              current_status TEXT NOT NULL DEFAULT 'review',
              ai_reason TEXT,
              request_type TEXT NOT NULL DEFAULT 'unblock_appeal',
              user_category TEXT DEFAULT '',
              user_reason TEXT DEFAULT '',
              request_count INTEGER NOT NULL DEFAULT 1,
              status TEXT NOT NULL DEFAULT 'pending',
              created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (channel_id, request_type)
            )
          `),
          db.prepare(`
            INSERT OR IGNORE INTO ReviewRequests_new (
              channel_id, numeric_id, title, username, current_status, ai_reason,
              request_type, user_category, user_reason, request_count, status, created_at, updated_at
            )
            SELECT
              channel_id, numeric_id, title, username, current_status, ai_reason,
              ${requestTypeExpr}, ${userCategoryExpr}, ${userReasonExpr},
              request_count, status, created_at, updated_at
            FROM ReviewRequests
          `),
          db.prepare("DROP TABLE ReviewRequests"),
          db.prepare("ALTER TABLE ReviewRequests_new RENAME TO ReviewRequests")
        ]);
      } else {
        const migrations: Array<{ name: string; sql: string }> = [
          {
            name: "request_type",
            sql: "ALTER TABLE ReviewRequests ADD COLUMN request_type TEXT NOT NULL DEFAULT 'unblock_appeal'"
          },
          {
            name: "user_category",
            sql: "ALTER TABLE ReviewRequests ADD COLUMN user_category TEXT DEFAULT ''"
          },
          {
            name: "user_reason",
            sql: "ALTER TABLE ReviewRequests ADD COLUMN user_reason TEXT DEFAULT ''"
          }
        ];

        for (const migration of migrations) {
          if (!existingColumns.has(migration.name)) {
            try {
              await db.prepare(migration.sql).run();
            } catch (alterErr: unknown) {
              const msg = alterErr instanceof Error ? alterErr.message : String(alterErr);
              if (!/duplicate column name/i.test(msg)) {
                throw alterErr;
              }
            }
          }
        }
      }

      await db.batch([
        db.prepare(`
          CREATE INDEX IF NOT EXISTS idx_review_requests_status_count
            ON ReviewRequests(status, request_count DESC, updated_at DESC)
        `),
        db.prepare(`
          CREATE INDEX IF NOT EXISTS idx_review_requests_type_status
            ON ReviewRequests(request_type, status, request_count DESC, updated_at DESC)
        `)
      ]);
    }).catch((err) => {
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
          features: [
            "inspect",
            "cache",
            "multi-provider-pipeline",
            "3-provider-cascade",
            "review-request",
            "violation-report",
            "admin-lock",
            "review-telegram-alerts"
          ],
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

        let payload: ScanPayload;
        try {
          payload = (await request.json()) as ScanPayload;
        } catch {
          return jsonResponse({ error: "Invalid JSON body" }, 400);
        }
        if (!payload || !payload.channelId) {
          return jsonResponse({ error: "Missing required parameter: channelId" }, 400);
        }

        const rawChannelIdStr = String(payload.channelId).trim();
        const numericChannelId = Number(rawChannelIdStr);
        if (!/^-?\d+$/.test(rawChannelIdStr) || !Number.isSafeInteger(numericChannelId) || numericChannelId === 0) {
          return jsonResponse({ error: "Invalid parameter: channelId must be a non-zero safe integer" }, 400);
        }
        const channelIdStr = String(numericChannelId);

        // 2a-0. Admin Decision Lock Check (takes precedence even when forceRescan is true)
        type ExistingChannelLockRow = {
          status: string;
          ban_reason: string | null;
          confidence_score: number | null;
          evidence_summary: string | null;
          reviewed_by: string | null;
        };
        const existingChannel = await env.DB.prepare(
          "SELECT status, ban_reason, confidence_score, evidence_summary, reviewed_by FROM channels WHERE channel_id = ?"
        ).bind(numericChannelId).first<ExistingChannelLockRow>();

        if (existingChannel && isAdminReviewed(existingChannel.reviewed_by)) {
          const lockedStatusRaw = (existingChannel.status || "").trim().toLowerCase();
          const lockedStatus = lockedStatusRaw === "allowed"
            ? "allowed"
            : (lockedStatusRaw === "review" ? "review" : "blocked");
          const lockedIsBanned = lockedStatus !== "allowed";
          const lockedConfidence = lockedStatus === "review"
            ? Math.min(existingChannel.confidence_score ?? 70, 79)
            : (existingChannel.confidence_score ?? 100);
          return jsonResponse({
            success: true,
            verdictStatus: lockedStatus,
            verdict: {
              shouldBan: lockedIsBanned,
              reason: existingChannel.ban_reason || "",
              confidence: lockedConfidence,
              details: existingChannel.evidence_summary || "قرار إداري معتمد ومقفول ضد التعديل التلقائي.",
              detectedContent: lockedIsBanned ? ["قرار إداري معتمد"] : []
            },
            providerUsed: "ADMIN_LOCK",
            cacheHit: true
          });
        }

        // 2a. Check D1 Centralized Cache (Permanent Cache unless forceRescan is requested)
        type CachedVerdictRow = {
          verdict: string;
          reason: string;
          confidence: number | null;
          details: string;
          scanned_at: number;
        };
        const cachedRow = await env.DB.prepare(
          "SELECT verdict, reason, confidence, details, scanned_at FROM ChannelVerdicts WHERE channel_id = ?"
        ).bind(channelIdStr).first<CachedVerdictRow>();

        if (cachedRow && !payload.forceRescan) {
          const verdictLower = (cachedRow.verdict || "").trim().toLowerCase();
          let verdictStatus = verdictLower === "allowed"
            ? "allowed"
            : (verdictLower === "review" ? "review" : "blocked");
          const rawConfidence = cachedRow.confidence ?? (verdictStatus === "allowed" ? 0 : (verdictStatus === "review" ? 70 : 100));
          const cleanReason = (cachedRow.reason || "").trim();
          // Fail-closed floor for cached non-admin "allowed" verdicts
          if (verdictStatus === "allowed" && (rawConfidence < MIN_CLEAN_CONFIDENCE || !cleanReason)) {
            verdictStatus = "review";
          }
          const isBanned = verdictStatus === "blocked" || verdictStatus === "review";
          const safeConfidence = verdictStatus === "review" ? Math.min(rawConfidence, 79) : rawConfidence;
          const cachedVerdict: ScanVerdict = {
            shouldBan: isBanned,
            reason: cachedRow.reason || "",
            confidence: safeConfidence,
            details: cachedRow.details || "Restored from Cloudflare D1 central cache.",
            detectedContent: isBanned ? ["محتوى محظور (سجل D1 المحفوظ)"] : []
          };

          return jsonResponse({
            success: true,
            verdictStatus,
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
            : (finalVerdict.confidence < MIN_CLEAN_CONFIDENCE || !finalVerdict.reason?.trim() ? "review" : "allowed");

          // Atomic Admin Decision Lock guard to close TOCTOU window during LLM scan
          const verdictStmt = env.DB.prepare(`
            INSERT INTO ChannelVerdicts (
              channel_id, username, verdict, reason, confidence, details, scanned_at
            )
            SELECT ?, ?, ?, ?, ?, ?, ?
            WHERE NOT EXISTS (
              SELECT 1 FROM channels
              WHERE channel_id = ? AND UPPER(TRIM(COALESCE(reviewed_by, ''))) LIKE 'ADMIN%'
            )
            ON CONFLICT(channel_id) DO UPDATE SET
              username = excluded.username,
              verdict = excluded.verdict,
              reason = excluded.reason,
              confidence = excluded.confidence,
              details = excluded.details,
              scanned_at = excluded.scanned_at
            WHERE NOT EXISTS (
              SELECT 1 FROM channels
              WHERE channel_id = ? AND UPPER(TRIM(COALESCE(reviewed_by, ''))) LIKE 'ADMIN%'
            )
          `).bind(
            channelIdStr,
            payload.username || "",
            verdictStatus,
            finalVerdict.reason || "",
            finalVerdict.confidence,
            finalVerdict.details || "",
            now,
            numericChannelId,
            numericChannelId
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
            WHERE UPPER(TRIM(COALESCE(channels.reviewed_by, ''))) NOT LIKE 'ADMIN%'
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

          const batchResults = await env.DB.batch([verdictStmt, channelStmt]);
          const channelWriteChanges = Number(batchResults[1]?.meta?.changes ?? 0);
          if (channelWriteChanges === 0) {
            const lockedNow = await env.DB.prepare(
              "SELECT status, ban_reason, confidence_score, evidence_summary, reviewed_by FROM channels WHERE channel_id = ?"
            ).bind(numericChannelId).first<ExistingChannelLockRow>();
            if (lockedNow && isAdminReviewed(lockedNow.reviewed_by)) {
              const lockedStatusRaw = (lockedNow.status || "").trim().toLowerCase();
              const lockedStatus = lockedStatusRaw === "allowed"
                ? "allowed"
                : (lockedStatusRaw === "review" ? "review" : "blocked");
              const lockedIsBanned = lockedStatus !== "allowed";
              const lockedConfidence = lockedStatus === "review"
                ? Math.min(lockedNow.confidence_score ?? 70, 79)
                : (lockedNow.confidence_score ?? 100);
              return jsonResponse({
                success: true,
                verdictStatus: lockedStatus,
                verdict: {
                  shouldBan: lockedIsBanned,
                  reason: lockedNow.ban_reason || "",
                  confidence: lockedConfidence,
                  details: lockedNow.evidence_summary || "قرار إداري معتمد ومقفول ضد التعديل التلقائي.",
                  detectedContent: lockedIsBanned ? ["قرار إداري معتمد"] : []
                },
                providerUsed: "ADMIN_LOCK",
                cacheHit: true
              });
            }
          }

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
            verdictStatus,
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

        const rawChannelIdStr = String(payload.channelId).trim();
        const numericChannelId = Number(rawChannelIdStr);
        if (!/^-?\d+$/.test(rawChannelIdStr) || !Number.isSafeInteger(numericChannelId) || numericChannelId === 0) {
          return jsonResponse({ error: "Invalid parameter: channelId must be a non-zero safe integer" }, 400);
        }
        const channelIdStr = String(numericChannelId);

        const rawRequestType =
          payload.requestType === undefined || payload.requestType === null || String(payload.requestType).trim() === ""
            ? "unblock_appeal"
            : String(payload.requestType).trim().toLowerCase();
        if (rawRequestType !== "unblock_appeal" && rawRequestType !== "violation_report") {
          return jsonResponse(
            { error: "Invalid parameter: requestType must be unblock_appeal or violation_report" },
            400
          );
        }
        const requestType: ReviewRequestType = rawRequestType;

        const existingChannel = await env.DB.prepare(
          "SELECT status, ban_reason FROM channels WHERE channel_id = ?"
        ).bind(numericChannelId).first<{ status: string; ban_reason: string | null }>();
        const dbStatus = (existingChannel?.status ?? "").trim().toLowerCase();

        if (requestType === "unblock_appeal" && dbStatus === "allowed") {
          return jsonResponse({
            success: true,
            alreadyAllowed: true,
            message: "هذه القناة مسموحة بالفعل."
          });
        }

        if (requestType === "violation_report" && dbStatus === "blocked") {
          return jsonResponse({
            success: true,
            alreadyBlocked: true,
            message: "هذه القناة محظورة بالفعل."
          });
        }

        await ensureReviewRequestsSchema(env.DB);

        const title = (typeof payload.title === "string" ? payload.title : "").trim().slice(0, 150);
        const username = (typeof payload.username === "string" ? payload.username : "")
          .trim()
          .replace(/^@+/, "")
          .slice(0, 100);
        const category = (typeof payload.category === "string" ? payload.category : "").trim().slice(0, 80);
        if (category && !ALLOWED_REVIEW_CATEGORIES[requestType].has(category)) {
          return jsonResponse({ error: "Invalid parameter: category is not recognized" }, 400);
        }
        const rawUserReason =
          typeof payload.userReason === "string" && payload.userReason.trim()
            ? payload.userReason
            : (typeof payload.reason === "string" ? payload.reason : "");
        const userReason = normalizeReviewReason(rawUserReason);
        const compactNoWs = userReason.replace(/\s+/g, "").toLowerCase();
        const uniqueChars = new Set(Array.from(compactNoWs)).size;
        const hasRepeatedSpam = /(.)\1{5,}/u.test(compactNoWs);
        if (userReason.length < 15 || uniqueChars < 4 || hasRepeatedSpam) {
          return jsonResponse(
            { error: "يرجى كتابة سبب واضح وصحيح لا يقل عن 15 حرفاً." },
            400
          );
        }
        const aiReason = (existingChannel?.ban_reason ?? "").trim().slice(0, 300);

        const rawStatus = (typeof payload.currentStatus === "string" ? payload.currentStatus : "")
          .trim()
          .toLowerCase();
        const currentStatus =
          dbStatus === "blocked" || dbStatus === "allowed" || dbStatus === "review"
            ? dbStatus
            : (rawStatus === "blocked" ? "blocked" : (rawStatus === "allowed" ? "allowed" : "review"));
        const now = Date.now();

        const upsertRow = await env.DB.prepare(`
          INSERT INTO ReviewRequests (
            channel_id, numeric_id, title, username, current_status, ai_reason,
            request_type, user_category, user_reason, request_count, status, created_at, updated_at
          ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 'pending', ?, ?)
          ON CONFLICT(channel_id, request_type) DO UPDATE SET
            title = COALESCE(NULLIF(excluded.title, ''), ReviewRequests.title),
            username = COALESCE(NULLIF(excluded.username, ''), ReviewRequests.username),
            current_status = excluded.current_status,
            ai_reason = COALESCE(NULLIF(excluded.ai_reason, ''), ReviewRequests.ai_reason),
            user_category = CASE
              WHEN ReviewRequests.status = 'resolved'
              THEN excluded.user_category
              ELSE COALESCE(NULLIF(excluded.user_category, ''), ReviewRequests.user_category)
            END,
            user_reason = CASE
              WHEN ReviewRequests.status = 'resolved'
              THEN excluded.user_reason
              ELSE COALESCE(NULLIF(excluded.user_reason, ''), ReviewRequests.user_reason)
            END,
            request_count = CASE
              WHEN ReviewRequests.status = 'resolved'
              THEN 1
              ELSE ReviewRequests.request_count + 1
            END,
            status = 'pending',
            updated_at = excluded.updated_at
          RETURNING request_count
        `).bind(
          channelIdStr,
          numericChannelId,
          title,
          username,
          currentStatus,
          aiReason,
          requestType,
          category,
          userReason,
          now,
          now
        ).first<{ request_count: number }>();

        const requestCount = upsertRow?.request_count ?? 1;

        ctx.waitUntil(
          notifyReviewRequest(env, {
            channelId: channelIdStr,
            numericId: numericChannelId,
            title,
            username,
            currentStatus,
            requestType,
            category,
            userReason,
            aiReason,
            requestCount
          })
        );

        const message =
          requestType === "violation_report"
            ? "تم استلام بلاغ المخالفة بنجاح وسيتم مراجعته."
            : "تم استلام طلب المراجعة اليدوية بنجاح.";

        return jsonResponse({
          success: true,
          message,
          requestType,
          requestCount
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

        let body: any;
        try {
          body = await request.json();
        } catch {
          return jsonResponse({ error: "Invalid JSON body" }, 400);
        }
        const channelId = body?.channel_id;
        if (channelId === undefined || channelId === null || channelId === "") {
          return jsonResponse({ error: "channel_id is required" }, 400);
        }

        const rawChannelIdStr = String(channelId).trim();
        const numericId = Number(rawChannelIdStr);
        if (!/^-?\d+$/.test(rawChannelIdStr) || !Number.isSafeInteger(numericId) || numericId === 0) {
          return jsonResponse({ error: "channel_id must be a non-zero safe integer" }, 400);
        }
        const channelIdStr = String(numericId);

        const username = typeof body.username === "string" ? body.username : "";
        const rawStatus = typeof body.status === "string" ? body.status.trim().toLowerCase() : "allowed";
        if (rawStatus !== "allowed" && rawStatus !== "blocked" && rawStatus !== "review") {
          return jsonResponse({ error: "status must be allowed, blocked, or review" }, 400);
        }
        const status = rawStatus;
        const banReason = typeof body.ban_reason === "string" ? body.ban_reason : "";
        const rawConfidence = typeof body.confidence_score === "number" && Number.isFinite(body.confidence_score)
          ? body.confidence_score
          : 0.0;
        const confidence = Math.max(0, Math.min(100, rawConfidence));
        const evidence = typeof body.evidence_summary === "string" ? body.evidence_summary : "";
        const reviewedBy =
          typeof body.reviewed_by === "string" && body.reviewed_by.trim()
            ? body.reviewed_by.trim()
            : "AI";
        // Never allow app-facing callers sharing APP_SHARED_SECRET to spoof ADMIN privileges
        const safeReviewedBy = isAdminReviewed(reviewedBy) ? "AI" : reviewedBy;
        const updatedAt = Date.now();

        const existingChannel = await env.DB.prepare(
          "SELECT status, reviewed_by FROM channels WHERE channel_id = ?"
        ).bind(numericId).first<{ status: string; reviewed_by: string | null }>();

        if (existingChannel && isAdminReviewed(existingChannel.reviewed_by)) {
          return jsonResponse({
            success: true,
            lockedByAdmin: true,
            channel_id: numericId,
            status: existingChannel.status
          });
        }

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
          WHERE UPPER(TRIM(COALESCE(channels.reviewed_by, ''))) NOT LIKE 'ADMIN%'
        `).bind(
          numericId,
          username,
          status,
          banReason,
          confidence,
          evidence,
          safeReviewedBy,
          updatedAt
        );

        // Keep ChannelVerdicts synchronized while respecting Admin Decision Lock atomically
        const mappedVerdict = status === "allowed" ? "allowed" : (status === "review" ? "review" : "blocked");
        const verdictStmt = env.DB.prepare(`
          INSERT INTO ChannelVerdicts (
            channel_id, username, verdict, reason, confidence, details, scanned_at
          )
          SELECT ?, ?, ?, ?, ?, ?, ?
          WHERE NOT EXISTS (
            SELECT 1 FROM channels
            WHERE channel_id = ? AND UPPER(TRIM(COALESCE(reviewed_by, ''))) LIKE 'ADMIN%'
          )
          ON CONFLICT(channel_id) DO UPDATE SET
            username = excluded.username,
            verdict = excluded.verdict,
            reason = excluded.reason,
            confidence = excluded.confidence,
            details = excluded.details,
            scanned_at = excluded.scanned_at
          WHERE NOT EXISTS (
            SELECT 1 FROM channels
            WHERE channel_id = ? AND UPPER(TRIM(COALESCE(reviewed_by, ''))) LIKE 'ADMIN%'
          )
        `).bind(
          channelIdStr,
          username,
          mappedVerdict,
          banReason,
          Math.round(confidence),
          evidence,
          updatedAt,
          numericId,
          numericId
        );

        const batchResults = await env.DB.batch([channelStmt, verdictStmt]);
        if (Number(batchResults[0]?.meta?.changes ?? 0) === 0) {
          const lockedNow = await env.DB.prepare(
            "SELECT status, reviewed_by FROM channels WHERE channel_id = ?"
          ).bind(numericId).first<{ status: string; reviewed_by: string | null }>();
          if (lockedNow && isAdminReviewed(lockedNow.reviewed_by)) {
            return jsonResponse({
              success: true,
              lockedByAdmin: true,
              channel_id: numericId,
              status: lockedNow.status
            });
          }
        }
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

        return jsonResponse({ success: true, channel_id: numericId, status });
      }

      return jsonResponse({ error: "Not Found" }, 404);
    } catch (err: any) {
      console.error(`[Worker Top-Level Error] ${err?.message || err}`);
      return jsonResponse({ error: "Internal Server Error" }, 500);
    }
  }
};

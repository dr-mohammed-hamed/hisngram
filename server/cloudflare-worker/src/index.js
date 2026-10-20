/**
 * Puregram Guard API — Cloudflare Worker + D1 Database
 * Isolated high-performance backend for Puregram channel security.
 */

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
  "Content-Type": "application/json; charset=utf-8"
};

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: CORS_HEADERS
  });
}

export default {
  async fetch(request, env, ctx) {
    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const pathname = url.pathname.replace(/\/+$/, "") || "/";

    try {
      // 1. Health check
      if (pathname === "/" && request.method === "GET") {
        return jsonResponse({
          service: "Puregram Guard API",
          status: "online",
          engine: "Cloudflare Workers + D1",
          version: "1.0.0"
        });
      }

      // 2. GET /channels/:id — الاستعلام عن قناة معينة
      const singleMatch = pathname.match(/^\/channels\/(-?\d+)$/);
      if (singleMatch && request.method === "GET") {
        const canonicalId = singleMatch[1];
        const row = await env.DB.prepare(
          "SELECT status, ban_reason FROM channels WHERE channel_id = ?"
        ).bind(canonicalId).first();

        if (row) {
          return jsonResponse({
            status: row.status,
            ban_reason: row.ban_reason || ""
          });
        }
        return jsonResponse({ status: "unknown" }, 404);
      }

      // 3. GET /channels — مزامنة كافة القواعد
      if (pathname === "/channels" && request.method === "GET") {
        const { results } = await env.DB.prepare(
          "SELECT channel_id, username, status FROM channels"
        ).all();

        return jsonResponse(results || []);
      }

      // 4. POST /channels — حفظ أو تحديث حكم قناة
      if (pathname === "/channels" && request.method === "POST") {
        const body = await request.json();
        const channelId = body.channel_id;
        if (channelId === undefined || channelId === null || channelId === '') {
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

        return jsonResponse({ success: true, channel_id: channelId, status });
      }

      return jsonResponse({ error: "Not Found" }, 404);
    } catch (err) {
      return jsonResponse({ error: err.message || "Internal Server Error" }, 500);
    }
  }
};

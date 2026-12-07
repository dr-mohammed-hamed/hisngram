import {
  base64UrlEncode,
  decryptHandle,
  encryptHandle,
  timingSafeEqual,
} from "./crypto";
import { FcmEnv, sendFcmDataMessage } from "./fcm";

const MAX_WEBPUSH_BODY_BYTES = 16384;
const MAX_INLINE_FCM_BODY_BYTES = 2600;
const MIN_FCM_TOKEN_LEN = 20;
const MAX_FCM_TOKEN_LEN = 512;
const REGISTER_RATE_LIMIT_WINDOW_MS = 60_000;
const REGISTER_RATE_LIMIT_MAX_REQUESTS = 10;

const registerRateBuckets = new Map<string, { count: number; resetAtMs: number }>();

function isRegisterRateLimited(request: Request): boolean {
  const clientIp =
    request.headers.get("CF-Connecting-IP") ??
    request.headers.get("X-Forwarded-For")?.split(",")[0]?.trim() ??
    "unknown";
  const now = Date.now();

  // Opportunistic cleanup to keep isolate memory bounded
  if (registerRateBuckets.size > 1000) {
    for (const [ip, bucket] of registerRateBuckets.entries()) {
      if (now >= bucket.resetAtMs) {
        registerRateBuckets.delete(ip);
      }
    }
    if (registerRateBuckets.size > 2000) {
      const excess = registerRateBuckets.size - 2000;
      let removed = 0;
      for (const ip of registerRateBuckets.keys()) {
        registerRateBuckets.delete(ip);
        if (++removed >= excess) {
          break;
        }
      }
    }
  }

  const existing = registerRateBuckets.get(clientIp);
  if (!existing || now >= existing.resetAtMs) {
    registerRateBuckets.set(clientIp, {
      count: 1,
      resetAtMs: now + REGISTER_RATE_LIMIT_WINDOW_MS,
    });
    return false;
  }

  existing.count += 1;
  return existing.count > REGISTER_RATE_LIMIT_MAX_REQUESTS;
}

export interface Env extends FcmEnv {
  PUSH_PROXY_ENC_KEY: string;
  PUSH_PROXY_REGISTER_SECRET?: string;
}

interface RegisterRequestBody {
  fcmToken?: unknown;
}

function jsonResponse(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

async function handleRegister(request: Request, env: Env): Promise<Response> {
  if (isRegisterRateLimited(request)) {
    return new Response(
      JSON.stringify({ ok: false, error: "Too Many Requests" }),
      {
        status: 429,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store",
          "Retry-After": "60",
        },
      }
    );
  }

  const configuredSecret = env.PUSH_PROXY_REGISTER_SECRET?.trim();
  if (typeof configuredSecret !== "string" || configuredSecret.length === 0) {
    return jsonResponse(500, {
      ok: false,
      error: "Server registration secret is not configured",
    });
  }
  const providedSecret = (request.headers.get("X-App-Secret") ?? "").trim();
  if (!timingSafeEqual(providedSecret, configuredSecret)) {
    return jsonResponse(401, { ok: false, error: "Unauthorized" });
  }

  if (!env.PUSH_PROXY_ENC_KEY || env.PUSH_PROXY_ENC_KEY.length === 0) {
    return jsonResponse(500, {
      ok: false,
      error: "Server encryption key is not configured",
    });
  }

  let parsedBody: RegisterRequestBody;
  try {
    parsedBody = (await request.json()) as RegisterRequestBody;
  } catch {
    return jsonResponse(400, { ok: false, error: "Invalid JSON body" });
  }

  if (typeof parsedBody !== "object" || parsedBody === null) {
    return jsonResponse(400, { ok: false, error: "Invalid JSON object" });
  }

  const fcmToken = parsedBody.fcmToken;
  if (
    typeof fcmToken !== "string" ||
    fcmToken.length < MIN_FCM_TOKEN_LEN ||
    fcmToken.length > MAX_FCM_TOKEN_LEN ||
    /\s/.test(fcmToken)
  ) {
    return jsonResponse(400, {
      ok: false,
      error: "fcmToken must be a string between 20 and 512 characters",
    });
  }

  const handle = await encryptHandle(fcmToken, env.PUSH_PROXY_ENC_KEY);
  const origin = new URL(request.url).origin;
  const endpoint = `${origin}/p/${handle}`;

  return jsonResponse(200, { endpoint });
}

async function handlePush(
  request: Request,
  env: Env,
  handle: string
): Promise<Response> {
  if (!handle || !/^[A-Za-z0-9_-]+$/.test(handle)) {
    return jsonResponse(400, { ok: false, error: "Malformed push handle" });
  }

  const contentLengthHeader = request.headers.get("Content-Length");
  if (contentLengthHeader !== null) {
    const declaredLength = Number(contentLengthHeader);
    if (!Number.isFinite(declaredLength) || declaredLength < 0) {
      return jsonResponse(400, { ok: false, error: "Invalid Content-Length" });
    }
    if (declaredLength > MAX_WEBPUSH_BODY_BYTES) {
      return jsonResponse(413, { ok: false, error: "Payload Too Large" });
    }
  }

  const body = await request.arrayBuffer();
  if (body.byteLength > MAX_WEBPUSH_BODY_BYTES) {
    return jsonResponse(413, { ok: false, error: "Payload Too Large" });
  }

  if (!env.PUSH_PROXY_ENC_KEY || env.PUSH_PROXY_ENC_KEY.length === 0) {
    return jsonResponse(500, {
      ok: false,
      error: "Server encryption key is not configured",
    });
  }

  const fcmToken = await decryptHandle(handle, env.PUSH_PROXY_ENC_KEY);
  if (!fcmToken) {
    // 410 Gone instructs Telegram to unregister the dead/invalid WebPush endpoint.
    return new Response(null, { status: 410 });
  }

  let dataPayload: Record<string, string>;
  if (body.byteLength > 0 && body.byteLength <= MAX_INLINE_FCM_BODY_BYTES) {
    const rawEncoding = request.headers.get("Content-Encoding")?.trim();
    const contentEncoding =
      rawEncoding === "aes128gcm" || rawEncoding === "aesgcm" ? rawEncoding : "aes128gcm";
    dataPayload = {
      wp: base64UrlEncode(body),
      enc: contentEncoding,
    };
  } else {
    dataPayload = {
      wp_wake: "1",
    };
  }

  try {
    const result = await sendFcmDataMessage(env, fcmToken, dataPayload);
    if (result.ok) {
      return new Response(null, { status: 201 });
    }
    if (result.unregistered) {
      return new Response(null, { status: 410 });
    }
    return jsonResponse(502, {
      ok: false,
      error: "Bad Gateway",
    });
  } catch {
    return jsonResponse(502, {
      ok: false,
      error: "Bad Gateway",
    });
  }
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const { pathname } = url;

    if (pathname === "/health") {
      if (request.method !== "GET") {
        return jsonResponse(405, { ok: false, error: "Method Not Allowed" });
      }
      return jsonResponse(200, { ok: true, service: "hisngram-push-proxy" });
    }

    if (pathname === "/register") {
      if (request.method !== "POST") {
        return jsonResponse(405, { ok: false, error: "Method Not Allowed" });
      }
      return handleRegister(request, env);
    }

    if (pathname.startsWith("/p/")) {
      if (request.method !== "POST") {
        return jsonResponse(405, { ok: false, error: "Method Not Allowed" });
      }
      const handle = pathname.slice("/p/".length);
      return handlePush(request, env, handle);
    }

    return jsonResponse(404, { ok: false, error: "Not Found" });
  },
};

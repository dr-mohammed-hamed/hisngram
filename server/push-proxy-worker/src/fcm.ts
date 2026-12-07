import { base64UrlEncode } from "./crypto";

const OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token";
const FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const TOKEN_REFRESH_BUFFER_MS = 5 * 60 * 1000;
const JWT_LIFETIME_SECONDS = 3600;

export interface FcmEnv {
  FIREBASE_SERVICE_ACCOUNT: string;
}

interface ServiceAccount {
  project_id: string;
  client_email: string;
  private_key: string;
}

interface CachedAccessToken {
  accessToken: string;
  expiresAtMs: number;
  cacheKey: string;
}

interface OAuthTokenResponse {
  access_token?: string;
  expires_in?: number;
  error?: string;
  error_description?: string;
}

interface FcmErrorDetail {
  "@type"?: string;
  errorCode?: string;
}

interface FcmErrorResponse {
  error?: {
    code?: number;
    message?: string;
    status?: string;
    details?: FcmErrorDetail[];
  };
}

export type FcmSendResult =
  | { ok: true }
  | { ok: false; unregistered: boolean; status: number; error: string };

const textEncoder = new TextEncoder();

let cachedToken: CachedAccessToken | null = null;
let inFlightRefresh: Promise<string> | null = null;

function parseServiceAccount(rawJson: string): ServiceAccount {
  const cleaned = rawJson ? rawJson.replace(/^\uFEFF/, "").trim() : "";
  if (cleaned.length === 0) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT is not configured");
  }
  const parsed: unknown = JSON.parse(cleaned);
  if (typeof parsed !== "object" || parsed === null) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT must be a JSON object");
  }
  const sa = parsed as Partial<ServiceAccount>;
  if (
    typeof sa.project_id !== "string" ||
    sa.project_id.trim().length === 0 ||
    typeof sa.client_email !== "string" ||
    sa.client_email.trim().length === 0 ||
    typeof sa.private_key !== "string" ||
    sa.private_key.trim().length === 0
  ) {
    throw new Error(
      "FIREBASE_SERVICE_ACCOUNT missing required fields (project_id, client_email, private_key)"
    );
  }
  return {
    project_id: sa.project_id.trim(),
    client_email: sa.client_email.trim(),
    private_key: sa.private_key,
  };
}

function pemToPkcs8Bytes(pem: string): Uint8Array {
  const normalized = pem
    .replace(/\\n/g, "\n")
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");

  const binary = atob(normalized);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

async function createSignedJwt(sa: ServiceAccount): Promise<string> {
  const nowSec = Math.floor(Date.now() / 1000);
  const header = base64UrlEncode(
    textEncoder.encode(JSON.stringify({ alg: "RS256", typ: "JWT" }))
  );
  const claims = base64UrlEncode(
    textEncoder.encode(
      JSON.stringify({
        iss: sa.client_email,
        scope: FCM_SCOPE,
        aud: OAUTH_TOKEN_URL,
        iat: nowSec,
        exp: nowSec + JWT_LIFETIME_SECONDS,
      })
    )
  );
  const signingInput = `${header}.${claims}`;

  const keyBytes = pemToPkcs8Bytes(sa.private_key);
  const signingKey = await crypto.subtle.importKey(
    "pkcs8",
    keyBytes,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );

  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    signingKey,
    textEncoder.encode(signingInput)
  );

  return `${signingInput}.${base64UrlEncode(signature)}`;
}

async function fetchNewAccessToken(sa: ServiceAccount): Promise<string> {
  const assertion = await createSignedJwt(sa);
  const body = new URLSearchParams({
    grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
    assertion,
  });

  const response = await fetch(OAUTH_TOKEN_URL, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: body.toString(),
    signal: AbortSignal.timeout(8000),
  });

  const rawText = await response.text();
  let payload: OAuthTokenResponse = {};
  try {
    payload = JSON.parse(rawText) as OAuthTokenResponse;
  } catch {
    throw new Error(`OAuth token exchange failed (${response.status}): non-JSON response`);
  }
  if (!response.ok || !payload.access_token) {
    const detail = payload.error_description || payload.error || response.statusText;
    throw new Error(`OAuth token exchange failed (${response.status}): ${detail}`);
  }

  const expiresInMs = Math.max(60, payload.expires_in ?? JWT_LIFETIME_SECONDS) * 1000;
  cachedToken = {
    accessToken: payload.access_token,
    expiresAtMs: Date.now() + expiresInMs,
    cacheKey: `${sa.project_id}:${sa.client_email}`,
  };
  return payload.access_token;
}

async function getAccessToken(sa: ServiceAccount): Promise<string> {
  const cacheKey = `${sa.project_id}:${sa.client_email}`;
  if (
    cachedToken &&
    cachedToken.cacheKey === cacheKey &&
    Date.now() < cachedToken.expiresAtMs - TOKEN_REFRESH_BUFFER_MS
  ) {
    return cachedToken.accessToken;
  }

  if (inFlightRefresh) {
    return inFlightRefresh;
  }

  inFlightRefresh = fetchNewAccessToken(sa).finally(() => {
    inFlightRefresh = null;
  });
  return inFlightRefresh;
}

function isUnregisteredError(status: number, rawBody: string): {
  unregistered: boolean;
  message: string;
} {
  if (status === 404) {
    return { unregistered: true, message: rawBody || "HTTP 404" };
  }

  try {
    const parsed = JSON.parse(rawBody) as FcmErrorResponse;
    const err = parsed.error;
    if (!err) {
      return { unregistered: false, message: rawBody || `HTTP ${status}` };
    }

    const message = err.message || rawBody || `HTTP ${status}`;
    const rpcStatus = err.status || "";
    const detailCodes = (err.details ?? [])
      .map((d) => d.errorCode)
      .filter((c): c is string => typeof c === "string");

    if (detailCodes.includes("UNREGISTERED") || rpcStatus === "NOT_FOUND") {
      return { unregistered: true, message };
    }

    const lowerMsg = message.toLowerCase();
    if (
      (detailCodes.includes("INVALID_ARGUMENT") || rpcStatus === "INVALID_ARGUMENT") &&
      (lowerMsg.includes("registration token") || lowerMsg.includes("unregistered"))
    ) {
      return { unregistered: true, message };
    }

    return { unregistered: false, message };
  } catch {
    return { unregistered: false, message: rawBody || `HTTP ${status}` };
  }
}

/**
 * Sends a high-priority Android data message via Firebase Cloud Messaging HTTP v1 API.
 */
export async function sendFcmDataMessage(
  env: FcmEnv,
  fcmToken: string,
  dataPayload: Record<string, string>
): Promise<FcmSendResult> {
  const sa = parseServiceAccount(env.FIREBASE_SERVICE_ACCOUNT);
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(
    sa.project_id
  )}/messages:send`;

  const requestBody = JSON.stringify({
    message: {
      token: fcmToken,
      data: dataPayload,
      android: {
        priority: "HIGH",
        ttl: "60s",
      },
    },
  });

  let accessToken = await getAccessToken(sa);
  let response = await fetch(endpoint, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json",
    },
    body: requestBody,
    signal: AbortSignal.timeout(8000),
  });

  if (response.status === 401) {
    if (cachedToken?.accessToken === accessToken) {
      cachedToken = null;
    }
    accessToken = await getAccessToken(sa);
    response = await fetch(endpoint, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: requestBody,
      signal: AbortSignal.timeout(8000),
    });
  }

  if (response.ok) {
    return { ok: true };
  }

  const errorText = await response.text();
  const parsed = isUnregisteredError(response.status, errorText);
  return {
    ok: false,
    unregistered: parsed.unregistered,
    status: response.status,
    error: parsed.message,
  };
}

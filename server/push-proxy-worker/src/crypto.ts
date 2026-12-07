const AES_GCM_IV_BYTES = 12;
const AES_GCM_TAG_BYTES = 16;
const HANDLE_VERSION = 1;
const MIN_FCM_TOKEN_LEN = 20;
const MAX_FCM_TOKEN_LEN = 512;

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder("utf-8", { fatal: true, ignoreBOM: false });

interface HandlePayload {
  t: string;
  v: number;
}

/**
 * Encodes raw bytes into unpadded Base64URL (`-` and `_`).
 */
export function base64UrlEncode(input: ArrayBuffer | Uint8Array): string {
  const bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
  const chunkSize = 0x8000;
  let binary = "";
  for (let i = 0; i < bytes.length; i += chunkSize) {
    const chunk = bytes.subarray(i, i + chunkSize);
    binary += String.fromCharCode(...chunk);
  }
  return btoa(binary)
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

/**
 * Decodes an unpadded or padded Base64URL string into bytes.
 * Returns null if the input is malformed.
 */
export function base64UrlDecode(input: string): Uint8Array | null {
  if (input.length === 0 || !/^[A-Za-z0-9_-]+=*$/.test(input)) {
    return null;
  }
  const normalized = input.replace(/-/g, "+").replace(/_/g, "/");
  const mod = normalized.length % 4;
  if (mod === 1) {
    return null;
  }
  const padded = mod === 0 ? normalized : normalized + "=".repeat(4 - mod);
  try {
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

async function deriveAesGcmKey(
  secretKeyB64: string,
  usages: ("encrypt" | "decrypt")[]
): Promise<CryptoKey> {
  if (!secretKeyB64 || secretKeyB64.length === 0) {
    throw new Error("PUSH_PROXY_ENC_KEY is not configured");
  }
  const keyDigest = await crypto.subtle.digest(
    "SHA-256",
    textEncoder.encode(secretKeyB64)
  );
  return crypto.subtle.importKey(
    "raw",
    keyDigest,
    { name: "AES-GCM" },
    false,
    usages
  );
}

/**
 * Encrypts an FCM registration token into a stateless Base64URL handle
 * using AES-256-GCM with a 12-byte random IV.
 */
export async function encryptHandle(
  fcmToken: string,
  secretKeyB64: string
): Promise<string> {
  const key = await deriveAesGcmKey(secretKeyB64, ["encrypt"]);
  const iv = crypto.getRandomValues(new Uint8Array(AES_GCM_IV_BYTES));
  const payload: HandlePayload = { t: fcmToken, v: HANDLE_VERSION };
  const plaintext = textEncoder.encode(JSON.stringify(payload));

  const ciphertextBuffer = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv },
    key,
    plaintext
  );
  const ciphertext = new Uint8Array(ciphertextBuffer);

  const packed = new Uint8Array(iv.byteLength + ciphertext.byteLength);
  packed.set(iv, 0);
  packed.set(ciphertext, iv.byteLength);

  return base64UrlEncode(packed);
}

/**
 * Decrypts and validates a stateless Base64URL handle back into an FCM token.
 * Returns null if authentication fails or the payload is malformed.
 */
export async function decryptHandle(
  handle: string,
  secretKeyB64: string
): Promise<string | null> {
  const packed = base64UrlDecode(handle);
  if (!packed || packed.byteLength < AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES + 2) {
    return null;
  }

  const iv = packed.subarray(0, AES_GCM_IV_BYTES);
  const ciphertext = packed.subarray(AES_GCM_IV_BYTES);

  try {
    const key = await deriveAesGcmKey(secretKeyB64, ["decrypt"]);
    const plaintextBuffer = await crypto.subtle.decrypt(
      { name: "AES-GCM", iv },
      key,
      ciphertext
    );
    const jsonText = textDecoder.decode(plaintextBuffer);
    const parsed: unknown = JSON.parse(jsonText);

    if (typeof parsed !== "object" || parsed === null) {
      return null;
    }
    const candidate = parsed as Partial<HandlePayload>;
    if (
      candidate.v !== HANDLE_VERSION ||
      typeof candidate.t !== "string" ||
      candidate.t.length < MIN_FCM_TOKEN_LEN ||
      candidate.t.length > MAX_FCM_TOKEN_LEN ||
      /\s/.test(candidate.t)
    ) {
      return null;
    }
    return candidate.t;
  } catch {
    return null;
  }
}

/**
 * Constant-time string comparison over UTF-8 bytes to prevent timing attacks
 * when verifying shared secrets such as X-App-Secret.
 */
export function timingSafeEqual(a: string, b: string): boolean {
  const aBytes = textEncoder.encode(a);
  const bBytes = textEncoder.encode(b);
  const maxLen = Math.max(aBytes.length, bBytes.length);

  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < maxLen; i++) {
    diff |= (aBytes[i] ?? 0) ^ (bBytes[i] ?? 0);
  }
  return diff === 0;
}

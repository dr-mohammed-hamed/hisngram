/**
 * Puregram Guard API — Shared Types and Interfaces
 */

export interface D1Database {
  prepare(query: string): D1PreparedStatement;
  batch<T = unknown>(statements: D1PreparedStatement[]): Promise<D1Result<T>[]>;
  exec(query: string): Promise<D1ExecResult>;
}

export interface D1PreparedStatement {
  bind(...values: unknown[]): D1PreparedStatement;
  first<T = unknown>(colName?: string): Promise<T | null>;
  run<T = unknown>(): Promise<D1Result<T>>;
  all<T = unknown>(): Promise<D1Result<T>>;
}

export interface D1Result<T = unknown> {
  results?: T[];
  success: boolean;
  error?: string;
  meta?: Record<string, unknown>;
}

export interface D1ExecResult {
  count: number;
  duration: number;
}

export interface KVNamespace {
  get(key: string, type?: "text"): Promise<string | null>;
  getWithMetadata<Metadata = unknown>(
    key: string,
    type?: "text"
  ): Promise<{ value: string | null; metadata: Metadata | null }>;
  put(
    key: string,
    value: string,
    options?: { expirationTtl?: number; metadata?: Record<string, unknown> }
  ): Promise<void>;
  delete(key: string): Promise<void>;
}

export interface Env {
  DB: D1Database;
  CHANNELS_CACHE_KV?: KVNamespace;
  APP_SHARED_SECRET?: string;
  GROQ_API_KEY?: string;
  GEMINI_API_KEY?: string;
  OPENROUTER_API_KEY?: string;
  GROQ_MODEL?: string;
  GEMINI_MODEL?: string;
  OPENROUTER_MODEL?: string;
  ALERT_BOT_TOKEN?: string;
  ALERT_CHAT_ID?: string;
  REVIEW_BOT_TOKEN?: string;
  REVIEW_CHAT_ID?: string;
  ADMIN_DASHBOARD_URL?: string;
}

export interface ScanPayload {
  channelId: string;
  title: string;
  username?: string;
  description?: string;
  messages: string[];
  imageBase64?: string; // Avatar or sample media JPEG Base64
  imageMimeType?: string;
  preferredProvider?: string;
  preferredModel?: string;
  isBot?: boolean;
  forceRescan?: boolean;
}

export interface ScanVerdict {
  shouldBan: boolean;
  reason: string;
  confidence: number;
  details: string;
  detectedContent: string[];
}

export type ReviewRequestType = "unblock_appeal" | "violation_report";

export interface ReviewRequestPayload {
  channelId: string;
  title?: string;
  username?: string;
  currentStatus?: string;
  reason?: string;
  requestType?: ReviewRequestType | string;
  category?: string;
  userReason?: string;
}

export interface ILLMProvider {
  name: string;
  scan(payload: ScanPayload, env: Env): Promise<ScanVerdict>;
}

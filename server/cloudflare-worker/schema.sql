-- Centralized Channel Verdicts (New LLM Inspection Pipeline)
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

-- Preserved Legacy Table (Backward Compatibility for existing /channels queries)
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

CREATE INDEX IF NOT EXISTS idx_channels_updated_at_covering
  ON channels(updated_at, channel_id, username, status);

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
);

CREATE INDEX IF NOT EXISTS idx_review_requests_status_count
  ON ReviewRequests(status, request_count DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_review_requests_type_status
  ON ReviewRequests(request_type, status, request_count DESC, updated_at DESC);

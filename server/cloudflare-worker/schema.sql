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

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

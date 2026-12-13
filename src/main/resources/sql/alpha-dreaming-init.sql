-- 阶段 3B 的入站顺序、受众队列、代与回执。
CREATE TABLE IF NOT EXISTS alpha_inbound(
  global_seq INTEGER PRIMARY KEY AUTOINCREMENT,
  event_key TEXT NOT NULL UNIQUE,
  received_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS wiki_audience(
  scope_key TEXT PRIMARY KEY,
  character_id TEXT NOT NULL,
  stream_id TEXT NOT NULL,
  conversation_id TEXT NOT NULL,
  fact_watermark INTEGER NOT NULL DEFAULT 0,
  committed_seq INTEGER NOT NULL DEFAULT 0,
  revision INTEGER NOT NULL DEFAULT 0,
  active_generation TEXT,
  state TEXT NOT NULL DEFAULT 'ABSENT',
  first_seen_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS wiki_inbound(
  scope_key TEXT NOT NULL,
  event_key TEXT NOT NULL,
  inbound_seq INTEGER NOT NULL,
  kind TEXT NOT NULL,
  record_id TEXT,
  record_rev INTEGER,
  target_id TEXT,
  target_rev INTEGER,
  arrived_at INTEGER NOT NULL,
  codepoints INTEGER,
  ready INTEGER NOT NULL DEFAULT 0,
  consumed INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(scope_key, event_key)
);
CREATE INDEX IF NOT EXISTS wiki_inbound_order ON wiki_inbound(scope_key, inbound_seq);

CREATE TABLE IF NOT EXISTS wiki_change(
  scope_key TEXT NOT NULL,
  seq INTEGER NOT NULL,
  event_key TEXT NOT NULL,
  kind TEXT NOT NULL,
  record_id TEXT NOT NULL,
  record_rev INTEGER NOT NULL,
  target_id TEXT,
  target_rev INTEGER,
  codepoints INTEGER,
  correlation TEXT,
  arrived_at INTEGER NOT NULL,
  consumed_gen TEXT,
  PRIMARY KEY(scope_key, seq)
);

CREATE TABLE IF NOT EXISTS wiki_generation(
  generation_id TEXT PRIMARY KEY,
  scope_key TEXT NOT NULL,
  base_generation TEXT,
  revision INTEGER NOT NULL,
  fact_watermark INTEGER NOT NULL,
  through_seq INTEGER NOT NULL,
  state TEXT NOT NULL,
  manifest_sha256 TEXT,
  detail TEXT,
  created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS wiki_receipt(
  scope_key TEXT NOT NULL,
  generation_id TEXT NOT NULL,
  page TEXT NOT NULL,
  event_id TEXT NOT NULL,
  record_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  seq INTEGER,
  PRIMARY KEY(scope_key, generation_id, page)
);

CREATE TABLE IF NOT EXISTS wiki_reject(
  scope_key TEXT NOT NULL,
  generation_id TEXT NOT NULL,
  reason TEXT NOT NULL,
  detail TEXT,
  at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS wiki_grant(
  grant_id TEXT PRIMARY KEY,
  scope_key TEXT NOT NULL,
  record_id TEXT NOT NULL,
  record_rev INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS wiki_retry(
  scope_key TEXT PRIMARY KEY REFERENCES wiki_audience(scope_key),
  failures INTEGER NOT NULL CHECK(failures BETWEEN 1 AND 3),
  retry_at_ms INTEGER,
  CHECK((failures=3)=(retry_at_ms IS NULL))
);

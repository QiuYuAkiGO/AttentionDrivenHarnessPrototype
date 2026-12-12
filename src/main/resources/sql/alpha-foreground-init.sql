CREATE TABLE IF NOT EXISTS foreground (
  event_id TEXT PRIMARY KEY REFERENCES events(event_id),
  attention TEXT NOT NULL DEFAULT '{}',
  model_times TEXT NOT NULL DEFAULT '{}',
  state TEXT NOT NULL DEFAULT 'PENDING',
  committed_count INTEGER NOT NULL DEFAULT 0,
  checkpoint TEXT,
  critical_consumed INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS foreground_actions (
  action_key TEXT PRIMARY KEY,
  event_id TEXT NOT NULL REFERENCES foreground(event_id),
  kind TEXT NOT NULL, step INTEGER NOT NULL,
  content TEXT NOT NULL, citations TEXT NOT NULL, dependencies TEXT NOT NULL,
  delivery TEXT NOT NULL DEFAULT 'QUEUED',
  receipt TEXT, review_stream TEXT, review_seq INTEGER, reviewed_at TEXT,
  UNIQUE (event_id, step)
);

CREATE TABLE IF NOT EXISTS foreground_evidence (
  event_id TEXT NOT NULL REFERENCES foreground(event_id),
  phase TEXT NOT NULL,
  audience TEXT NOT NULL, stream_id TEXT NOT NULL,
  read_seq INTEGER NOT NULL, through_seq INTEGER NOT NULL, read_at TEXT NOT NULL,
  refs TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS foreground_nudges (
  target TEXT NOT NULL REFERENCES foreground(event_id),
  source TEXT NOT NULL REFERENCES foreground(event_id),
  received TEXT NOT NULL,
  PRIMARY KEY (target, source)
);

CREATE TABLE IF NOT EXISTS foreground_cooldown (
  single INTEGER PRIMARY KEY CHECK (single=1),
  remaining_ns INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS foreground_urgent (
  event_id TEXT PRIMARY KEY REFERENCES foreground(event_id)
);

CREATE TABLE IF NOT EXISTS foreground_focus (
  single INTEGER PRIMARY KEY CHECK (single=1),
  event_id TEXT REFERENCES foreground(event_id)
);

CREATE TABLE IF NOT EXISTS foreground_handoffs (
  action_key TEXT PRIMARY KEY REFERENCES foreground_actions(action_key),
  handed_at TEXT NOT NULL,
  deadline_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS foreground_send_errors (
  action_key TEXT PRIMARY KEY REFERENCES foreground_actions(action_key),
  code TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS foreground_score_repair (
  score_id TEXT PRIMARY KEY,
  dispatched TEXT NOT NULL,
  attempts INTEGER NOT NULL,
  feedback TEXT NOT NULL,
  exhausted INTEGER NOT NULL
);

INSERT OR IGNORE INTO foreground(event_id)
SELECT event_id FROM events WHERE path='/v2/ingest';

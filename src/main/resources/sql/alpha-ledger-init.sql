PRAGMA journal_mode=WAL;
PRAGMA synchronous=FULL;
PRAGMA foreign_keys=ON;

CREATE TABLE IF NOT EXISTS binding (
  singleton INTEGER PRIMARY KEY CHECK (singleton=1),
  character TEXT NOT NULL, source TEXT NOT NULL, account TEXT NOT NULL,
  stream TEXT NOT NULL, initial_head INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS events (
  event_id TEXT NOT NULL UNIQUE, chat_type TEXT NOT NULL, chat_id TEXT NOT NULL,
  reply_id TEXT, first_received_at TEXT NOT NULL, path TEXT NOT NULL, request TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'PENDING', details TEXT NOT NULL DEFAULT '{}',
  conflict_seen INTEGER NOT NULL DEFAULT 0, sent INTEGER NOT NULL DEFAULT 0,
  retries INTEGER NOT NULL DEFAULT 0, retry_at INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS events_retry ON events(state, retry_at);

CREATE TABLE IF NOT EXISTS control_identity (
  event_id TEXT PRIMARY KEY REFERENCES events(event_id),
  occurred_at TEXT NOT NULL
);

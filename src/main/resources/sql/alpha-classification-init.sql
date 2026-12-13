CREATE TABLE IF NOT EXISTS alpha_classification (
  event_id TEXT PRIMARY KEY REFERENCES events(event_id),
  classification TEXT NOT NULL CHECK (classification IN ('FACT', 'QUESTION', 'MIXED', 'TASK')),
  fact_spans TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS alpha_question_route (
  event_id TEXT PRIMARY KEY REFERENCES events(event_id),
  route TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS alpha_question_delta (
  event_id TEXT NOT NULL REFERENCES events(event_id),
  record_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  codepoints INTEGER NOT NULL CHECK (codepoints BETWEEN 1 AND 2048),
  PRIMARY KEY (event_id, record_id, revision)
);

CREATE TABLE IF NOT EXISTS alpha_tool_commit (
  event_id TEXT NOT NULL REFERENCES events(event_id),
  step TEXT NOT NULL,
  tool TEXT NOT NULL,
  arguments TEXT NOT NULL,
  result TEXT NOT NULL,
  PRIMARY KEY (event_id,step)
);

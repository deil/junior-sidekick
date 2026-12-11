CREATE TABLE automation_runs (
    id INTEGER PRIMARY KEY,
    automation_id INTEGER NOT NULL REFERENCES automations(id),
    session_id INTEGER NOT NULL UNIQUE REFERENCES sessions(id),
    started_at TEXT NOT NULL,
    finished_at TEXT
);

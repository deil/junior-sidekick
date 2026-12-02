CREATE TABLE sessions (
    id INTEGER PRIMARY KEY,
    project_id INTEGER REFERENCES projects(id),
    started_at TEXT NOT NULL
);

CREATE TABLE tasks (
    id INTEGER PRIMARY KEY,
    uid TEXT NOT NULL UNIQUE,
    session_id INTEGER NOT NULL UNIQUE REFERENCES sessions(id),
    parent_session_id INTEGER REFERENCES sessions(id),
    description TEXT NOT NULL,
    subagent_type TEXT NOT NULL,
    prompt TEXT NOT NULL,
    started_at TEXT NOT NULL,
    CHECK (parent_session_id <> session_id)
);

CREATE INDEX tasks_by_parent_session ON tasks (parent_session_id);

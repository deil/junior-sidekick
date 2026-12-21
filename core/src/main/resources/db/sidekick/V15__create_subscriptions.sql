CREATE TABLE subscriptions (
    id INTEGER PRIMARY KEY,
    session_id INTEGER NOT NULL REFERENCES sessions(id),
    source_type TEXT NOT NULL,
    source_key TEXT NOT NULL
);

CREATE UNIQUE INDEX subscriptions_by_source_and_session
    ON subscriptions (source_type, source_key, session_id);

CREATE UNIQUE INDEX subscriptions_by_chat_source
    ON subscriptions (source_type, source_key)
    WHERE source_type IN ('slack:Thread', 'discord:Thread', 'discord:DM');

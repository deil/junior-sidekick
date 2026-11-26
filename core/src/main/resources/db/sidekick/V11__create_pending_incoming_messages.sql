CREATE TABLE pending_incoming_messages (
    id INTEGER PRIMARY KEY,
    platform TEXT NOT NULL,
    batch_key TEXT NOT NULL,
    queued_at TEXT NOT NULL,
    message_json TEXT NOT NULL CHECK (json_valid(message_json))
);

CREATE INDEX pending_incoming_messages_by_batch
    ON pending_incoming_messages (platform, batch_key, id);

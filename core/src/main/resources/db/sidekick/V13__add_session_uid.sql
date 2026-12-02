ALTER TABLE sessions ADD COLUMN uid TEXT;

UPDATE sessions SET uid = 'legacy-session:' || id;

ALTER TABLE sessions ALTER COLUMN uid SET NOT NULL;

CREATE UNIQUE INDEX sessions_by_uid ON sessions (uid);

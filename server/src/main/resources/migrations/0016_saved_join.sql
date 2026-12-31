-- For the join with the app: a new version for each change, the versions before it as JSON, and deletions that stay.
ALTER TABLE saved ADD COLUMN version TEXT NOT NULL DEFAULT '';
ALTER TABLE saved ADD COLUMN history TEXT NOT NULL DEFAULT '[]';
ALTER TABLE saved ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
UPDATE saved SET version = lower(hex(randomblob(8)));

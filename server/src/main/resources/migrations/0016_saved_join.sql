-- For the join with the app: when its device changed an entry, a number that grows with each change here, and deletions that stay.
ALTER TABLE saved ADD COLUMN changed_ms INTEGER NOT NULL DEFAULT 0;
ALTER TABLE saved ADD COLUMN stamp INTEGER NOT NULL DEFAULT 0;
ALTER TABLE saved ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
UPDATE saved SET stamp = rowid;
-- Another store, for example a new server or one without its database, has another ID, and an app joins it anew.
CREATE TABLE saved_store (id TEXT NOT NULL);
INSERT INTO saved_store (id) VALUES (lower(hex(randomblob(8))));

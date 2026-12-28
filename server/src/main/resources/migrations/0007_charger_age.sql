-- "imported" is when the source gave the data. A data server can hand out old data every day, so "checked" is when yabrp last asked.
ALTER TABLE charger_import ADD COLUMN checked INTEGER NOT NULL DEFAULT 0;
UPDATE charger_import SET checked = imported;

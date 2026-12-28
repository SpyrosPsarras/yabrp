-- 0 when the source has no power for a fast plug. Then power_kw is a guess.
ALTER TABLE charger_connector ADD COLUMN power_known INTEGER NOT NULL DEFAULT 1;

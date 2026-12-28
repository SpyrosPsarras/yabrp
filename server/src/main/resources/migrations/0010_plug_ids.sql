-- The official IDs of the plugs, without signs and with a space between them. Only of fast ones, to know which are free.
ALTER TABLE charger_connector ADD COLUMN ids TEXT NOT NULL DEFAULT '';

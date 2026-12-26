-- All rows of a country come from one source. An import replaces them.
CREATE TABLE charger (
    row_id INTEGER PRIMARY KEY,
    id TEXT NOT NULL UNIQUE,
    country TEXT NOT NULL,
    name TEXT NOT NULL,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    network TEXT,
    source TEXT NOT NULL,
    -- Credit and licence, as the app must show them.
    attribution TEXT NOT NULL,
    -- ISO 8601, UTC.
    updated TEXT
);
CREATE INDEX charger_country ON charger (country);

-- Only connectors with a known power. A station without one has no rows here.
CREATE TABLE charger_connector (
    charger_row INTEGER NOT NULL REFERENCES charger (row_id) ON DELETE CASCADE,
    plug TEXT NOT NULL,
    power_kw REAL NOT NULL CHECK (power_kw > 0),
    count INTEGER
);
CREATE INDEX charger_connector_charger ON charger_connector (charger_row);

CREATE VIRTUAL TABLE charger_position USING rtree (row_id, south, north, west, east);
CREATE TRIGGER charger_position_insert AFTER INSERT ON charger BEGIN
    INSERT INTO charger_position VALUES (new.row_id, new.lat, new.lat, new.lon, new.lon);
END;
CREATE TRIGGER charger_position_delete AFTER DELETE ON charger BEGIN
    DELETE FROM charger_position WHERE row_id = old.row_id;
END;

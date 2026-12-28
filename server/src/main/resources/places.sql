-- Places of OpenStreetMap, in a file of their own: anybody can load them again, so no backup needs them.
CREATE TABLE place (
    row_id INTEGER PRIMARY KEY,
    -- "node/1" or "way/1". A place near a border is in the files of both countries.
    osm TEXT NOT NULL,
    country TEXT NOT NULL,
    kind TEXT NOT NULL,
    name TEXT,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    -- Only of a speed camera, as it is in OpenStreetMap.
    max_speed TEXT,
    direction TEXT
);
CREATE INDEX place_country ON place (country);
CREATE VIRTUAL TABLE place_position USING rtree (row_id, south, north, west, east);
CREATE TABLE place_import (
    country TEXT PRIMARY KEY,
    imported INTEGER NOT NULL
);

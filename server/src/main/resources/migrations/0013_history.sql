-- Live samples, thinned and without a position, for the charge curve. Kept 30 days, at most 50,000 (History.kt).
CREATE TABLE sample (
    utc REAL NOT NULL,
    soc REAL,
    power REAL,
    speed REAL,
    charging INTEGER,
    dcfc INTEGER,
    batt_temp REAL,
    source TEXT
);
CREATE INDEX sample_utc ON sample (utc);

-- The drives that the server followed, for the history. Kept a year, at most 500, each with at most 2,000 points.
CREATE TABLE drive (
    id TEXT PRIMARY KEY,
    from_name TEXT NOT NULL,
    to_name TEXT NOT NULL
);
CREATE TABLE drive_point (
    drive_id TEXT NOT NULL REFERENCES drive (id) ON DELETE CASCADE,
    plan_id TEXT NOT NULL,
    utc REAL NOT NULL,
    -- Along the plan, and along the whole drive.
    plan_m REAL NOT NULL,
    metres REAL NOT NULL,
    percent REAL NOT NULL,
    expected REAL NOT NULL,
    live INTEGER NOT NULL
);
CREATE INDEX drive_point_drive ON drive_point (drive_id, utc);
CREATE INDEX drive_point_plan ON drive_point (plan_id);

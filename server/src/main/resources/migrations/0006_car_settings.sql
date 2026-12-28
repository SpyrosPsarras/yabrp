-- What the user and the drives changed about a car, as JSON (CarSettings).
CREATE TABLE car_settings (
    vehicle_id TEXT PRIMARY KEY,
    changed_ms INTEGER NOT NULL,
    settings TEXT NOT NULL
);

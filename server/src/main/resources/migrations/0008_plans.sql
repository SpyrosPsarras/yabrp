-- The last plans with their traces, as gzipped JSON (StoredPlan). None when Google gives the roads.
CREATE TABLE plan (
    id TEXT PRIMARY KEY,
    saved BLOB NOT NULL
);

-- Links to a plan for somebody without the access code. The plan is a copy without what the owner keeps to himself (SharedPlan, JSON).
-- The secret is not here, only its SHA-256.
CREATE TABLE link (
    id TEXT PRIMARY KEY,
    secret_sha256 TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    expires_ms INTEGER NOT NULL,
    plan TEXT NOT NULL
);

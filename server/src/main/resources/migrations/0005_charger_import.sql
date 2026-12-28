-- When each country was last imported, in seconds since 1970.
CREATE TABLE charger_import (
    country TEXT PRIMARY KEY,
    imported INTEGER NOT NULL
) WITHOUT ROWID;

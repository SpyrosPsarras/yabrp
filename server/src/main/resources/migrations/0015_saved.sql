-- Home, Work, bookmarks and trips of the user, as JSON. The kind is PLACES or TRIPS.
CREATE TABLE saved (
    kind TEXT NOT NULL,
    name TEXT NOT NULL,
    value TEXT NOT NULL,
    PRIMARY KEY (kind, name)
);

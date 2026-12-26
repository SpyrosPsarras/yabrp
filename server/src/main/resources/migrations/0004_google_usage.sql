-- Google calls per SKU and day. A day is a date in US Pacific time, as Google counts, and a month is the sum of its days.
CREATE TABLE google_usage (
    sku TEXT NOT NULL,
    day TEXT NOT NULL,
    calls INTEGER NOT NULL,
    PRIMARY KEY (sku, day)
) WITHOUT ROWID;

-- When a drive really began and ended. Its points are thinned, so they say less.
ALTER TABLE drive ADD COLUMN from_utc REAL;
ALTER TABLE drive ADD COLUMN to_utc REAL;
UPDATE drive SET from_utc = (SELECT MIN(utc) FROM drive_point WHERE drive_id = id), to_utc = (SELECT MAX(utc) FROM drive_point WHERE drive_id = id);

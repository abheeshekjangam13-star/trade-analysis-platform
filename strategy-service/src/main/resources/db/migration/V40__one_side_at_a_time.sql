-- One side at a time: while one of a user's strategies holds a CE (or PE) on an index, their other strategies open no
-- PE (or CE) on that index in the same mode. Off by default; open positions are never closed by it.
ALTER TABLE app_user ADD COLUMN one_side_at_a_time BOOLEAN DEFAULT FALSE NOT NULL;
-- Whether a portfolio report applied it (null = reports from before it existed).
ALTER TABLE portfolio_report ADD COLUMN one_side_at_a_time BOOLEAN;
-- How many entries it left out for it (their trades are stored with skip reason OPPOSITE_SIDE_OPEN).
ALTER TABLE portfolio_report ADD COLUMN one_side_blocked INTEGER;

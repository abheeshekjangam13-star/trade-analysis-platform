-- One position per side: while one of a user's strategies holds a CE (or PE) on an index, their other strategies open no
-- other CE (or PE) on that index in the same mode. Off by default; open positions are never closed by it.
ALTER TABLE app_user ADD COLUMN one_position_per_side BOOLEAN DEFAULT FALSE NOT NULL;
-- Whether a portfolio report applied it (null = reports from before it existed).
ALTER TABLE portfolio_report ADD COLUMN one_position_per_side BOOLEAN;
-- How many entries it left out for it (their trades are stored with skip reason SAME_SIDE_OPEN).
ALTER TABLE portfolio_report ADD COLUMN same_side_blocked INTEGER;

-- The stop a live position opened with (current_stop moves as it trails); null for positions opened before this.
ALTER TABLE live_position ADD COLUMN initial_stop DOUBLE PRECISION;

-- When a strategy's settings last changed, so backtests run before that can be marked as out of date.
ALTER TABLE strategy ADD COLUMN parameters_changed_at TIMESTAMP(6) WITH TIME ZONE;

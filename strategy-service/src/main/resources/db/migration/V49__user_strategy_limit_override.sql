-- Per-user strategy limit set by an admin (NULL = the plan's limit).
ALTER TABLE app_user ADD COLUMN strategy_limit_override INTEGER;

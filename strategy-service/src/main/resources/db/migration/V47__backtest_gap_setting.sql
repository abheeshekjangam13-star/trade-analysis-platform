-- The EMA crossover's gap filter and size each backtest ran with, so runs from before and after an edit can be told apart.
-- Nullable: older runs and other engines have none.
ALTER TABLE backtest_result ADD COLUMN gap_filter VARCHAR(20);
ALTER TABLE backtest_result ADD COLUMN gap_pct DOUBLE PRECISION;

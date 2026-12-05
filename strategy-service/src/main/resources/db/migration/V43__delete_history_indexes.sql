-- Deleting a strategy deletes its backtests' trades and report lines (StrategyService.deleteHistory). Without these
-- indexes every trade-log row removed made PostgreSQL scan all of portfolio_trade for its cascade (its primary key
-- starts with the report id), and the report-line delete scanned portfolio_report_item: minutes per strategy.
-- V43, not V42: staging already applied its own V42.
CREATE INDEX IF NOT EXISTS idx_portfolio_trade_trade_log ON portfolio_trade (trade_log_id);
CREATE INDEX IF NOT EXISTS idx_portfolio_report_item_strategy ON portfolio_report_item (strategy_id);
CREATE INDEX IF NOT EXISTS idx_portfolio_report_item_backtest ON portfolio_report_item (backtest_result_id);
CREATE INDEX IF NOT EXISTS idx_portfolio_report_item_report ON portfolio_report_item (portfolio_report_id);

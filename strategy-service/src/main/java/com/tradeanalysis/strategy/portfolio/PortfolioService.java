package com.tradeanalysis.strategy.portfolio;

import com.tradeanalysis.common.exception.NotFoundException;
import com.tradeanalysis.strategy.engine.CandleMemo;
import com.tradeanalysis.strategy.estimate.DayLossStop;
import com.tradeanalysis.strategy.estimate.PairStop;
import com.tradeanalysis.strategy.model.BacktestResult;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import com.tradeanalysis.strategy.service.StrategyService;
import com.tradeanalysis.strategy.user.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import jakarta.annotation.PreDestroy;

@Service
public class PortfolioService {

    /** Backtests take the max day loss where it was reached inside the minute, as live trading's few-second check does (DayLossStop). */
    @org.springframework.beans.factory.annotation.Value("${backtest.day-loss.at-limit:true}")
    boolean dayLossAtLimit = true;

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PortfolioService.class);

    private final PortfolioRepository portfolios;
    private final PortfolioReportRepository reports;
    private final StrategyService strategies;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.tradeanalysis.strategy.user.DeleteAllowance deletes;
    private final com.tradeanalysis.strategy.estimate.CapitalFit capitalFit;
    private final com.tradeanalysis.strategy.estimate.OptionPrices optionPrices;

    public PortfolioService(PortfolioRepository portfolios, PortfolioReportRepository reports, StrategyService strategies,
                            org.springframework.jdbc.core.JdbcTemplate jdbc, com.tradeanalysis.strategy.user.DeleteAllowance deletes,
                            com.tradeanalysis.strategy.estimate.CapitalFit capitalFit,
                            com.tradeanalysis.strategy.estimate.OptionPrices optionPrices) {
        this.portfolios = portfolios; this.reports = reports; this.strategies = strategies; this.jdbc = jdbc;
        this.deletes = deletes; this.capitalFit = capitalFit; this.optionPrices = optionPrices;
    }

    /** What an update did: the portfolio, and how many stored reports were deleted (strategies changed = start fresh). */
    public record UpdateResult(Portfolio portfolio, int reportsDeleted, boolean strategiesChanged) {}

    /**
     * Renames a portfolio, changes its description and/or its strategies (null = keep). Changing the strategies deletes
     * every stored report of the portfolio and the backtests those reports ran, since they no longer match: run a fresh
     * report afterwards.
     */
    @Transactional
    public UpdateResult update(Long id, String name, String description, Collection<Long> strategyIds) {
        Portfolio p = get(id);
        if (name != null) {
            String n = name.trim();
            if (n.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name can't be empty");
            if (!n.equalsIgnoreCase(p.getName()) && portfolios.existsByNameIgnoreCaseAndCreatedByUserId(n, p.getCreatedByUserId()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "You already have a portfolio named '" + n + "'");
            p.setName(n);
        }
        if (description != null) p.setDescription(description);
        int deleted = 0;
        boolean changed = false;
        if (strategyIds != null) {
            if (strategyIds.isEmpty())
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A portfolio needs at least one strategy");
            java.util.Set<Long> wanted = new LinkedHashSet<>(strategyIds);
            wanted.forEach(strategies::get);   // 404 for unknown strategies and other users' strategies
            if (!wanted.equals(new java.util.HashSet<>(p.getStrategyIds()))) {
                deleted = deleteReportData(id);
                p.setStrategyIds(wanted);
                changed = true;
            }
        }
        return new UpdateResult(portfolios.save(p), deleted, changed);
    }

    /**
     * Soft-deletes a portfolio: it disappears from every list and page, but the row and its stored reports are kept.
     * Its strategies stay (and can be deleted afterwards). Counts towards the plan's delete allowance (Free: 4).
     */
    @Transactional
    public void delete(Long id) {
        Portfolio p = get(id);
        deletes.check();
        p.softDelete(CurrentUser.id().orElse(null), java.time.Instant.now());
        portfolios.save(p);
    }

    /**
     * Deletes every stored report of the portfolio (their items cascade) and the backtests those reports ran (with their
     * daily/monthly reports and trade logs), unless another portfolio's report also uses them. Returns the reports deleted.
     */
    private int deleteReportData(Long portfolioId) {
        List<Long> backtests = jdbc.queryForList(
                "SELECT DISTINCT i.backtest_result_id FROM portfolio_report_item i JOIN portfolio_report r ON r.id = i.portfolio_report_id "
                        + "WHERE r.portfolio_id = ?", Long.class, portfolioId);
        int deleted = jdbc.update("DELETE FROM portfolio_report WHERE portfolio_id = ?", portfolioId);
        deleteUnusedBacktests(backtests);
        return deleted;
    }

    @Transactional
    public Portfolio create(String name, String description, Collection<Long> strategyIds) {
        if (name == null || name.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing required field: name");
        if (strategyIds == null || strategyIds.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing required field: strategyIds");
        if (portfolios.existsByNameIgnoreCaseAndCreatedByUserId(name.trim(), CurrentUser.id().orElse(null)))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Portfolio already exists: " + name.trim());
        strategyIds.forEach(strategies::get);   // 404 for unknown strategies and other users' strategies
        return portfolios.save(new Portfolio(name.trim(), description, new LinkedHashSet<>(strategyIds),
                CurrentUser.id().orElse(null)));
    }

    @Transactional(readOnly = true)
    public Portfolio get(Long id) {
        Portfolio p = portfolios.findById(id).filter(x -> !x.isDeleted())
                .orElseThrow(() -> new NotFoundException("Portfolio not found: " + id));
        if (!CurrentUser.owns(p.getCreatedByUserId())) throw new NotFoundException("Portfolio not found: " + id);
        return p;
    }

    /** The caller's portfolios (admins: everyone's). */
    @Transactional(readOnly = true)
    public List<Portfolio> list() {
        return portfolios.findAll().stream().filter(p -> !p.isDeleted() && CurrentUser.owns(p.getCreatedByUserId())).toList();
    }

    /** Deletes one stored report of the caller's portfolio, with the backtests it ran unless another report uses them. */
    @Transactional
    public void deleteReport(Long portfolioId, Long reportId) {
        get(portfolioId);
        PortfolioReport r = reports.findById(reportId).filter(x -> portfolioId.equals(x.getPortfolioId()))
                .orElseThrow(() -> new NotFoundException("Report not found: " + reportId));
        List<Long> backtests = jdbc.queryForList(
                "SELECT DISTINCT backtest_result_id FROM portfolio_report_item WHERE portfolio_report_id = ?", Long.class, r.getId());
        jdbc.update("DELETE FROM portfolio_report WHERE id = ?", r.getId());   // its items cascade
        deleteUnusedBacktests(backtests);
    }

    @Transactional(readOnly = true)
    public List<PortfolioReport> reports(Long portfolioId) {
        get(portfolioId);
        List<PortfolioReport> list = reports.findByPortfolioIdOrderByCreatedAtDescWindowDaysAsc(portfolioId);
        withRealPriced(list);
        return list;
    }

    /** Fills each report's count of counted trades priced with real option premiums (the rest are estimates). */
    void withRealPriced(List<PortfolioReport> list) {
        if (list.isEmpty()) return;
        Map<Long, PortfolioReport> byId = new HashMap<>();
        for (PortfolioReport r : list) if (r.getId() != null) byId.put(r.getId(), r);
        if (byId.isEmpty()) return;
        String in = String.join(",", java.util.Collections.nCopies(byId.size(), "?"));
        jdbc.query("SELECT portfolio_report_id, COUNT(*) FILTER (WHERE skip_reason IS NULL AND entry_premium IS NOT NULL "
                        + "AND exit_premium IS NOT NULL) FROM portfolio_trade WHERE portfolio_report_id IN (" + in + ") GROUP BY 1",
                rs -> { PortfolioReport r = byId.get(rs.getLong(1)); if (r != null) r.setRealPricedTrades(rs.getInt(2)); },
                byId.keySet().toArray());
    }

    /**
     * Runs a fresh backtest of every strategy for each window, combines their trades and stores one report per
     * window. Backtests (with their daily/monthly reports) are saved as they complete.
     *
     * <p>The strategies run {@link #PARALLEL} at a time, all reading one shared copy of the candles ({@link CandleMemo}).
     * Each strategy runs its windows longest first: the long window stores every day it simulates (BacktestDayCache), so
     * the shorter ones only reuse them.
     */
    public List<PortfolioReport> run(Long portfolioId, List<Integer> windows, double capital, String symbol) {
        return run(portfolioId, windows, capital, symbol, null, null);
    }

    public List<PortfolioReport> run(Long portfolioId, List<Integer> windows, double capital, String symbol, Double maxDayLossOverride) {
        return run(portfolioId, windows, capital, symbol, maxDayLossOverride, null);
    }

    public List<PortfolioReport> run(Long portfolioId, List<Integer> windows, double capital, String symbol, Double maxDayLossOverride,
                                     Boolean oneSideOverride) {
        return run(portfolioId, windows, capital, symbol, maxDayLossOverride, oneSideOverride, null);
    }

    /**
     * As above at this max day loss instead of the account's (null = the account's, 0 = none), for comparing limits.
     * oneSideOverride / onePerSideOverride: one side at a time / one position per side for this report only (null = the
     * account's setting).
     */
    public List<PortfolioReport> run(Long portfolioId, List<Integer> windows, double capital, String symbol, Double maxDayLossOverride,
                                     Boolean oneSideOverride, Boolean onePerSideOverride) {
        StrategyService.checkMaxDayLoss(maxDayLossOverride);   // before the backtests run
        Portfolio portfolio = get(portfolioId);
        if (windows == null || windows.isEmpty() || windows.stream().anyMatch(w -> w == null || w < 1 || w > 3650))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "windows must be day counts between 1 and 3650");
        Long user = CurrentUser.id().orElse(null);
        LocalDate today = LocalDate.now(IST);
        // Blank = each strategy on the index it trades (NIFTY or Bank Nifty), so one portfolio can mix them.
        boolean ownIndex = symbol == null || symbol.isBlank();
        String label = ownIndex ? "Each strategy's index" : symbol.trim();
        Map<Long, Map<Integer, BacktestResult>> backtests = backtestAll(portfolio.getStrategyIds(), windows,
                ownIndex ? null : symbol, capital);
        // The user's max day loss covers all the portfolio's strategies together, as in live trading (DayLossStop).
        Double maxDayLoss = strategies.maxDayLossFor(maxDayLossOverride);
        // Two strategies holding the same option from the same minute: one's losing stop closes the other (PairStop).
        Integer pairStopPoints = strategies.currentPairStopPoints();
        // While one strategy holds a CE (PE) on an index, the others open no PE (CE) on it (OneSide), as live.
        boolean oneSide = oneSideOverride != null ? oneSideOverride : strategies.currentOneSideAtATime();
        // While one strategy holds a CE (PE) on an index, the others open no other CE (PE) on it (OneSide), as live.
        boolean onePerSide = onePerSideOverride != null ? onePerSideOverride : strategies.currentOnePositionPerSide();
        int longest = windows.stream().mapToInt(Integer::intValue).max().orElse(0);
        Map<String, com.tradeanalysis.common.dto.PriceSeries> minutes = new HashMap<>();
        List<PortfolioReport> saved = new ArrayList<>();
        for (int window : windows) {
            // All the strategies' trades share one capital pool. A trade that the free capital can't buy at its entry
            // is left out, as in a single backtest (CapitalFit).
            List<NiftyTradeLog> all = new ArrayList<>();
            Map<Long, Long> strategyOfBacktest = new LinkedHashMap<>();
            for (Long strategyId : portfolio.getStrategyIds()) {
                BacktestResult bt = backtests.get(strategyId).get(window);
                all.addAll(strategies.getNiftyTradeLogs(bt.getId()));
                strategyOfBacktest.put(bt.getId(), strategyId);
            }
            // The stored trades carry their real premiums; the max day loss also needs each option's minute prices.
            optionPrices.apply(all);
            // One side at a time first: an entry refused live never uses capital.
            com.tradeanalysis.strategy.estimate.OneSide.Result sides = com.tradeanalysis.strategy.estimate.OneSide.apply(
                    all, t -> strategyOfBacktest.get(t.getBacktestResultId()), oneSide, onePerSide);
            com.tradeanalysis.strategy.estimate.CapitalFit.Fit fit = capitalFit.fit(sides.kept(), capital);
            if (maxDayLoss != null || (pairStopPoints != null && pairStopPoints > 0)) {
                List<String> missing = fit.kept().stream().map(NiftyTradeLog::getSymbol).distinct()
                        .filter(sym -> !minutes.containsKey(sym)).toList();
                if (!missing.isEmpty()) minutes.putAll(strategies.minuteCandles(missing, today.minusDays(longest), today));
            }
            PairStop.apply(fit.kept(), pairStopPoints, minutes);
            DayLossStop.Result stop = DayLossStop.apply(fit.kept(), maxDayLoss, minutes, dayLossAtLimit);
            List<NiftyTradeLog> kept = stop.kept();
            List<PortfolioReportItem> items = new ArrayList<>();
            for (Map.Entry<Long, Long> e : strategyOfBacktest.entrySet()) {
                List<NiftyTradeLog> mine = kept.stream().filter(t -> e.getKey().equals(t.getBacktestResultId())).toList();
                items.add(new PortfolioReportItem(e.getValue(), e.getKey(), PortfolioMath.summarize(mine)));
            }
            PortfolioReport made = new PortfolioReport(portfolioId, window, label, today.minusDays(window), today,
                    capital, PortfolioMath.summarize(kept), PortfolioMath.capitalUse(kept), fit.skipped(), user, items);
            made.setCapitalToFitAll(PortfolioMath.capitalToFitAll(all));   // kept and left out, at the lots asked for
            made.setDayLoss(maxDayLoss, stop.stops().size());
            made.setPairStopPoints(pairStopPoints);
            made.setOneSide(oneSide, sides.blocked().size());
            made.setOnePerSide(onePerSide, sides.sameSide().size());
            PortfolioReport report = reports.save(made);
            // The report's own version of the trades; the backtests' trades stay as each backtest made them.
            PortfolioTrades.store(jdbc, report.getId(), kept, fit.left(), stop.blocked(), sides.blocked(), sides.sameSide());
            replaceOlderReports(report);
            saved.add(report);
        }
        withRealPriced(saved);
        return saved;
    }

    /** Strategies backtested at once in a report: enough to overlap the waits on the database and market-data. */
    static final int PARALLEL = 3;
    private final ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "portfolio-backtest");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void stopPool() { pool.shutdownNow(); }

    /** Every strategy's backtest for every window, as strategy → window → backtest. Fails if any backtest fails. */
    private Map<Long, Map<Integer, BacktestResult>> backtestAll(Collection<Long> strategyIds, List<Integer> windows, String symbol,
                                                               double capital) {
        List<Integer> longestFirst = windows.stream().distinct().sorted(Comparator.reverseOrder()).toList();
        CandleMemo candles = new CandleMemo();
        Map<Long, Future<Map<Integer, BacktestResult>>> running = new LinkedHashMap<>();
        for (Long strategyId : new LinkedHashSet<>(strategyIds)) {
            running.put(strategyId, pool.submit(CurrentUser.carry(() -> candles.with(() -> {
                Map<Integer, BacktestResult> byWindow = new HashMap<>();
                for (int window : longestFirst) byWindow.put(window, strategies.backtest(strategyId, symbol, window, capital, false));
                return byWindow;
            }))));
        }
        Map<Long, Map<Integer, BacktestResult>> done = new HashMap<>();
        try {
            for (Map.Entry<Long, Future<Map<Integer, BacktestResult>>> e : running.entrySet()) done.put(e.getKey(), e.getValue().get());
        } catch (ExecutionException e) {
            running.values().forEach(f -> f.cancel(true));
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            running.values().forEach(f -> f.cancel(true));
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backtesting", e);
        }
        log.info("PORTFOLIO_BACKTESTS strategies={} windows={} candleFetches={}", done.size(), longestFirst, candles.fetches());
        return done;
    }

    /**
     * A re-run replaces the portfolio's earlier reports for the same window, capital, max day loss and index (a report
     * at another capital or max day loss is kept beside it, to compare): they are deleted with
     * the backtests they ran (and those backtests' trade logs and daily/monthly reports), unless another report still
     * uses a backtest. Called after the new report is saved, so a failed run leaves the old one in place.
     */
    private void replaceOlderReports(PortfolioReport report) {
        List<Long> older = jdbc.queryForList("SELECT id FROM portfolio_report WHERE portfolio_id = ? AND window_days = ? "
                + "AND capital = ? AND symbol = ? AND COALESCE(max_day_loss, 0) = ? AND id <> ?", Long.class, report.getPortfolioId(),
                report.getWindowDays(), report.getCapital(), report.getSymbol(),
                report.getMaxDayLoss() == null ? 0.0 : report.getMaxDayLoss(), report.getId());
        for (Long id : older) {
            List<Long> backtests = jdbc.queryForList(
                    "SELECT DISTINCT backtest_result_id FROM portfolio_report_item WHERE portfolio_report_id = ?", Long.class, id);
            jdbc.update("DELETE FROM portfolio_report WHERE id = ?", id);   // its items cascade
            deleteUnusedBacktests(backtests);
        }
    }

    /** Deletes these backtests with their trade logs (daily/monthly reports cascade), skipping any a report still uses. */
    private void deleteUnusedBacktests(List<Long> backtests) {
        for (Long bt : backtests) {
            Integer elsewhere = jdbc.queryForObject("SELECT COUNT(*) FROM portfolio_report_item WHERE backtest_result_id = ?", Integer.class, bt);
            if (elsewhere != null && elsewhere > 0) continue;
            jdbc.update("DELETE FROM nifty_trade_log WHERE backtest_result_id = ?", bt);
            jdbc.update("DELETE FROM backtest_result WHERE id = ?", bt);   // daily/monthly reports cascade
        }
    }
}

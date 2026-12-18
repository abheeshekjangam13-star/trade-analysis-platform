package com.tradeanalysis.strategy.service;

import com.tradeanalysis.strategy.describe.StrategyDescriber;

import com.tradeanalysis.strategy.report.BacktestDailyReport;
import com.tradeanalysis.strategy.report.BacktestDailyReportRepository;
import com.tradeanalysis.strategy.report.BacktestMonthlyStat;
import com.tradeanalysis.strategy.report.BacktestMonthlyStatRepository;
import com.tradeanalysis.strategy.report.ReportBuilder;
import com.tradeanalysis.strategy.user.CurrentUser;

import com.tradeanalysis.common.exception.NotFoundException;
import com.tradeanalysis.strategy.engine.BacktestEngine;
import com.tradeanalysis.strategy.model.BacktestResult;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import com.tradeanalysis.strategy.model.Strategy;
import com.tradeanalysis.strategy.repository.BacktestResultRepository;
import com.tradeanalysis.strategy.repository.NiftyTradeLogRepository;
import com.tradeanalysis.strategy.repository.StrategyRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Service
public class StrategyService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StrategyService.class);

    private final StrategyRepository       stratRepo;
    private final BacktestResultRepository btRepo;
    private final NiftyTradeLogRepository  niftyRepo;
    private final BacktestEngine           engine;
    private final BacktestDailyReportRepository dailyRepo;
    private final BacktestMonthlyStatRepository monthlyRepo;
    private final com.tradeanalysis.strategy.user.SharedStrategies shared;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.tradeanalysis.strategy.user.DeleteAllowance deletes;
    private final BacktestRows rows;

    public StrategyService(StrategyRepository stratRepo,
                           BacktestResultRepository btRepo,
                           NiftyTradeLogRepository niftyRepo,
                           BacktestEngine engine,
                           BacktestDailyReportRepository dailyRepo,
                           BacktestMonthlyStatRepository monthlyRepo,
                           com.tradeanalysis.strategy.user.SharedStrategies shared,
                           org.springframework.jdbc.core.JdbcTemplate jdbc,
                           com.tradeanalysis.strategy.user.DeleteAllowance deletes) {
        this.deletes = deletes;
        this.shared = shared;
        this.jdbc = jdbc;
        this.rows = new BacktestRows(jdbc);
        this.stratRepo = stratRepo;
        this.btRepo    = btRepo;
        this.niftyRepo = niftyRepo;
        this.engine    = engine;
        this.dailyRepo = dailyRepo;
        this.monthlyRepo = monthlyRepo;
    }

    @Transactional
    public Strategy create(String name, String description, String type, Map<String, String> params) {
        Long owner = CurrentUser.id().orElse(null);
        if (name != null && owner != null && stratRepo.existsByNameAndCreatedByUserId(name, owner))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "You already have a strategy named '" + name + "'");
        checkStrategyLimit(owner);
        params = cleanParams(type, params, null);
        // No description given: write one from the settings, which "create from description" reads back exactly.
        if (description == null || description.isBlank()) description = StrategyDescriber.describe(type, params);
        Strategy strategy = new Strategy(name, description, type, params);
        strategy.setCreatedByUserId(owner);
        return stratRepo.save(strategy);
    }

    /** Refuses a new strategy when the caller already owns as many as their plan allows (admins: no limit). */
    private void checkStrategyLimit(Long owner) {
        if (owner == null) return;
        CurrentUser.strategyLimit().ifPresent(limit -> {
            if (stratRepo.countByCreatedByUserIdAndDeletedAtIsNull(owner) >= limit) {
                // Name the plan and offer an upgrade only at the plan's own limit; an admin's limit is named by its number.
                com.tradeanalysis.strategy.user.Plan plan = CurrentUser.limitedPlan().orElse(null);
                boolean planLimit = plan != null && limit == plan.maxStrategies();
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "You've reached your limit of " + limit + " strategies"
                                + (planLimit ? " on the " + plan + " plan" : "") + "."
                                + (planLimit ? upgradeFor(plan) : ""));
            }
        });
    }

    private static String upgradeFor(com.tradeanalysis.strategy.user.Plan plan) {
        var next = java.util.Arrays.stream(com.tradeanalysis.strategy.user.Plan.values())
                .filter(p -> p.maxStrategies() > plan.maxStrategies()).findFirst();
        return next.map(p -> " Upgrade your account to " + p + " (₹" + p.pricePerMonth() + "/month) to create up to "
                + p.maxStrategies() + " strategies.").orElse("");
    }

    /** Refuses a look-back longer than the caller's plan allows (admins and scheduled jobs: no limit). */
    private static void checkBacktestDays(int lookbackDays) {
        if (lookbackDays < 1)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "lookbackDays must be at least 1");
        CurrentUser.limitedPlan().ifPresent(plan -> {
            if (lookbackDays > plan.maxBacktestDays())
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "Your " + plan + " plan backtests up to the last " + plan.maxBacktestDays() + " days"
                                + (plan.atLeast(com.tradeanalysis.strategy.user.Plan.PREMIUM) ? "." : ": upgrade for longer backtests."));
        });
    }

    /**
     * Drops empty values (an empty field means "use the default": e.g. no skipDays = trade every day) and, for
     * NIFTY_OPENING_BREAKOUT, refuses parameters the engine would reject, so a strategy that cannot run is never saved.
     */
    static Map<String, String> cleanParams(String type, Map<String, String> params) {
        return cleanParams(type, params, null);
    }

    /** Settings a crossover strategy may have been saved with before they were retired: left alone when unchanged. */
    private static final java.util.List<String> RETIRED_GAP_KEYS = java.util.List.of("maxGapPct", "maxGapPoints", "gapPoints");

    /** The retired gap settings a crossover strategy may carry as leftovers (none for other kinds). */
    static java.util.List<String> leftoverKeys(String type, Map<String, String> stored) {
        if (!"NIFTY_OPENING_BREAKOUT".equals(type) || stored == null) return java.util.List.of();
        String ref = stored.getOrDefault("referenceMode", "").trim().toUpperCase(java.util.Locale.ROOT);
        if ("SMA_CROSS".equals(ref)) return java.util.stream.Stream.concat(RETIRED_GAP_KEYS.stream(), java.util.stream.Stream.of("gapFilter", "gapPct")).toList();
        if ("EMA_CROSS".equals(ref)) return RETIRED_GAP_KEYS;
        return java.util.List.of();
    }

    /**
     * @param stored the settings already saved for this strategy (null when creating one). A retired gap setting that is
     *               unchanged from what was saved is a leftover, so it is dropped rather than refused; a new or changed one is refused.
     */
    static Map<String, String> cleanParams(String type, Map<String, String> params, Map<String, String> stored) {
        Map<String, String> clean = new java.util.LinkedHashMap<>();
        if (params != null) params.forEach((k, v) -> { if (k != null && v != null && !v.isBlank()) clean.put(k, v.trim()); });
        if ("NIFTY_OPENING_BREAKOUT".equals(type)) {
            clean.remove("lotSize");   // the index decides the lot size; a value saved earlier is dropped
            String ref = clean.getOrDefault("referenceMode", "").trim().toUpperCase(java.util.Locale.ROOT);
            if (stored != null && ("EMA_CROSS".equals(ref) || "SMA_CROSS".equals(ref))) {
                // The SMA crossover ignores any gap setting, so its stored filter and size are leftovers too.
                java.util.List<String> keys = "SMA_CROSS".equals(ref)
                        ? java.util.stream.Stream.concat(RETIRED_GAP_KEYS.stream(), java.util.stream.Stream.of("gapFilter", "gapPct")).toList()
                        : RETIRED_GAP_KEYS;
                for (String k : keys) {
                    String was = stored.get(k);
                    if (was != null && was.trim().equals(clean.get(k))) clean.remove(k);
                }
            }
            try {
                var p = new com.tradeanalysis.common.indicator.Params(new java.util.HashMap<>(clean));
                // The crossover's gap check first: its messages are plainer than the shared check's for the same values.
                com.tradeanalysis.strategy.engine.EmaCrossEngine.checkGapSettingsForSave(p);   // saving refuses retired gap settings
                com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine.validateParams(p);
            } catch (IllegalArgumentException e) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "Invalid parameters: " + e.getMessage());
            }
        }
        return clean;
    }

    public static final int MAX_LOTS = 50;

    /** Copies a strategy with the caller's own number of lots only (see {@link #cloneStrategy}). */
    @Transactional
    public Strategy cloneWithLots(Long sourceId, int lots, String name) {
        return cloneStrategy(sourceId, name, null, null, lots);
    }

    /**
     * Copies a strategy the caller can see (their own, or any for an admin) into a new strategy owned by the caller.
     * Everything can be changed in the copy: name, description and the full parameters (null = the source's), and
     * {@code lots} on top of them. The type stays the same. The name defaults to "&lt;source&gt; (copy)" (or
     * "(N lots)" when only the lots change), made unique among the caller's strategies. Counts towards the plan's
     * strategy limit, like creating one.
     */
    @Transactional
    public Strategy cloneStrategy(Long sourceId, String name, String description, Map<String, String> params, Integer lots) {
        Strategy src = get(sourceId);
        Map<String, String> p = new java.util.LinkedHashMap<>(params != null ? params
                : src.getParameters() == null ? Map.of() : src.getParameters());
        if (lots != null) {
            if (!"NIFTY_OPENING_BREAKOUT".equals(src.getType()))
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "Only NIFTY_OPENING_BREAKOUT strategies trade in lots");
            if (lots < 1 || lots > MAX_LOTS)
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                        "Lots must be between 1 and " + MAX_LOTS);
            p.put("lots", String.valueOf(lots));
        }
        p = cleanParams(src.getType(), p, src.getParameters());
        boolean lotsOnly = params == null && lots != null;
        String fallback = src.getName() + (lotsOnly ? " (" + lots + " lots)" : " (copy)");
        // No description given (or a blank one, or the source's own written-from-settings text the copy form fills in):
        // describe the copy's own settings (its lots included). The source stays linked through clonedFromStrategyId,
        // which the strategy page shows as "Cloned from".
        String srcDesc = src.getDescription();
        boolean followsSettings = description == null || description.isBlank()
                || (description.equals(srcDesc) && srcDesc.equals(StrategyDescriber.describe(src.getType(), src.getParameters())));
        String desc = followsSettings ? StrategyDescriber.describe(src.getType(), p) : description;
        return saveCopy(src, CurrentUser.id().orElse(null), name, fallback, desc, p);
    }

    /**
     * A strategy shared by an admin, accepted by the caller: their own copy with the same rules (see
     * StrategyShareService). Counts towards the caller's plan limit.
     */
    @Transactional
    public Strategy copyShared(Long sourceId, Long owner, String sharedBy) {
        Strategy src = load(sourceId);
        String desc = (src.getDescription() == null || src.getDescription().isBlank() ? "" : src.getDescription() + "\n\n")
                + "Shared with you by " + sharedBy + ".";
        return saveCopy(src, owner, null, src.getName(), desc,
                new java.util.LinkedHashMap<>(src.getParameters() == null ? Map.of() : src.getParameters()));
    }

    private Strategy saveCopy(Strategy src, Long owner, String name, String fallback, String description, Map<String, String> params) {
        checkStrategyLimit(owner);
        boolean named = name != null && !name.isBlank();
        String wanted = named ? name.trim() : fallback;
        if (named && owner != null && stratRepo.existsByNameAndCreatedByUserId(wanted, owner))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "You already have a strategy named '" + wanted + "'");
        String unique = wanted;
        for (int n = 2; owner != null && stratRepo.existsByNameAndCreatedByUserId(unique, owner); n++) unique = wanted + " #" + n;
        Strategy copy = new Strategy(unique, description, src.getType(), params);
        copy.setCreatedByUserId(owner);
        copy.setClonedFromStrategyId(src.getId());
        return stratRepo.save(copy);
    }

    /**
     * A strategy the caller may change or delete: their own (any plan), or any for an admin. Shared master strategies
     * are admin-only; someone else's private strategy is 404, as for reading it.
     */
    private Strategy editable(Long id) {
        Strategy s = get(id);
        if (!CurrentUser.unrestricted() && (shared.contains(s.getId()) || !CurrentUser.owns(s.getCreatedByUserId())))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "Shared strategies can't be changed: clone it to make your own copy");
        return s;
    }

    /**
     * Refuses when the strategy is being traded: an open position first (it must exit before trading is turned off,
     * or nothing would manage it), then a PAPER/LIVE setting (the caller's own, or someone else's).
     */
    private void requireNotTrading(Strategy s, String action) {
        Long id = s.getId();
        requireNoOpenPosition(s, action);
        Long me = CurrentUser.id().orElse(null);
        Integer mine = me == null ? 0 : jdbc.queryForObject(
                "SELECT COUNT(*) FROM strategy_user_mode WHERE strategy_id = ? AND user_id = ? AND mode <> 'OFF'", Integer.class, id, me);
        if (mine != null && mine > 0)
            throw new StrategyBlockedException(StrategyBlockedException.Reason.TRADING_ON,
                    "'" + s.getName() + "' is switched on for paper/live trading, so you can't " + action + " it yet. "
                            + "Turn its trading off first, then try again.");
        Integer others = jdbc.queryForObject("SELECT COUNT(*) FROM strategy_user_mode WHERE strategy_id = ? AND mode <> 'OFF'", Integer.class, id);
        if (others != null && others > 0)
            throw new StrategyBlockedException(StrategyBlockedException.Reason.TRADING_ON_BY_OTHERS,
                    "'" + s.getName() + "' is being traded by an admin, so you can't " + action + " it yet. Ask the admin to turn it off.");
    }

    /** Refuses while the strategy has an open trade (nothing else would manage it if its rules changed under it). */
    private void requireNoOpenPosition(Strategy s, String action) {
        Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM live_position WHERE strategy_id = ? AND status = 'OPEN'", Integer.class, s.getId());
        if (open != null && open > 0)
            throw new StrategyBlockedException(StrategyBlockedException.Reason.OPEN_POSITION,
                    "'" + s.getName() + "' has an open trade, so you can't " + action + " it yet. Let the trade finish "
                            + "(it exits at its stop loss, target, or the 15:20 square-off), then turn trading off and try again.");
    }

    /**
     * Whether the only parameter that changed is skipMonthEndExpiry. That one may change while the strategy trades
     * PAPER/LIVE (it can only take entries away, never add or alter one), though not while a trade is open.
     */
    static boolean onlySkipMonthEndChanged(Map<String, String> before, Map<String, String> after) {
        Map<String, String> a = new java.util.HashMap<>(before == null ? Map.of() : before);
        Map<String, String> b = new java.util.HashMap<>(after == null ? Map.of() : after);
        for (String k : java.util.List.of(com.tradeanalysis.strategy.engine.MonthEndExpiry.PARAM, "lotSize")) {   // lotSize: dropped on save, unused
            a.remove(k);
            b.remove(k);
        }
        return a.equals(b);
    }

    /**
     * Renames a strategy, changes its description and/or replaces its parameters (null = keep). The type can't change.
     * Parameters can't change while the strategy is being traded, except skipMonthEndExpiry (see
     * {@link #onlySkipMonthEndChanged}). Past backtests keep the results of the old parameters.
     */
    @Transactional
    public Strategy update(Long id, String name, String description, Map<String, String> params) {
        CurrentUser.limitedPlan().ifPresent(plan -> {
            if (!plan.editStrategies()) {
                var next = plan.next();
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "Editing strategies isn't part of the " + plan + " plan."
                                + (next == null ? "" : " Upgrade to " + next + " (₹" + next.pricePerMonth()
                                + "/month) to edit your strategies, or create a new one."));
            }
        });
        Strategy s = editable(id);
        if (name != null) {
            String n = name.trim();
            if (n.isEmpty())
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Name can't be empty");
            if (!n.equals(s.getName()) && stratRepo.existsByNameAndCreatedByUserIdAndIdNot(n, s.getCreatedByUserId(), id))
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                        "You already have a strategy named '" + n + "'");
            s.setName(n);
        }
        // A blank description means "write it from the settings", as when creating one.
        boolean describe = description != null && description.isBlank();
        if (description != null && !describe) s.setDescription(description);
        if (params != null) {
            Map<String, String> clean = cleanParams(s.getType(), params, s.getParameters());
            // A saved retired setting that was dropped above is not a change: compare with the saved map minus those leftovers.
            Map<String, String> savedComparable = new java.util.HashMap<>(s.getParameters());
            for (String k : leftoverKeys(s.getType(), s.getParameters())) if (!clean.containsKey(k)) savedComparable.remove(k);
            if (!clean.equals(savedComparable)) {
                if (onlySkipMonthEndChanged(s.getParameters(), clean)) requireNoOpenPosition(s, "change the parameters of");
                else requireNotTrading(s, "change the parameters of");
                // A description written from the old settings (or none) follows the new ones; one the user wrote stays.
                String old = s.getDescription();
                if (description == null && (old == null || old.isBlank() || old.equals(StrategyDescriber.describe(s.getType(), s.getParameters()))))
                    s.setDescription(StrategyDescriber.describe(s.getType(), clean));
                s.setParameters(clean);
                s.setParametersChangedAt(Instant.now());
            }
        }
        if (describe) s.setDescription(StrategyDescriber.describe(s.getType(), s.getParameters()));
        return stratRepo.save(s);
    }

    /**
     * Deletes a strategy: it disappears from every list and page and its backtests and reports are deleted (see
     * {@link #deleteHistory}); the hidden row and its paper/live trades stay, for admins only. Refused while it is being traded or is in a portfolio, and when the caller's plan has
     * used up its deletes (Free: 4).
     */
    @Transactional
    public void delete(Long id) {
        Strategy s = editable(id);
        requireNotTrading(s, "delete");
        java.util.List<String> portfolios = jdbc.queryForList(
                "SELECT DISTINCT p.name FROM portfolio p JOIN portfolio_strategy ps ON ps.portfolio_id = p.id "
                        + "WHERE ps.strategy_id = ? AND p.deleted_at IS NULL", String.class, id);
        if (!portfolios.isEmpty())
            throw new StrategyBlockedException(StrategyBlockedException.Reason.IN_PORTFOLIO,
                    "'" + s.getName() + "' is part of " + (portfolios.size() == 1 ? "the portfolio '" + portfolios.get(0) + "'"
                            : "the portfolios " + String.join(", ", portfolios.stream().map(n -> "'" + n + "'").toList()))
                            + ". Delete " + (portfolios.size() == 1 ? "that portfolio" : "those portfolios") + " first, then try again.");
        deletes.check();
        s.softDelete(CurrentUser.id().orElse(null), Instant.now());
        stratRepo.save(s);
        deleteHistory(id);
    }

    /**
     * What a deleted strategy leaves behind is deleted with it: its backtests (daily and monthly reports cascade), their
     * trade logs and its lines in stored portfolio reports (a report left empty goes too). The strategy row stays, hidden,
     * so the plan's delete count and its shares still add up. Its paper and live orders and positions stay as the record,
     * shown to admins only (see TradingService).
     */
    private void deleteHistory(Long id) {
        List<Long> reports = jdbc.queryForList(
                "SELECT DISTINCT portfolio_report_id FROM portfolio_report_item WHERE strategy_id = ?", Long.class, id);
        // Each delete in two parts, not one "a OR b": an OR across two columns can't use their indexes, so it scanned
        // the whole table for every strategy deleted
        jdbc.update("DELETE FROM portfolio_report_item WHERE strategy_id = ?", id);
        jdbc.update("DELETE FROM portfolio_report_item WHERE backtest_result_id IN "
                + "(SELECT b.id FROM backtest_result b WHERE b.strategy_id = ?)", id);
        for (Long r : reports)
            jdbc.update("DELETE FROM portfolio_report WHERE id = ? "
                    + "AND NOT EXISTS (SELECT 1 FROM portfolio_report_item i WHERE i.portfolio_report_id = ?)", r, r);
        jdbc.update("DELETE FROM nifty_trade_log WHERE backtest_result_id IN "
                + "(SELECT b.id FROM backtest_result b WHERE b.strategy_id = ?)", id);
        jdbc.update("DELETE FROM nifty_trade_log WHERE strategy_id = ?", id);
        jdbc.update("DELETE FROM backtest_result WHERE strategy_id = ?", id);
    }

    /** A strategy the caller may see: their own, or any for an admin (else 404). Master strategies are admin-only. */
    @Transactional(readOnly = true)
    public Strategy get(Long id) {
        Strategy s = load(id);
        if (!canSee(s)) throw new NotFoundException("Strategy not found: " + id);
        return s;
    }

    /** Any strategy, deleted ones included, or null: for showing a share's strategy whatever happened to it. */
    @Transactional(readOnly = true)
    public Strategy findAny(Long id) {
        return stratRepo.findById(id).filter(s -> !s.isDeleted()).orElse(null);
    }

    /** Any strategy, without the owner check: for the live runner, which trades for every user. */
    @Transactional(readOnly = true)
    public Strategy load(Long id) {
        return stratRepo.findById(id).filter(s -> !s.isDeleted())
                .orElseThrow(() -> new NotFoundException("Strategy not found: " + id));
    }

    public boolean canSee(Strategy s) {
        return CurrentUser.owns(s.getCreatedByUserId()) && (CurrentUser.unrestricted() || !shared.contains(s.getId()));
    }

    public boolean isShared(Long strategyId) { return shared.contains(strategyId); }

    /** The master strategy ids, for admins (everyone else can't see them, so gets none). */
    public java.util.Set<Long> sharedIds() {
        return CurrentUser.unrestricted() ? new java.util.TreeSet<>(shared.ids()) : java.util.Set.of();
    }

    @Transactional(readOnly = true)
    public List<Strategy> list() { return stratRepo.findByDeletedAtIsNull().stream().filter(this::canSee).toList(); }

    /** The index symbols ("NIFTY 50", "NIFTY BANK") the user's own strategies trade, whether or not they are switched on. */
    public List<String> indexesOf(Long userId) {
        if (userId == null) return List.of();
        return stratRepo.findByDeletedAtIsNull().stream()
                .filter(s -> userId.equals(s.getCreatedByUserId()) && "NIFTY_OPENING_BREAKOUT".equals(s.getType()))
                .map(s -> com.tradeanalysis.common.market.Underlying.of(s.getParameters() == null ? null : s.getParameters().get("underlying")).indexSymbol)
                .distinct().toList();
    }

    @Transactional
    public BacktestResult backtest(Long strategyId, String symbol, int lookbackDays, double capital) {
        return backtest(strategyId, symbol, lookbackDays, capital, true);
    }

    /**
     * A backtest at this max day loss instead of the account's, to compare limits: null = the account's (My account),
     * 0 = none. Only this run uses it; the account's limit and live trading stay as they are.
     */
    @Transactional
    public BacktestResult backtest(Long strategyId, String symbol, int lookbackDays, double capital, Double maxDayLoss) {
        BacktestResult saved = runBacktest(strategyId, symbol, lookbackDays, capital, maxDayLossFor(maxDayLoss));
        replaceOlderBacktests(saved);
        return saved;
    }

    /**
     * A re-run replaces the caller's earlier backtests of this strategy with the same window, index, capital and max
     * day loss: one stored backtest per combination, so a run at another capital or max day loss is kept beside it.
     * Kept as well: a backtest a portfolio report still uses, and runs made before the strategy's settings last changed
     * (the "before" run a trader compares an edit against). Called after the new one is saved, so a failed run leaves
     * the old one in place.
     */
    private void replaceOlderBacktests(BacktestResult b) {
        if (b.getRunByUserId() == null || b.getStrategy() == null) return;
        List<Long> older = jdbc.queryForList("SELECT b.id FROM backtest_result b WHERE b.strategy_id = ? AND b.run_by_user_id = ? "
                + "AND b.lookback_days = ? AND b.symbol = ? AND b.initial_capital = ? AND COALESCE(b.max_day_loss, 0) = ? AND b.id <> ? "
                + "AND NOT EXISTS (SELECT 1 FROM portfolio_report_item i WHERE i.backtest_result_id = b.id) "
                + "AND NOT EXISTS (SELECT 1 FROM strategy s WHERE s.id = b.strategy_id AND s.parameters_changed_at IS NOT NULL "
                + "AND b.created_at < s.parameters_changed_at)", Long.class,
                b.getStrategy().getId(), b.getRunByUserId(), b.getLookbackDays(), b.getSymbol(), b.getInitialCapital(),
                b.getMaxDayLoss() == null ? 0.0 : b.getMaxDayLoss(), b.getId());
        for (Long id : older) {
            jdbc.update("DELETE FROM nifty_trade_log WHERE backtest_result_id = ?", id);
            jdbc.update("DELETE FROM backtest_result WHERE id = ?", id);   // daily/monthly reports cascade
        }
        if (!older.isEmpty()) log.info("BACKTEST_REPLACED new={} strategy={} older={}", b.getId(), b.getStrategy().getId(), older);
    }

    /** The highest max day loss a backtest may try (rupees). */
    public static final double MAX_DAY_LOSS_LIMIT = 1_000_000;

    /** Checks a backtest's max day loss: null (use the account's) or 0 (none) to {@link #MAX_DAY_LOSS_LIMIT} rupees. */
    public static void checkMaxDayLoss(Double maxDayLoss) {
        if (maxDayLoss != null && (maxDayLoss.isNaN() || maxDayLoss < 0 || maxDayLoss > MAX_DAY_LOSS_LIMIT))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "maxDayLoss must be between 0 (no limit) and 1000000 rupees; leave it out to use your account's limit");
    }

    /** The limit a backtest applies: the account's when none is given, none for 0, else the one given. */
    public Double maxDayLossFor(Double maxDayLoss) {
        checkMaxDayLoss(maxDayLoss);
        if (maxDayLoss == null) return currentMaxDayLoss();
        return maxDayLoss == 0 ? null : maxDayLoss;
    }

    /**
     * @param dayLoss whether to apply the caller's max day loss to this strategy alone. A portfolio report passes false
     *                and applies it to all its strategies together (the limit covers the whole account, as live).
     */
    @Transactional
    public BacktestResult backtest(Long strategyId, String symbol, int lookbackDays, double capital, boolean dayLoss) {
        return runBacktest(strategyId, symbol, lookbackDays, capital, dayLoss ? currentMaxDayLoss() : null);
    }

    private BacktestResult runBacktest(Long strategyId, String symbol, int lookbackDays, double capital, Double maxDayLoss) {
        Strategy strategy = get(strategyId);
        checkBacktestDays(lookbackDays);   // the plan's limit first, then the index
        if ("NIFTY_OPENING_BREAKOUT".equals(strategy.getType())) {
            var u = com.tradeanalysis.common.market.Underlying.of(strategy.getParameters() == null ? null : strategy.getParameters().get("underlying"));
            if (symbol == null || symbol.isBlank()) symbol = u.indexSymbol;
            else if (!symbol.trim().equalsIgnoreCase(u.indexSymbol))
                throw new IllegalArgumentException("This strategy trades " + (u == com.tradeanalysis.common.market.Underlying.BANKNIFTY ? "Bank Nifty" : "NIFTY")
                        + ": backtest it on " + u.indexSymbol + ", not " + symbol);
        }
        BacktestEngine.BacktestOutput out = engine.run(strategy, symbol, lookbackDays, capital, maxDayLoss);
        BacktestResult result = new BacktestResult(
                strategy, symbol, Instant.now().minusSeconds((long) lookbackDays * 86400), Instant.now(),
                capital, out.finalCapital(), out.totalReturn(), out.maxDrawdown(),
                out.totalTrades(), out.winningTrades(), out.sharpeRatio(), out.signals());
        result.setRunContext(lookbackDays, CurrentUser.id().orElse(null));
        result.setSkippedTrades(out.skippedTrades());
        result.setDayLoss(out.maxDayLoss(), out.dayLossStops());
        // The gap setting this run used, so a run made before an edit can be told apart from one made after it.
        var gap = com.tradeanalysis.strategy.engine.EmaCrossEngine.gapSettingOf(strategy.getParameters());
        if (gap != null) result.setGapSetting(gap.filter(), gap.pct());
        long saveStarted = System.nanoTime();
        BacktestResult saved = btRepo.save(result);

        // Batched inserts (see BacktestRows): the trades, and the stored reports for the UI, one row per trading day
        // and per month.
        out.tradeLogs().forEach(log -> log.setBacktestResultId(saved.getId()));
        rows.insertTrades(out.tradeLogs());
        List<NiftyTradeLog> taken = out.tradeLogs().stream().filter(t -> t.getSkipReason() == null).toList();
        rows.insertDaily(ReportBuilder.daily(saved.getId(), out.days(), taken));
        rows.insertMonthly(ReportBuilder.monthly(saved.getId(), out.days(), taken));
        log.info("BACKTEST_SAVED id={} strategy={} trades={} days={} save={}ms", saved.getId(), strategyId,
                out.tradeLogs().size(), out.days().size(), (System.nanoTime() - saveStarted) / 1_000_000);

        return saved;
    }

    /** Each index's 1-minute candles over these days (for the max day loss across a portfolio, see DayLossStop). */
    public Map<String, com.tradeanalysis.common.dto.PriceSeries> minuteCandles(java.util.Collection<String> symbols, java.time.LocalDate from, java.time.LocalDate until) {
        return engine.minuteCandles(symbols, from, until);
    }

    /** The caller's own pair stop (points; 0 = close at once), or null when off: portfolio reports apply it as live trading does. */
    public Integer currentPairStopPoints() {
        Long id = CurrentUser.id().orElse(null);
        if (id == null) return null;
        List<Integer> v = jdbc.queryForList("SELECT pair_stop_points FROM app_user WHERE id = ?", Integer.class, id);
        return v.isEmpty() || v.get(0) == null || v.get(0) < 0 ? null : v.get(0);
    }

    /** Whether the caller's strategies trade one side at a time: portfolio reports apply it as live trading does. */
    public boolean currentOneSideAtATime() {
        Long id = CurrentUser.id().orElse(null);
        if (id == null) return false;
        List<Boolean> v = jdbc.queryForList("SELECT one_side_at_a_time FROM app_user WHERE id = ?", Boolean.class, id);
        return !v.isEmpty() && Boolean.TRUE.equals(v.get(0));
    }

    /** Whether the caller's strategies hold one position per side: portfolio reports apply it as live trading does. */
    public boolean currentOnePositionPerSide() {
        Long id = CurrentUser.id().orElse(null);
        if (id == null) return false;
        List<Boolean> v = jdbc.queryForList("SELECT one_position_per_side FROM app_user WHERE id = ?", Boolean.class, id);
        return !v.isEmpty() && Boolean.TRUE.equals(v.get(0));
    }

    /** The caller's own max day loss (My account), or null when none is set: backtests apply it as live trading does. */
    public Double currentMaxDayLoss() {
        Long id = CurrentUser.id().orElse(null);
        if (id == null) return null;
        List<Double> v = jdbc.queryForList("SELECT max_day_loss FROM app_user WHERE id = ?", Double.class, id);
        return v.isEmpty() || v.get(0) == null || v.get(0) <= 0 ? null : v.get(0);
    }

    @Transactional(readOnly = true)
    public List<BacktestResult> getBacktests(Long strategyId) {
        get(strategyId);
        List<BacktestResult> list = CurrentUser.unrestricted() ? btRepo.findByStrategyId(strategyId)
                : btRepo.findByStrategyIdAndRunByUserId(strategyId, CurrentUser.id().orElseThrow());
        java.util.Map<Long, Double> reportLimits = reportDayLosses(list.stream().map(BacktestResult::getId).toList());
        list.forEach(b -> {
            b.setFromReport(reportLimits.containsKey(b.getId()));
            b.setReportMaxDayLoss(reportLimits.get(b.getId()));
        });
        return list;
    }

    /**
     * For the backtests a portfolio report ran: the max day loss that report applied (newest report first; 0 = none).
     * A backtest not in any report is not in the map.
     */
    public java.util.Map<Long, Double> reportDayLosses(java.util.Collection<Long> backtestIds) {
        java.util.Map<Long, Double> out = new java.util.HashMap<>();
        if (backtestIds.isEmpty()) return out;
        String in = String.join(",", java.util.Collections.nCopies(backtestIds.size(), "?"));
        jdbc.query("SELECT i.backtest_result_id, COALESCE(r.max_day_loss, 0) AS limit_ FROM portfolio_report_item i "
                + "JOIN portfolio_report r ON r.id = i.portfolio_report_id WHERE i.backtest_result_id IN (" + in + ") "
                + "ORDER BY r.created_at DESC, r.id DESC",
                rs -> { out.putIfAbsent(rs.getLong(1), rs.getDouble(2)); }, backtestIds.toArray());
        return out;
    }

    /** Which of these backtests a portfolio report ran (the report applied the max day loss, not the backtest). */
    public java.util.Set<Long> fromReports(java.util.Collection<Long> backtestIds) {
        if (backtestIds.isEmpty()) return java.util.Set.of();
        String in = String.join(",", java.util.Collections.nCopies(backtestIds.size(), "?"));
        return new java.util.HashSet<>(jdbc.queryForList("SELECT DISTINCT backtest_result_id FROM portfolio_report_item "
                + "WHERE backtest_result_id IN (" + in + ")", Long.class, backtestIds.toArray()));
    }

    /**
     * Deletes one of the caller's backtests with its trades and daily/monthly reports. A backtest a portfolio report
     * uses is refused: delete that report instead.
     */
    @Transactional
    public void deleteBacktest(Long backtestId) {
        BacktestResult b = getBacktest(backtestId);
        if (!fromReports(List.of(b.getId())).isEmpty())
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "This backtest belongs to a portfolio report: delete that report on the portfolio's page instead");
        jdbc.update("DELETE FROM nifty_trade_log WHERE backtest_result_id = ?", b.getId());
        jdbc.update("DELETE FROM backtest_result WHERE id = ?", b.getId());   // daily/monthly reports cascade
        log.info("BACKTEST_DELETED id={} strategy={}", b.getId(), b.getStrategy() == null ? null : b.getStrategy().getId());
    }

    public static final List<Integer> PERFORMANCE_WINDOWS = List.of(30, 90, 180, 360);
    /** A 365-day run (the Run backtest dialog's "1 year") counts as the 360-day window, newest of the two wins. */
    private static final List<Integer> SUMMARY_LOOKBACKS = List.of(30, 90, 180, 360, 365);

    /**
     * One window's latest backtest. grossWin / grossLoss: the sums of the winning and losing trades' P&L (loss negative),
     * lots: lots traded over its trades, for average win/loss, ₹ per trade and ₹ per lot (null when not known).
     */
    public record WindowStat(Long backtestId, double returnPct, double netPnl, double capital, int trades, int wins,
                             double maxDrawdown, Instant runAt, Double grossWin, Double grossLoss, Integer lots) {
        WindowStat withTotals(Double win, Double loss, Integer lotsTraded) {
            return new WindowStat(backtestId, returnPct, netPnl, capital, trades, wins, maxDrawdown, runAt, win, loss, lotsTraded);
        }
    }

    public record Performance(Long strategyId, Map<Integer, WindowStat> windows) {}

    /**
     * For every strategy the caller can see: the latest backtest the caller ran (admins: anyone's) for each of the
     * 30/90/180/360-day windows. Strategies without such backtests are left out.
     */
    @Transactional(readOnly = true)
    public List<Performance> performance() {
        Long runBy = CurrentUser.unrestricted() ? null : CurrentUser.id().orElseThrow();
        java.util.Set<Long> visible = new java.util.HashSet<>(list().stream().map(Strategy::getId).toList());
        Map<Long, Map<Integer, WindowStat>> out = new java.util.LinkedHashMap<>();
        for (Object[] r : btRepo.summaries(SUMMARY_LOOKBACKS, runBy)) {
            Long strategyId = (Long) r[0];
            if (!visible.contains(strategyId)) continue;
            Map<Integer, WindowStat> w = out.computeIfAbsent(strategyId, k -> new java.util.TreeMap<>());
            Integer window = (Integer) r[1] == 365 ? Integer.valueOf(360) : (Integer) r[1];
            if (w.containsKey(window)) continue;   // rows are newest first: keep the latest per window
            double capital = ((Number) r[4]).doubleValue(), end = ((Number) r[5]).doubleValue();
            w.put(window, new WindowStat((Long) r[2], ((Number) r[3]).doubleValue(), end - capital, capital,
                    ((Number) r[6]).intValue(), ((Number) r[7]).intValue(), ((Number) r[8]).doubleValue(), (Instant) r[9], null, null, null));
        }
        withTradeTotals(out);
        return out.entrySet().stream().map(e -> new Performance(e.getKey(), e.getValue())).toList();
    }

    /** Fills each window's gross win, gross loss and lots from its backtest's taken trades (one query). */
    private void withTradeTotals(Map<Long, Map<Integer, WindowStat>> out) {
        Map<Long, List<Map.Entry<Map<Integer, WindowStat>, Integer>>> byBacktest = new java.util.HashMap<>();
        for (Map<Integer, WindowStat> w : out.values())
            for (Map.Entry<Integer, WindowStat> e : w.entrySet())
                if (e.getValue().backtestId() != null)
                    byBacktest.computeIfAbsent(e.getValue().backtestId(), k -> new java.util.ArrayList<>()).add(Map.entry(w, e.getKey()));
        if (byBacktest.isEmpty()) return;
        String in = String.join(",", java.util.Collections.nCopies(byBacktest.size(), "?"));
        jdbc.query("SELECT backtest_result_id, COALESCE(SUM(estimated_pnl) FILTER (WHERE estimated_pnl > 0), 0), "
                        + "COALESCE(SUM(estimated_pnl) FILTER (WHERE estimated_pnl < 0), 0), COALESCE(SUM(lots), 0) "
                        + "FROM nifty_trade_log WHERE skip_reason IS NULL AND backtest_result_id IN (" + in + ") GROUP BY 1",
                rs -> {
                    for (Map.Entry<Map<Integer, WindowStat>, Integer> e : byBacktest.getOrDefault(rs.getLong(1), List.of()))
                        e.getKey().computeIfPresent(e.getValue(), (k, v) -> {
                            try { return v.withTotals(rs.getDouble(2), rs.getDouble(3), rs.getInt(4)); }
                            catch (java.sql.SQLException ex) { throw new IllegalStateException(ex); }
                        });
                },
                byBacktest.keySet().toArray());
    }

    /** A backtest the caller ran (admins: any), else 404. A deleted strategy's backtests are for admins only. */
    @Transactional(readOnly = true)
    public BacktestResult getBacktest(Long backtestId) {
        BacktestResult b = btRepo.findById(backtestId).orElseThrow(() -> new NotFoundException("Backtest not found: " + backtestId));
        if (!CurrentUser.owns(b.getRunByUserId())) throw new NotFoundException("Backtest not found: " + backtestId);
        if (!CurrentUser.unrestricted() && b.getStrategy() != null && b.getStrategy().isDeleted())
            throw new NotFoundException("Backtest not found: " + backtestId);
        return b;
    }

    @Transactional(readOnly = true)
    public List<BacktestDailyReport> getDailyReport(Long backtestId) {
        getBacktest(backtestId);
        return dailyRepo.findByBacktestResultIdOrderByTradeDate(backtestId);
    }

    @Transactional(readOnly = true)
    public List<BacktestMonthlyStat> getMonthlyStats(Long backtestId) {
        getBacktest(backtestId);
        return monthlyRepo.findByBacktestResultIdOrderByPeriodMonth(backtestId);
    }

    @Transactional(readOnly = true)
    public List<NiftyTradeLog> getNiftyTradeLogs(Long backtestResultId) {
        getBacktest(backtestResultId);
        return niftyRepo.findByBacktestResultId(backtestResultId);
    }

    /**
     * A backtest's trades; with a portfolio report, as that report counted them (its lots from the shared capital,
     * trades it left out, max day loss exits; see PortfolioTrades). Read-only: the backtest's own trades never change.
     */
    @Transactional(readOnly = true)
    public List<NiftyTradeLog> getNiftyTradeLogs(Long backtestResultId, Long portfolioReportId) {
        List<NiftyTradeLog> trades = getNiftyTradeLogs(backtestResultId);
        return portfolioReportId == null ? trades
                : com.tradeanalysis.strategy.portfolio.PortfolioTrades.asCounted(jdbc, portfolioReportId, backtestResultId, trades);
    }

    /** Trades of the caller's own backtests of a strategy (admins: everyone's). */
    @Transactional(readOnly = true)
    public List<NiftyTradeLog> getNiftyTradeLogsByStrategy(Long strategyId) {
        Strategy s = get(strategyId);
        return currentSettings(s, mine(niftyRepo.findByStrategyId(strategyId)));
    }

    /**
     * Only the trades of backtests run with the strategy's current settings: those run at or after its last parameter
     * change (parametersChangedAt). Older runs made trades the settings no longer take (e.g. Tuesdays after skipDays=TUE)
     * and would stay on the Trades calendar next to the new ones. When no backtest has run since the change, the newest
     * one's trades stand in. A strategy never edited (parametersChangedAt null) keeps every run.
     */
    static List<NiftyTradeLog> currentSettings(Strategy s, List<NiftyTradeLog> trades,
                                               java.util.function.Function<java.util.Set<Long>, Map<Long, Instant>> runTimes) {
        Instant changed = s.getParametersChangedAt();
        if (changed == null || trades.isEmpty()) return trades;
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (NiftyTradeLog t : trades) if (t.getBacktestResultId() != null) ids.add(t.getBacktestResultId());
        if (ids.isEmpty()) return trades;
        Map<Long, Instant> ran = runTimes.apply(ids);
        java.util.Set<Long> keep = new java.util.HashSet<>();
        ran.forEach((id, at) -> { if (at != null && !at.isBefore(changed)) keep.add(id); });
        if (keep.isEmpty())   // nothing run since the change: the newest run
            ran.entrySet().stream().filter(e -> e.getValue() != null).max(Map.Entry.comparingByValue())
                    .ifPresent(e -> keep.add(e.getKey()));
        return trades.stream().filter(t -> t.getBacktestResultId() == null || keep.contains(t.getBacktestResultId())).toList();
    }

    private List<NiftyTradeLog> currentSettings(Strategy s, List<NiftyTradeLog> trades) {
        return currentSettings(s, trades, ids -> {
            Map<Long, Instant> out = new java.util.HashMap<>();
            for (BacktestResult r : btRepo.findAllById(ids)) out.put(r.getId(), r.getCreatedAt());
            return out;
        });
    }

    @Transactional(readOnly = true)
    public List<NiftyTradeLog> getNiftyTradeLogsByDate(LocalDate date) {
        return mine(niftyRepo.findByTradeDate(date));
    }

    /** Trades with a trade date in [from, to], both inclusive and optional; neither returns every trade. */
    @Transactional(readOnly = true)
    public List<NiftyTradeLog> getNiftyTradeLogsBetween(LocalDate from, LocalDate to) {
        if (from != null && to != null && from.isAfter(to))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "from (" + from + ") is after to (" + to + ")");
        LocalDate lo = from == null ? LocalDate.of(1900, 1, 1) : from;
        LocalDate hi = to == null ? LocalDate.of(9999, 12, 31) : to;
        return mine(from == null && to == null ? niftyRepo.findAll() : niftyRepo.findByTradeDateBetween(lo, hi));
    }

    /**
     * The caller's own trades (admins: everyone's). Trades of deleted strategies are for admins only, so a user's
     * totals only count the strategies they still have.
     */
    private List<NiftyTradeLog> mine(List<NiftyTradeLog> trades) {
        if (CurrentUser.unrestricted()) return trades;
        java.util.Set<Long> own = new java.util.HashSet<>(btRepo.idsRunBy(CurrentUser.id().orElseThrow()));
        List<NiftyTradeLog> kept = trades.stream().filter(t -> t.getBacktestResultId() != null && own.contains(t.getBacktestResultId())).toList();
        java.util.Set<Long> strategyIds = new java.util.HashSet<>();
        for (NiftyTradeLog t : kept) if (t.getStrategyId() != null) strategyIds.add(t.getStrategyId());
        java.util.Set<Long> deleted = strategyIds.isEmpty() ? java.util.Set.of() : stratRepo.findDeletedIds(strategyIds);
        return deleted.isEmpty() ? kept : kept.stream().filter(t -> !deleted.contains(t.getStrategyId())).toList();
    }
}

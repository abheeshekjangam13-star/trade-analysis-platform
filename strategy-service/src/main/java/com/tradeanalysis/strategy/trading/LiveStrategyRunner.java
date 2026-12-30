package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.engine.Charges;

import com.tradeanalysis.strategy.engine.CandleMemo;

import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.common.market.Underlying;
import com.tradeanalysis.strategy.engine.MarketDataClient;
import com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine;
import com.tradeanalysis.strategy.engine.VixFilter;
import com.tradeanalysis.strategy.estimate.PairStop;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import com.tradeanalysis.strategy.model.Strategy;
import com.tradeanalysis.strategy.service.StrategyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Trades strategies switched to PAPER or LIVE, separately for every user who switched them on (each user has their
 * own positions and orders; the engine runs once per strategy). A few seconds after every minute's close in market hours
 * (trading.runner.cron, 3 s past by default, just after market-data counts the closed candle as final, so 5-minute signals go out right after their candle closes) it reruns the backtest engine
 * (NIFTY_OPENING_BREAKOUT, same parameters) on today's completed candles and makes positions follow it:
 * a new engine entry opens a position (BUY the option), an engine exit closes it (SELL). Because the engine is the
 * one the backtests use, live decisions follow exactly the backtested rules, decided on completed candles.
 *
 * An entry is only taken while fresh (signal candle closed at most trading.runner.max-entry-delay-minutes ago),
 * so a late start never enters an old trade.
 *
 * Between runs, {@link LiveExitWatcher} closes a position the moment the index touches its stop or target, through
 * {@link #exitOnTouch}. Every change to positions happens under one lock, so the two never sell the same position twice.
 */
@Component
@ConditionalOnProperty(name = "trading.runner.enabled", havingValue = "true", matchIfMissing = true)
public class LiveStrategyRunner {

    private static final Logger log = LoggerFactory.getLogger(LiveStrategyRunner.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final StrategyLiveConfigRepository configs;
    private final LivePositionRepository positions;
    private final TradeOrderRepository orders;
    private final TradingControlRepository controls;
    private final OrderService orderService;
    private final StrategyService strategies;
    private final MarketDataClient marketData;
    private final NiftyOpeningBreakoutEngine engine;
    private final NiftyOptions options;
    private final KiteApi kite;
    private final Clock clock;
    private final Duration maxEntryDelay;
    private final TradeAlerts alerts;
    private KiteTicker stream;
    private final Set<String> invalidWarned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Held while positions are opened or closed: the minute run and the exit watcher never act on one at the same time. */
    private final Object positionLock = new Object();

    public LiveStrategyRunner(StrategyLiveConfigRepository configs, LivePositionRepository positions, TradeOrderRepository orders,
                              TradingControlRepository controls, OrderService orderService, StrategyService strategies,
                              MarketDataClient marketData, NiftyOpeningBreakoutEngine engine, NiftyOptions options, KiteApi kite,
                              Clock clock, @Value("${trading.runner.max-entry-delay-minutes:5}") long maxEntryDelayMinutes,
                              TradeAlerts alerts) {
        this.alerts = alerts;
        this.configs = configs; this.positions = positions; this.orders = orders; this.controls = controls;
        this.orderService = orderService; this.strategies = strategies; this.marketData = marketData; this.engine = engine;
        this.options = options; this.kite = kite; this.clock = clock;
        this.maxEntryDelay = Duration.ofMinutes(maxEntryDelayMinutes);
    }

    /** Kite's live stream, when the server runs one: order prices come from it instead of a Kite call. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useStream(KiteTicker stream) { this.stream = stream; }

    @Scheduled(cron = "${trading.runner.cron:3 * * * * *}", zone = "Asia/Kolkata")
    public void tick() {
        squareOffLive(clock.instant());   // safety net first: from 15:20, nothing live stays open past the square-off
        // Entries first: the broker sync and price refresh run after, so they never delay a signal's order.
        if (marketOpen(clock.instant()))
            for (String line : runAll())   // log only what changed (an entry, exit, refusal or error), not every quiet minute
                if (!line.endsWith("no change")) log.info("RUNNER {}", line);
        syncOrders();
    }

    /**
     * Fills and rejections of open live orders, every couple of seconds (trading.runner.order-sync-ms) instead of once a
     * minute, so a filled entry shows its price and a rejected one is marked within seconds. No broker call when no live
     * order is open.
     */
    @Scheduled(fixedDelayString = "${trading.runner.order-sync-ms:2000}", initialDelayString = "${trading.runner.order-sync-initial-ms:20000}")
    public void syncOpenOrders() {
        int open;
        try { open = orderService.syncLiveOrders(); } catch (RuntimeException e) { log.warn("LIVE_SYNC_FAILED {}", e.getMessage()); return; }
        if (open > 0) refreshLivePrices();
    }

    private void syncOrders() {
        try { orderService.syncLiveOrders(); } catch (RuntimeException e) { log.warn("LIVE_SYNC_FAILED {}", e.getMessage()); }
        refreshLivePrices();
        try { retryRejectedExits(); } catch (RuntimeException e) { log.error("EXIT_RETRY_FAILED {}", e.getMessage(), e); }
    }

    /** Runs every PAPER/LIVE strategy once now (engine once per strategy, positions per user); a line per user and strategy. */
    public List<String> runAll() {
        long started = System.nanoTime();
        // Every strategy reads the same index candles: fetch them once per run, not twice per strategy (with 18
        // strategies that took most of the minute, so the last ones acted on a closed candle ~50 s late).
        CandleMemo candles = new CandleMemo(clock.instant());
        List<String> report = candles.with(this::runEach);
        log.info("RUNNER_TIMING lines={} candleFetches={} total={}ms", report.size(), candles.fetches(),
                (System.nanoTime() - started) / 1_000_000);
        return report;
    }

    private List<String> runEach() {
        List<String> report = new ArrayList<>();
        Map<Long, List<StrategyLiveConfig>> byStrategy = new TreeMap<>();
        for (StrategyLiveConfig cfg : configs.findByModeNot(TradingMode.OFF))
            byStrategy.computeIfAbsent(cfg.getStrategyId(), k -> new ArrayList<>()).add(cfg);
        for (var e : byStrategy.entrySet()) {
            Evaluation ev;
            try {
                ev = evaluate(e.getKey());
            } catch (RuntimeException ex) {
                log.error("RUNNER_FAILED strategy={}: {}", e.getKey(), ex.getMessage(), ex);
                report.add("#" + e.getKey() + ": error — " + ex.getMessage());
                continue;
            }
            for (StrategyLiveConfig cfg : e.getValue()) {
                try {
                    synchronized (positionLock) {
                        report.add(ev.result == null ? ev.problem : reconcile(cfg, ev.strategy, ev.params, ev.result, ev.today, ev.now));
                    }
                } catch (RuntimeException ex) {
                    log.error("RUNNER_FAILED strategy={} user={} mode={}: {}", cfg.getStrategyId(), cfg.getUserId(), cfg.getMode(), ex.getMessage(), ex);
                    report.add("#" + cfg.getStrategyId() + " user " + cfg.getUserId() + ": error — " + ex.getMessage());
                }
            }
        }
        synchronized (positionLock) { report.addAll(enforceDayLoss()); }
        return report;
    }

    /**
     * From {@link LiveExitWatcher}: the live price reached a strategy's breakeven trigger before the minute run saw it.
     * Lifts the open position's stop (never loosens it) under the lock; true when it moved.
     */
    public boolean protectStop(Long positionId, double stop, Instant from) {
        synchronized (positionLock) {
            LivePosition p = positions.findById(positionId).orElse(null);
            if (p == null || p.getStatus() != LivePosition.Status.OPEN || !p.tightenStop(stop, from)) return false;
            positions.save(p);
            return true;
        }
    }

    /**
     * Closes an open position now because the index touched its stop or target (from {@link LiveExitWatcher}). Reads the
     * position again under the lock, so one the minute run already closed is left alone. Returns what it did, or null.
     */
    public String exitOnTouch(Long positionId, double spot, String reason) {
        synchronized (positionLock) {
            LivePosition p = positions.findById(positionId).orElse(null);
            if (p == null || p.getStatus() != LivePosition.Status.OPEN) return null;
            Strategy s = strategies.load(p.getStrategyId());
            Params params = new Params(new HashMap<>(Charges.withDefault(s.getParameters())));
            Double pairLevel = pairLevels.remove(p.getId());
            if ("SL_HIT".equals(reason) && pairLevel != null && pairLevel.equals(p.getCurrentStop())) reason = PairStop.REASON;
            return "#" + p.getStrategyId() + " " + p.getMode() + " user " + p.getUserId() + ": " + exit(p, spot, reason, null, "STRATEGY", params);
        }
    }

    /**
     * Closes an open position because its user stopped it (a strategy's Stop or Stop all), at the market price. Under
     * the lock, so a position the exit watcher or the minute run is closing at the same moment is never sold twice;
     * null when it was already closed.
     */
    public String exitOnStop(Long positionId) {
        synchronized (positionLock) {
            LivePosition p = positions.findById(positionId).orElse(null);
            if (p == null || p.getStatus() != LivePosition.Status.OPEN) return null;
            return exit(p, null, "STOPPED_BY_USER", null, "STOPPED_BY_USER", null);
        }
    }

    /**
     * Each user's own max day loss covers all their strategies together: once today's loss in a mode (realized plus
     * open positions) reaches it, every open strategy position of that user in that mode is closed. New entries are
     * refused for the rest of the day (see OrderService#dayLossRefusal).
     */
    public List<String> enforceDayLoss() {
        List<String> report = new ArrayList<>();
        LocalDate today = LocalDate.now(clock.withZone(IST));
        Map<String, List<LivePosition>> byUserMode = new TreeMap<>();
        for (TradingMode mode : List.of(TradingMode.PAPER, TradingMode.LIVE))
            for (LivePosition p : positions.findByTradeDateAndModeAndStatus(today, mode, LivePosition.Status.OPEN))
                if (p.getUserId() != null) byUserMode.computeIfAbsent(p.getUserId() + "|" + mode, k -> new ArrayList<>()).add(p);
        for (List<LivePosition> open : byUserMode.values()) {
            LivePosition first = open.get(0);
            String refusal;
            try { refusal = orderService.dayLossRefusal(first.getMode(), first.getUserId()); }
            catch (RuntimeException e) { log.warn("DAY_LOSS_CHECK_FAILED user={}: {}", first.getUserId(), e.getMessage()); continue; }
            if (refusal == null) continue;
            report.addAll(closeForDayLoss(open));
            log.warn("MAX_DAY_LOSS user={} mode={}: {}", first.getUserId(), first.getMode(), refusal);
        }
        return report;
    }

    /**
     * From {@link LiveExitWatcher}, every few seconds: the same max day loss check for one user and mode, valued at the
     * option prices the watcher already read, so the loss is caught within seconds instead of at the next minute run.
     * Reads the open positions again under the lock, so ones the minute run or a stop already closed are left alone.
     */
    public List<String> exitOnDayLoss(Long userId, TradingMode mode, Map<String, Double> optionPrices) {
        synchronized (positionLock) {
            LocalDate today = LocalDate.now(clock.withZone(IST));
            List<LivePosition> open = positions.findByTradeDateAndModeAndStatus(today, mode, LivePosition.Status.OPEN).stream()
                    .filter(p -> userId.equals(p.getUserId())).toList();
            if (open.isEmpty()) return List.of();
            String refusal = orderService.dayLossRefusal(mode, userId, optionPrices);
            if (refusal == null) return List.of();
            List<String> report = closeForDayLoss(open);
            log.warn("MAX_DAY_LOSS user={} mode={} (exit watcher): {}", userId, mode, refusal);
            return report;
        }
    }

    /** Sells every one of these open positions with exit reason MAX_DAY_LOSS; a line for each. Call under the lock. */
    private List<String> closeForDayLoss(List<LivePosition> open) {
        List<String> report = new ArrayList<>();
        for (LivePosition p : open) {
            try {
                Params params = new Params(new HashMap<>(Charges.withDefault(strategies.load(p.getStrategyId()).getParameters())));
                report.add("#" + p.getStrategyId() + " " + p.getMode() + " user " + p.getUserId() + ": "
                        + exit(p, null, "MAX_DAY_LOSS", null, "MAX_DAY_LOSS", params));
            } catch (RuntimeException e) {
                log.error("DAY_LOSS_EXIT_FAILED position={}: {}", p.getId(), e.getMessage(), e);
                report.add("#" + p.getStrategyId() + " user " + p.getUserId() + ": max day loss exit failed — " + e.getMessage());
            }
        }
        return report;
    }

    private record Evaluation(Strategy strategy, Params params, NiftyOpeningBreakoutEngine.BreakoutResult result,
                              LocalDate today, Instant now, String problem) {}

    static boolean marketOpen(Instant now) {
        ZonedDateTime t = now.atZone(IST);
        DayOfWeek d = t.getDayOfWeek();
        LocalTime time = t.toLocalTime();
        return (d != DayOfWeek.SATURDAY && d != DayOfWeek.SUNDAY
                && !time.isBefore(LocalTime.of(9, 20)) && !time.isAfter(LocalTime.of(15, 31)))
                || com.tradeanalysis.common.market.SpecialSessions.open(now);   // e.g. Muhurat trading on a Sunday
    }

    /**
     * Whether NSE itself is trading (09:15 to 15:30 IST on a weekday that is not a listed holiday, or a special
     * session), for what the user is shown. {@link #marketOpen} is the runner's own window, which starts at 09:20 once
     * the first 5-minute candle is complete, so it must not be used to tell people the market is closed.
     */
    static boolean exchangeOpen(Instant now, TradingDays days) {
        ZonedDateTime t = now.atZone(IST);
        LocalTime time = t.toLocalTime();
        boolean normal = (days == null ? t.getDayOfWeek() != DayOfWeek.SATURDAY && t.getDayOfWeek() != DayOfWeek.SUNDAY
                                       : days.isTradingDay(t.toLocalDate()))
                && !time.isBefore(LocalTime.of(9, 15)) && time.isBefore(LocalTime.of(15, 30));
        return normal || com.tradeanalysis.common.market.SpecialSessions.open(now);
    }

    /** When NSE next opens (09:15 IST), skipping weekends and listed holidays: today if it is before 09:15 on a trading day. */
    static ZonedDateTime nextExchangeOpen(Instant now, TradingDays days) {
        ZonedDateTime t = now.atZone(IST);
        java.time.LocalDate d = t.toLocalDate();
        if (!t.toLocalTime().isBefore(LocalTime.of(9, 15)) || !tradingDay(d, days)) {
            d = d.plusDays(1);
            for (int i = 0; i < 30 && !tradingDay(d, days); i++) d = d.plusDays(1);
        }
        return d.atTime(9, 15).atZone(IST);
    }

    private static boolean tradingDay(java.time.LocalDate d, TradingDays days) {
        return days != null ? days.isTradingDay(d) : d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    String run(StrategyLiveConfig cfg) {
        Evaluation ev = evaluate(cfg.getStrategyId());
        return ev.result == null ? ev.problem : reconcile(cfg, ev.strategy, ev.params, ev.result, ev.today, ev.now);
    }

    /** Runs the backtest engine on today's completed candles (the same for every user trading this strategy). */
    private Evaluation evaluate(Long strategyId) {
        Strategy s = strategies.load(strategyId);
        Instant now = clock.instant();
        LocalDate today = now.atZone(IST).toLocalDate();
        if (!"NIFTY_OPENING_BREAKOUT".equals(s.getType()))
            return new Evaluation(s, null, null, today, now, "#" + s.getId() + ": only NIFTY_OPENING_BREAKOUT can trade live");
        Params params = new Params(new HashMap<>(Charges.withDefault(s.getParameters())));
        String symbol = underlying(params).indexSymbol;   // NIFTY 50 or NIFTY BANK, as the strategy says
        PriceSeries five = CandleMemo.getRange(marketData, symbol, Interval.MINUTE_5,
                today.minusDays(NiftyOpeningBreakoutEngine.warmupDays(params)).atStartOfDay(IST).toInstant(), now);
        five = com.tradeanalysis.strategy.engine.FuturesVolume.attach(marketData, five, params);   // minRvol: futures volume
        PriceSeries one = CandleMemo.getRange(marketData, symbol, Interval.MINUTE_1, today.atStartOfDay(IST).toInstant(), now);
        if (TradingService.entryMinutes(s) != 5) {   // set to 3 after it was switched on: never traded
            String problem = "#" + s.getId() + ": not traded, " + TradingService.THREE_MINUTE_BACKTEST_ONLY;
            if (invalidWarned.add(s.getId() + "|" + today + "|3m")) log.warn("RUNNER_SKIPPED {}", problem);
            return new Evaluation(s, null, null, today, now, problem);
        }
        try {
            NiftyOpeningBreakoutEngine.validateParams(params);
        } catch (IllegalArgumentException e) {   // saved before parameters were checked: skip it, warn once a day
            String problem = "#" + s.getId() + ": not traded, invalid parameters (" + e.getMessage() + "); fix or recreate the strategy";
            if (invalidWarned.add(s.getId() + "|" + today + "|" + e.getMessage())) log.warn("RUNNER_SKIPPED {}", problem);
            return new Evaluation(s, null, null, today, now, problem);
        }
        return new Evaluation(s, params, engine.runLive(five, one, params, s.getId(), now, today), today, now, null);
    }

    static final LocalTime SQUARE_OFF = LocalTime.of(15, 20);
    static final LocalTime SESSION_END = LocalTime.of(15, 30);

    /**
     * Safety net for the 15:20 square-off: from 15:20 IST until the session ends, every live position still open for the
     * day is sold at market with reason EOD_SQUAREOFF, whatever the engine's trade log says. Idempotent: a position
     * already closed is not touched, and a refused sell is handled by the exit retry.
     */
    void squareOffLive(Instant now) {
        LocalTime ist = now.atZone(IST).toLocalTime();
        if (ist.isBefore(SQUARE_OFF)) return;
        if (ist.isAfter(SESSION_END)) {
            if (ist.isBefore(SESSION_END.plusMinutes(1))) sessionEndCheck();   // once, just after the session
            return;
        }
        synchronized (positionLock) {
            LocalDate today;
            List<LivePosition> open;
            try {
                today = LocalDate.now(clock.withZone(IST));
                open = positions.findByTradeDateAndModeAndStatus(today, TradingMode.LIVE, LivePosition.Status.OPEN);
            } catch (RuntimeException e) {
                log.error("SQUARE_OFF_SAFETY_FAILED could not read the open positions: {}", e.getMessage(), e);
                return;
            }
            for (LivePosition p : open) {
                try {
                    TradeOrder entry = p.getEntryOrderId() == null ? null : orderService.sync(orders.findById(p.getEntryOrderId()).orElse(null));
                    boolean entryOpen = entry != null && entry.getStatus() == TradeOrder.Status.OPEN;
                    List<TradeOrder> mine = orders.findByTradeDateAndMode(today, TradingMode.LIVE).stream()
                            .filter(o -> "SELL".equals(o.getTransactionType())
                                    && Objects.equals(o.getStrategyId(), p.getStrategyId()) && Objects.equals(o.getUserId(), p.getUserId())
                                    && p.getTradingsymbol().equals(o.getTradingsymbol())
                                    && o.getCreatedAt() != null && p.getOpenedAt() != null && !o.getCreatedAt().isBefore(p.getOpenedAt()))
                            .toList();
                    if (!entryOpen) {
                        // this position's own sell already placed: never sell it again
                        if (mine.stream().anyMatch(o -> o.getStatus() == TradeOrder.Status.OPEN || o.getStatus() == TradeOrder.Status.COMPLETE)) continue;
                        // a timed-out sell is sold again only when the broker's order book shows it was not placed
                        boolean resend = true;
                        for (TradeOrder u : mine) {
                            if (!unconfirmed(u)) continue;
                            OrderService.BookCheck c = orderService.inBook(u, "SELL");
                            if (c.state() == OrderService.BookState.PLACED) {
                                // the broker has this sell: adopt it, so the position is closed through it and not sold again
                                u.placed(c.brokerOrderId(), "Recovered from the broker order book");
                                u.update(TradeOrder.Status.OPEN, 0, null, "Recovered from the broker order book");
                                orders.save(u);
                                p.closed(u, null, "EOD_SQUAREOFF", null, "Recovered: the square-off sell is at the broker");
                                positions.save(p);
                                alerts.positionClosed(p);
                                try { orderService.sync(u); } catch (RuntimeException e) { log.warn("ADOPTED_SYNC_FAILED {}: {}", p.getId(), e.getMessage()); }
                                resend = false;
                                break;
                            }
                            if (c.state() == OrderService.BookState.UNKNOWN) {
                                squareOffUncertain(p, "a timed-out sell could not be checked against the broker's order book: nothing was sent");
                                resend = false;
                                break;
                            }
                        }
                        if (!resend) continue;
                        // only what the broker really holds is sold
                        int needed = entry != null && entry.getFilledQuantity() > 0 ? entry.getFilledQuantity() : p.getQuantity();
                        String product = entry == null ? "MIS" : entry.getProduct();
                        Integer net;
                        try {
                            net = orderService.brokerNetQuantity(p.getUserId(), p.getTradingsymbol(), product);
                        } catch (RuntimeException e) {
                            net = null;
                        }
                        if (net == null) { squareOffUncertain(p, "the broker's position could not be read: nothing was sold"); continue; }
                        if (net < needed) { squareOffUncertain(p, "the broker shows " + net + " held, not " + needed + ": nothing was sold"); continue; }
                    }
                    // an entry still open at 15:20 is cancelled by exit(); closed only once the broker confirms it is not filled
                    String did = exit(p, null, "EOD_SQUAREOFF", null, "STRATEGY", paramsOf(p.getStrategyId()), true);
                    log.warn("SQUARE_OFF_SAFETY position={} strategy={} user={} {}: {}", p.getId(), p.getStrategyId(), p.getUserId(),
                            p.getTradingsymbol(), did);
                } catch (RuntimeException e) {
                    log.error("SQUARE_OFF_SAFETY_FAILED position={} {}: {}", p.getId(), p.getTradingsymbol(), e.getMessage(), e);
                }
            }
        }
    }

    static final String SQUARE_OFF_UNCERTAIN = "15:20 square-off not confirmed:";
    static final String ENTRY_UNCONFIRMED = "Buy not confirmed:";
    static final String EXIT_WAITING_EOD = "Exit waiting: 15:20 square-off: the entry is still open at the broker; cancel retried each minute";

    /** A square-off that cannot be carried out safely: noted and alerted once; the user checks the broker. */
    private void squareOffUncertain(LivePosition p, String why) {
        if (String.valueOf(p.getMessage()).startsWith(SQUARE_OFF_UNCERTAIN)) return;   // already noted and alerted
        p.note(SQUARE_OFF_UNCERTAIN + " " + why + ". Check the broker.");
        positions.save(p);
        alerts.squareOffUncertain(p, why);
        log.error("SQUARE_OFF_UNCERTAIN position={} strategy={} user={} {}: {}", p.getId(), p.getStrategyId(), p.getUserId(),
                p.getTradingsymbol(), why);
    }

    /** Just after the session: a square-off still waiting at 15:30 is noted and alerted. */
    private void sessionEndCheck() {
        synchronized (positionLock) {
            LocalDate today = LocalDate.now(clock.withZone(IST));
            for (LivePosition p : positions.findByTradeDateAndModeAndStatus(today, TradingMode.LIVE, LivePosition.Status.OPEN))
                if (String.valueOf(p.getMessage()).startsWith(EXIT_WAITING_EOD))
                    squareOffUncertain(p, "still open at 15:30: the broker did not confirm the cancel or the sell");
        }
    }

    /** Rejected without a broker id and not a broker refusal: it may have been placed (a timeout or error). */
    private static boolean unconfirmed(TradeOrder o) {
        return o.getStatus() == TradeOrder.Status.REJECTED && o.getBrokerOrderId() == null
                && !String.valueOf(o.getMessage()).startsWith(OrderService.BROKER_REFUSED);
    }

    /** Makes today's positions follow the engine's trades. */
    String reconcile(StrategyLiveConfig cfg, Strategy s, Params params, NiftyOpeningBreakoutEngine.BreakoutResult r,
                     LocalDate today, Instant now) {
        List<String> did = new ArrayList<>();
        Set<NiftyTradeLog> open = Collections.newSetFromMap(new IdentityHashMap<>());
        open.addAll(r.openTrades());
        List<NiftyTradeLog> todays = new ArrayList<>(r.openTrades());
        r.tradeLogs().stream().filter(t -> today.equals(t.getTradeDate())).forEach(todays::add);
        for (NiftyTradeLog t : todays) {
            Optional<LivePosition> existing = positions.findByStrategyIdAndUserIdAndModeAndEntryCandle(s.getId(), cfg.getUserId(), cfg.getMode(), t.getEntryTimestamp());
            boolean stillOpen = open.contains(t);
            if (existing.isEmpty()) {
                if (!stillOpen) {                                           // engine trade already over before we saw it
                    if (!now.atZone(IST).toLocalTime().isBefore(SQUARE_OFF))
                        log.info("RECONCILE_CLOSED_NO_POSITION strategy={} user={} mode={} trade#{} entry={} exit={} {} at {}: no position (not taken)",
                                s.getId(), cfg.getUserId(), cfg.getMode(), t.getTradeNumber(), t.getEntryTimestamp(), t.getExitReason(),
                                t.getOptionType(), now);
                    continue;
                }
                Instant signalAt = t.getEntryTimestamp().plus(Duration.ofMinutes(5));
                if (now.isAfter(signalAt.plus(maxEntryDelay))) {
                    did.add("skipped stale entry from " + signalAt.atZone(IST).toLocalTime());
                    continue;
                }
                if (controls.get().isKillSwitch()) { did.add("entry blocked: kill switch on"); continue; }
                if (cfg.getMode() == TradingMode.LIVE && !controls.get().isLiveEnabled()) { did.add("entry blocked: live trading is off"); continue; }
                if (cfg.getMode() == TradingMode.LIVE && orderService.accessRefusal(cfg.getUserId()) != null) { did.add("entry blocked: no live access"); continue; }
                // An ended plan: skip quietly rather than record (and alert) a refused paper order every day
                if (cfg.getMode() == TradingMode.PAPER && orderService.paperPlanRefusal(cfg.getUserId()) != null) { did.add("entry blocked: plan has no paper trading"); continue; }
                if (cfg.getMode() == TradingMode.LIVE && orderService.livePlanRefusal(cfg.getUserId()) != null) { did.add("entry skipped quietly: plan does not allow live"); continue; }
                String dayLoss = orderService.entryDayLossRefusal(cfg.getMode(), cfg.getUserId());
                if (dayLoss != null) { did.add("entry blocked: " + dayLoss); continue; }
                String vix = vixRefusal(params, today, now);
                if (vix != null) { did.add("entry blocked: " + vix); continue; }
                String key = s.getId() + "/" + cfg.getUserId() + "/" + cfg.getMode() + "/" + t.getEntryTimestamp();
                if (oneSideBlocked.contains(key)) continue;                 // refused once: not entered late either
                String side = oppositeSideRefusal(cfg, params, t.getOptionType(), today);
                if (side != null) {
                    oneSideBlocked.add(key);
                    did.add("entry blocked: " + side);
                    continue;
                }
                did.add(enter(cfg, s, params, t, today));
            } else if (existing.get().getStatus() == LivePosition.Status.OPEN) {
                LivePosition p = existing.get();
                if (stillOpen && !now.atZone(IST).toLocalTime().isBefore(SQUARE_OFF))
                    log.info("RECONCILE_STILL_OPEN_AFTER_1520 strategy={} user={} mode={} position={} trade#{} engine says open at {}",
                            s.getId(), cfg.getUserId(), cfg.getMode(), existing.get().getId(), t.getTradeNumber(), now);
                // The engine has walked every closed 1-min candle, so its stop applies from the minute now forming.
                boolean moved = p.tightenStop(t.getFinalStopLoss(), now.truncatedTo(ChronoUnit.MINUTES));
                if (stillOpen) {
                    if (moved) positions.save(p);
                } else {   // the closed trade keeps the stop it exited at, not the one it started with
                    // from 15:20 the square-off safety net sells, with its broker checks: the engine's EOD exit never sells here
                    if (cfg.getMode() == TradingMode.LIVE && "EOD_SQUAREOFF".equals(t.getExitReason())
                            && !now.atZone(IST).toLocalTime().isBefore(SQUARE_OFF)) {
                        log.info("RECONCILE_EOD_LEFT_TO_SAFETY_NET strategy={} user={} position={} trade#{}", s.getId(), cfg.getUserId(), p.getId(), t.getTradeNumber());
                        continue;
                    }
                    did.add(exit(p, t.getExitSpotPrice(), t.getExitReason(), estimate(t), "STRATEGY", params));
                }
            }
        }
        return "#" + s.getId() + " " + cfg.getMode() + " user " + cfg.getUserId() + ": " + (did.isEmpty() ? "no change" : String.join("; ", did));
    }

    /** Entries one side at a time refused (strategy/user/mode/entry candle), so they aren't entered late once the other side exits. */
    private final Set<String> oneSideBlocked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile LocalDate oneSideDay;

    /**
     * One side at a time (the user's own setting): why this entry is refused because another of the user's strategies
     * holds the opposite option type on the same index in the same mode, or null when it may enter. Only entries are
     * refused; the open position keeps trading. The runner walks strategies by id, so in the same minute the lower id
     * enters first (portfolio reports order them the same way, see OneSide).
     */
    String oppositeSideRefusal(StrategyLiveConfig cfg, Params params, String optionType, LocalDate today) {
        if (!today.equals(oneSideDay)) { oneSideBlocked.clear(); oneSideDay = today; }
        if (optionType == null) return null;
        boolean opposite = orderService.oneSideAtATime(cfg.getUserId());
        // One position per side: no second CE (PE) on the index while one is held (the user's own setting, the same way).
        boolean same = orderService.onePositionPerSide(cfg.getUserId());
        if (!opposite && !same) return null;
        Underlying index = underlying(params);
        String sameSide = null;
        for (LivePosition p : positions.findByTradeDateAndModeAndStatus(today, cfg.getMode(), LivePosition.Status.OPEN)) {
            if (!Objects.equals(p.getUserId(), cfg.getUserId()) || Objects.equals(p.getStrategyId(), cfg.getStrategyId())) continue;
            if (underlying(paramsOf(p.getStrategyId())) != index) continue;
            boolean held = optionType.equals(p.getOptionType());
            if (!held && opposite)
                return "opposite side open (#" + p.getStrategyId() + " holds a " + p.getOptionType() + "; one side at a time is on)";
            if (held && same && sameSide == null)
                sameSide = "same side open (#" + p.getStrategyId() + " holds a " + p.getOptionType() + "; one position per side is on)";
        }
        return sameSide;
    }

    /** Today's India VIX at the open, once known (the same all day). */
    private final Map<LocalDate, Double> vixOpen = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<LocalDate> vixWarned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * vixMin / vixMax: why the strategy takes no new entry today (India VIX opened outside its range), or null. Only
     * entries are refused: a position already open keeps its stop and exits. While today's VIX isn't available the
     * strategy trades as it would without the filter (logged once a day).
     */
    String vixRefusal(Params params, LocalDate today, Instant now) {
        if (!VixFilter.enabled(params)) return null;
        Double vix = vixOpen.get(today);
        if (vix == null) {
            vix = VixFilter.todayOpen(marketData, today, now);
            if (vix != null) { vixOpen.keySet().removeIf(d -> !d.equals(today)); vixOpen.put(today, vix); }
            else if (vixWarned.add(today))
                log.warn("VIX_FILTER India VIX not available for {}: strategies with vixMin/vixMax trade without the filter until it is", today);
        }
        return VixFilter.refusal(params, vix);
    }

    private String enter(StrategyLiveConfig cfg, Strategy s, Params params, NiftyTradeLog t, LocalDate today) {
        KiteApi.OptionInstrument opt;
        try {
            opt = options.resolve(underlying(params), t.getOptionType(), t.getStrikePrice(), today);
        } catch (RuntimeException e) {
            LivePosition failed = new LivePosition(s.getId(), cfg.getUserId(), today, cfg.getMode(), t.getOptionType(), null, 0,
                    t.getEntryTimestamp(), t.getEntrySpotPrice(), t.getFinalStopLoss());
            failed.failed("Option not found: " + e.getMessage());
            positions.save(failed);
            return "entry failed: " + e.getMessage();
        }
        int qty = params.intOr("lots", 2) * opt.lotSize();
        OrderRequest req = marketable(opt.tradingsymbol(), "BUY", qty, cfg.getProduct(), opt.tickSize(), cfg.getMode());
        LivePosition p = new LivePosition(s.getId(), cfg.getUserId(), today, cfg.getMode(), t.getOptionType(), opt.tradingsymbol(), qty,
                t.getEntryTimestamp(), t.getEntrySpotPrice(), t.getFinalStopLoss());
        if (req == null) {
            p.failed("No option price from Kite for a live order");
            positions.save(p);
            return "entry failed: no option price";
        }
        TradeOrder o = orderService.place(req, cfg.getMode(), "STRATEGY", s.getId(), cfg.getUserId(), false);
        p.entered(o);
        positions.save(p);
        return o.getStatus() == TradeOrder.Status.REJECTED
                ? "entry refused: " + o.getMessage()
                : "BUY " + qty + " " + opt.tradingsymbol() + (o.getAveragePrice() == null ? "" : " @ " + o.getAveragePrice());
    }

    /** Closes a position: cancels an unfilled live entry, otherwise sells what was bought. */
    String exit(LivePosition p, Double exitSpot, String reason, Double estimate, String source, Params params) {
        return exit(p, exitSpot, reason, estimate, source, params, false);
    }

    /** {@code market}: a MARKET sell (the 15:20 square-off), else the marketable LIMIT used for stops. */
    String exit(LivePosition p, Double exitSpot, String reason, Double estimate, String source, Params params, boolean market) {
        TradeOrder entry = p.getEntryOrderId() == null ? null : orders.findById(p.getEntryOrderId()).orElse(null);
        // The minute sync can be up to a minute old: ask the broker now whether the entry filled or was rejected.
        entry = orderService.sync(entry);
        if (entry != null && entry.getStatus() == TradeOrder.Status.OPEN) {
            // Unfilled, or only partly filled: cancel the rest so nothing fills after we sell.
            try {
                entry = orderService.cancelAtBroker(entry.getId());
            } catch (RuntimeException e) {
                log.warn("Cancel entry {} failed: {}", entry.getId(), e.getMessage());
                entry = orderService.sync(orders.findById(entry.getId()).orElse(entry));   // filled meanwhile? then it is sold below
            }
        }
        if (entry != null && entry.getStatus() == TradeOrder.Status.OPEN) {
            // The broker still has the entry open (the cancel did not go through): it may yet fill, so nothing is sold or
            // closed. The exit is marked as waiting and retried on each tick until the broker shows the entry cancelled or filled.
            p.note("EOD_SQUAREOFF".equals(reason) ? EXIT_WAITING_EOD : EXIT_WAITING);
            positions.save(p);
            log.warn("ENTRY_STILL_OPEN position={} {}: not closed, retried", p.getId(), p.getTradingsymbol());
            return PENDING_ENTRY;
        }
        if (entry != null && entry.getStatus() != TradeOrder.Status.COMPLETE && entry.getFilledQuantity() == 0) {
            // Nothing was bought (unfilled and cancelled, or rejected by the broker): selling would open a short.
            String why = entry.getStatus() == TradeOrder.Status.REJECTED
                    ? "Entry was rejected by the broker" + (entry.getMessage() == null ? "" : ": " + entry.getMessage()) + "; nothing to sell"
                    : "Entry was not filled; cancelled";
            p.closed(null, exitSpot, "ENTRY_NOT_FILLED", 0.0, why);
            positions.save(p);
            alerts.positionClosed(p);
            return entry.getStatus() == TradeOrder.Status.REJECTED ? "no sell: entry was rejected by the broker" : "entry cancelled (not filled)";
        }
        int qty = entry != null && entry.getFilledQuantity() > 0 ? entry.getFilledQuantity() : p.getQuantity();
        double tick = options.find(underlying(params), p.getTradingsymbol()).map(KiteApi.OptionInstrument::tickSize).orElse(0.05);
        OrderRequest req = market ? null : marketable(p.getTradingsymbol(), "SELL", qty, entry == null ? "MIS" : entry.getProduct(), tick, p.getMode());
        if (req == null) req = new OrderRequest("NFO", p.getTradingsymbol(), "SELL", qty, entry == null ? "MIS" : entry.getProduct(), "MARKET", null, null);
        TradeOrder o = orderService.place(req, p.getMode(), source, p.getStrategyId(), p.getUserId(), true);
        // Ask the broker for the sell's fill now, so the position's P&L is set at once. Otherwise it waits for the minute
        // sync, and today's loss (the entry check) counts it as zero in the meantime.
        o = orderService.sync(o);
        if (entry != null) p.entryPrice(entry.getAveragePrice());
        String msg = o.getMessage();
        if (PairStop.REASON.equals(reason) && p.getMessage() != null && p.getMessage().startsWith(PAIR_NOTE))   // say why
            msg = p.getMessage() + (msg == null || msg.isBlank() ? "" : " · " + msg);
        p.closed(o, exitSpot, reason, pnl(p, o, estimate, params), msg == null || msg.length() <= 512 ? msg : msg.substring(0, 512));
        positions.save(p);
        if (o.getStatus() != TradeOrder.Status.REJECTED) alerts.positionClosed(p);   // a refused exit leaves the position open: the refusal is alerted instead
        String did = "SELL " + qty + " " + p.getTradingsymbol() + " (" + reason + ")";
        String pair = pairStop(p);
        return pair == null ? did : did + "; " + pair;
    }

    /** How the pair stop's note on the partner starts; the exit keeps it, so the user sees why it was closed. */
    static final String PAIR_NOTE = "Pair stop: ";

    /** "#56 CE gap-up" for messages; just "#56" when the strategy can't be read. */
    private String strategyLabel(Long id) {
        try {
            String name = strategies.load(id).getName();
            return "#" + id + (name == null || name.isBlank() ? "" : " " + name);
        } catch (RuntimeException e) {
            return "#" + id;
        }
    }

    /** Positions whose stop was moved by the pair stop, with the level it was moved to: a touch there is a PAIR_STOP. */
    private final Map<Long, Double> pairLevels = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The pair stop (the user's setting, off when null; PairStop for backtests): when {@code p} was just stopped out at a
     * loss, the user's other open positions in the same option from the same signal minute (another strategy that bought
     * it too) are closed at once (0 points), or get their stop moved to that many index points past p's exit (lower for
     * calls, higher for puts), which the exit watcher then closes as PAIR_STOP. Call under the lock. What it did, or null.
     */
    private String pairStop(LivePosition p) {
        if (!"SL_HIT".equals(p.getExitReason()) || p.getTradingsymbol() == null || p.getEntryCandle() == null) return null;
        boolean call = "CE".equals(p.getOptionType());
        Double spot = p.getExitSpot();
        boolean lost = p.getPnl() != null ? p.getPnl() < 0 : spot != null && (call ? spot < p.getEntrySpot() : spot > p.getEntrySpot());
        if (!lost) return null;
        Integer points;
        try { points = orderService.pairStopPoints(p.getUserId()); }
        catch (RuntimeException e) { log.warn("PAIR_STOP_CHECK_FAILED user={}: {}", p.getUserId(), e.getMessage()); return null; }
        if (points == null || points < 0) return null;
        List<LivePosition> partners = positions.findByTradeDateAndModeAndStatus(p.getTradeDate(), p.getMode(), LivePosition.Status.OPEN).stream()
                .filter(o -> !o.getId().equals(p.getId()) && Objects.equals(o.getUserId(), p.getUserId())
                        && p.getTradingsymbol().equals(o.getTradingsymbol()) && p.getEntryCandle().equals(o.getEntryCandle()))
                .toList();
        List<String> did = new ArrayList<>();
        String by = strategyLabel(p.getStrategyId());
        for (LivePosition o : partners) {
            try {
                String why = PAIR_NOTE + by + " bought the same option on the same minute and was stopped out at a loss";
                if (points == 0 || spot == null) {
                    o.note(why + (spot == null ? "" : " at " + spot));
                    Strategy s = strategies.load(o.getStrategyId());
                    Params params = new Params(new HashMap<>(Charges.withDefault(s.getParameters())));
                    did.add("pair stop #" + o.getStrategyId() + ": " + exit(o, spot, PairStop.REASON, null, PairStop.REASON, params));
                } else {
                    double level = call ? spot - points : spot + points;
                    Instant from = clock.instant().truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(1));
                    if (o.tightenStop(level, from)) {
                        pairLevels.put(o.getId(), level);
                        o.note(why + " at " + spot + "; stop moved " + points + " points further, to " + level);
                        positions.save(o);
                        did.add("pair stop #" + o.getStrategyId() + ": stop moved to " + level);
                    }
                }
            } catch (RuntimeException e) {
                log.error("PAIR_STOP_FAILED position={}: {}", o.getId(), e.getMessage(), e);
                did.add("pair stop #" + o.getStrategyId() + " failed — " + e.getMessage());
            }
        }
        if (!did.isEmpty()) log.info("PAIR_STOP user={} after #{} {}: {}", p.getUserId(), p.getStrategyId(), p.getTradingsymbol(), did);
        return did.isEmpty() ? null : String.join("; ", did);
    }

    /** Real option P&L when both fills have prices, otherwise the engine's estimate. */
    private Double pnl(LivePosition p, TradeOrder exit, Double estimate, Params params) {
        Double in = p.getEntryPrice(), out = exit == null ? null : exit.getAveragePrice();
        if (in == null || out == null) return estimate;
        return (out - in) * (exit.getFilledQuantity() > 0 ? exit.getFilledQuantity() : p.getQuantity())
                - (params == null ? 0 : params.doubleOr("costPerTrade", 0));
    }

    /** The index a strategy trades (NIFTY unless its parameters say BANKNIFTY); NIFTY when there are no parameters. */
    private static Underlying underlying(Params params) {
        return params == null ? Underlying.NIFTY : NiftyOpeningBreakoutEngine.underlyingOf(params);
    }

    private static Double estimate(NiftyTradeLog t) { return t.getEstimatedPnl(); }

    /** Live: LIMIT a little through the last price (3%) so it fills like a market order with a cap; paper: MARKET. */
    private OrderRequest marketable(String symbol, String side, int qty, String product, double tick, TradingMode mode) {
        if (mode == TradingMode.PAPER) return new OrderRequest("NFO", symbol, side, qty, product, "MARKET", null, null);
        Double ltp = stream == null ? null : stream.prices(List.of("NFO:" + symbol)).get("NFO:" + symbol);   // streamed: no Kite call
        if (ltp == null)
            try { ltp = kite.ltp(List.of("NFO:" + symbol)).get("NFO:" + symbol); } catch (RuntimeException e) { ltp = null; }
        if (ltp == null || ltp <= 0) return null;
        double raw = "BUY".equals(side) ? ltp * 1.03 : ltp * 0.97;
        BigDecimal ticks = BigDecimal.valueOf(raw / tick).setScale(0, "BUY".equals(side) ? RoundingMode.CEILING : RoundingMode.FLOOR);
        double price = Math.max(tick, ticks.multiply(BigDecimal.valueOf(tick)).setScale(2, RoundingMode.HALF_UP).doubleValue());
        return new OrderRequest("NFO", symbol, side, qty, product, "LIMIT", price, null);
    }

    /**
     * Live fills and rejections arrive after the order is sent (see OrderService#syncLiveOrders). For today's live
     * positions: fill in entry/exit prices, mark a position FAILED when the broker rejected its entry (so it is never
     * sold), note an exit the broker rejected, and work out the real P&L once both prices are known, whichever came
     * first. Under the position lock, so a stale copy never overwrites a position the exit watcher just closed.
     */
    void refreshLivePrices() {
        synchronized (positionLock) {
            for (LivePosition p : positions.findByTradeDateOrderByOpenedAtDesc(LocalDate.now(clock.withZone(IST)))) {
                if (p.getMode() != TradingMode.LIVE) continue;
                if (p.getStatus() == LivePosition.Status.FAILED && p.getEntryOrderId() != null) {
                    TradeOrder failedEntry = orders.findById(p.getEntryOrderId()).orElse(null);
                    if (failedEntry != null && failedEntry.getStatus() == TradeOrder.Status.REJECTED && failedEntry.getBrokerOrderId() == null
                            && !String.valueOf(failedEntry.getMessage()).startsWith(OrderService.BROKER_REFUSED)) {
                        OrderService.BookCheck c = orderService.inBook(failedEntry, "BUY");
                        if (c.state() == OrderService.BookState.PLACED) {
                            failedEntry.placed(c.brokerOrderId(), "Recovered from the broker order book");
                            failedEntry.update(TradeOrder.Status.OPEN, 0, null, "Recovered from the broker order book");
                            orders.save(failedEntry);
                            p.reopened("Recovered: the broker order book shows this buy");
                            log.warn("ENTRY_RECOVERED position={} strategy={} user={} {}: the buy is at the broker", p.getId(),
                                    p.getStrategyId(), p.getUserId(), p.getTradingsymbol());
                            orderService.sync(failedEntry);
                        } else if (c.state() == OrderService.BookState.UNKNOWN
                                && !String.valueOf(p.getMessage()).startsWith(ENTRY_UNCONFIRMED)) {
                            p.note(ENTRY_UNCONFIRMED + " the buy could not be checked against the broker's book. Check the broker.");
                            positions.save(p);
                            alerts.entryUnconfirmed(p, "a timed-out buy could not be checked against the broker's order book");
                            log.error("ENTRY_UNCONFIRMED position={} {}: the broker's book could not be checked", p.getId(), p.getTradingsymbol());
                        }
                    }
                }
                TradeOrder entry = p.getEntryOrderId() == null ? null : orders.findById(p.getEntryOrderId()).orElse(null);
                if (entry != null && p.getEntryPrice() == null) p.entryPrice(entry.getAveragePrice());
                if (p.getStatus() == LivePosition.Status.OPEN && entry != null && entry.getFilledQuantity() == 0
                        && (entry.getStatus() == TradeOrder.Status.REJECTED || entry.getStatus() == TradeOrder.Status.CANCELLED)) {
                    p.failed("Entry was " + entry.getStatus().name().toLowerCase(Locale.ROOT) + " by the broker"
                            + (entry.getMessage() == null ? "" : ": " + entry.getMessage()));
                    log.warn("POSITION_FAILED id={} strategy={} user={}: {}", p.getId(), p.getStrategyId(), p.getUserId(), p.getMessage());
                }
                TradeOrder exit = p.getStatus() == LivePosition.Status.CLOSED && p.getExitOrderId() != null
                        ? orders.findById(p.getExitOrderId()).orElse(null) : null;
                if (exit != null) {
                    if (p.getExitPrice() == null) p.exitPrice(exit.getAveragePrice());
                    String note = String.valueOf(p.getMessage());
                    if (exit.getStatus() == TradeOrder.Status.REJECTED && !note.startsWith(EXIT_REJECTED) && !note.startsWith(EXIT_GAVE_UP)
                            && !note.startsWith(EXIT_UNCERTAIN)) {
                        p.note(EXIT_REJECTED + (exit.getMessage() == null ? "" : ": " + exit.getMessage()) + ". Check the position at the broker.");
                        log.error("EXIT_REJECTED position={} strategy={} user={} {}: {}", p.getId(), p.getStrategyId(), p.getUserId(),
                                p.getTradingsymbol(), exit.getMessage());
                    }
                    if (p.getEntryPrice() != null && p.getExitPrice() != null) p.pnl(pnl(p, exit, p.getPnl(), paramsOf(p.getStrategyId())));
                }
                positions.save(p);
            }
        }
    }

    static final String EXIT_REJECTED = "Exit order rejected by the broker";
    /** A stop, kill-switch or square-off exit whose entry the broker still shows open: retried each tick. */
    static final String EXIT_WAITING = "Exit waiting: the entry is still open at the broker; cancel retried each minute";
    static final String PENDING_ENTRY = "entry still open at the broker: not closed, retried";
    /** A live exit the broker refused this many times in a row is not retried again: the user is alerted. */
    static final int EXIT_ATTEMPTS = 3;
    static final String EXIT_GAVE_UP = "Exit refused by the broker 3 times: the position is still open at the broker";
    static final String EXIT_UNCERTAIN = "Exit not confirmed by the broker: it may have been placed";

    /**
     * From the minute run: a live position whose exit the broker refused is sold again, while the user still holds the
     * quantity and fewer than {@link #EXIT_ATTEMPTS} sells were refused. After the last refusal the user is alerted once.
     */
    void retryRejectedExits() {
        if (!marketOpen(clock.instant())) return;   // refusals outside the session are not retried (or counted)
        synchronized (positionLock) {
            LocalDate today = LocalDate.now(clock.withZone(IST));
            for (LivePosition p : positions.findByTradeDateOrderByOpenedAtDesc(today)) {
                try {
                    retryRejectedExit(p, today);
                } catch (RuntimeException e) {   // one position's failure must not stop the others this minute
                    log.error("EXIT_RETRY_FAILED position={} {}: {}", p.getId(), p.getTradingsymbol(), e.getMessage(), e);
                }
            }
        }
    }

    private void retryRejectedExit(LivePosition p, LocalDate today) {
        {
            {
                if (p.getMode() == TradingMode.LIVE && p.getStatus() == LivePosition.Status.OPEN && String.valueOf(p.getMessage()).startsWith("Exit waiting:")) {
                    boolean eod = String.valueOf(p.getMessage()).startsWith(EXIT_WAITING_EOD);   // a square-off stays a market sell
                    exit(p, null, eod ? "EOD_SQUAREOFF" : "RETRY_EXIT", null, "STRATEGY", paramsOf(p.getStrategyId()), eod);
                    return;
                }
                if (p.getMode() != TradingMode.LIVE || p.getStatus() != LivePosition.Status.CLOSED || p.getExitOrderId() == null) return;
                TradeOrder last = orders.findById(p.getExitOrderId()).orElse(null);
                if (last == null || last.getStatus() != TradeOrder.Status.REJECTED) return;
                // Not placed (the broker turned it down): safe to send again. Otherwise it may have been placed (a timeout or
                // error): a resend could be a second sell, so the user checks the broker instead.
                boolean notPlaced = last.getBrokerOrderId() != null
                        || String.valueOf(last.getMessage()).startsWith(OrderService.BROKER_REFUSED);
                if (!notPlaced) {
                    // The broker never confirmed this sell (a timeout or error after sending it): it may have been placed.
                    // A resend could be a second sell, so nothing is sent again: the user checks the broker.
                    if (!String.valueOf(p.getMessage()).startsWith(EXIT_UNCERTAIN)) {
                        p.note(EXIT_UNCERTAIN + ". Check the broker before selling again.");
                        positions.save(p);
                        alerts.exitFailed(p, 0);
                        log.error("EXIT_UNCERTAIN position={} strategy={} user={} {}: {}", p.getId(), p.getStrategyId(), p.getUserId(),
                                p.getTradingsymbol(), last.getMessage());
                    }
                    return;
                }
                TradeOrder entry = p.getEntryOrderId() == null ? null : orders.findById(p.getEntryOrderId()).orElse(null);
                String product = entry == null ? "MIS" : entry.getProduct();
                // the refused sell's own quantity: a partly filled entry sold less than the position's requested lots
                if (orderService.heldQuantity(p.getMode(), p.getUserId(), p.getTradingsymbol(), product, null) < last.getQuantity()) return;   // not held: nothing to sell
                // only this position's refusals: sells made since it opened, not an earlier position's on the same contract
                long refused = orders.findByTradeDateAndMode(today, p.getMode()).stream()
                        .filter(o -> "SELL".equals(o.getTransactionType()) && o.getStatus() == TradeOrder.Status.REJECTED)
                        .filter(o -> Objects.equals(o.getStrategyId(), p.getStrategyId()) && Objects.equals(o.getUserId(), p.getUserId()))
                        .filter(o -> p.getTradingsymbol().equals(o.getTradingsymbol()))
                        .filter(o -> o.getCreatedAt() != null && p.getOpenedAt() != null && !o.getCreatedAt().isBefore(p.getOpenedAt()))
                        .count();
                if (refused >= EXIT_ATTEMPTS) {
                    if (!String.valueOf(p.getMessage()).startsWith(EXIT_GAVE_UP)) {
                        p.note(EXIT_GAVE_UP + ". Sell it yourself.");
                        positions.save(p);
                        alerts.exitFailed(p, refused);
                        log.error("EXIT_GAVE_UP position={} strategy={} user={} {} after {} refusals", p.getId(), p.getStrategyId(),
                                p.getUserId(), p.getTradingsymbol(), refused);
                    }
                    return;
                }
                log.warn("EXIT_RETRY position={} strategy={} user={} {}: refusal {} of {}", p.getId(), p.getStrategyId(), p.getUserId(),
                        p.getTradingsymbol(), refused, EXIT_ATTEMPTS);
                exit(p, null, p.getExitReason(), null, "STRATEGY", paramsOf(p.getStrategyId()), "EOD_SQUAREOFF".equals(p.getExitReason()));
            }
        }
    }

    /** A strategy's parameters (for its charges per trade), or null when it can't be loaded. */
    private Params paramsOf(Long strategyId) {
        try {
            Strategy s = strategies.load(strategyId);
            return new Params(new HashMap<>(Charges.withDefault(s.getParameters())));
        } catch (RuntimeException e) {
            return null;
        }
    }
}

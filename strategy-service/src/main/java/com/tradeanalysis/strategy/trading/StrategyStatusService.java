package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.market.Underlying;
import com.tradeanalysis.strategy.engine.MarketDataClient;
import com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine;
import com.tradeanalysis.strategy.model.Strategy;
import com.tradeanalysis.strategy.service.StrategyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * What each of a user's PAPER/LIVE strategies is doing today, for the Trading page: in a trade (with its stop), done
 * (with today's P&L), waiting for a signal (with the levels that would trigger it and how far the index is from them),
 * or not trading today (with the engine's reason). The engine run per strategy is cached for a minute.
 */
@Service
public class StrategyStatusService {

    private static final Logger log = LoggerFactory.getLogger(StrategyStatusService.class);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Duration CACHE = Duration.ofSeconds(60);
    /**
     * Engine reasons that mean "no signal yet" rather than "no trade today" (until the entry window closes); the pullback
     * engine's: the range still forming, no break yet, no pullback turned back yet. A cancelled pullback is final.
     */
    static final Pattern NOT_YET = Pattern.compile("(?i)no (fresh )?breakout|no close beyond|no ema|before the entry cutoff|in the entry window"
            + "|waiting for the opening range|didn't break before|turned back before");

    /** STOPPED: the day's max loss was reached in this mode, so nothing more trades today and no levels are live. */
    public enum State { IN_TRADE, DONE, WAITING, NO_TRADE_TODAY, PROBLEM, STOPPED }
    /**
     * A level that would open a trade, the points still to go, and the stop and target the trade would start with if it
     * opened right at the level (null when the rule doesn't fix one in advance, e.g. a breakout-candle stop without a cap).
     * {@code state}: INSIDE = the baseline is still inside the level and the next candle may start the entry window, so a
     * close through the level buys; BEFORE_WINDOW = inside, but the next candle starts before entryFrom, so a close through
     * it would not buy yet; NOT_ARMED = the baseline is already past the level, so the engine needs a close back inside
     * first; WAITING_REFERENCE = the 09:15 candle hasn't closed; UNKNOWN = entry candles that aren't 5-minute.
     * {@code baselineAt} / {@code baselineClose}: the candle (its start time, the chart's label) and close used as baseline.
     */
    public record Trigger(String side, double level, double distance, Double stop, Double target, String state,
                          String baselineAt, Double baselineClose) {
        public static final String INSIDE = "INSIDE", NOT_ARMED = "NOT_ARMED", BEFORE_WINDOW = "BEFORE_WINDOW",
                WAITING_REFERENCE = "WAITING_REFERENCE", UNKNOWN = "UNKNOWN";
        public Trigger(String side, double level, double distance, Double stop, Double target, String state) { this(side, level, distance, stop, target, state, null, null); }
        public Trigger(String side, double level, double distance) { this(side, level, distance, null, null, null); }
    }
    public record Position(String optionType, String tradingsymbol, double entrySpot, Double stop, Double target, Double entryPrice,
                           int quantity, Instant openedAt) {}
    /**
     * A trade the strategy closed today, for the chart's entry and exit marks and rows: {@code mode} is the trade's own
     * (paper or live, even if the strategy was switched since), {@code exitText} why it sold in words ("Target hit",
     * "Stop hit in profit").
     */
    public record ClosedTrade(String optionType, double entrySpot, Instant openedAt, Double exitSpot, Instant closedAt, Double pnl, String exitReason,
                              TradingMode mode, String exitText,
                              Double entryPremium, Double exitPremium, Double initialStop, Double trailedStop,
                              Double targetPoints, Double trailAfterPoints, Integer trailMinutes) {}
    /**
     * {@code sidesOff}: while waiting, the sides today's side filters rule out and why ("PE off today: …"); {@code closed}:
     * today's closed trades of this strategy in either mode (each tagged with its own), oldest first.
     */
    public record Status(Long strategyId, String name, TradingMode mode, String underlying, State state, String note, Double spot,
                         List<Trigger> triggers, Position position, Double todayPnl, LocalTime entryFrom, LocalTime entryUntil,
                         List<String> sidesOff, List<ClosedTrade> closed) {
        public Status(Long strategyId, String name, TradingMode mode, String underlying, State state, String note, Double spot,
                      List<Trigger> triggers, Position position, Double todayPnl, LocalTime entryFrom, LocalTime entryUntil) {
            this(strategyId, name, mode, underlying, state, note, spot, triggers, position, todayPnl, entryFrom, entryUntil, List.of(), List.of());
        }
        Status withSidesOff(List<String> off) {
            return new Status(strategyId, name, mode, underlying, state, note, spot, triggers, position, todayPnl, entryFrom, entryUntil, off, closed);
        }
        Status withClosed(List<ClosedTrade> c) {
            return new Status(strategyId, name, mode, underlying, state, note, spot, triggers, position, todayPnl, entryFrom, entryUntil, sidesOff, c);
        }
    }
    /** A 5-minute candle of the index, for the Trading page chart. */
    public record Bar(Instant t, double o, double h, double l, double c) {}
    /** The last trading day before today: its open, high, low and close, for the chart's day-level lines. */
    public record PreviousDay(double open, double high, double low, double close) {}
    /**
     * One index's chart for today: its 5-minute candles, last price, yesterday's close and yesterday's levels. For the
     * screen, yesterday's close is NSE's official close (the daily candle) when there is one, and after 15:30
     * {@code spot} is today's official close from Kite ({@code closeOfficial}); the strategies keep reading the
     * 5-minute candles, as their backtests do.
     */
    public record IndexChart(String index, Double spot, Double previousClose, List<Bar> bars, PreviousDay previousDay, boolean closeOfficial) {
        public IndexChart(String index, Double spot, Double previousClose, List<Bar> bars, PreviousDay previousDay) {
            this(index, spot, previousClose, bars, previousDay, false);
        }
    }
    /**
     * The Trading page's live view: the Nifty 50 chart for today (index, spot, previousClose, bars), every PAPER/LIVE
     * strategy's status, and {@code charts}: Nifty 50 first, then each other index the user's strategies trade.
     */
    public record Today(String index, Double spot, Double previousClose, List<Bar> bars, List<Status> strategies, List<IndexChart> charts,
                        PreviousDay previousDay, boolean closeOfficial) {
        public Today(String index, Double spot, Double previousClose, List<Bar> bars, List<Status> strategies, List<IndexChart> charts,
                     PreviousDay previousDay) {
            this(index, spot, previousClose, bars, strategies, charts, previousDay, false);
        }
    }

    /** {@code signals}: when today's engine trades were signalled (their 5-min entry candle's close), oldest first. */
    /** {@code noSideLeft}: today's side filters have ruled out every side the strategy trades, so no entry can come. */
    record Engine(Instant at, Double spot, List<Trigger> triggers, String dayStatus, String dayReason, String problem, List<Instant> signals,
                  List<String> sidesOff, boolean noSideLeft) {
        Engine(Instant at, Double spot, List<Trigger> triggers, String dayStatus, String dayReason, String problem, List<Instant> signals) {
            this(at, spot, triggers, dayStatus, dayReason, problem, signals, List.of(), false);
        }
        Engine(Instant at, Double spot, List<Trigger> triggers, String dayStatus, String dayReason, String problem, List<Instant> signals,
               List<String> sidesOff) {
            this(at, spot, triggers, dayStatus, dayReason, problem, signals, sidesOff, false);
        }
    }

    private final StrategyLiveConfigRepository configs;
    private final LivePositionRepository positions;
    private final StrategyService strategies;
    private final MarketDataClient marketData;
    private final NiftyOpeningBreakoutEngine engine;
    private final Clock clock;
    private final TradingDays tradingDays;
    private final Duration maxEntryDelay;
    final Map<Long, Engine> cache = new ConcurrentHashMap<>();   // package-private for tests

    public StrategyStatusService(StrategyLiveConfigRepository configs, LivePositionRepository positions, StrategyService strategies,
                                 MarketDataClient marketData, NiftyOpeningBreakoutEngine engine, Clock clock, TradingDays tradingDays,
                                 @org.springframework.beans.factory.annotation.Value("${trading.runner.max-entry-delay-minutes:5}") long maxEntryDelayMinutes) {
        this.configs = configs; this.positions = positions; this.strategies = strategies;
        this.marketData = marketData; this.engine = engine; this.clock = clock; this.tradingDays = tradingDays;
        this.maxEntryDelay = Duration.ofMinutes(maxEntryDelayMinutes);   // the runner's: older signals are never entered
    }

    /** Today's 5-minute candles (cached for a minute) of Nifty 50 and each other index the user trades, and their PAPER/LIVE strategies. */
    public Today today(Long userId) {
        Instant now = clock.instant();
        List<Status> mine = forUser(userId);
        String nifty = Underlying.NIFTY.indexSymbol;
        // The indexes of the strategies switched on, then of the user's other strategies; Nifty 50 first when it is one of
        // them, and Nifty 50 alone when the user has none (a Bank Nifty-only user sees Bank Nifty, not Nifty).
        List<String> indexes = new ArrayList<>();
        mine.stream().map(Status::underlying).filter(u -> u != null && !indexes.contains(u)).forEach(indexes::add);
        List<String> own;
        try { own = strategies.indexesOf(userId); } catch (RuntimeException e) { own = List.of(); }
        own.stream().filter(u -> !indexes.contains(u)).forEach(indexes::add);
        if (indexes.isEmpty()) indexes.add(nifty);
        else if (indexes.remove(nifty)) indexes.add(0, nifty);
        List<IndexChart> charts = indexes.stream().map(i -> chart(i, now)).toList();
        IndexChart main = charts.get(0);
        return new Today(main.index(), main.spot(), main.previousClose(), main.bars(), mine, charts, main.previousDay(), main.closeOfficial());
    }

    IndexChart chart(String index, Instant now) {   // package-private for tests
        LocalDate today = now.atZone(IST).toLocalDate();
        List<Bar> bars = List.of();
        Double prevClose = null;
        PreviousDay prevDay = null;
        try {
            var hit = barsCache.get(index);
            if (hit == null || !fresh(hit.at(), now)) {
                PriceSeries five = series(index, Interval.MINUTE_5, today.minusDays(7).atStartOfDay(IST).toInstant(), now);
                List<Candle> done = five.candles().stream().filter(c -> c.timestamp().plus(Duration.ofMinutes(5)).compareTo(now) <= 0)
                        .sorted(Comparator.comparing(Candle::timestamp)).toList();
                Double pc = done.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().isBefore(today))
                        .reduce((a, b) -> b).map(c -> c.close().doubleValue()).orElse(null);
                PreviousDay pd = previousDay(done, today);
                // The screen shows yesterday's official close (NSE's, from the last 30 minutes) where the daily candle has
                // it: the last 5-minute close is the last trade, which can be tens of points away.
                LocalDate prevDate = done.stream().map(c -> c.timestamp().atZone(IST).toLocalDate()).filter(d -> d.isBefore(today))
                        .reduce((a, b) -> b).orElse(null);
                Double official = prevDate == null ? null : dailyClose(index, prevDate, now);
                if (official != null) {
                    pc = official;
                    if (pd != null) pd = new PreviousDay(pd.open(), pd.high(), pd.low(), official);
                }
                List<Bar> todays = done.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(today))
                        .map(c -> new Bar(c.timestamp(), c.open().doubleValue(), c.high().doubleValue(), c.low().doubleValue(), c.close().doubleValue())).toList();
                hit = new Chart(now, pc, todays, pd);
                barsCache.put(index, hit);
            }
            bars = hit.bars(); prevClose = hit.previousClose(); prevDay = hit.previousDay();
        } catch (RuntimeException e) {
            log.warn("STATUS_CHART_FAILED {}: {}", index, e.getMessage());
        }
        Double spot = bars.isEmpty() ? prevClose : Double.valueOf(bars.get(bars.size() - 1).c());   // no unboxing of a null close
        Double close = bars.isEmpty() ? null : officialClose(index, now);
        return close != null ? new IndexChart(index, close, prevClose, bars, prevDay, true) : new IndexChart(index, spot, prevClose, bars, prevDay);
    }

    /** The service's clock, for tests. */
    Instant clockNow() { return clock.instant(); }

    /** NSE closes the cash market at 15:30; from then Kite's last price is the day's official close. */
    static final LocalTime MARKET_CLOSE = LocalTime.of(15, 30);

    private QuoteCache quotes;
    /** Kite prices, when the server has them (not in most tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useQuotes(QuoteCache quotes) { this.quotes = quotes; }

    /** True once today's cash market has closed: 15:30, or a special session's own cash close (e.g. an evening one) if later. */
    static boolean marketClosed(Instant now, java.util.Optional<com.tradeanalysis.common.market.SpecialSessions.Session> special) {
        LocalTime t = now.atZone(IST).toLocalTime();
        if (t.isBefore(MARKET_CLOSE)) return false;
        return special.isEmpty() || !t.isBefore(special.get().tradingTo());
    }

    /** When an index's official close was last missing (Kite not connected, no price): not asked again for a minute. */
    private final Map<String, Instant> closeMissedAt = new ConcurrentHashMap<>();

    /**
     * Today's official close of {@code index} once the market has closed (Kite's last price then), or null: before
     * 15:30, while a special session's cash market (e.g. Muhurat trading) is still open, or within a minute of a miss.
     */
    public Double officialClose(String index, Instant now) {
        if (quotes == null || !marketClosed(now, com.tradeanalysis.common.market.SpecialSessions.on(now.atZone(IST).toLocalDate()))) return null;
        Instant missed = closeMissedAt.get(index);
        if (missed != null && Duration.between(missed, now).compareTo(Duration.ofMinutes(1)) < 0) return null;
        String symbol = "NSE:" + index;
        try {
            Double close = quotes.get(List.of(symbol)).prices().get(symbol);
            if (close != null) { closeMissedAt.remove(index); return close; }
            log.info("STATUS_OFFICIAL_CLOSE_MISSING {}: no Kite price; the chart shows the last 5-minute close", index);
        } catch (RuntimeException e) {
            log.warn("STATUS_OFFICIAL_CLOSE_FAILED {}: {}; the chart shows the last 5-minute close", index, e.getMessage());
        }
        closeMissedAt.put(index, now);
        return null;
    }

    /** The daily candle's close of {@code index} on {@code day} (NSE's official close), or null when there is none. */
    private Double dailyClose(String index, LocalDate day, Instant now) {
        try {
            PriceSeries daily = series(index, Interval.DAY_1, day.minusDays(7).atStartOfDay(IST).toInstant(), now);
            return daily.candles().stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(day))
                    .reduce((a, b) -> b).map(c -> c.close().doubleValue()).orElse(null);
        } catch (RuntimeException e) {
            log.warn("STATUS_DAILY_CLOSE_FAILED {}: {}; yesterday's close is the last 5-minute close", index, e.getMessage());
            return null;
        }
    }

    /**
     * Today's closed 1-minute candles of an index ("NIFTY 50" or "NIFTY BANK"), for the chart's other timeframes (the
     * page builds 2, 3, 10, 15 and 60-minute candles from them). Cached until just after the next 1-minute close; a
     * failed fetch is not cached and gives no candles.
     */
    public List<Bar> minuteBars(String index) {
        String symbol = indexSymbol(index);
        Instant now = clock.instant();
        MinuteBars hit = minuteCache.get(symbol);
        if (hit != null && freshMinute(hit.at(), now)) return hit.bars();
        LocalDate today = now.atZone(IST).toLocalDate();
        try {
            PriceSeries one = marketData.getRange(symbol, Interval.MINUTE_1, today.atStartOfDay(IST).toInstant(), now);
            List<Bar> bars = closedToday(one.candles(), today, now, Duration.ofMinutes(1));
            minuteCache.put(symbol, new MinuteBars(now, bars));
            return bars;
        } catch (RuntimeException e) {
            log.warn("STATUS_MINUTE_BARS_FAILED {}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    /** The index's candle symbol for a name the page sends; IllegalArgumentException for any other. */
    static String indexSymbol(String index) {
        String n = index == null ? "" : index.trim();
        return Arrays.stream(Underlying.values()).map(u -> u.indexSymbol).filter(n::equalsIgnoreCase).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown index: " + n + " (NIFTY 50 or NIFTY BANK)"));
    }

    /** Today's candles of {@code length} that have closed by {@code now}, oldest first. */
    static List<Bar> closedToday(List<Candle> candles, LocalDate today, Instant now, Duration length) {
        return candles.stream().filter(c -> c.timestamp().plus(length).compareTo(now) <= 0)
                .filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(today))
                .sorted(Comparator.comparing(Candle::timestamp))
                .map(c -> new Bar(c.timestamp(), c.open().doubleValue(), c.high().doubleValue(), c.low().doubleValue(), c.close().doubleValue()))
                .toList();
    }

    /** {@link #fresh} for 1-minute candles: never past a 1-minute close (plus the same few seconds' grace). */
    static boolean freshMinute(Instant at, Instant now) {
        long close = 60, grace = 5;
        return Duration.between(at, now).compareTo(CACHE) < 0
                && Math.floorDiv(at.getEpochSecond() - grace, close) == Math.floorDiv(now.getEpochSecond() - grace, close);
    }

    private record MinuteBars(Instant at, List<Bar> bars) {}
    private final Map<String, MinuteBars> minuteCache = new ConcurrentHashMap<>();

    /** The open, high, low and close of the latest day before {@code today} among the candles (oldest first); null if none. */
    static PreviousDay previousDay(List<Candle> candles, LocalDate today) {
        LocalDate day = candles.stream().map(c -> c.timestamp().atZone(IST).toLocalDate()).filter(d -> d.isBefore(today))
                .reduce((a, b) -> b).orElse(null);
        if (day == null) return null;
        List<Candle> of = candles.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(day)).toList();
        return new PreviousDay(of.get(0).open().doubleValue(),
                of.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow(),
                of.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow(),
                of.get(of.size() - 1).close().doubleValue());
    }

    /**
     * A cached result is good for a minute, but never past a 5-minute candle close (plus a few seconds for the candle to
     * reach market data), so a new candle and any signal on it show right away. IST is UTC+5:30, so closes fall on whole
     * 5 minutes of epoch time.
     */
    static boolean fresh(Instant at, Instant now) {
        long close = 300, grace = 5;
        return Duration.between(at, now).compareTo(CACHE) < 0
                && Math.floorDiv(at.getEpochSecond() - grace, close) == Math.floorDiv(now.getEpochSecond() - grace, close);
    }

    private record Chart(Instant at, Double previousClose, List<Bar> bars, PreviousDay previousDay) {}

    /**
     * Candles of one index, shared by every strategy (and the chart) on that index for as long as {@link #fresh} allows:
     * the page used to fetch the same Nifty / Bank Nifty candles once per strategy, ~40 calls in a row on each load.
     */
    private record Series(Instant at, PriceSeries data) {}
    private final Map<String, Series> seriesCache = new ConcurrentHashMap<>();

    private PriceSeries series(String index, Interval interval, Instant from, Instant now) {
        String key = index + "|" + interval + "|" + from;
        Series hit = seriesCache.get(key);
        if (hit != null && fresh(hit.at(), now)) return hit.data();
        synchronized (key.intern()) {   // two strategies (or users) asking at once fetch it once
            hit = seriesCache.get(key);
            if (hit != null && fresh(hit.at(), now)) return hit.data();
            PriceSeries data = marketData.getRange(index, interval, from, now);
            seriesCache.put(key, new Series(now, data));
            seriesCache.entrySet().removeIf(e -> !fresh(e.getValue().at(), now));   // yesterday's keys don't pile up
            return data;
        }
    }
    private final Map<String, Chart> barsCache = new ConcurrentHashMap<>();

    /** Whether the day's max loss closed one of these (one user's, today's) positions in this mode. */
    static boolean maxDayLossHit(List<LivePosition> todays, TradingMode mode) {
        return todays.stream().anyMatch(x -> x.getMode() == mode && x.getStatus() == LivePosition.Status.CLOSED
                && "MAX_DAY_LOSS".equals(x.getExitReason()));
    }

    /** The user's strategies set to PAPER or LIVE, live ones first. */
    public List<Status> forUser(Long userId) {
        Instant now = clock.instant();
        LocalDate today = now.atZone(IST).toLocalDate();
        List<LivePosition> todays = positions.findByTradeDateAndUserIdOrderByOpenedAtDesc(today, userId);
        List<Status> out = new ArrayList<>();
        // the day's max loss, per mode: once it closed one of this user's positions in a mode, that mode is stopped for the day
        for (StrategyLiveConfig cfg : configs.findByUserId(userId)) {
            if (cfg.getMode() == TradingMode.OFF) continue;
            Strategy s;
            try { s = strategies.load(cfg.getStrategyId()); } catch (RuntimeException e) { continue; }   // deleted
            List<LivePosition> its = todays.stream()
                    .filter(p -> p.getStrategyId().equals(s.getId()) && p.getMode() == cfg.getMode()).toList();
            // Closed trades in either mode: a paper trade closed before a switch to live still shows (tagged with its mode).
            List<LivePosition> allOfIt = todays.stream().filter(p -> p.getStrategyId().equals(s.getId())).toList();
            boolean dayLossHit = maxDayLossHit(todays, cfg.getMode());
            out.add(status(s, cfg.getMode(), its, now, cfg.getUpdatedAt(), dayLossHit).withClosed(closedTrades(allOfIt, s.getParameters())));
        }
        out.sort(Comparator.comparing((Status x) -> x.mode() != TradingMode.LIVE).thenComparing(Status::name));
        return out;
    }

    Status status(Strategy s, TradingMode mode, List<LivePosition> mine, Instant now, Instant switchedOnAt) {
        return status(s, mode, mine, now, switchedOnAt, false);
    }

    Status status(Strategy s, TradingMode mode, List<LivePosition> mine, Instant now, Instant switchedOnAt, boolean dayLossHit) {
        Params p = new Params(new HashMap<String, Object>(s.getParameters() == null ? Map.of() : s.getParameters()));
        LocalTime from = time(p, "entryFrom", LocalTime.of(9, 20)), until = time(p, "entryUntil", LocalTime.of(14, 0));
        String u = Underlying.of(p.stringOr("underlying", "")).indexSymbol;
        double tp = p.doubleOr("targetPoints", 0);
        Engine e = engine(s, p, now);
        Optional<LivePosition> open = mine.stream().filter(x -> x.getStatus() == LivePosition.Status.OPEN).findFirst();
        if (open.isPresent()) {
            LivePosition x = open.get();
            return new Status(s.getId(), s.getName(), mode, u, State.IN_TRADE, "In " + x.getOptionType() + " from spot "
                    + Math.round(x.getEntrySpot()) + (x.getCurrentStop() == null ? "" : " · stop " + Math.round(x.getCurrentStop())),
                    e.spot(), List.of(), new Position(x.getOptionType(), x.getTradingsymbol(), x.getEntrySpot(), x.getCurrentStop(),
                    tp > 0 ? x.getEntrySpot() + ("CE".equals(x.getOptionType()) ? tp : -tp) : null,
                    x.getEntryPrice(), x.getQuantity(), x.getOpenedAt()), pnl(mine), from, until);
        }
        // A position the broker refused (entry rejected: FAILED) also ends the strategy's day.
        List<LivePosition> closed = mine.stream()
                .filter(x -> x.getStatus() == LivePosition.Status.CLOSED || x.getStatus() == LivePosition.Status.FAILED).toList();
        if (!closed.isEmpty()) {
            return new Status(s.getId(), s.getName(), mode, u, State.DONE, doneNote(closed.get(0)),
                    e.spot(), List.of(), null, pnl(mine), from, until);
        }
        // The day's max loss was reached in this mode: nothing more trades today, and no level is live
        if (dayLossHit)
            return new Status(s.getId(), s.getName(), mode, u, State.STOPPED, "Max day loss reached: stopped for the day",
                    e.spot(), List.of(), null, pnl(mine), from, until);
        if (e.problem() != null)
            return new Status(s.getId(), s.getName(), mode, u, State.PROBLEM, e.problem(), e.spot(), List.of(), null, null, from, until);
        // The engine already traded today's signal(s) but this user has no position: the signal came before the
        // strategy was switched on (the runner never enters an old signal), so the day is over for it.
        String missed = missedSignals(e.signals(), maxTradesPerDay(p), maxEntryDelay, now, switchedOnAt);
        if (missed != null)
            return new Status(s.getId(), s.getName(), mode, u, State.NO_TRADE_TODAY, missed, e.spot(), List.of(), null, null, from, until);
        LocalTime t = now.atZone(IST).toLocalTime();
        boolean windowOpen = t.isBefore(until);
        String reason = e.dayReason();
        boolean notYet = e.dayStatus() == null || ("NO_TRADE".equals(e.dayStatus()) && reason != null && NOT_YET.matcher(reason).find());
        if ("SKIPPED".equals(e.dayStatus()) || ("NO_TRADE".equals(e.dayStatus()) && !notYet) || !windowOpen)
            return new Status(s.getId(), s.getName(), mode, u, State.NO_TRADE_TODAY,
                    !windowOpen && notYet ? closedNote(until, e.triggers()) : "No trade today: " + reason, e.spot(), List.of(), null, null, from, until);
        if (e.noSideLeft() && !e.sidesOff().isEmpty())   // e.g. a gap that filled took the only side the filters had left
            return new Status(s.getId(), s.getName(), mode, u, State.NO_TRADE_TODAY, noSideNote(e.sidesOff()),
                    e.spot(), List.of(), null, null, from, until);
        String note = e.triggers().isEmpty()
                ? ("EMA_CROSS".equalsIgnoreCase(p.stringOr("referenceMode", "")) ? ("RETEST_BREAKOUT".equalsIgnoreCase(p.stringOr("entryMode", "")) ? "Waiting for a retest and breakout from " + from : "Waiting for an EMA cross from " + from)
                   : "SMA_CROSS".equalsIgnoreCase(p.stringOr("referenceMode", "")) ? "Waiting for an SMA cross from " + from
                   : "CUP_HANDLE".equalsIgnoreCase(p.stringOr("referenceMode", "")) ? "Waiting for a cup and handle"
                   : "PULLBACK".equalsIgnoreCase(p.stringOr("referenceMode", "")) ? "Waiting for the first move out of the opening range, then a pullback"
                   : e.dayStatus() == null ? "Waiting for the opening candles" : "Waiting for a signal")
                : "Waiting for a signal";
        return new Status(s.getId(), s.getName(), mode, u, State.WAITING, note, e.spot(), e.triggers(), null, null, from, until)
                .withSidesOff(e.sidesOff());
    }

    /**
     * skipIfGapFilled rules a side out during the day, once the gap in its direction has filled: the engine then refuses
     * every breakout on that side, so its buy line goes too (the day's other side filters are kept).
     */
    static NiftyOpeningBreakoutEngine.DaySides withGapFilled(NiftyOpeningBreakoutEngine.DaySides sides, Params p, List<Candle> bars, LocalDate today) {
        return withGapFilled(sides, p, bars, List.of(), today);
    }

    /**
     * As above, with today's completed 1-minute candles ({@code minutes}) when there are any: the fill is then seen within
     * the minute, as the engine sees it with 3-minute entries, rather than at the next 5-minute close.
     */
    static NiftyOpeningBreakoutEngine.DaySides withGapFilled(NiftyOpeningBreakoutEngine.DaySides sides, Params p, List<Candle> bars,
                                                             List<Candle> minutes, LocalDate today) {
        var guard = com.tradeanalysis.strategy.engine.EntryGuard.from(p);
        List<Candle> fives = bars.stream().filter(c -> today.equals(c.timestamp().atZone(IST).toLocalDate())).toList();
        List<Candle> ones = minutes.stream().filter(c -> today.equals(c.timestamp().atZone(IST).toLocalDate()))
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        Double prevClose = bars.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().isBefore(today))
                .reduce((a, b) -> b).map(c -> c.close().doubleValue()).orElse(null);
        // The 09:15 open sets the gap's direction: from the 5-minute candles, else the first 1-minute one. A fill counts
        // when either feed shows it (the 1-minute one is quicker; the 5-minute one covers a lagging minute feed).
        // Without the day's first candle (5-minute, or the 09:15 one-minute one) the gap's direction isn't known yet.
        if (fives.isEmpty() && (ones.isEmpty() || !ones.get(0).timestamp().atZone(IST).toLocalTime().equals(java.time.LocalTime.of(9, 15))))
            return sides;
        double open = (fives.isEmpty() ? ones : fives).get(0).open().doubleValue();
        java.util.function.Function<Boolean, String> gone = call -> {
            String w = guard.gapFilledOff(fives, call, prevClose, open);
            return w != null ? w : guard.gapFilledOff(ones, call, prevClose, open);
        };
        String ceGone = gone.apply(true), peGone = gone.apply(false);
        if (ceGone == null && peGone == null) return sides;
        boolean ce = sides == null ? trades(p, true) : sides.ce(), pe = sides == null ? trades(p, false) : sides.pe();
        String ceOff = sides == null ? null : sides.ceOff(), peOff = sides == null ? null : sides.peOff();
        if (ce && ceGone != null) { ce = false; ceOff = ceGone; }
        if (pe && peGone != null) { pe = false; peOff = peGone; }
        return new NiftyOpeningBreakoutEngine.DaySides(today, ce, pe, ceOff, peOff);
    }

    /** Whether the strategy trades this side at all (directions; an empty one is PE for the previous-day mode, else both). */
    static boolean trades(Params p, boolean call) {
        String dirs = p.stringOr("directions", "").trim().toUpperCase(Locale.ROOT);
        if (dirs.isEmpty()) dirs = "PREVIOUS_DAY".equalsIgnoreCase(p.stringOr("referenceMode", "").trim()) ? "PE" : "BOTH";
        return call ? !dirs.equals("PE") : !dirs.equals("CE");
    }

    private Engine engine(Strategy s, Params p, Instant now) {
        Engine hit = cache.get(s.getId());
        if (hit != null && fresh(hit.at(), now)) return hit;
        Engine fresh;
        try {
            LocalDate today = now.atZone(IST).toLocalDate();
            NiftyOpeningBreakoutEngine.validateParams(p);
            Underlying u = Underlying.of(p.stringOr("underlying", ""));
            PriceSeries five = com.tradeanalysis.strategy.engine.FuturesVolume.attach(marketData, series(u.indexSymbol, Interval.MINUTE_5,
                    today.minusDays(Math.max(7, NiftyOpeningBreakoutEngine.warmupDays(p))).atStartOfDay(IST).toInstant(), now), p);   // minRvol: futures volume
            PriceSeries one = series(u.indexSymbol, Interval.MINUTE_1, today.atStartOfDay(IST).toInstant(), now);
            NiftyOpeningBreakoutEngine.BreakoutResult r = engine.runLive(five, one, p, s.getId(), now, today);
            var day = r.days().stream().filter(d -> today.equals(d.date())).findFirst().orElse(null);
            var sides = NiftyOpeningBreakoutEngine.DaySides.of(r.sides(), today);   // the engine's side filters today
            List<Candle> bars = five.candles().stream().filter(c -> c.timestamp().plus(Duration.ofMinutes(5)).compareTo(now) <= 0)
                    .sorted(Comparator.comparing(Candle::timestamp)).toList();
            Double spot = bars.isEmpty() ? null : bars.get(bars.size() - 1).close().doubleValue();
            List<Candle> minutes = one.candles().stream().filter(c -> c.timestamp().plus(Duration.ofMinutes(1)).compareTo(now) <= 0).toList();
            sides = withGapFilled(sides, p, bars, minutes, today);
            boolean noSideLeft = noSideLeft(p, sides);
            List<Instant> signals = java.util.stream.Stream.concat(r.tradeLogs().stream(), r.openTrades().stream())
                    .filter(tl -> today.equals(tl.getTradeDate()) && tl.getEntryTimestamp() != null)
                    .map(tl -> tl.getEntryTimestamp().plus(Duration.ofMinutes(5))).distinct().sorted().toList();
            // vixMin / vixMax: the runner takes no new entry today when India VIX opened outside the range.
            String vixWhy = com.tradeanalysis.strategy.engine.VixFilter.enabled(p)
                    ? com.tradeanalysis.strategy.engine.VixFilter.refusal(p, com.tradeanalysis.strategy.engine.VixFilter.todayOpen(marketData, today, now))
                    : null;
            fresh = vixWhy != null
                    ? new Engine(now, spot, List.of(), "SKIPPED", vixWhy, null, List.of())
                    : new Engine(now, spot, triggers(p, bars, today, spot, sides), day == null ? null : day.status(), day == null ? null : day.reason(), null, signals,
                            sidesOff(sides), noSideLeft);
        } catch (IllegalArgumentException ex) {
            fresh = new Engine(now, null, List.of(), null, null, "Invalid parameters: " + ex.getMessage(), List.of());
        } catch (RuntimeException ex) {
            log.warn("STATUS_FAILED strategy={}: {}", s.getId(), ex.getMessage());
            fresh = new Engine(now, null, List.of(), null, null, dataProblem(now, tradingDays), List.of());
        }
        cache.put(s.getId(), fresh);
        return fresh;
    }

    /**
     * What a strategy shows when today's candles couldn't be fetched: before 09:15, after 15:30, on weekends and holidays
     * there are simply none yet, so "Market closed"; while NSE is trading it is a real problem worth seeing.
     */
    static String dataProblem(Instant now, TradingDays days) {
        return LiveStrategyRunner.exchangeOpen(now, days) ? "Market data unavailable right now" : "Market closed";
    }

    private static String hhmm(Instant i) {
        java.time.LocalTime t = i.atZone(IST).toLocalTime();
        return String.format("%02d:%02d", t.getHour(), t.getMinute());
    }

    /** Trades a day: one for the fixed-stop modes (previous day, CPR, gap fill, EMA cross), maxTradesPerDay (2) for the opening range. */
    static int maxTradesPerDay(Params p) {
        return p.stringOr("referenceMode", "").isBlank() ? Math.max(1, p.intOr("maxTradesPerDay", 2)) : 1;
    }

    /**
     * Why a strategy with no position today won't trade any more today, or null: the engine has already used all of
     * today's trades on signals too old for the runner to enter (it enters only within {@code maxEntryDelay} of a
     * signal): usually they came before the strategy was switched on ({@code switchedOnAt}, its mode's last change).
     */
    static String missedSignals(List<Instant> signals, int maxTrades, Duration maxEntryDelay, Instant now, Instant switchedOnAt) {
        if (signals == null || signals.isEmpty() || signals.size() < maxTrades) return null;
        if (!now.isAfter(signals.get(signals.size() - 1).plus(maxEntryDelay))) return null;   // the runner can still take it
        String at = signals.stream().map(StrategyStatusService::hhmm).collect(java.util.stream.Collectors.joining(", "));
        return (signals.size() == 1 ? "Today’s signal came at " + at : "Today’s " + signals.size() + " signals came at " + at)
                + (switchedOnAt != null && switchedOnAt.isAfter(signals.get(signals.size() - 1))
                        ? ", before this strategy was switched on at " + hhmm(switchedOnAt) + ". "
                        : ", and no order went out for it then. ")
                + (maxTrades == 1 ? "It takes one trade a day" : "It takes up to " + maxTrades + " trades a day")
                + ", so it trades again on the next trading day.";
    }

    /**
     * The card when no side is left: "No trade today. CE: <why>. PE: <why>." — the side notes without their
     * "CE off today:" lead-in or the gap fill's "so no CE for the rest of the day" tail, which the opening already says.
     */
    static String noSideNote(List<String> sidesOff) {
        StringBuilder out = new StringBuilder("No trade today.");
        for (String line : sidesOff) {
            String side = line.startsWith("CE") ? "CE" : "PE";
            String why = line.replaceFirst("^(CE|PE) off today: ", "").replaceFirst(", so no (CE|PE) for the rest of the day$", "");
            out.append(' ').append(side).append(": ").append(why).append(why.endsWith(".") ? "" : ".");
        }
        return out.toString();
    }

    /** Whether today's side filters have ruled out every side the strategy trades (null sides = none ruled out). */
    static boolean noSideLeft(Params p, NiftyOpeningBreakoutEngine.DaySides sides) {
        return sides != null && !(trades(p, true) && sides.ce()) && !(trades(p, false) && sides.pe());
    }

    /** "PE off today: yesterday didn't close red (PE needs a red day)", one per side the engine's filters ruled out. */
    static List<String> sidesOff(NiftyOpeningBreakoutEngine.DaySides sides) {
        if (sides == null) return List.of();
        List<String> out = new ArrayList<>();
        if (!sides.ce() && sides.ceOff() != null) out.add("CE off today: " + sides.ceOff());
        if (!sides.pe() && sides.peOff() != null) out.add("PE off today: " + sides.peOff());
        return out;
    }

    /** Today's closed trades among {@code mine} (not the refused ones), oldest first. */
    static List<ClosedTrade> closedTrades(List<LivePosition> mine) {
        return closedTrades(mine, Map.of());
    }

    /** The strategy's parameters give the target (index points) and the trail rule: they are the same for every trade of it. */
    static List<ClosedTrade> closedTrades(List<LivePosition> mine, Map<String, String> params) {
        // "0" means no target / no trail in the strategy's words, so it is absent here
        Double target = positive(number(params, "targetPoints")), trailAfter = positive(number(params, "trailAfterPoints"));
        Double trailMin = number(params, "trailMinutes");
        return mine.stream().filter(x -> x.getStatus() == LivePosition.Status.CLOSED && x.getClosedAt() != null)
                .sorted(Comparator.comparing(LivePosition::getEntryCandle).thenComparing(LivePosition::getOpenedAt))
                .map(x -> new ClosedTrade(x.getOptionType(), x.getEntrySpot(), x.getOpenedAt(), x.getExitSpot(), x.getClosedAt(), x.getPnl(),
                        x.getExitReason(), x.getMode(), readable(x),
                        x.getEntryPrice(), x.getExitPrice(), x.getInitialStop(), x.getCurrentStop(),
                        target, trailAfter, trailMin == null ? null : (int) Math.round(trailMin)))
                .toList();
    }

    private static Double positive(Double v) { return v == null || v <= 0 ? null : v; }

    private static Double number(Map<String, String> params, String key) {
        if (params == null || params.get(key) == null) return null;
        try { return Double.valueOf(params.get(key).trim()); } catch (NumberFormatException e) { return null; }
    }

    /**
     * The index levels that would open a trade today, for the modes with fixed levels: previous-day range (CE above
     * yesterday's high, PE below its low), CPR (R1 / S1) and the opening range (reference candles' high / low, once
     * complete), less any side the engine's side filters rule out today. Distance is the points the index still has
     * to move (CE: level − spot; PE: spot − level).
     */
    static List<Trigger> triggers(Params p, List<Candle> bars, LocalDate today, Double spot) {
        return triggers(p, bars, today, spot, null);
    }

    /** {@code sides}: the engine's side filters today (null = none ruled a side out). */
    static List<Trigger> triggers(Params p, List<Candle> bars, LocalDate today, Double spot, NiftyOpeningBreakoutEngine.DaySides sides) {
        String mode = p.stringOr("referenceMode", "").trim().toUpperCase(Locale.ROOT);
        boolean ce = trades(p, true), pe = trades(p, false);   // an empty directions is PE-only for the previous-day mode
        LocalDate prevDay = bars.stream().map(c -> c.timestamp().atZone(IST).toLocalDate()).filter(d -> d.isBefore(today))
                .max(Comparator.naturalOrder()).orElse(null);
        List<Candle> prev = prevDay == null ? List.of() : bars.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(prevDay)).toList();
        Double up = null, down = null;
        if (mode.equals("PREVIOUS_DAY") || mode.equals("CPR")) {
            if (prev.isEmpty()) return List.of();
            double h = prev.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double l = prev.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
            double cl = prev.get(prev.size() - 1).close().doubleValue();
            if (mode.equals("PREVIOUS_DAY")) { up = h; down = l; }
            else { double piv = (h + l + cl) / 3; up = 2 * piv - l; down = 2 * piv - h; }
        } else if (mode.isEmpty()) {   // opening range
            LocalTime ref = time(p, "referenceTime", LocalTime.of(9, 15));
            int minutes = p.intOr("referenceMinutes", 5);
            LocalTime end = ref.plusMinutes(minutes);
            List<Candle> range = bars.stream().filter(c -> {
                var z = c.timestamp().atZone(IST);
                return z.toLocalDate().equals(today) && !z.toLocalTime().isBefore(ref) && z.toLocalTime().isBefore(end);
            }).toList();
            if (range.size() * 5 < minutes) return List.of();   // still forming
            up = range.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            down = range.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
        } else return List.of();   // EMA cross, gap fill: no fixed level
        // The engine's side filters (previous candle's colour, range sweep, trend, gap direction, previous close / body):
        // no line for a side it won't take today.
        if (sides != null) { ce &= sides.ce(); pe &= sides.pe(); }
        double s = spot == null ? Double.NaN : spot;
        Double pivot = null;
        if (mode.equals("CPR")) {
            double h = prev.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double l = prev.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
            pivot = (h + l + prev.get(prev.size() - 1).close().doubleValue()) / 3;
        }
        List<Trigger> out = new ArrayList<>();
        // breakBufferPoints (previous day): the entry close must clear yesterday's high / low by this much; the stop stays put.
        double buf = mode.equals("PREVIOUS_DAY") ? Math.max(0, p.doubleOr("breakBufferPoints", 0)) : 0;
        Baseline base = baseline(p, mode, bars, today);   // the engine's fresh-cross baseline (null: 09:15 not closed yet)
        double upLevel = up + buf, downLevel = down - buf;
        // The engines refuse a close on a candle that starts before entryFrom: the next candle starts 5 minutes after the last one.
        Instant lastStart = bars.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(today))
                .map(Candle::timestamp).max(Comparator.naturalOrder()).orElse(null);
        boolean beforeWindow = lastStart != null
                && lastStart.plus(Duration.ofMinutes(5)).atZone(IST).toLocalTime().isBefore(time(p, "entryFrom", LocalTime.of(9, 20)));
        if (ce) out.add(trigger(p, mode, true, upLevel, down, pivot, upLevel - s, stateFor(p, base, true, upLevel, beforeWindow), base));
        if (pe) out.add(trigger(p, mode, false, downLevel, up, pivot, s - downLevel, stateFor(p, base, false, downLevel, beforeWindow), base));
        return out;
    }

    /** The close the engines' fresh-cross check starts from: the 5-min candle that starts at {@code startedAt} (the chart's label) and its close. */
    record Baseline(Instant startedAt, double close) {}

    /**
     * The reference candle's close, then each closed 5-min candle after it (the engines walk the same candles). The
     * opening range uses its referenceTime and referenceMinutes; previous day and CPR always use the 09:15 candle.
     * Null when the reference candle isn't closed yet.
     */
    static Baseline baseline(Params p, String mode, List<Candle> bars, LocalDate today) {
        boolean openingRange = mode.isEmpty();
        LocalTime ref = openingRange ? time(p, "referenceTime", LocalTime.of(9, 15)) : LocalTime.of(9, 15);
        LocalTime end = ref.plusMinutes(openingRange ? p.intOr("referenceMinutes", 5) : 5);
        List<Candle> day = bars.stream().filter(c -> c.timestamp().atZone(IST).toLocalDate().equals(today))
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        Candle refCandle = null;
        for (Candle c : day) {
            LocalTime t = c.timestamp().atZone(IST).toLocalTime();
            if (!t.isBefore(ref) && t.isBefore(end)) refCandle = c;
        }
        if (refCandle == null) return null;
        Instant startedAt = refCandle.timestamp();
        double close = refCandle.close().doubleValue();
        for (Candle c : day) if (c.timestamp().isAfter(refCandle.timestamp())) { startedAt = c.timestamp(); close = c.close().doubleValue(); }
        return new Baseline(startedAt, close);
    }

    /** "Entry window closed at 14:00." plus, when a level never armed today, why: "Not armed today: the 09:15 candle closed at 25,500, below 25,533." */
    static String closedNote(LocalTime until, List<Trigger> triggers) {
        String closed = "Entry window closed at " + until;
        Trigger t = triggers.stream().filter(x -> Trigger.NOT_ARMED.equals(x.state()) && x.baselineAt() != null && x.baselineClose() != null)
                .findFirst().orElse(null);
        if (t == null) return closed;
        String past = "CE".equals(t.side()) ? "above" : "below";
        return closed + ". Not armed today: the " + t.baselineAt() + " candle closed at " + String.format(java.util.Locale.ENGLISH, "%,.0f", t.baselineClose())
                + ", " + past + " " + String.format(java.util.Locale.ENGLISH, "%,.0f", t.level()) + ".";
    }

    /**
     * INSIDE while the baseline is still on the inside of the level (a close through it buys); NOT_ARMED once it is past
     * it. WAITING_REFERENCE before the reference candle closes; UNKNOWN for entry candles that aren't 5-minute, since the
     * engine then looks at other candles than these.
     */
    static String stateFor(Params p, Baseline base, boolean call, double level, boolean beforeWindow) {
        if (p.intOr("entryCandleMinutes", 5) != 5) return Trigger.UNKNOWN;
        if (base == null) return Trigger.WAITING_REFERENCE;
        boolean inside = call ? base.close() <= level : base.close() >= level;
        if (!inside) return Trigger.NOT_ARMED;
        return beforeWindow ? Trigger.BEFORE_WINDOW : Trigger.INSIDE;
    }

    /**
     * The trade a trigger would open at its level, by the engines' rules: previous day → the other side of yesterday's
     * range; CPR → the pivot; opening range → initialStop (MIDPOINT of the range, OPPOSITE side, or BREAKOUT_CANDLE,
     * unknown until that candle). maxStopPoints pulls the stop to at most that far from entry. Target: targetPoints,
     * or targetR × the initial risk (opening range and previous day).
     */
    private static Trigger trigger(Params p, String mode, boolean call, double level, double other, Double pivot, double distance,
                                   String state, Baseline base) {
        // Plain ifs, not ?: chains: a ?: mixing double and a null Double unboxes the null and throws.
        double cap = p.doubleOr("maxStopPoints", 0);
        Double stop = null;
        if (mode.equals("PREVIOUS_DAY")) stop = other;
        else if (mode.equals("CPR")) stop = pivot;
        else {
            String basis = p.stringOr("initialStop", "MIDPOINT").trim().toUpperCase(Locale.ROOT);
            if (basis.equals("OPPOSITE")) stop = other;
            else if (!basis.equals("BREAKOUT_CANDLE")) stop = (level + other) / 2;
        }
        if (cap > 0) {
            double capped = call ? level - cap : level + cap;
            if (stop == null) stop = capped;
            else stop = call ? Math.max(stop, capped) : Math.min(stop, capped);
        }
        double minStop = p.doubleOr("minStopPoints", 0);
        // Measured from the trigger level; the engines measure from the actual entry, so the live line can differ by a few points.
        if (stop != null && minStop > 0) stop = com.tradeanalysis.strategy.engine.MinStop.apply(level, stop, call, minStop);
        double tp = p.doubleOr("targetPoints", 0), tr = mode.isEmpty() || mode.equals("PREVIOUS_DAY") || mode.equals("EMA_CROSS") ? p.doubleOr("targetR", 0) : 0;
        Double target = null;
        if (tp > 0) target = call ? level + tp : level - tp;
        else if (tr > 0 && stop != null) {
            double reward = tr * Math.max(1, Math.abs(level - stop));
            target = call ? level + reward : level - reward;
        }
        Double roundedStop = null, roundedTarget = null;
        if (stop != null) roundedStop = round(stop);
        if (target != null) roundedTarget = round(target);
        boolean usesBaseline = Trigger.INSIDE.equals(state) || Trigger.NOT_ARMED.equals(state);   // only then is the baseline the reason
        String baselineAt = usesBaseline ? hhmm(base.startedAt()) : null;
        Double baselineClose = usesBaseline ? base.close() : null;
        return new Trigger(call ? "CE" : "PE", round(level), round(distance), roundedStop, roundedTarget, state, baselineAt, baselineClose);
    }

    private static double round(double v) { return Double.isNaN(v) ? v : Math.round(v * 100) / 100.0; }

    private static Double pnl(List<LivePosition> ps) {
        double sum = 0; boolean any = false;
        for (LivePosition x : ps) if (x.getPnl() != null) { sum += x.getPnl(); any = true; }
        return any ? Math.round(sum * 100) / 100.0 : null;
    }

    /**
     * What happened to the strategy's last trade today. A broker refusal comes first, since the trade did not happen the
     * way its exit reason says: an entry the broker rejected bought nothing, and an exit it rejected may have left the
     * position open at the broker (or another order sold it), so the real result is only in Kite.
     */
    static String doneNote(LivePosition last) {
        String msg = last.getMessage() == null ? "" : last.getMessage();
        if (last.getStatus() == LivePosition.Status.FAILED || "ENTRY_NOT_FILLED".equals(last.getExitReason()))
            return (msg.toLowerCase(Locale.ROOT).contains("rejected") ? "Entry rejected by the broker" : "Entry not filled")
                    + " · no trade today";
        if (msg.startsWith(LiveStrategyRunner.EXIT_REJECTED))
            return "Exit rejected by the broker · check this position in Kite";
        return readable(last) + " · done for today";
    }

    /**
     * Why a closed position sold, in words. A stop's P&L (option price, after costs) says how it ended: "Stopped at cost"
     * at ₹0, "Stop hit in profit" above (usually a trailed stop, but premium can also move a stop that never did).
     */
    public static String readable(LivePosition p) {
        if ("SL_HIT".equals(p.getExitReason()) && p.getPnl() != null) {
            long r = Math.round(p.getPnl());
            if (r == 0) return "Stopped at cost";
            if (r > 0) return "Stop hit in profit";
        }
        return readable(p.getExitReason());
    }

    static String readable(String exitReason) {
        if (exitReason == null) return "Closed";
        return switch (exitReason) {
            case "TARGET_HIT" -> "Target hit";
            case "SL_HIT" -> "Stop hit";
            case "EOD_SQUAREOFF" -> "Squared off at 15:20";
            case "MAX_DAY_LOSS" -> "Max day loss reached";
            case "KILL_SWITCH" -> "Closed by the kill switch";
            case "STOPPED_BY_USER" -> "Closed by you";
            case "NO_FOLLOW_THROUGH" -> "No follow-through in time";
            case "FAILED_BREAKOUT" -> "Failed breakout";
            case "EARLY_EXIT" -> "Early exit: went against the entry";
            case "PAIR_STOP" -> "Another strategy on the same option was stopped out";
            default -> exitReason.replace('_', ' ').toLowerCase(Locale.ROOT);
        };
    }

    private static LocalTime time(Params p, String name, LocalTime fallback) {
        String v = p.stringOr(name, "").trim();
        try { return v.isEmpty() ? fallback : LocalTime.parse(v); } catch (DateTimeException e) { return fallback; }
    }
}

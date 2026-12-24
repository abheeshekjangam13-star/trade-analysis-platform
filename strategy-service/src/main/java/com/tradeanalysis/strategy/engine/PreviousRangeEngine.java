package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.dto.Signal;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.common.market.Underlying;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Breakout of yesterday's high-low range, for a day that opens inside it: CE above yesterday's high, PE below
 * yesterday's low.
 *
 * Rules (backtests, and paper/live trading through {@link #runLive}):
 * - Yesterday's high and low (the previous trading day in the data) are the reference range; today's 09:15 candle
 *   is used only for the opening price.
 * - The day must open (09:15 open) inside that range; otherwise no trade.
 * - Entry: the first 5-min candle that closes above yesterday's high (CE) or below yesterday's low (PE), a fresh
 *   cross, after 09:15 (or from entryFrom, when set) and before entryUntil (default 14:00), once a day; the entry
 *   guards skipIfGapFilled / maxSwingPoints can refuse a breakout (see {@link EntryGuard}). With directions BOTH the first breakout
 *   either way is taken.
 * - Stop: the other side of the range (CE: yesterday's low, PE: yesterday's high), but never more than maxStopPoints
 *   from entry when that is set (0 or missing = no cap). Target: targetPoints in favour (0 = none), checked on 1-min
 *   candles, stop first.
 * - Square-off at 15:20 IST.
 * - Optional narrow-range filter: with narrowRangeDays N, trade only after an NR-N day, when yesterday's high-low range
 *   was the smallest of the last N sessions (yesterday included; NR7 = 7, NR4 = 4). With excludeNarrowRangeDays M
 *   (above N), skip the day when yesterday was also an NR-M day, so an NR4 strategy and an NR7 one never trade the
 *   same day.
 * - Optional filters on yesterday's daily candle (each side checked on its own when directions is BOTH):
 *   prevCandleConfirms (false): PE only after a red day (close below open), CE only after a green one;
 *   prevBodyMinFraction (0 = off, up to 1): yesterday's body |close − open| at least this share of its high-low range;
 *   prevCloseFraction (0 = off, up to 1): yesterday closed in this bottom share of its range for PE
 *   ((close − low) / (high − low) ≤ x), top share for CE.
 * - Optional trend filter, trendSma N (0 = off, 2-200): PE only when yesterday's close is below the average of the last
 *   N session closes (yesterday included), CE only when above, as in the opening-range engine.
 * - Optional clean break, breakBufferPoints (0): the entry close must be at least this many points beyond yesterday's
 *   low (PE) / high (CE); the stop stays at the other side of the range.
 * - Target: targetPoints, or targetR (0 = off; not with targetPoints) × the initial risk |entry − stop| (after the cap).
 * - Optional liquidity filter, liquidityLookback L (sessions) with liquidityBodyPct X (both or neither; needs a target):
 *   no trade when one of the last L daily candles has a body of X% of its open or more that overlaps the price zone
 *   between entry and target. The day's one chance is then used up.
 *
 * Selected by {@code referenceMode=PREVIOUS_DAY} in the strategy's parameters; see {@link BacktestEngine}.
 * Parameters used: lots (2), underlying, targetPoints (0), targetR (0), maxStopPoints (0 = no cap), entryUntil (14:00), skipDays (none), costPerTrade (0),
 * directions (PE when empty, so older PE-only strategies keep their results; CE, PE or BOTH),
 * narrowRangeDays (0 = off, 2-20), excludeNarrowRangeDays (0 = off, above narrowRangeDays, up to 20), and the filters above.
 */
@Component
public class PreviousRangeEngine {

    public static final String MODE = "PREVIOUS_DAY";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime REF_CANDLE_TIME = LocalTime.of(9, 15);
    private static final LocalTime EOD_EXIT_TIME = LocalTime.of(15, 20);
    private static final LocalTime DEFAULT_ENTRY_UNTIL = LocalTime.of(14, 0);

    /** True when the strategy asks for this engine. */
    public static boolean handles(Params params) {
        return MODE.equalsIgnoreCase(params.stringOr("referenceMode", "").trim());
    }

    /** Throws IllegalArgumentException with a readable message when the parameters don't fit this engine. */
    public static void validateParams(Params params) {
        Settings.from(params);
        FixedStopTrade.Protect.from(params);
        String trig = params.stringOr("triggerOnReferenceClose", "false").trim().toLowerCase(Locale.ROOT);
        if (!trig.equals("true") && !trig.equals("false"))
            throw new IllegalArgumentException("triggerOnReferenceClose must be true or false: " + trig);
    }

    public NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params,
                                                         Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, true);
    }

    /** Live use: the same rules, but a trade still open at {@code now} stays open (in openTrades, with its stop). */
    public NiftyOpeningBreakoutEngine.BreakoutResult runLive(PriceSeries series, PriceSeries minutes, Params params,
                                                             Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, false);
    }

    private NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params,
                                                          Long strategyId, Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        FixedStopTrade.Protect protect = FixedStopTrade.Protect.from(params);
        EntryGuard guard = EntryGuard.from(params).withVolumes(series);   // minRvol reads the futures volume on the 5-min candles
        int entryMinutes = EntryCandles.minutes(params);   // 5, or 3 for 3-minute entry candles
        String from = params.stringOr("entryFrom", "").trim();
        LocalTime entryFrom = from.isEmpty() ? null : LocalTime.parse(from);   // checked by the engine's validateParams
        // triggerOnReferenceClose (opt-in): the 09:15 candle itself is the signal when it closes beyond the level.
        boolean refTrigger = "true".equalsIgnoreCase(params.stringOr("triggerOnReferenceClose", "false").trim());

        Map<LocalDate, List<Candle>> byDay = series.candles().stream()
                .collect(Collectors.groupingBy(c -> c.timestamp().atZone(IST).toLocalDate(), TreeMap::new, Collectors.toList()));
        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        List<Signal> signals = new ArrayList<>();
        List<NiftyTradeLog> logs = new ArrayList<>();
        List<NiftyOpeningBreakoutEngine.DayReport> days = new ArrayList<>();
        List<NiftyOpeningBreakoutEngine.DaySides> sides = new ArrayList<>();
        List<NiftyTradeLog> openTrades = new ArrayList<>();

        List<LocalDate> dates = new ArrayList<>(byDay.keySet());
        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = dates.get(i);
            if (tradeFrom != null && date.isBefore(tradeFrom)) continue;
            List<Candle> day = byDay.get(date).stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
            Candle ref = day.stream().filter(c -> istTime(c).equals(REF_CANDLE_TIME)).findFirst().orElse(null);

            if (i == 0) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, null, "NO_DATA", "No previous day in the data", 0));
                continue;
            }
            List<Candle> prevDay = byDay.get(dates.get(i - 1)).stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
            double pHigh = prevDay.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double pLow = prevDay.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
            double pClose = prevDay.get(prevDay.size() - 1).close().doubleValue();

            Double gap = ref == null ? null : (ref.open().doubleValue() - pClose) / pClose * 100;
            if (cfg.skipDays().contains(date.getDayOfWeek())) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", "skipDays includes " + date.getDayOfWeek(), 0));
                continue;
            }
            if (MonthEndExpiry.skips(params, date)) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", MonthEndExpiry.reason(params, date), 0));
                continue;
            }
            if (ref == null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, null, "NO_DATA", "No 09:15 candle", 0));
                continue;
            }
            if (cfg.narrowRangeDays() > 0) {
                int needed = Math.max(cfg.narrowRangeDays(), cfg.excludeNarrowRangeDays());
                if (i < needed) {
                    days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_DATA",
                            "Fewer than " + needed + " previous sessions for the narrow-range check", 0));
                    continue;
                }
                double yRange = pHigh - pLow;
                if (yRange > smallestRange(byDay, dates, i, cfg.narrowRangeDays())) {
                    days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE",
                            String.format("Yesterday's range %.2f was not the smallest of the last %d sessions (not NR%d)",
                                    yRange, cfg.narrowRangeDays(), cfg.narrowRangeDays()), 0));
                    continue;
                }
                if (cfg.excludeNarrowRangeDays() > 0 && yRange <= smallestRange(byDay, dates, i, cfg.excludeNarrowRangeDays())) {
                    days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE",
                            "Yesterday was also an NR" + cfg.excludeNarrowRangeDays() + " day (excluded)", 0));
                    continue;
                }
            }
            // Filters on yesterday's daily candle and the trend: each can rule out one side or both.
            boolean ceToday = cfg.allowCe(), peToday = cfg.allowPe();
            List<String> why = new ArrayList<>();
            String ceOff = null, peOff = null;   // the first reason each side was ruled out, for the Trading page
            double pOpen = prevDay.get(0).open().doubleValue(), pRange = pHigh - pLow;
            if (cfg.prevCandleConfirms()) {
                if (ceToday && !(pClose > pOpen)) { ceToday = false; why.add("yesterday was not green"); ceOff = "yesterday didn't close green (CE needs a green day)"; }
                if (peToday && !(pClose < pOpen)) { peToday = false; why.add("yesterday was not red"); peOff = "yesterday didn't close red (PE needs a red day)"; }
            }
            if (cfg.prevBodyMinFraction() > 0 && (ceToday || peToday)
                    && (pRange <= 0 || Math.abs(pClose - pOpen) / pRange < cfg.prevBodyMinFraction())) {
                ceToday = peToday = false;
                why.add(String.format("yesterday's body %.0f was under %s of its range %.0f",
                        Math.abs(pClose - pOpen), pct(cfg.prevBodyMinFraction()), pRange));
            }
            if (cfg.prevCloseFraction() > 0 && (ceToday || peToday)) {
                double pos = pRange <= 0 ? 0.5 : (pClose - pLow) / pRange;
                if (ceToday && pos < 1 - cfg.prevCloseFraction()) { ceToday = false; why.add("yesterday didn't close in the top " + pct(cfg.prevCloseFraction()) + " of its range"); ceOff = why.get(why.size() - 1) + " (CE needs a close near the high)"; }
                if (peToday && pos > cfg.prevCloseFraction()) { peToday = false; why.add("yesterday didn't close in the bottom " + pct(cfg.prevCloseFraction()) + " of its range"); peOff = why.get(why.size() - 1) + " (PE needs a close near the low)"; }
            }
            if (cfg.trendSma() > 0 && (ceToday || peToday)) {
                if (i < cfg.trendSma()) {
                    days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_DATA",
                            "Fewer than " + cfg.trendSma() + " earlier sessions for the trend average", 0));
                    continue;
                }
                double avg = 0;
                for (int k = i - cfg.trendSma(); k < i; k++) avg += lastClose(byDay.get(dates.get(k)));
                avg /= cfg.trendSma();
                if (ceToday && !(pClose > avg)) { ceToday = false; why.add(String.format("yesterday's last price %.2f is not above the %d-day average %.2f", pClose, cfg.trendSma(), avg)); ceOff = NiftyOpeningBreakoutEngine.trendOff(true, pClose, cfg.trendSma(), avg); }
                if (peToday && !(pClose < avg)) { peToday = false; why.add(String.format("yesterday's last price %.2f is not below the %d-day average %.2f", pClose, cfg.trendSma(), avg)); peOff = NiftyOpeningBreakoutEngine.trendOff(false, pClose, cfg.trendSma(), avg); }
            }
            if (!ceToday && !peToday) {
                String reason = String.join("; ", why);
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE",
                        Character.toUpperCase(reason.charAt(0)) + reason.substring(1), 0));
                continue;
            }
            if (ceOff != null || peOff != null) sides.add(new NiftyOpeningBreakoutEngine.DaySides(date, ceToday, peToday, ceOff, peOff));
            if (cfg.liquidityLookback() > 0 && i < cfg.liquidityLookback()) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_DATA",
                        "Fewer than " + cfg.liquidityLookback() + " previous sessions for the liquidity check", 0));
                continue;
            }

            double open = ref.open().doubleValue();
            if (open < pLow || open > pHigh) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE",
                        String.format("Opened %.2f outside yesterday's range %.2f-%.2f", open, pLow, pHigh), 0));
                continue;
            }

            // The first close (5-min, or 3-min with entryCandleMinutes=3) outside yesterday's range, fresh from inside
            // it, before the entry cutoff.
            Instant tradingFrom = ref.timestamp().plus(java.time.Duration.ofMinutes(5));
            EntryCandles.Day entries = EntryCandles.of(day.stream().filter(c -> c.timestamp().isAfter(ref.timestamp())).toList(),
                    day, oneMin, date, tradingFrom, entryMinutes);
            List<Candle> trading = entries.candles();
            Candle entryCandle = null;
            boolean call = false;
            double prevClose = ref.close().doubleValue();
            double upLevel = pHigh + cfg.breakBufferPoints(), downLevel = pLow - cfg.breakBufferPoints();
            String refused = null;   // the last breakout an entry guard refused, for the day report
            LocalTime refTime = istTime(ref);   // the trigger needs the reference candle inside the entry window and the session
            if (refTrigger && refTime.isBefore(cfg.entryUntil()) && refTime.isBefore(EOD_EXIT_TIME)
                    && !ref.timestamp().plus(entries.length()).isAfter(now)) {   // the 09:15 candle has closed
                double refClose = ref.close().doubleValue();
                boolean up = ceToday && refClose > upLevel;
                boolean down = peToday && refClose < downLevel;
                if (up || down) {
                    String guardWhy = guard.on() ? guard.refusal(entries.guardDay(), ref, up, pClose, entries.length()) : null;
                    if (guardWhy != null) refused = guardWhy;
                    else { entryCandle = entries.entry(ref); call = up; }
                }
            }
            for (Candle c : entryCandle == null ? trading : List.<Candle>of()) {
                if (c.timestamp().plus(entries.length()).isAfter(now)) break;   // still forming
                LocalTime t = istTime(c);
                if (!t.isBefore(cfg.entryUntil()) || !t.isBefore(EOD_EXIT_TIME)) break;
                double spot = c.close().doubleValue();
                boolean up = ceToday && prevClose <= upLevel && spot > upLevel;
                boolean down = peToday && prevClose >= downLevel && spot < downLevel;
                if (entryFrom != null && t.isBefore(entryFrom)) up = down = false;   // a cross before entryFrom isn't fresh later
                if ((up || down) && guard.on()) {
                    String guardWhy = guard.refusal(entries.guardDay(), c, up, pClose, entries.length());
                    if (guardWhy != null) { refused = guardWhy; up = down = false; }
                }
                if (up) { entryCandle = entries.entry(c); call = true; break; }
                if (down) { entryCandle = entries.entry(c); call = false; break; }
                prevClose = spot;
            }
            if (entryCandle == null && refused != null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", refused, 0));
                continue;
            }
            if (entryCandle == null) {
                String buffer = cfg.breakBufferPoints() > 0 ? " by " + num(cfg.breakBufferPoints()) + " points" : "";
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE",
                        "No close " + (ceToday && peToday ? "outside yesterday's range" + buffer
                                : ceToday ? "above yesterday's high" + buffer : "below yesterday's low" + buffer) + " before the entry cutoff", 0));
                continue;
            }

            double entrySpot = entryCandle.close().doubleValue();
            String side = call ? "CE" : "PE";
            double stop = cfg.capStop(call, entrySpot, call ? pLow : pHigh);
            double reward = cfg.targetR() > 0 ? cfg.targetR() * Math.max(1, Math.abs(entrySpot - stop)) : cfg.targetPoints();
            double target = call ? entrySpot + reward : entrySpot - reward;
            if (cfg.liquidityLookback() > 0) {
                String block = liquidityBlock(byDay, dates, i, cfg, entrySpot, target);
                if (block != null) {
                    days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", block, 0));
                    continue;
                }
            }
            int strike = cfg.underlying().strike(call, entrySpot, StrikeChoice.steps(params));
            NiftyTradeLog trade = new NiftyTradeLog(strategyId, series.symbol(), date, 1, call ? "BULLISH" : "BEARISH", pHigh, pLow,
                    ref.timestamp(), entryCandle.timestamp(), entrySpot, side, strike, cfg.lots(), cfg.lotSize(), stop);
            trade.setContext(gap, cfg.costPerTrade());
            signals.add(new Signal(entryCandle.timestamp(), Signal.SignalType.BUY,
                    BigDecimal.valueOf(entrySpot), String.format("ENTRY %s | Strike %d | YesterdayHigh %.2f | YesterdayLow %.2f | Stop %.2f",
                            side, strike, pHigh, pLow, stop)));

            FixedStopTrade.Exit exit = FixedStopTrade.exitFor(call, stop, entrySpot, target, reward > 0, protect,
                    entryCandle, date, oneMin, now, closeAtEnd, trade::trackStop);
            if (exit == null) {   // live: still open now
                openTrades.add(trade);
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "TRADED", null, 1));
                continue;
            }
            trade.close(exit.bar().timestamp(), exit.price(), exit.reason(), exit.stop());
            logs.add(trade);
            signals.add(new Signal(exit.bar().timestamp(), Signal.SignalType.SELL, BigDecimal.valueOf(exit.price()),
                    String.format("EXIT %s %d | %s | EntrySpot %.2f | ExitSpot %.2f", side, strike, exit.reason(), entrySpot, exit.price())));
            days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "TRADED", null, 1));
        }
        return new NiftyOpeningBreakoutEngine.BreakoutResult(signals, logs, days, openTrades, sides);
    }

    private static LocalTime istTime(Candle c) {
        return c.timestamp().atZone(IST).toLocalTime();
    }

    /** Smallest high-low range of the {@code n} sessions before {@code dates[i]} (yesterday and the n-1 before it). */
    private static double smallestRange(Map<LocalDate, List<Candle>> byDay, List<LocalDate> dates, int i, int n) {
        double min = Double.MAX_VALUE;
        for (int k = i - n; k < i; k++) {
            List<Candle> d = byDay.get(dates.get(k));
            double hi = d.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double lo = d.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
            min = Math.min(min, hi - lo);
        }
        return min;
    }

    private static double lastClose(List<Candle> day) {
        return day.stream().max(Comparator.comparing(Candle::timestamp)).orElseThrow().close().doubleValue();
    }

    /**
     * Why the liquidity filter refuses a trade, or null: the most recent of the last liquidityLookback daily candles
     * whose body is liquidityBodyPct of its open or more and overlaps the zone [lo, hi] between entry and target.
     */
    private static String liquidityBlock(Map<LocalDate, List<Candle>> byDay, List<LocalDate> dates, int i, Settings cfg,
                                         double entry, double target) {
        double lo = Math.min(entry, target), hi = Math.max(entry, target);
        for (int k = i - 1; k >= i - cfg.liquidityLookback(); k--) {
            List<Candle> d = byDay.get(dates.get(k)).stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
            double o = d.get(0).open().doubleValue(), c = d.get(d.size() - 1).close().doubleValue();
            double bodyPct = Math.abs(c - o) / o * 100;
            if (bodyPct >= cfg.liquidityBodyPct() && Math.max(o, c) > lo && Math.min(o, c) < hi)
                return String.format("Liquidity block: the %s candle's body %.2f-%.2f (%.2f%%) lies between the entry %.2f and the target %.2f",
                        dates.get(k), Math.min(o, c), Math.max(o, c), bodyPct, entry, target);
        }
        return null;
    }

    private static String pct(double fraction) { return num(fraction * 100) + "%"; }

    private static String num(double v) {
        String s = String.valueOf(Math.round(v * 100) / 100.0);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** Trading sessions of history the narrow-range, trend and liquidity filters need before the first trading day (0 when off). */
    public static int sessionsNeeded(Params params) {
        int n = Math.max(Math.max(0, params.intOr("narrowRangeDays", 0)), Math.max(0, params.intOr("excludeNarrowRangeDays", 0)));
        return Math.max(n, Math.max(Math.max(0, params.intOr("trendSma", 0)), Math.max(0, params.intOr("liquidityLookback", 0))));
    }

    private record Settings(int lots, int lotSize, double targetPoints, LocalTime entryUntil, Set<DayOfWeek> skipDays,
                            double costPerTrade, Underlying underlying, boolean allowCe, boolean allowPe, double maxStopPoints,
                            int narrowRangeDays, int excludeNarrowRangeDays, boolean prevCandleConfirms,
                            double prevBodyMinFraction, double prevCloseFraction, int trendSma, double breakBufferPoints,
                            double targetR, int liquidityLookback, double liquidityBodyPct, double minStopPoints) {

        /** The range stop, moved closer to entry when it is further away than maxStopPoints (CE below entry, PE above). */
        double capStop(boolean call, double entry, double rangeStop) {
            double s = rangeStop;
            if (maxStopPoints > 0) s = call ? Math.max(s, entry - maxStopPoints) : Math.min(s, entry + maxStopPoints);
            return MinStop.apply(entry, s, call, minStopPoints);
        }

        static Settings from(Params p) {
            String dirs = p.stringOr("directions", "").trim().toUpperCase(Locale.ROOT);
            if (dirs.isEmpty()) dirs = "PE";   // older previous-day strategies were PE-only
            if (!Set.of("CE", "PE", "BOTH").contains(dirs))
                throw new IllegalArgumentException("The previous-day strategy trades CE, PE or BOTH: " + dirs);
            Underlying u = Underlying.of(p.stringOr("underlying", ""));
            String until = p.stringOr("entryUntil", "").trim();
            double cap = p.doubleOr("maxStopPoints", 0);
            if (cap < 0) throw new IllegalArgumentException("maxStopPoints can't be negative: " + cap);
            MinStop.validate(p);
            LocalTime entryUntil = until.isEmpty() ? DEFAULT_ENTRY_UNTIL : parseTime("entryUntil", until);
            int nr = p.intOr("narrowRangeDays", 0), nrExclude = p.intOr("excludeNarrowRangeDays", 0);
            if (nr != 0 && (nr < 2 || nr > 20))
                throw new IllegalArgumentException("narrowRangeDays must be 0 (off) or 2-20: " + nr);
            if (nrExclude != 0 && nr == 0)
                throw new IllegalArgumentException("excludeNarrowRangeDays needs narrowRangeDays");
            if (nrExclude != 0 && (nrExclude <= nr || nrExclude > 20))
                throw new IllegalArgumentException("excludeNarrowRangeDays must be above narrowRangeDays and at most 20: " + nrExclude);
            String confirms = p.stringOr("prevCandleConfirms", "false").trim().toLowerCase(Locale.ROOT);
            if (!confirms.equals("true") && !confirms.equals("false"))
                throw new IllegalArgumentException("prevCandleConfirms must be true or false: " + confirms);
            double body = fraction(p, "prevBodyMinFraction"), closeIn = fraction(p, "prevCloseFraction");
            int trend = p.intOr("trendSma", 0);
            if (trend != 0 && (trend < 2 || trend > 200))
                throw new IllegalArgumentException("trendSma must be 0 (off) or 2-200 sessions: " + trend);
            double buffer = p.doubleOr("breakBufferPoints", 0);
            if (buffer < 0 || buffer > 1000) throw new IllegalArgumentException("breakBufferPoints must be 0-1000: " + buffer);
            double target = p.doubleOr("targetPoints", 0), targetR = p.doubleOr("targetR", 0);
            if (targetR < 0 || targetR > 20) throw new IllegalArgumentException("targetR must be 0 (off) to 20: " + targetR);
            if (targetR > 0 && target > 0) throw new IllegalArgumentException("Set targetR or targetPoints, not both");
            int lookback = p.intOr("liquidityLookback", 0);
            double bodyPct = p.doubleOr("liquidityBodyPct", 0);
            if (lookback < 0 || lookback > 250) throw new IllegalArgumentException("liquidityLookback must be 0 (off) to 250 sessions: " + lookback);
            if (bodyPct < 0 || bodyPct > 10) throw new IllegalArgumentException("liquidityBodyPct must be 0 (off) to 10: " + bodyPct);
            if ((lookback > 0) != (bodyPct > 0))
                throw new IllegalArgumentException("The liquidity filter needs both liquidityLookback and liquidityBodyPct");
            if (lookback > 0 && target <= 0 && targetR <= 0)
                throw new IllegalArgumentException("The liquidity filter needs a target (targetPoints or targetR)");
            return new Settings(p.intOr("lots", 2), u.defaultLotSize, target, entryUntil,
                    parseDays(p.stringOr("skipDays", "")), p.doubleOr("costPerTrade", 0), u,
                    !dirs.equals("PE"), !dirs.equals("CE"), cap, nr, nrExclude, confirms.equals("true"),
                    body, closeIn, trend, buffer, targetR, lookback, bodyPct, p.doubleOr("minStopPoints", 0));
        }

        /** A 0-1 share setting (0 = off). */
        private static double fraction(Params p, String name) {
            double v = p.doubleOr(name, 0);
            if (v < 0 || v > 1) throw new IllegalArgumentException(name + " must be 0 (off) to 1: " + v);
            return v;
        }

        private static LocalTime parseTime(String name, String v) {
            try { return LocalTime.parse(v); }
            catch (DateTimeException e) { throw new IllegalArgumentException(name + " must be HH:mm: " + v); }
        }

        private static Set<DayOfWeek> parseDays(String raw) {
            Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
            if (raw == null || raw.isBlank()) return out;
            for (String s : raw.split(",")) {
                String t = s.trim().toUpperCase(Locale.ROOT);
                if (t.isEmpty()) continue;
                String prefix = t.substring(0, Math.min(3, t.length()));
                DayOfWeek d = Arrays.stream(DayOfWeek.values()).filter(x -> x.name().startsWith(prefix)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("skipDays has an unknown weekday: " + s));
                out.add(d);
            }
            return out;
        }
    }
}

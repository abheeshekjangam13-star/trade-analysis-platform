package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.dto.Signal;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.tradeanalysis.strategy.engine.FixedStopTrade.*;

/**
 * Smart Money Concepts with Candle Range Theory on 5-minute candles.
 *
 * The 1-hour candle from 09:15 to 10:15 sets a range (not a bias). Then, in order, on completed 5-min candles:
 * - Sweep: a candle that trades beyond one side of the range and closes back inside it, after 10:15 and no later than
 *   entryUntil (default 13:00). A sweep of the low leads to a long (CE) idea, a sweep of the high to a short (PE) one.
 * - Displacement: within the next 6 candles, a strong candle in the trade's direction: its body is at least
 *   displacementBody (default 0.6) of its full range, and its range at least displacementRange (default 1.0) times the
 *   average range of the 20 candles before it (no size test while there is too little history).
 * - Fair value gap: the candle before the displacement and the candle after it leave a gap between them (the candle
 *   before's extreme on the far side, and the candle after's on the near side). The gap must be at least minGapPoints
 *   (default 3) wide, and the candle after must be complete.
 * - Entry: price returns into the gap (a candle trades back to it), and a 5-min candle then closes back out of it in the
 *   trade's direction, before entryUntil. The entry is at that candle's close. A close through the far side of the gap
 *   first cancels the setup.
 * - Stop: stopBufferPoints (default 5) beyond the sweep candle's extreme (highest high for PE); a retest trading through it is no trade. A
 *   setup whose stop is further than maxRiskPoints (default 60) from entry is skipped.
 * - Target: the opposite side of the range (the other liquidity). The setup is taken only when that reward is at
 *   least minRewardRisk (default 2) times the risk.
 * - One trade a day: the earlier of the two sides' setups. Exit: stop first, then target, else square-off at 15:20, on
 *   1-min candles as in the other engines. trailAfterPoints / breakeven settings apply as they do elsewhere.
 *
 * Selected by {@code referenceMode=SMC_CRT}; see {@link BacktestEngine}. Parameters: those of {@link FixedStopTrade.Basics}
 * (directions default BOTH), entryUntil, minGapPoints, displacementBody, displacementRange, stopBufferPoints,
 * maxRiskPoints, minRewardRisk, farSideRule (STRICT: a touch of the far side counts; CLOSE_BEYOND: only a close beyond it),
 * displacementSizeRef (AVERAGE: against the 20-candle average range; SWEEP: against the sweep candle's range).
 * targetPoints is not used: the target is the range's opposite side.
 */
@Component
public class SmcCrtEngine {

    public static final String MODE = "SMC_CRT";
    static final LocalTime RANGE_START = LocalTime.of(9, 15);
    static final LocalTime RANGE_END = LocalTime.of(10, 15);
    static final LocalTime DEFAULT_ENTRY_UNTIL = LocalTime.of(13, 0);
    static final int AVG_BARS = 20;
    static final int MIN_AVG_BARS = 5;
    static final int DISPLACEMENT_WITHIN = 6;

    public static boolean handles(Params params) {
        return MODE.equalsIgnoreCase(params.stringOr("referenceMode", "").trim());
    }

    /** Throws IllegalArgumentException with a readable message when the parameters don't fit this engine. */
    public static void validateParams(Params params) { Settings.from(params); }

    public NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params,
                                                         Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, true);
    }

    /** Live use: the same rules, but a trade still open at {@code now} stays open (in openTrades). */
    public NiftyOpeningBreakoutEngine.BreakoutResult runLive(PriceSeries series, PriceSeries minutes, Params params,
                                                             Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, false);
    }

    /** A setup found on one side: the entry candle's index, the stop, the target and the gap (all as prices). */
    record Setup(int entryIdx, boolean call, double stop, double target, double gapLow, double gapHigh) {}

    private NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                                                          Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        Basics b = cfg.basics();
        List<Candle> bars = series.candles().stream()
                .filter(c -> !c.timestamp().plus(Duration.ofMinutes(5)).isAfter(now))   // completed candles only
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        double[] avgRange = averageRanges(bars);
        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        Map<LocalDate, int[]> dayRange = new TreeMap<>();
        for (int i = 0; i < bars.size(); i++) {
            LocalDate d = bars.get(i).timestamp().atZone(IST).toLocalDate();
            int idx = i;
            dayRange.compute(d, (k, v) -> v == null ? new int[]{idx, idx} : new int[]{v[0], idx});
        }

        List<Signal> signals = new ArrayList<>();
        List<NiftyTradeLog> logs = new ArrayList<>(), openTrades = new ArrayList<>();
        List<NiftyOpeningBreakoutEngine.DayReport> days = new ArrayList<>();

        for (var e : dayRange.entrySet()) {
            LocalDate date = e.getKey();
            if (tradeFrom != null && date.isBefore(tradeFrom)) continue;
            int first = e.getValue()[0], last = e.getValue()[1];
            Double gap = null;
            if (first > 0) {
                double prevClose = bars.get(first - 1).close().doubleValue();
                gap = (bars.get(first).open().doubleValue() - prevClose) / prevClose * 100;
            }
            if (b.skipDays().contains(date.getDayOfWeek())) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", "skipDays includes " + date.getDayOfWeek(), 0));
                continue;
            }
            if (MonthEndExpiry.skips(params, date)) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", MonthEndExpiry.reason(params, date), 0));
                continue;
            }

            // The 1-hour range: the candles from 09:15 to 10:15.
            double rangeHigh = -Double.MAX_VALUE, rangeLow = Double.MAX_VALUE;
            int rangeEnd = -1;
            for (int i = first; i <= last; i++) {
                LocalTime t = istTime(bars.get(i));
                if (!t.isBefore(RANGE_START) && t.isBefore(RANGE_END)) {
                    rangeHigh = Math.max(rangeHigh, bars.get(i).high().doubleValue());
                    rangeLow = Math.min(rangeLow, bars.get(i).low().doubleValue());
                    rangeEnd = i;
                }
            }
            if (rangeEnd < 0) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", "No 09:15–10:15 candles to set the range", 0));
                continue;
            }

            String[] why = new String[2];
            Setup ce = b.allowCe() ? setup(bars, avgRange, first, last, rangeEnd, rangeHigh, rangeLow, true, cfg, why, 0) : null;
            Setup pe = b.allowPe() ? setup(bars, avgRange, first, last, rangeEnd, rangeHigh, rangeLow, false, cfg, why, 1) : null;
            Setup s = ce == null ? pe : pe == null ? ce : (pe.entryIdx() < ce.entryIdx() ? pe : ce);
            if (s == null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", reason(b, why), 0));
                continue;
            }

            Candle entry = bars.get(s.entryIdx());
            double entrySpot = entry.close().doubleValue();
            boolean call = s.call();
            double stop = s.stop(), target = s.target();
            String side = call ? "CE" : "PE";
            int strike = b.underlying().strike(call, entrySpot, StrikeChoice.steps(params));
            NiftyTradeLog trade = new NiftyTradeLog(strategyId, series.symbol(), date, 1, call ? "BULLISH" : "BEARISH",
                    rangeHigh, rangeLow, bars.get(first).timestamp(), entry.timestamp(), entrySpot, side, strike,
                    b.lots(), b.lotSize(), stop);
            trade.setContext(gap, b.costPerTrade());
            signals.add(new Signal(entry.timestamp(), Signal.SignalType.BUY, BigDecimal.valueOf(entrySpot), String.format(
                    "ENTRY %s | Strike %d | SMC+CRT | Range %.2f-%.2f | Gap %.2f-%.2f | Stop %.2f | Target %.2f",
                    side, strike, rangeLow, rangeHigh, s.gapLow(), s.gapHigh(), stop, target)));

            Exit exit = exitFor(call, stop, entrySpot, target, true, b.protect(), entry, date, oneMin, now, closeAtEnd, trade::trackStop);
            if (exit == null) {   // live: still open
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
        return new NiftyOpeningBreakoutEngine.BreakoutResult(signals, logs, days, openTrades);
    }

    /**
     * The day's setup on one side, or null with the reason in {@code why[slot]}. Prices are read with the side's sign
     * (PE: highs become lows, negated), so the long rules serve both sides; the result is converted back to prices.
     */
    static Setup setup(List<Candle> bars, double[] avgRange, int first, int last, int rangeEnd, double rangeHigh, double rangeLow,
                       boolean call, Settings cfg, String[] why, int slot) {
        double rh = call ? rangeHigh : -rangeLow, rl = call ? rangeLow : -rangeHigh;   // the range, read with the side's sign
        LocalTime lastEntry = cfg.basics().entryUntil();
        // The far side of the range reached after the range and before a sweep: sweeps after it are no trade.
        int reached = -1;
        for (int k = rangeEnd + 1; k <= last; k++) {
            if (farSideHit(bars.get(k), call, rh, cfg)) { reached = k; break; }
        }
        for (int i = rangeEnd + 1; i <= last; i++) {
            Candle sw = bars.get(i);
            LocalTime t = istTime(sw);
            if (!t.isBefore(lastEntry)) break;
            if (reached >= 0 && i > reached) { why[slot] = "the far side of the range was reached before the sweep"; break; }
            if (!(L(sw, call) < rl && C(sw, call) >= rl)) continue;   // a sweep of the range's low (PE: its high) that closes back inside
            why[slot] = "no displacement and fair value gap after the sweep";
            Setup s = fromSweep(bars, avgRange, i, last, rh, rl, call, cfg, why, slot);
            if (s != null) return s;
        }
        if (why[slot] == null) why[slot] = "no sweep of the 10:15 range's " + (call ? "low" : "high") + " before " + lastEntry;
        return null;
    }

    /** The setup that starts with the sweep at {@code sweep}: displacement, fair value gap, retest, entry, stop, target. */
    private static Setup fromSweep(List<Candle> bars, double[] avgRange, int sweep, int last, double rh, double rl, boolean call,
                                   Settings cfg, String[] why, int slot) {
        boolean any = false;
        for (int j = sweep + 1; j <= Math.min(sweep + DISPLACEMENT_WITHIN, last - 1); j++) {
            if (!displacement(bars, avgRange, j, call, cfg, sweepRange(bars, sweep, cfg))) continue;
            any = true;
            Setup s = fromDisplacement(bars, sweep, j, last, rh, call, cfg, why, slot);
            if (s != null) return s;
        }
        if (!any) why[slot] = "no strong displacement within " + DISPLACEMENT_WITHIN + " candles of the sweep";
        return null;
    }

    /** The setup for one displacement candle {@code d}: fair value gap, retest, entry, stop and target. */
    private static Setup fromDisplacement(List<Candle> bars, int sweep, int d, int last, double rh, boolean call,
                                          Settings cfg, String[] why, int slot) {
        LocalTime lastEntry = cfg.basics().entryUntil();
        // Fair value gap: the candle before the displacement and the candle after it do not overlap.
        double gapBottom = H(bars.get(d - 1), call), gapTop = L(bars.get(d + 1), call);
        if (gapTop - gapBottom < cfg.minGapPoints()) { why[slot] = "no fair value gap of " + num(cfg.minGapPoints()) + "+ points after the displacement"; return null; }
        // Retest: price comes back into the gap, then a candle closes back out of it.
        int touch = -1, entry = -1;
        for (int k = d + 2; k <= last; k++) {
            Candle c = bars.get(k);
            if (!istTime(c).isBefore(lastEntry)) break;
            double close = C(c, call);
            if (touch < 0) {
                if (L(c, call) <= gapTop) {
                    if (close < gapBottom) { why[slot] = "price closed through the fair value gap before entry"; return null; }
                    touch = k;
                    if (close > gapTop) { entry = k; break; }
                }
                continue;
            }
            if (close < gapBottom) { why[slot] = "price closed through the fair value gap before entry"; return null; }
            if (close > gapTop) { entry = k; break; }
        }
        if (entry < 0) { why[slot] = touch < 0 ? "no retest of the fair value gap before " + lastEntry : "no close back out of the fair value gap before " + lastEntry; return null; }
        // The far side of the range must not have been reached yet: a target already traded through is no trade.
        for (int k = sweep; k <= entry; k++) {
            if (farSideHit(bars.get(k), call, rh, cfg)) { why[slot] = "the far side of the range was reached before the entry"; return null; }
        }
        // Stop beyond the sweep candle's own extreme; a retest that trades through it breaks the sweep: no trade.
        double low = L(bars.get(sweep), call);
        for (int k = sweep + 1; k <= entry; k++) {
            if (L(bars.get(k), call) < low) { why[slot] = "a candle after the sweep traded through the sweep's extreme"; return null; }
        }
        double entryPx = C(bars.get(entry), call), stopPx = low - cfg.stopBufferPoints();
        double risk = entryPx - stopPx, reward = rh - entryPx;
        if (risk <= 0) { why[slot] = "entry not above the stop"; return null; }
        if (risk > cfg.maxRiskPoints()) { why[slot] = "stop " + num(Math.round(risk)) + " points away, more than " + num(cfg.maxRiskPoints()); return null; }
        if (reward < cfg.minRewardRisk() * risk) { why[slot] = "reward to the range's far side below " + num(cfg.minRewardRisk()) + " times the risk"; return null; }
        double gLow = sign(gapBottom, call), gHigh = sign(gapTop, call);   // the gap as prices, low first
        return new Setup(entry, call, sign(stopPx, call), sign(rh, call), Math.min(gLow, gHigh), Math.max(gLow, gHigh));
    }

    /**
     * The far side of the range counts as reached when a candle trades through it (STRICT, the default), or only when a
     * candle closes beyond it (CLOSE_BEYOND). Prices are read with the side's sign.
     */
    static boolean farSideHit(Candle c, boolean call, double rh, Settings cfg) {
        return cfg.farSideCloseOnly() ? C(c, call) >= rh : H(c, call) >= rh;
    }

    /** Whether the candle is a strong candle in the trade's direction, measured against the candles before it. */
    static boolean displacement(List<Candle> bars, double[] avgRange, int j, boolean call, Settings cfg, double sweepRange) {
        Candle c = bars.get(j);
        double range = c.high().doubleValue() - c.low().doubleValue();
        if (range <= 0) return false;
        double body = Math.abs(c.close().doubleValue() - c.open().doubleValue());
        boolean direction = call ? c.close().doubleValue() > c.open().doubleValue() : c.close().doubleValue() < c.open().doubleValue();
        if (!direction || body < cfg.displacementBody() * range) return false;
        if (cfg.sizeFromSweep()) return sweepRange <= 0 || range >= cfg.displacementRange() * sweepRange;
        return avgRange[j] == 0 || range >= cfg.displacementRange() * avgRange[j];
    }

    /** The sweep candle's high-low range: the reference for the size test when displacementSizeRef is SWEEP. */
    static double sweepRange(List<Candle> bars, int sweep, Settings cfg) {
        if (!cfg.sizeFromSweep()) return 0;
        return bars.get(sweep).high().doubleValue() - bars.get(sweep).low().doubleValue();
    }

    /** The average high-low range of the {@link #AVG_BARS} candles before each candle (0 with too little history). */
    static double[] averageRanges(List<Candle> bars) {
        double[] out = new double[bars.size()];
        for (int i = 0; i < bars.size(); i++) {
            double sum = 0;
            int n = 0;
            for (int k = Math.max(0, i - AVG_BARS); k < i; k++, n++) sum += bars.get(k).high().doubleValue() - bars.get(k).low().doubleValue();
            out[i] = n < MIN_AVG_BARS ? 0 : sum / n;
        }
        return out;
    }

    /** Prices read with the side's sign: for PE highs become lows and the other way round, negated. */
    private static double H(Candle c, boolean call) { return call ? c.high().doubleValue() : -c.low().doubleValue(); }
    private static double L(Candle c, boolean call) { return call ? c.low().doubleValue() : -c.high().doubleValue(); }
    private static double C(Candle c, boolean call) { return call ? c.close().doubleValue() : -c.close().doubleValue(); }
    private static double sign(double x, boolean call) { return call ? x : -x; }

    private static String reason(Basics b, String[] why) {
        if (b.allowCe() && b.allowPe()) return "No SMC+CRT setup: long " + why[0] + "; short " + why[1];
        return "No SMC+CRT setup: " + (b.allowCe() ? why[0] : why[1]);
    }

    private static String num(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }

    record Settings(Basics basics, double minGapPoints, double displacementBody, double displacementRange,
                    double stopBufferPoints, double maxRiskPoints, double minRewardRisk, boolean farSideCloseOnly, boolean sizeFromSweep) {

        static Settings from(Params p) {
            Basics b = Basics.from(p, "SMC+CRT");
            if (b.targetPoints() > 0) throw new IllegalArgumentException("The SMC+CRT strategy's target is the far side of the range; targetPoints can't be set");
            LocalTime until = time(p, "entryUntil", DEFAULT_ENTRY_UNTIL);
            if (until.isBefore(LocalTime.of(10, 30)) || until.isAfter(LocalTime.of(14, 0)))
                throw new IllegalArgumentException("entryUntil must be 10:30-14:00 for SMC+CRT: " + until);
            Basics withUntil = new Basics(b.lots(), b.lotSize(), b.underlying(), b.allowCe(), b.allowPe(), 0, 0, until,
                    b.skipDays(), b.costPerTrade(), b.protect(), b.minStopPoints());
            double gap = p.doubleOr("minGapPoints", 3);
            if (gap < 0 || gap > 500) throw new IllegalArgumentException("minGapPoints must be 0-500: " + gap);
            double body = p.doubleOr("displacementBody", 0.6);
            if (body < 0.3 || body > 0.95) throw new IllegalArgumentException("displacementBody must be 0.3-0.95 of the candle's range: " + body);
            double range = p.doubleOr("displacementRange", 1.0);
            if (range < 0 || range > 5) throw new IllegalArgumentException("displacementRange must be 0 (no size test) to 5 times the average range: " + range);
            double buffer = p.doubleOr("stopBufferPoints", 5);
            if (buffer < 0 || buffer > 100) throw new IllegalArgumentException("stopBufferPoints must be 0-100: " + buffer);
            double risk = p.doubleOr("maxRiskPoints", 60);
            if (risk < 5 || risk > 500) throw new IllegalArgumentException("maxRiskPoints must be 5-500: " + risk);
            double rr = p.doubleOr("minRewardRisk", 2);
            if (rr < 1 || rr > 5) throw new IllegalArgumentException("minRewardRisk must be 1-5: " + rr);
            // Settings this engine does not read. A value that means "off" (blank, false, none, 0, or the default MIDPOINT stop)
            // is allowed; anything else is refused. vixMin and vixMax are not here: BacktestEngine applies them to every mode.
            for (String key : List.of("narrowRangeDays", "excludeNarrowRangeDays", "prevCandleConfirms", "openVsPrevRange", "prevRangeSweep",
                    "gapFilter", "gapPct", "gapPoints", "maxGapPct", "maxGapPoints", "entryFrom", "referenceMinutes", "referenceTime",
                    "maxTradesPerDay", "onlyOn", "breakoutStrength", "breakBufferPoints", "prevBodyMinFraction", "prevCloseFraction",
                    "skipIfGapFilled", "maxSwingPoints", "swingBars", "swingMinutes", "minRvol", "entryCandleMinutes", "followThroughPoints",
                    "minRangePoints", "maxRangePoints", "prevRangeMaxPoints", "targetR", "initialStop", "maxPrevRangeRatio", "prevRangeDays",
                    "cupMinPoints", "cupMaxPoints", "rimEnd", "pullbackTarget", "stopMode", "entryMode", "retestWindow")) {
                String v = p.stringOr(key, "").trim();
                boolean off = v.isEmpty() || v.equalsIgnoreCase("false") || v.equalsIgnoreCase("none") || v.equals("0") || v.equals("0.0")
                        || (key.equals("initialStop") && v.equalsIgnoreCase("MIDPOINT"));
                if (!off) throw new IllegalArgumentException(key + " doesn't apply to the SMC + CRT strategy");
            }
            if (p.intOr("trendSma", 0) > 0) throw new IllegalArgumentException("trendSma doesn't apply to the SMC + CRT strategy");
            if (p.doubleOr("maxStopPoints", 0) > 0) throw new IllegalArgumentException("maxStopPoints doesn't apply to the SMC + CRT strategy: use maxRiskPoints");
            if (p.doubleOr("minStopPoints", 0) > 0) throw new IllegalArgumentException("minStopPoints doesn't apply to the SMC + CRT strategy: its stop is set by the sweep");
            String far = p.stringOr("farSideRule", "STRICT").trim().toUpperCase(Locale.ROOT);
            if (!far.equals("STRICT") && !far.equals("CLOSE_BEYOND"))
                throw new IllegalArgumentException("farSideRule must be STRICT or CLOSE_BEYOND: " + far);
            String ref = p.stringOr("displacementSizeRef", "AVERAGE").trim().toUpperCase(Locale.ROOT);
            if (!ref.equals("AVERAGE") && !ref.equals("SWEEP"))
                throw new IllegalArgumentException("displacementSizeRef must be AVERAGE or SWEEP: " + ref);
            return new Settings(withUntil, gap, body, range, buffer, risk, rr, far.equals("CLOSE_BEYOND"), ref.equals("SWEEP"));
        }
    }
}

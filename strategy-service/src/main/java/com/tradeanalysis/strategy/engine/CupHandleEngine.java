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
 * Intraday cup and handle on 5-minute candles: CE on the break above the morning high after a cup and a shallow
 * handle; PE is the mirror image (an inverted cup below the morning low).
 *
 * Rules, written for CE, on completed 5-min candles:
 * - Rim: the day's highest high R on the candles before rimEnd (default 11:00).
 * - Cup: from the candle after the rim, the lowest low B. The cup is in place on the first candle at or after rimEnd
 *   whose high comes back to within rimTolerance (default 0.3) of the depth D = R − B under the rim, with D at least
 *   cupMinPoints (default 40) and at most cupMaxPoints (0 = no maximum). A close above R before that ends the day.
 * - Handle: the candles after that one. Their lowest low P must stay in the cup's upper half (P ≥ B + D/2), the
 *   handle's depth (its highest high − P) at most handleMax (default 0.5) of D, and with handleEma each handle candle
 *   must close at or above the 20-period EMA of 5-min closes. Any of these failing ends the day.
 * - Entry: the first close above R once the handle has at least 2 candles, before entryUntil (default 14:00), once a
 *   day; a close above R with a shorter handle ends the day. With directions BOTH, the earlier of the two breakouts.
 * - Stop: stopBufferPoints (default 5) below P (PE: above the handle's highest high), never more than maxStopPoints
 *   from entry when that is set. Target: targetPoints in favour when set, else cupTarget × D (0 = none). Checked on
 *   1-min candles, stop first; square-off at 15:20. trailAfterPoints protects the stop as in {@link FixedStopTrade.Protect}.
 * - Wide-day skip (maxPrevRangeRatio, 0 = off): no trade when the previous session's range (high − low) is more than
 *   maxPrevRangeRatio times the average range of the prevRangeDays (default 10) sessions before it. Big days tend to be
 *   followed by two-way sessions, where the breakout from the rim fails. Without that many earlier sessions in the
 *   data the filter can't decide and the day trades.
 *
 * Selected by {@code referenceMode=CUP_HANDLE}; see {@link BacktestEngine}. Parameters: those of
 * {@link FixedStopTrade.Basics} (directions default BOTH), rimEnd, cupMinPoints, cupMaxPoints, rimTolerance,
 * handleMax, handleEma, stopBufferPoints, cupTarget, maxPrevRangeRatio, prevRangeDays.
 */
@Component
public class CupHandleEngine {

    public static final String MODE = "CUP_HANDLE";
    static final int EMA_BARS = 20;
    static final int MIN_HANDLE_BARS = 2;
    private static final LocalTime OPEN = LocalTime.of(9, 15);

    public static boolean handles(Params params) {
        return MODE.equalsIgnoreCase(params.stringOr("referenceMode", "").trim());
    }

    /** Throws IllegalArgumentException with a readable message when the parameters don't fit this engine. */
    public static void validateParams(Params params) { Settings.from(params); }

    /** Sessions of 5-minute history needed before the first day: the wide-day skip's prevRangeDays plus the previous session. */
    static int sessionsNeeded(Params params) {
        if (!handles(params)) return 0;
        Settings s = Settings.from(params);
        return s.maxPrevRangeRatio() > 0 ? s.prevRangeDays() + 1 : 0;
    }

    public NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params,
                                                         Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, true);
    }

    /** Live use: the same rules, but a trade still open at {@code now} stays open (in openTrades). */
    public NiftyOpeningBreakoutEngine.BreakoutResult runLive(PriceSeries series, PriceSeries minutes, Params params,
                                                             Long strategyId, Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, false);
    }

    /** A breakout found on one side: the entry candle's index, the stop, the cup's depth, the rim and the cup's far end. */
    record Setup(int entryIdx, boolean call, double stop, double depth, double rim, double cupEnd) {}

    private NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                                                          Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        Basics b = cfg.basics();
        List<Candle> bars = series.candles().stream()
                .filter(c -> !c.timestamp().plus(Duration.ofMinutes(5)).isAfter(now))   // completed candles only
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        double[] ema = EmaCrossEngine.ema(bars, EMA_BARS);
        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        Map<LocalDate, int[]> dayRange = new TreeMap<>();
        for (int i = 0; i < bars.size(); i++) {
            LocalDate d = bars.get(i).timestamp().atZone(IST).toLocalDate();
            int idx = i;
            dayRange.compute(d, (k, v) -> v == null ? new int[]{idx, idx} : new int[]{v[0], idx});
        }

        List<LocalDate> sessions = new ArrayList<>(dayRange.keySet());
        Map<LocalDate, Double> sessionRange = new HashMap<>();
        dayRange.forEach((d, r) -> {
            double hi = -Double.MAX_VALUE, lo = Double.MAX_VALUE;
            for (int i = r[0]; i <= r[1]; i++) { hi = Math.max(hi, bars.get(i).high().doubleValue()); lo = Math.min(lo, bars.get(i).low().doubleValue()); }
            sessionRange.put(d, hi - lo);
        });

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

            String wide = wideDay(cfg, sessions, sessionRange, date);
            if (wide != null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", wide, 0));
                continue;
            }

            String[] why = new String[2];
            Setup ce = b.allowCe() ? setup(bars, ema, first, last, true, cfg, b, why, 0) : null;
            Setup pe = b.allowPe() ? setup(bars, ema, first, last, false, cfg, b, why, 1) : null;
            Setup s = ce == null ? pe : pe == null ? ce : (pe.entryIdx() < ce.entryIdx() ? pe : ce);
            if (s == null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", reason(b, why), 0));
                continue;
            }

            Candle entry = bars.get(s.entryIdx());
            double entrySpot = entry.close().doubleValue();
            boolean call = s.call();
            double stop = b.capStop(call, entrySpot, s.stop());
            double targetPts = b.targetPoints() > 0 ? b.targetPoints() : cfg.cupTarget() * s.depth();
            String side = call ? "CE" : "PE";
            int strike = b.underlying().strike(call, entrySpot, StrikeChoice.steps(params));
            double refHigh = call ? s.rim() : s.cupEnd(), refLow = call ? s.cupEnd() : s.rim();
            NiftyTradeLog trade = new NiftyTradeLog(strategyId, series.symbol(), date, 1, call ? "BULLISH" : "BEARISH",
                    refHigh, refLow, bars.get(first).timestamp(), entry.timestamp(), entrySpot, side, strike,
                    b.lots(), b.lotSize(), stop);
            trade.setContext(gap, b.costPerTrade());
            signals.add(new Signal(entry.timestamp(), Signal.SignalType.BUY, BigDecimal.valueOf(entrySpot), String.format(
                    "ENTRY %s | Strike %d | Cup and handle | Rim %.2f | Cup depth %.2f | Stop %.2f", side, strike, s.rim(), s.depth(), stop)));

            Exit exit = exitFor(call, stop, entrySpot, call ? entrySpot + targetPts : entrySpot - targetPts, targetPts > 0,
                    b.protect(), entry, date, oneMin, now, closeAtEnd, trade::trackStop);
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
     * Why the wide-day skip keeps {@code date} out, or null: the previous session's range is more than maxPrevRangeRatio
     * times the average of the prevRangeDays sessions before it. Null too when it's off or there's too little history.
     */
    static String wideDay(Settings cfg, List<LocalDate> sessions, Map<LocalDate, Double> range, LocalDate date) {
        if (cfg.maxPrevRangeRatio() <= 0) return null;
        int k = sessions.indexOf(date);
        int n = cfg.prevRangeDays();
        if (k < n + 1) return null;
        double prev = range.get(sessions.get(k - 1)), sum = 0;
        for (int j = k - 1 - n; j < k - 1; j++) sum += range.get(sessions.get(j));
        double avg = sum / n;
        if (avg <= 0 || prev <= cfg.maxPrevRangeRatio() * avg) return null;
        return String.format("Wide day before: the previous session's range %.2f is %.2fx the %d-session average %.2f (max %sx)",
                prev, prev / avg, n, avg, num(cfg.maxPrevRangeRatio()));
    }

    /**
     * The day's setup on one side, or null with the reason in {@code why[slot]}. Prices are read with the side's sign
     * (PE: highs become lows, negated), so the CE rules serve both sides.
     */
    static Setup setup(List<Candle> bars, double[] ema, int first, int last, boolean call, Settings cfg, Basics b,
                       String[] why, int slot) {
        double sg = call ? 1 : -1;
        int rimIdx = -1;
        double rim = 0;
        for (int i = first; i <= last; i++) {
            if (!istTime(bars.get(i)).isBefore(cfg.rimEnd())) break;
            double h = hi(bars.get(i), call);
            if (rimIdx < 0 || h > rim) { rim = h; rimIdx = i; }
        }
        if (rimIdx < 0) { why[slot] = "no candles before " + cfg.rimEnd(); return null; }

        boolean inHandle = false;
        double cupLow = Double.MAX_VALUE, handleLow = Double.MAX_VALUE, handleHigh = -Double.MAX_VALUE;
        int handleBars = 0;
        for (int i = rimIdx + 1; i <= last; i++) {
            Candle c = bars.get(i);
            LocalTime t = istTime(c);
            if (!t.isBefore(b.entryUntil()) || !t.isBefore(EOD_EXIT_TIME)) break;
            double close = sg * c.close().doubleValue(), h = hi(c, call), l = lo(c, call);
            if (!inHandle) {
                if (close > rim) { why[slot] = "broke out before a cup formed"; return null; }
                cupLow = Math.min(cupLow, l);
                double depth = rim - cupLow;
                if (!t.isBefore(cfg.rimEnd()) && depth >= cfg.cupMinPoints() && (cfg.cupMaxPoints() <= 0 || depth <= cfg.cupMaxPoints())
                        && h >= rim - cfg.rimTolerance() * depth) {
                    inHandle = true;
                    handleHigh = h;
                }
                continue;
            }
            double depth = rim - cupLow;
            if (close > rim) {
                if (handleBars < MIN_HANDLE_BARS) { why[slot] = "broke out with no handle"; return null; }
                double stop = sg * (handleLow - cfg.stopBufferPoints());
                return new Setup(i, call, stop, depth, sg * rim, sg * cupLow);
            }
            handleHigh = Math.max(handleHigh, h);
            handleLow = Math.min(handleLow, l);
            handleBars++;
            if (handleHigh - handleLow > cfg.handleMax() * depth) { why[slot] = "handle deeper than " + pct(cfg.handleMax()) + "% of the cup"; return null; }
            if (handleLow < cupLow + depth / 2) { why[slot] = "handle fell into the cup's lower half"; return null; }
            if (cfg.handleEma() && close < sg * ema[i]) { why[slot] = "handle closed beyond the " + EMA_BARS + " EMA"; return null; }
        }
        why[slot] = inHandle ? "no breakout above the rim before " + b.entryUntil()
                : "no cup of " + num(cfg.cupMinPoints()) + "+ points back to the rim after " + cfg.rimEnd();
        return null;
    }

    private static double hi(Candle c, boolean call) { return call ? c.high().doubleValue() : -c.low().doubleValue(); }
    private static double lo(Candle c, boolean call) { return call ? c.low().doubleValue() : -c.high().doubleValue(); }

    private static String reason(Basics b, String[] why) {
        if (b.allowCe() && b.allowPe()) return "No cup and handle: CE " + why[0] + "; PE " + why[1];
        return "No cup and handle: " + (b.allowCe() ? why[0] : why[1]);
    }

    private static String pct(double f) { return num(f * 100); }
    private static String num(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }

    record Settings(Basics basics, LocalTime rimEnd, double cupMinPoints, double cupMaxPoints, double rimTolerance,
                    double handleMax, boolean handleEma, double stopBufferPoints, double cupTarget,
                    double maxPrevRangeRatio, int prevRangeDays) {
        static final LocalTime DEFAULT_RIM_END = LocalTime.of(11, 0);

        static Settings from(Params p) {
            Basics b = Basics.from(p, "cup and handle");
            LocalTime rimEnd = time(p, "rimEnd", DEFAULT_RIM_END);
            if (!rimEnd.isAfter(OPEN.plusMinutes(10)))
                throw new IllegalArgumentException("rimEnd must be after 09:25, to leave candles for the rim: " + rimEnd);
            if (!rimEnd.isBefore(b.entryUntil()))
                throw new IllegalArgumentException("rimEnd must be before entryUntil (" + b.entryUntil() + "): " + rimEnd);
            double min = p.doubleOr("cupMinPoints", 40), max = p.doubleOr("cupMaxPoints", 0);
            if (min < 1 || min > 5000) throw new IllegalArgumentException("cupMinPoints must be 1-5000: " + num(min));
            if (max < 0 || max > 10000) throw new IllegalArgumentException("cupMaxPoints must be 0 (no maximum) to 10000: " + num(max));
            if (max > 0 && max < min) throw new IllegalArgumentException("cupMaxPoints must be above cupMinPoints: " + num(max));
            double tol = p.doubleOr("rimTolerance", 0.3);
            if (tol < 0 || tol > 0.5) throw new IllegalArgumentException("rimTolerance must be 0-0.5 of the cup's depth: " + tol);
            double handle = p.doubleOr("handleMax", 0.5);
            if (handle < 0.05 || handle > 0.5) throw new IllegalArgumentException("handleMax must be 0.05-0.5 of the cup's depth: " + handle);
            String emaRaw = p.stringOr("handleEma", "false").trim();
            if (!emaRaw.equalsIgnoreCase("true") && !emaRaw.equalsIgnoreCase("false"))
                throw new IllegalArgumentException("handleEma must be true or false: " + emaRaw);
            double buffer = p.doubleOr("stopBufferPoints", 5);
            if (buffer < 0 || buffer > 500) throw new IllegalArgumentException("stopBufferPoints must be 0-500: " + num(buffer));
            double target = p.doubleOr("cupTarget", 0);
            if (target < 0 || target > 5) throw new IllegalArgumentException("cupTarget must be 0 (none) to 5 times the cup's depth: " + target);
            if (target > 0 && b.targetPoints() > 0)
                throw new IllegalArgumentException("Set either targetPoints or cupTarget, not both");
            double wide = p.doubleOr("maxPrevRangeRatio", 0);
            if (wide != 0 && (wide < 1 || wide > 5))
                throw new IllegalArgumentException("maxPrevRangeRatio must be 0 (off) or 1-5 times the average range: " + wide);
            int look = p.intOr("prevRangeDays", 10);
            if (look < 3 || look > 60) throw new IllegalArgumentException("prevRangeDays must be 3-60 sessions: " + look);
            return new Settings(b, rimEnd, min, max, tol, handle, Boolean.parseBoolean(emaRaw), buffer, target, wide, look);
        }
    }
}

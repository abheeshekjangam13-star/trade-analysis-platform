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
 * Intraday moving-average crossover on 5-minute candles: CE when the fast average crosses above the slow one, PE when
 * it crosses below. referenceMode=EMA_CROSS uses exponential averages (fastEma / slowEma), SMA_CROSS simple ones
 * (fastSma / slowSma); the rules are otherwise the same.
 *
 * Rules (backtests, and paper/live trading through {@link #runLive}):
 * - EMAs of 5-min closes (fastEma, default 9; slowEma, default 21), carried across days: every loaded candle feeds
 *   them, so the history before the first trading day warms them up. Seeded with the first close. SMA_CROSS: plain
 *   averages of the last fastSma (default 9) / slowSma (default 21) closes, also across days.
 * - Entry: the first completed 5-min candle starting at or after entryFrom (default 09:45) and before entryUntil
 *   (default 14:00) on which the fast EMA crosses the slow one in an allowed direction (fast ≤ slow on the previous
 *   candle and fast > slow on this one for CE, the reverse for PE). Enter at its close, once a day.
 * - Stop: the lowest low (CE) / highest high (PE) of the last swingBars 5-min candles, the entry candle included
 *   (default 3), but never more than maxStopPoints from entry when that is set. Target: targetPoints in favour
 *   (0 = none). Checked on 1-min candles, stop first; square-off at 15:20.
 *
 * Optional retest-and-breakout entry ({@code entryMode=RETEST_BREAKOUT}, default CROSS): after the fast/slow cross,
 * the first candle whose low (CE) touches the fast average while closing above the slow one is the retest. The entry
 * is the first later candle whose high breaks above the retest candle's high, entered at its close, inside the entry
 * window. A close through the slow average before that cancels the setup, and no retest within {@code retestWindow}
 * candles of the cross means no trade. {@code stopMode=SLOW_EMA} puts the stop at the slow average instead of the swing
 * low, and {@code targetR} (when above 0) sets the target to that multiple of the stop distance.
 *
 * Selected by {@code referenceMode=EMA_CROSS} or {@code SMA_CROSS}; see {@link BacktestEngine}. Parameters: those of
 * {@link FixedStopTrade.Basics} (directions default BOTH), fastEma / slowEma (fastSma / slowSma), entryFrom, swingBars (1-20).
 */
@Component
public class EmaCrossEngine {

    public static final String MODE = "EMA_CROSS";
    public static final String SMA_MODE = "SMA_CROSS";
    /** 5-minute candles in a session (09:15-15:30). */
    static final int BARS_PER_SESSION = 75;
    private static final LocalTime DEFAULT_ENTRY_FROM = LocalTime.of(9, 45);

    public static boolean handles(Params params) {
        String m = params.stringOr("referenceMode", "").trim();
        return MODE.equalsIgnoreCase(m) || SMA_MODE.equalsIgnoreCase(m);
    }

    /** The gap filter and size a backtest of these settings runs with, or null when the strategy is not the EMA crossover. */
    public record GapSetting(String filter, double pct) {}

    public static GapSetting gapSettingOf(java.util.Map<String, String> parameters) {
        Params p = new Params(parameters == null ? java.util.Map.of() : new java.util.HashMap<>(parameters));
        if (!handles(p) || simple(p)) return null;
        String f = p.stringOr("gapFilter", "NONE").trim().toUpperCase(Locale.ROOT);
        if (f.isEmpty()) f = "NONE";
        return new GapSetting(f, gapPctOf(p, f));
    }

    /**
     * The gap size the engine runs with: none without a filter; with one, the size given, or 0.2% (the form's default)
     * when it is blank or not finite. A size that is not a number at all fails the run with or without a filter (and on
     * the SMA crossover), as the live runner's check (NiftyOpeningBreakoutEngine.validateParams) fails it, so backtest
     * and live agree. Saving refuses both.
     */
    static double gapPctOf(Params p, String gapFilter) {
        String raw = p.stringOr("gapPct", "").trim();
        double v = 0.2;
        if (!raw.isEmpty()) {
            try { v = Double.parseDouble(raw); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Gap must be a number, for example 0.2 (percent of yesterday's close)."); }
        }
        if (gapFilter.equals("NONE")) return 0;
        return raw.isEmpty() || !Double.isFinite(v) ? 0.2 : v;
    }

    /**
     * Refuses the gap settings a strategy may not be saved with. Called when a strategy is saved, never when it runs: a
     * stored strategy must keep running even if it carries a setting the engine has since retired.
     */
    public static void checkGapSettingsForSave(Params p) {
        if (!handles(p)) return;   // only the EMA and SMA crossovers have these settings; the opening-range gaps use them legitimately
        boolean sma = simple(p);
        for (String k : List.of("maxGapPct", "maxGapPoints")) {
            if (!p.stringOr(k, "").trim().isEmpty())
                throw new IllegalArgumentException(sma
                        ? "The SMA crossover has no gap settings. Remove the maximum gap."
                        : "The EMA crossover has no maximum gap. Remove the maximum gap, or use the gap-up, gap-down or flat filter.");
        }
        String gapFilter = p.stringOr("gapFilter", "NONE").trim().toUpperCase(Locale.ROOT);
        if (gapFilter.isEmpty()) gapFilter = "NONE";
        if (sma && !gapFilter.equals("NONE"))
            throw new IllegalArgumentException("The SMA crossover has no gap filter. Remove the gap filter, or use the EMA crossover.");
        if (!Set.of("NONE", "GAP_UP", "GAP_DOWN", "NOT_GAP_DOWN", "FLAT", "ANY_GAP").contains(gapFilter))
            throw new IllegalArgumentException("Gap filter '" + gapFilter + "' is not available for the EMA crossover. Choose "
                    + "gap-up, gap-down, gap either way, flat, not gap-down, or no gap filter.");
        if (!p.stringOr("gapPoints", "").trim().isEmpty())
            throw new IllegalArgumentException(sma
                    ? "The SMA crossover has no gap filter. Remove the gap settings, or use the EMA crossover."
                    : "The EMA crossover gap is a percentage of yesterday's close. Remove the points gap.");
        String pctRaw = p.stringOr("gapPct", "").trim();
        if (sma && !pctRaw.isEmpty())
            throw new IllegalArgumentException("The SMA crossover has no gap filter. Remove the gap settings, or use the EMA crossover.");
        if (!pctRaw.isEmpty()) {
            double pct;
            try { pct = Double.parseDouble(pctRaw); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Gap must be a number, for example 0.2 (percent of yesterday's close)."); }
            if (!(pct >= 0 && pct <= 5)) throw new IllegalArgumentException("Gap must be between 0% and 5% of yesterday's close.");   // also refuses NaN
            // A filter at 0% passes every gap-up (or every open), which is not what the filter promises.
            if (pct == 0 && !gapFilter.equals("NONE"))
                throw new IllegalArgumentException("A gap filter needs a gap above 0%. Enter a size (for example 0.2%), or choose no gap filter.");
        }
    }

    /** True for the simple-average version (referenceMode=SMA_CROSS). */
    public static boolean simple(Params params) {
        return SMA_MODE.equalsIgnoreCase(params.stringOr("referenceMode", "").trim());
    }

    /**
     * Sessions of 5-min history a simple average needs before the first trading day (0 for the EMA version, which
     * warms up on whatever is loaded): the slow average's candles, plus one.
     */
    public static int sessionsNeeded(Params params) {
        if (!simple(params)) return 0;
        return (int) Math.ceil(Settings.from(params).slow() / (double) BARS_PER_SESSION) + 1;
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

    private NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                                                          Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        Basics b = cfg.basics();
        // Only completed candles feed the EMAs.
        List<Candle> bars = series.candles().stream()
                .filter(c -> !c.timestamp().plus(Duration.ofMinutes(5)).isAfter(now))
                .sorted(Comparator.comparing(Candle::timestamp)).toList();
        double[] fast = cfg.simple() ? sma(bars, cfg.fast()) : ema(bars, cfg.fast());
        double[] slow = cfg.simple() ? sma(bars, cfg.slow()) : ema(bars, cfg.slow());
        String ma = cfg.simple() ? "SMA" : "EMA";
        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        // Index range of each trading day in bars.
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
            int first = e.getValue()[0], lastIdx = e.getValue()[1];
            if (first == 0) { days.add(new NiftyOpeningBreakoutEngine.DayReport(date, null, "NO_DATA", "No earlier candles to warm up the " + ma + "s", 0)); continue; }
            double prevClose = bars.get(first - 1).close().doubleValue();
            Double gap = (bars.get(first).open().doubleValue() - prevClose) / prevClose * 100;
            if (b.skipDays().contains(date.getDayOfWeek())) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", "skipDays includes " + date.getDayOfWeek(), 0));
                continue;
            }
            if (MonthEndExpiry.skips(params, date)) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", MonthEndExpiry.reason(params, date), 0));
                continue;
            }
            if (!cfg.gapFilter().equals("NONE") && !Double.isFinite(gap)) {   // no usable previous close: a filter cannot judge the gap, so the day is skipped with the reason
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, null, "SKIPPED", "No previous close to measure the gap against", 0));
                continue;
            }
            // Rounded to four decimals on purpose: an exact boundary is not lost to float error (a 0.19996% gap counts as 0.2000%).
            if (!cfg.gapAllowed(Math.round(gap * 10000) / 10000.0)) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", gapSkipReason(cfg, gap), 0));
                continue;
            }

            int entryIdx = -1;
            boolean call = false;
            if (cfg.retestBreakout()) {
                int[] hit = retestBreakoutEntry(bars, fast, slow, first, lastIdx, cfg, b);
                if (hit != null) { entryIdx = hit[0]; call = hit[1] > 0; }
            } else {
                for (int i = first; i <= lastIdx; i++) {
                    LocalTime t = istTime(bars.get(i));
                    if (t.isBefore(cfg.entryFrom())) continue;
                    if (!t.isBefore(b.entryUntil()) || !t.isBefore(EOD_EXIT_TIME)) break;
                    boolean up = fast[i - 1] <= slow[i - 1] && fast[i] > slow[i];
                    boolean down = fast[i - 1] >= slow[i - 1] && fast[i] < slow[i];
                    if (up && b.allowCe()) { entryIdx = i; call = true; break; }
                    if (down && b.allowPe()) { entryIdx = i; call = false; break; }
                }
            }
            if (entryIdx < 0) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", "No " + ma + " " + cfg.fast() + "/" + cfg.slow()
                        + (cfg.retestBreakout() ? " retest and breakout" : " crossover") + " between " + cfg.entryFrom() + " and "
                        + b.entryUntil(), 0));
                continue;
            }

            Candle entry = bars.get(entryIdx);
            double entrySpot = entry.close().doubleValue();
            double stopRaw = cfg.slowEmaStop() ? slow[entryIdx] : swingStop(bars, entryIdx, cfg.swingBars(), call);
            double stop = b.capStop(call, entrySpot, stopRaw);
            String side = call ? "CE" : "PE";
            int strike = b.underlying().strike(call, entrySpot, StrikeChoice.steps(params));
            NiftyTradeLog trade = new NiftyTradeLog(strategyId, series.symbol(), date, 1, call ? "BULLISH" : "BEARISH",
                    fast[entryIdx], slow[entryIdx], bars.get(first).timestamp(), entry.timestamp(), entrySpot, side, strike,
                    b.lots(), b.lotSize(), stop);
            trade.setContext(gap, b.costPerTrade());
            signals.add(new Signal(entry.timestamp(), Signal.SignalType.BUY, BigDecimal.valueOf(entrySpot), String.format(
                    "ENTRY %s | Strike %d | %s%d %.2f | %s%d %.2f | Stop %.2f", side, strike, ma, cfg.fast(), fast[entryIdx],
                    ma, cfg.slow(), slow[entryIdx], stop)));

            double targetPts = cfg.targetR() > 0 ? cfg.targetR() * Math.abs(entrySpot - stop) : b.targetPoints();
            Exit exit = exitFor(call, stop, entrySpot, call ? entrySpot + targetPts : entrySpot - targetPts,
                    targetPts > 0, b.protect(), entry, date, oneMin, now, closeAtEnd, trade::trackStop);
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

    /** Exponential moving average of closes, k = 2 / (n + 1), seeded with the first close. */
    static double[] ema(List<Candle> bars, int n) {
        double[] out = new double[bars.size()];
        double k = 2.0 / (n + 1);
        for (int i = 0; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            out[i] = i == 0 ? c : out[i - 1] + k * (c - out[i - 1]);
        }
        return out;
    }

    /**
     * Retest-and-breakout entry for the allowed directions: the earliest setup wins. Returns {index, +1 for CE / -1 for
     * PE}, or null when no setup completes inside the entry window.
     */
    static int[] retestBreakoutEntry(List<Candle> bars, double[] fast, double[] slow, int first, int lastIdx, Settings cfg, Basics b) {
        int[] best = null;
        if (b.allowCe()) best = pick(best, setupFor(bars, fast, slow, first, lastIdx, cfg, b, +1));
        if (b.allowPe()) best = pick(best, setupFor(bars, fast, slow, first, lastIdx, cfg, b, -1));
        return best;
    }

    /** The day report's reason for skipping a day on its opening gap, in trader words. */
    static String gapSkipReason(Settings cfg, double gap) {
        // Four decimals, the precision the check uses, so a message never shows equal numbers for a skipped day.
        String fmt = "%.4f";
        String g = String.format(fmt, gap) + "%", t = String.format(fmt, cfg.gapPct()) + "%";
        return "Gap " + g + " is " + switch (cfg.gapFilter()) {
            case "GAP_UP" -> "not a gap-up of " + t + " or more";
            case "GAP_DOWN" -> "not a gap-down of " + t + " or more";
            case "NOT_GAP_DOWN" -> "a gap-down of " + t + " or more";
            case "FLAT" -> "outside a flat open within " + t;
            case "ANY_GAP" -> "not a gap of " + t + " or more either way";
            // Saving refuses an unknown filter, so only a row stored before that check can reach here. Skipping (not
            // trading) is deliberate: the day shows as skipped with this reason rather than trading on a rule nobody set.
            default -> "not recognised: the filter '" + cfg.gapFilter() + "' is not one the EMA crossover reads, so the day is skipped";
        };
    }

    private static int[] pick(int[] best, int[] cand) {
        if (cand == null) return best;
        return best == null || cand[0] < best[0] ? cand : best;
    }

    /** One direction (d = +1 CE, -1 PE): cross, then retest of the fast average, then breakout of the retest candle's extreme. */
    private static int[] setupFor(List<Candle> bars, double[] fast, double[] slow, int first, int lastIdx, Settings cfg, Basics b, int d) {
        int cross = -1, retest = -1;
        for (int i = Math.max(first, 1); i <= lastIdx; i++) {
            LocalTime t = istTime(bars.get(i));
            if (!t.isBefore(b.entryUntil()) || !t.isBefore(EOD_EXIT_TIME)) return null;
            double close = bars.get(i).close().doubleValue();
            double high = bars.get(i).high().doubleValue(), low = bars.get(i).low().doubleValue();
            if (cross < 0) {
                boolean crossed = d > 0 ? fast[i - 1] <= slow[i - 1] && fast[i] > slow[i]
                                        : fast[i - 1] >= slow[i - 1] && fast[i] < slow[i];
                if (crossed) cross = i;
                continue;
            }
            if (retest < 0) {
                if (i - cross > cfg.retestWindow()) return null;
                if (d * (close - slow[i]) <= 0) return null;                  // closed through the slow average: setup cancelled
                boolean touched = d > 0 ? low <= fast[i] : high >= fast[i];
                if (touched) retest = i;
                continue;
            }
            if (d * (close - slow[i]) <= 0) return null;                      // cancelled before the breakout
            double retestHigh = bars.get(retest).high().doubleValue(), retestLow = bars.get(retest).low().doubleValue();
            boolean broke = d > 0 ? high > retestHigh : low < retestLow;
            if (broke && !t.isBefore(cfg.entryFrom())) return new int[]{i, d};
        }
        return null;
    }

    private static double swingStop(List<Candle> bars, int entryIdx, int swingBars, boolean call) {
        double swing = call ? Double.MAX_VALUE : -Double.MAX_VALUE;
        for (int k = Math.max(0, entryIdx - swingBars + 1); k <= entryIdx; k++)
            swing = call ? Math.min(swing, bars.get(k).low().doubleValue()) : Math.max(swing, bars.get(k).high().doubleValue());
        return swing;
    }

    /** Simple average of the last n closes; before n candles, of all of them so far. */
    static double[] sma(List<Candle> bars, int n) {
        double[] out = new double[bars.size()];
        double sum = 0;
        for (int i = 0; i < bars.size(); i++) {
            sum += bars.get(i).close().doubleValue();
            if (i >= n) sum -= bars.get(i - n).close().doubleValue();
            out[i] = sum / Math.min(i + 1, n);
        }
        return out;
    }

    private record Settings(Basics basics, boolean simple, int fast, int slow, LocalTime entryFrom, int swingBars,
                            boolean retestBreakout, int retestWindow, boolean slowEmaStop, double targetR,
                            String gapFilter, double gapPct) {
        /**
         * Whether the day's opening gap (percent of the previous close) passes gapFilter. NONE passes every day; GAP_UP
         * needs a gap of at least gapPct, GAP_DOWN a gap of at least gapPct down, NOT_GAP_DOWN anything above -gapPct,
         * FLAT a gap within gapPct either way, and ANY_GAP a gap of at least gapPct either way.
         */
        boolean gapAllowed(double gap) {
            return switch (gapFilter) {
                case "GAP_UP" -> gap >= gapPct;
                case "GAP_DOWN" -> gap <= -gapPct;
                case "NOT_GAP_DOWN" -> gap > -gapPct;
                case "FLAT" -> Math.abs(gap) <= gapPct;
                case "ANY_GAP" -> Math.abs(gap) >= gapPct;
                case "NONE" -> true;
                default -> false;   // an unknown filter skips the day rather than trading every day
            };
        }

        static Settings from(Params p) {
            boolean simple = EmaCrossEngine.simple(p);
            String fk = simple ? "fastSma" : "fastEma", sk = simple ? "slowSma" : "slowEma";
            int f = p.intOr(fk, 9), s = p.intOr(sk, 21), swing = p.intOr("swingBars", 3);
            if (f < 2 || f > 200) throw new IllegalArgumentException(fk + " must be 2-200: " + f);
            if (s <= f || s > 400) throw new IllegalArgumentException(sk + " must be above " + fk + " and at most 400: " + s);
            if (swing < 1 || swing > 20) throw new IllegalArgumentException("swingBars must be 1-20: " + swing);
            String entryMode = p.stringOr("entryMode", "CROSS").trim().toUpperCase(Locale.ROOT);
            if (!entryMode.equals("CROSS") && !entryMode.equals("RETEST_BREAKOUT"))
                throw new IllegalArgumentException("entryMode must be CROSS or RETEST_BREAKOUT: " + entryMode);
            String stopMode = p.stringOr("stopMode", "SWING").trim().toUpperCase(Locale.ROOT);
            if (!stopMode.equals("SWING") && !stopMode.equals("SLOW_EMA"))
                throw new IllegalArgumentException("stopMode must be SWING or SLOW_EMA: " + stopMode);
            int retestWindow = p.intOr("retestWindow", 12);
            if (retestWindow < 1 || retestWindow > 60) throw new IllegalArgumentException("The retest window must be 1 to 60 candles: " + retestWindow);
            double targetR = p.doubleOr("targetR", 0);
            if (targetR < 0 || targetR > 10) throw new IllegalArgumentException("The target in R must be between 0 and 10: " + targetR);
            // Retired gap settings (a maximum gap, points, a filter on the SMA) are ignored when a strategy runs, so a stored
            // strategy never stops; they are refused when the strategy is saved (checkGapSettingsForSave).
            String gapFilter = p.stringOr("gapFilter", "NONE").trim().toUpperCase(Locale.ROOT);
            if (gapFilter.isEmpty() || simple) gapFilter = "NONE";
            // No size given (or an unreadable one): 0.2%, the default the form shows, so a gap filter never runs at 0%.
            double gapPct = gapPctOf(p, gapFilter);
            Basics b = Basics.from(p, simple ? "SMA crossover" : "EMA crossover");
            LocalTime from = time(p, "entryFrom", DEFAULT_ENTRY_FROM);
            if (!from.isBefore(b.entryUntil())) throw new IllegalArgumentException("entryFrom must be before entryUntil: " + from);
            return new Settings(b, simple, f, s, from, swing, entryMode.equals("RETEST_BREAKOUT"), retestWindow,
                    stopMode.equals("SLOW_EMA"), targetR, gapFilter, gapPct);
        }
    }
}

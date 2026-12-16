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
import java.util.stream.Collectors;

import static com.tradeanalysis.strategy.engine.FixedStopTrade.*;

/**
 * Pullback continuation (lower high on a down day, higher low on an up day): after the first leg breaks out of the
 * opening range, wait for a measured pullback and enter when it rolls over in the leg's direction.
 *
 * Rules, written for PE (CE is the mirror image), on completed 5-min candles:
 * - Opening range: the referenceMinutes (default 15) from 09:15. Leg 1 starts on the first candle after it that closes
 *   below the range low (CE: above the range high). The leg's start H is the day's high up to that candle, its end L
 *   the lowest low since. One leg a day: whichever side breaks first, in an allowed direction.
 * - Pullback: a candle with a new low moves L and restarts the pullback; otherwise the highest high since L is the
 *   pullback high P, and the candle that made it the pullback candle. Retracement = (P − L) / (H − L).
 * - The setup is cancelled for the day once the retracement passes pullbackCancel (default 0.786).
 * - Entry: a candle after the pullback candle that closes below the pullback candle's low, while the leg H − L is at
 *   least legMinPoints (default 80) and the retracement is between pullbackMin (0.382) and pullbackMax (0.618).
 *   Before entryUntil (default 14:00), once a day.
 * - Stop: P (or the entry candle's high, if higher) + stopBufferPoints (default 5), never more than maxStopPoints from
 *   entry when that is set.
 * - Target: targetPoints in favour when set, else targetR × the initial risk when set, else pullbackTarget: LEG_LOW
 *   (default; the leg's end L, CE: its high) or EXTENSION (a 1:1 repeat of leg 1 from P: P − (H − L)). No trade when
 *   the entry is already past it. Checked on 1-min candles, stop first; square-off at 15:20.
 *
 * Selected by {@code referenceMode=PULLBACK}; see {@link BacktestEngine}. Parameters: those of
 * {@link FixedStopTrade.Basics} (directions default BOTH), referenceMinutes, legMinPoints, pullbackMin, pullbackMax,
 * pullbackCancel, stopBufferPoints, pullbackTarget, targetR.
 */
@Component
public class PullbackEngine {

    public static final String MODE = "PULLBACK";
    private static final LocalTime OPEN = LocalTime.of(9, 15);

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

    private NiftyOpeningBreakoutEngine.BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                                                          Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        Basics b = cfg.basics();
        Map<LocalDate, List<Candle>> byDay = series.candles().stream()
                .filter(c -> !c.timestamp().plus(Duration.ofMinutes(5)).isAfter(now))   // completed candles only
                .collect(Collectors.groupingBy(c -> c.timestamp().atZone(IST).toLocalDate(), TreeMap::new, Collectors.toList()));
        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        List<Signal> signals = new ArrayList<>();
        List<NiftyTradeLog> logs = new ArrayList<>(), openTrades = new ArrayList<>();
        List<NiftyOpeningBreakoutEngine.DayReport> days = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>(byDay.keySet());
        LocalTime rangeEnd = OPEN.plusMinutes(cfg.referenceMinutes());

        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = dates.get(i);
            if (tradeFrom != null && date.isBefore(tradeFrom)) continue;
            List<Candle> day = byDay.get(date).stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
            Double gap = null;
            if (i > 0) {
                List<Candle> prev = byDay.get(dates.get(i - 1));
                double pc = prev.stream().max(Comparator.comparing(Candle::timestamp)).orElseThrow().close().doubleValue();
                gap = (day.get(0).open().doubleValue() - pc) / pc * 100;
            }
            if (b.skipDays().contains(date.getDayOfWeek())) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", "skipDays includes " + date.getDayOfWeek(), 0));
                continue;
            }
            if (MonthEndExpiry.skips(params, date)) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "SKIPPED", MonthEndExpiry.reason(params, date), 0));
                continue;
            }
            List<Candle> range = day.stream().filter(c -> !istTime(c).isBefore(OPEN) && istTime(c).isBefore(rangeEnd)).toList();
            if (range.size() * 5 < cfg.referenceMinutes()) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", "Waiting for the opening range to complete", 0));
                continue;
            }
            double orHigh = range.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double orLow = range.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();

            Setup setup = findEntry(day, rangeEnd, orHigh, orLow, cfg);
            if (setup.entryIdx() < 0) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", setup.reason(), 0));
                continue;
            }

            boolean call = setup.call();
            Candle entry = day.get(setup.entryIdx());
            double entrySpot = entry.close().doubleValue();
            double extreme = call ? Math.min(setup.pullback(), entry.low().doubleValue()) : Math.max(setup.pullback(), entry.high().doubleValue());
            double stop = b.capStop(call, entrySpot, call ? extreme - cfg.stopBufferPoints() : extreme + cfg.stopBufferPoints());
            double risk = Math.abs(entrySpot - stop);
            double leg = Math.abs(setup.legStart() - setup.legEnd());
            double target = b.targetPoints() > 0 ? (call ? entrySpot + b.targetPoints() : entrySpot - b.targetPoints())
                    : cfg.targetR() > 0 ? (call ? entrySpot + cfg.targetR() * risk : entrySpot - cfg.targetR() * risk)
                    : cfg.extension() ? (call ? setup.pullback() + leg : setup.pullback() - leg)
                    : setup.legEnd();
            if (call ? target <= entrySpot : target >= entrySpot) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(date, gap, "NO_TRADE", "Skipped: price was already past the target at entry", 0));
                continue;
            }

            String side = call ? "CE" : "PE";
            int strike = b.underlying().strike(call, entrySpot, StrikeChoice.steps(params));
            NiftyTradeLog trade = new NiftyTradeLog(strategyId, series.symbol(), date, 1, call ? "BULLISH" : "BEARISH",
                    orHigh, orLow, range.get(0).timestamp(), entry.timestamp(), entrySpot, side, strike, b.lots(), b.lotSize(), stop);
            trade.setContext(gap, b.costPerTrade());
            signals.add(new Signal(entry.timestamp(), Signal.SignalType.BUY, BigDecimal.valueOf(entrySpot), String.format(
                    "ENTRY %s | Strike %d | Leg %.2f→%.2f | Pullback %.2f (%.0f%%) | Target %.2f | Stop %.2f", side, strike,
                    setup.legStart(), setup.legEnd(), setup.pullback(), setup.retrace() * 100, target, stop)));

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

    /** The day's entry candle (index into {@code day}, −1 for none, with why), and the leg and pullback behind it. */
    record Setup(int entryIdx, boolean call, double legStart, double legEnd, double pullback, double retrace, String reason) {
        static Setup none(String reason) { return new Setup(-1, false, 0, 0, 0, 0, reason); }
    }

    /** Walks the day's completed 5-min candles through leg 1, the pullback and the roll-over (see the class rules). */
    static Setup findEntry(List<Candle> day, LocalTime rangeEnd, double orHigh, double orLow, Settings cfg) {
        Basics b = cfg.basics();
        Boolean call = null;          // the leg's side, once the range breaks
        double start = 0, end = 0;    // H and L for PE (L and H for CE)
        double pb = Double.NaN;       // pullback extreme since the leg's end
        int pbIdx = -1;
        double dayHigh = -Double.MAX_VALUE, dayLow = Double.MAX_VALUE;
        String reason = "The opening range didn't break before " + b.entryUntil();
        for (int i = 0; i < day.size(); i++) {
            Candle c = day.get(i);
            LocalTime t = istTime(c);
            double hi = c.high().doubleValue(), lo = c.low().doubleValue(), close = c.close().doubleValue();
            dayHigh = Math.max(dayHigh, hi);
            dayLow = Math.min(dayLow, lo);
            if (t.isBefore(rangeEnd)) continue;
            if (!t.isBefore(b.entryUntil()) || !t.isBefore(EOD_EXIT_TIME)) break;

            if (call == null) {
                if (close < orLow && b.allowPe()) { call = false; start = dayHigh; end = lo; }
                else if (close > orHigh && b.allowCe()) { call = true; start = dayLow; end = hi; }
                if (call != null) reason = "No pullback into the " + pct(cfg.pullbackMin()) + "–" + pct(cfg.pullbackMax()) + "% zone turned back before " + b.entryUntil();
                continue;
            }
            double leg = Math.abs(start - end);
            // 1. Roll-over: a close beyond the pullback candle's far side, with the leg and the retracement in bounds.
            if (pbIdx >= 0 && i > pbIdx) {
                // The rolling candle's own extreme counts too: one that first pushed the pullback past the zone (or the
                // cancel level) and then closed back is not an entry.
                double pbNow = call ? Math.min(pb, lo) : Math.max(pb, hi);
                double retrace = leg == 0 ? 0 : Math.abs(pbNow - end) / leg;
                Candle pc = day.get(pbIdx);
                boolean rolled = call ? close > pc.high().doubleValue() : close < pc.low().doubleValue();
                if (rolled && leg >= cfg.legMinPoints() && retrace >= cfg.pullbackMin() && retrace <= cfg.pullbackMax())
                    return new Setup(i, call, start, end, pbNow, retrace, null);
            }
            // 2. Otherwise the candle extends the leg (restarting the pullback) or deepens the pullback.
            if (call ? hi > end : lo < end) { end = call ? hi : lo; pb = Double.NaN; pbIdx = -1; continue; }
            if (Double.isNaN(pb) || (call ? lo < pb : hi > pb)) { pb = call ? lo : hi; pbIdx = i; }
            double retrace = leg == 0 ? 0 : Math.abs(pb - end) / leg;
            if (retrace > cfg.pullbackCancel())
                return Setup.none("The pullback went past " + pct(cfg.pullbackCancel()) + "% of the leg: setup cancelled");
        }
        return Setup.none(reason);
    }

    private static String pct(double f) {
        String s = String.valueOf(Math.round(f * 1000) / 10.0);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** Opening-range settings this engine doesn't read, with their names in the strategy form. */
    private static final Map<String, String> UNUSED = new LinkedHashMap<>(Map.of(
            "referenceTime", "Reference candle", "trendSma", "Trend filter", "failedBreakoutPoints", "Failed-breakout exit",
            "narrowRangeDays", "Only after a quiet day"));

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    record Settings(Basics basics, int referenceMinutes, double legMinPoints, double pullbackMin, double pullbackMax,
                    double pullbackCancel, double stopBufferPoints, boolean extension, double targetR) {
        static Settings from(Params p) {
            Basics b = Basics.from(p, "pullback");
            int ref = p.intOr("referenceMinutes", 15);
            if (ref < 5 || ref > 60 || ref % 5 != 0) throw new IllegalArgumentException("Reference range (minutes) must be a multiple of 5 from 5 to 60, not " + ref);
            double leg = p.doubleOr("legMinPoints", 80);
            if (leg <= 0 || leg > 3000) throw new IllegalArgumentException("Min leg must be above 0 and at most 3,000 points, not " + trim(leg));
            double min = p.doubleOr("pullbackMin", 0.382), max = p.doubleOr("pullbackMax", 0.618), cancel = p.doubleOr("pullbackCancel", 0.786);
            if (min <= 0 || min >= max) throw new IllegalArgumentException("Pullback zone from must be above 0 and below Pullback zone to, not " + trim(min));
            if (max >= cancel) throw new IllegalArgumentException("Pullback zone to must be below Cancel past, not " + trim(max));
            if (cancel > 1) throw new IllegalArgumentException("Cancel past must be at most 1 (the whole leg), not " + trim(cancel));
            double buffer = p.doubleOr("stopBufferPoints", 5);
            if (buffer < 0 || buffer > 500) throw new IllegalArgumentException("Stop buffer must be 0 to 500 points, not " + trim(buffer));
            String tgt = p.stringOr("pullbackTarget", "LEG_LOW").trim().toUpperCase(Locale.ROOT);
            if (tgt.isEmpty()) tgt = "LEG_LOW";
            if (!Set.of("LEG_LOW", "EXTENSION").contains(tgt))
                throw new IllegalArgumentException("Pullback target must be the leg's end (LEG_LOW) or a 1:1 repeat of the leg (EXTENSION), not " + tgt);
            double r = p.doubleOr("targetR", 0);
            if (r < 0 || r > 20) throw new IllegalArgumentException("Target (× risk) must be 0 (off) to 20, not " + trim(r));
            if (r > 0 && b.targetPoints() > 0) throw new IllegalArgumentException("Set Target in points or in × risk, not both");
            if ((r > 0 || b.targetPoints() > 0) && !p.stringOr("pullbackTarget", "").isBlank())
                throw new IllegalArgumentException("Pullback target is used only without a Target: clear one of them");
            // Opening-range settings this engine doesn't use: refused rather than silently ignored.
            if (p.doubleOr("earlyExitPoints", 0) > 0 || !p.stringOr("earlyExitCandles", "").isBlank())
                throw new IllegalArgumentException(NiftyOpeningBreakoutEngine.EARLY_EXIT_ONLY);
            for (Map.Entry<String, String> k : UNUSED.entrySet())
                if (!p.stringOr(k.getKey(), "").isBlank())
                    throw new IllegalArgumentException(k.getValue() + " (" + k.getKey() + ") isn't used by the pullback strategy: clear it");
            if (Boolean.parseBoolean(p.stringOr("prevCandleConfirms", "false").trim()))
                throw new IllegalArgumentException("Yesterday's candle confirms (prevCandleConfirms) isn't used by the pullback strategy: clear it");
            if (!p.stringOr("entryFrom", "").isBlank())
                throw new IllegalArgumentException("Entry from isn't used by the pullback strategy (it looks for entries from the end of the opening range): clear it");
            return new Settings(b, ref, leg, min, max, cancel, buffer, tgt.equals("EXTENSION"), r);
        }
    }
}

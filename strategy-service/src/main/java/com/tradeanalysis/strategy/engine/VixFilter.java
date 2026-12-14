package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.dto.Signal;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/**
 * Trade only when India VIX is in a range, in every reference mode.
 * <p>
 * Strategy parameters {@code vixMin} and {@code vixMax} (optional; blank or 0 = no limit): no new entries on a day
 * whose India VIX opened (09:15) below vixMin or above vixMax. The 09:15 value is known before the first entry
 * (09:20), so backtests use nothing live trading wouldn't have had.
 * <ul>
 *   <li>Backtests ({@link BacktestEngine}): the day's trades are dropped and the day is reported SKIPPED with why.
 *       No position is held overnight, so dropping a whole day is the same as never trading it.</li>
 *   <li>Paper/live trading (LiveStrategyRunner): new entries are refused, like the max day loss refuses them; a
 *       position already open stays managed by its strategy (its stop and exits carry on).</li>
 * </ul>
 * When India VIX isn't available for a day the filter can't decide, so the strategy trades as it would without it
 * (backtest days say so).
 */
public final class VixFilter {

    public static final String MIN = "vixMin";
    public static final String MAX = "vixMax";
    /** India VIX candles, as market-data names them. */
    public static final String SYMBOL = "INDIA VIX";
    static final String UNAVAILABLE = "India VIX unavailable, VIX filter not applied";

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Logger log = LoggerFactory.getLogger(VixFilter.class);

    private VixFilter() {}

    /** vixMin, or null when not set (blank or 0). */
    public static Double min(Params params) { return limit(params, MIN); }

    /** vixMax, or null when not set (blank or 0). */
    public static Double max(Params params) { return limit(params, MAX); }

    /** Whether the strategy sets either limit. */
    public static boolean enabled(Params params) { return min(params) != null || max(params) != null; }

    /** Checks both settings: numbers from 0 to 100, and vixMin below vixMax when both are set. */
    public static void validate(Params params) {
        Double lo = min(params), hi = max(params);   // both read, so a bad value in either is reported
        if (lo != null && hi != null && lo >= hi)
            throw new IllegalArgumentException(MIN + " (" + trim(lo) + ") must be below " + MAX + " (" + trim(hi) + ")");
    }

    private static Double limit(Params params, String key) {
        String raw = params.stringOr(key, "").trim();
        if (raw.isEmpty()) return null;
        double v;
        try { v = Double.parseDouble(raw); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(key + " must be a number (India VIX level): " + raw); }
        if (v < 0 || v > 100 || Double.isNaN(v)) throw new IllegalArgumentException(key + " must be between 0 and 100: " + raw);
        return v == 0 ? null : v;
    }

    /** Why the strategy takes no new entry at this India VIX, or null when it may (no limit hit, or VIX unknown). */
    public static String refusal(Params params, Double vix) {
        if (vix == null) return null;
        Double lo = min(params), hi = max(params);
        if (lo != null && vix < lo) return "India VIX " + trim(vix) + " below " + MIN + " " + trim(lo);
        if (hi != null && vix > hi) return "India VIX " + trim(vix) + " above " + MAX + " " + trim(hi);
        return null;
    }

    /** India VIX at each day's open from {@code from} to {@code until} (inclusive); empty when it can't be had. */
    public static Map<LocalDate, Double> dailyOpens(MarketDataClient md, LocalDate from, LocalDate until) {
        Map<LocalDate, Double> out = new TreeMap<>();
        try {
            PriceSeries s = CandleMemo.getRange(md, SYMBOL, Interval.DAY_1, from.atStartOfDay(IST).toInstant(),
                    until.plusDays(1).atStartOfDay(IST).toInstant().minusSeconds(1));
            for (Candle c : s.candles()) out.put(c.timestamp().atZone(IST).toLocalDate(), c.open().doubleValue());
        } catch (RuntimeException e) {
            log.warn("VIX_FILTER India VIX not available for {}..{}: {}", from, until, e.getMessage());
        }
        return out;
    }

    /** Today's India VIX at the open (its first 5-minute candle, else today's daily candle); null when not available yet. */
    public static Double todayOpen(MarketDataClient md, LocalDate today, Instant now) {
        Instant start = today.atStartOfDay(IST).toInstant();
        for (Interval iv : List.of(Interval.MINUTE_5, Interval.DAY_1)) {
            try {
                PriceSeries s = CandleMemo.getRange(md, SYMBOL, iv, start, now);
                Optional<Candle> first = s.candles().stream()
                        .filter(c -> today.equals(c.timestamp().atZone(IST).toLocalDate()))
                        .min(Comparator.comparing(Candle::timestamp));
                if (first.isPresent()) return first.get().open().doubleValue();
            } catch (RuntimeException e) {
                log.debug("VIX_FILTER no {} India VIX for {}: {}", iv, today, e.getMessage());
            }
        }
        return null;
    }

    /**
     * A backtest's result with the VIX filter applied: on days India VIX opened outside the range the trades and signals
     * are dropped and the day is reported SKIPPED with why; days already skipped for another reason are left as they are.
     */
    public static NiftyOpeningBreakoutEngine.BreakoutResult apply(NiftyOpeningBreakoutEngine.BreakoutResult r, Params params,
                                                                  Map<LocalDate, Double> vix) {
        if (!enabled(params)) return r;
        Map<LocalDate, String> skip = new HashMap<>();
        List<NiftyOpeningBreakoutEngine.DayReport> days = new ArrayList<>(r.days().size());
        for (NiftyOpeningBreakoutEngine.DayReport d : r.days()) {
            if ("SKIPPED".equals(d.status()) || "NO_DATA".equals(d.status())) { days.add(d); continue; }
            Double v = vix.get(d.date());
            String why = refusal(params, v);
            if (why != null) {
                skip.put(d.date(), why);
                days.add(new NiftyOpeningBreakoutEngine.DayReport(d.date(), d.gapPercent(), "SKIPPED", why, 0));
            } else if (v == null) {
                days.add(new NiftyOpeningBreakoutEngine.DayReport(d.date(), d.gapPercent(), d.status(),
                        d.reason() == null || d.reason().isBlank() ? UNAVAILABLE : d.reason() + ". " + UNAVAILABLE, d.trades()));
            } else {
                days.add(d);
            }
        }
        // Trades on a day the day reports don't list (shouldn't happen) are judged by the same rule.
        for (NiftyTradeLog t : r.tradeLogs())
            if (!skip.containsKey(t.getTradeDate())) {
                String why = refusal(params, vix.get(t.getTradeDate()));
                if (why != null) skip.put(t.getTradeDate(), why);
            }
        if (skip.isEmpty()) return new NiftyOpeningBreakoutEngine.BreakoutResult(r.signals(), r.tradeLogs(), days, r.openTrades(), r.sides());
        List<NiftyTradeLog> trades = r.tradeLogs().stream().filter(t -> !skip.containsKey(t.getTradeDate())).toList();
        List<NiftyTradeLog> open = r.openTrades().stream().filter(t -> !skip.containsKey(t.getTradeDate())).toList();
        List<Signal> signals = r.signals().stream()
                .filter(s -> s.timestamp() == null || !skip.containsKey(s.timestamp().atZone(IST).toLocalDate())).toList();
        return new NiftyOpeningBreakoutEngine.BreakoutResult(signals, trades, days, open, r.sides());
    }

    static String trim(double v) {
        double r = Math.round(v * 100) / 100.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
}

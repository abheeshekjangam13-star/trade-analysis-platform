package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Opening-range day filters on the previous session (both off by default):
 * - openVsPrevRange BELOW | ABOVE | INSIDE | OUTSIDE: trade only when today's 09:15 open is below the previous
 *   session's low, above its high, inside its high-low range, or outside it;
 * - prevCandleConfirms (false): CE only after a green session (close above open), PE only after a red one;
 * - prevRangeSweep (false): PE only when the reference range traded above the previous session's high, CE only when it
 *   traded below its low (a failed sweep of yesterday's extreme: trapped breakout traders fuel the reversal).
 * The previous session is the last trading day in the data before today (its first candle's open, its last close).
 */
record PrevSessionFilter(String openVsPrevRange, boolean confirms, boolean sweep) {

    static final Set<String> OPEN_MODES = Set.of("BELOW", "ABOVE", "INSIDE", "OUTSIDE");

    static PrevSessionFilter from(Params p) {
        String open = p.stringOr("openVsPrevRange", "").trim().toUpperCase(Locale.ROOT);
        if (!open.isEmpty() && !OPEN_MODES.contains(open))
            throw new IllegalArgumentException("openVsPrevRange must be BELOW, ABOVE, INSIDE or OUTSIDE: " + open);
        String confirms = p.stringOr("prevCandleConfirms", "false").trim().toLowerCase(Locale.ROOT);
        if (!confirms.equals("true") && !confirms.equals("false"))
            throw new IllegalArgumentException("prevCandleConfirms must be true or false: " + confirms);
        String sweep = p.stringOr("prevRangeSweep", "false").trim().toLowerCase(Locale.ROOT);
        if (!sweep.equals("true") && !sweep.equals("false"))
            throw new IllegalArgumentException("prevRangeSweep must be true or false: " + sweep);
        return new PrevSessionFilter(open, confirms.equals("true"), sweep.equals("true"));
    }

    boolean on() { return !openVsPrevRange.isEmpty() || confirms || sweep; }

    /** Why the day doesn't trade at all, or null. Needs the previous session (null = none in the data). */
    String dayBlock(List<Candle> prevSession, double open) {
        if (openVsPrevRange.isEmpty()) return null;
        if (prevSession == null || prevSession.isEmpty()) return "No previous session in the data";
        double hi = prevSession.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
        double lo = prevSession.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
        boolean ok = switch (openVsPrevRange) {
            case "BELOW" -> open < lo;
            case "ABOVE" -> open > hi;
            case "INSIDE" -> open >= lo && open <= hi;
            default -> open < lo || open > hi;
        };
        if (ok) return null;
        String want = switch (openVsPrevRange) {
            case "BELOW" -> "below the previous session's low";
            case "ABOVE" -> "above the previous session's high";
            case "INSIDE" -> "inside the previous session's range";
            default -> "outside the previous session's range";
        };
        return String.format("Opened %.2f, not %s (%.2f-%.2f)", open, want, lo, hi);
    }

    /**
     * Whether the reference range swept the previous session's extreme on the trade's side: PE needs refHigh above its
     * high, CE refLow below its low. Always true when prevRangeSweep is off.
     */
    boolean sweptFor(List<Candle> prevSession, double refHigh, double refLow, boolean call) {
        if (!sweep) return true;
        if (prevSession == null || prevSession.isEmpty()) return false;
        return call ? refLow < prevSession.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow()
                    : refHigh > prevSession.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
    }

    /** Whether the previous session's colour allows CE (green) / PE (red); always true when prevCandleConfirms is off. */
    boolean allows(List<Candle> prevSession, boolean call) {
        if (!confirms) return true;
        if (prevSession == null || prevSession.isEmpty()) return false;
        List<Candle> s = prevSession.stream().sorted(Comparator.comparing(Candle::timestamp)).toList();
        double o = s.get(0).open().doubleValue(), c = s.get(s.size() - 1).close().doubleValue();
        return call ? c > o : c < o;
    }
}

package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Entry guards shared by the opening-range, previous-day and CPR breakouts: they refuse one breakout entry and leave the
 * rest of the day's rules alone. A refused breakout is not entered late; the next entry needs a fresh cross, as with
 * breakoutStrength. Paper and live use the same engines, so they apply there too.
 * <ul>
 *   <li>{@code skipIfGapFilled} (false): on a day that opened above the previous session's close, no CE once the index
 *       has traded at or below that close (the gap has filled), up to and including the breakout candle. A gap-down
 *       day is the mirror for PE (traded at or above the close). A CE on a gap-down day, or a PE on a gap-up day, is
 *       not affected.</li>
 *   <li>{@code maxSwingPoints} (0 = off, up to 2000) with {@code swingMinutes} (15; a multiple of 5 from 5 to 120):
 *       no entry when, in the {@code swingMinutes} of 5-min candles up to and including the breakout candle, the index
 *       fell this many points from a high to a later low (CE), or rose this many from a low to a later high (PE): the
 *       breakout comes straight out of a V-reversal. A candle's own high and low count as a fall (CE) or a rise (PE),
 *       since a 5-min candle doesn't say which came first.</li>
 * </ul>
 */
public final class EntryGuard {

    static final String GAP_FILLED = "skipIfGapFilled", SWING = "maxSwingPoints", SWING_MINUTES = "swingMinutes";
    static final int DEFAULT_SWING_MINUTES = 15;

    private final boolean gapFilled;
    private final double maxSwing;
    private final int swingMinutes;

    private EntryGuard(boolean gapFilled, double maxSwing, int swingMinutes) {
        this.gapFilled = gapFilled; this.maxSwing = maxSwing; this.swingMinutes = swingMinutes;
    }

    /** Throws IllegalArgumentException when the settings are not valid. */
    public static void validate(Params p) { from(p); }

    /** The guards a strategy has; {@link #on()} is false when none is set. */
    public static EntryGuard from(Params p) {
        String gf = p.stringOr(GAP_FILLED, "").trim();
        if (!gf.isEmpty() && !gf.equalsIgnoreCase("true") && !gf.equalsIgnoreCase("false"))
            throw new IllegalArgumentException(GAP_FILLED + " must be true or false: " + gf);
        double swing = p.doubleOr(SWING, 0);
        if (swing < 0 || swing > 2000) throw new IllegalArgumentException(SWING + " must be 0 (off) to 2000: " + swing);
        boolean hasMinutes = !p.stringOr(SWING_MINUTES, "").isBlank();
        if (hasMinutes && swing == 0) throw new IllegalArgumentException(SWING_MINUTES + " needs " + SWING);
        int minutes = p.intOr(SWING_MINUTES, DEFAULT_SWING_MINUTES);
        if (minutes < 5 || minutes > 120 || minutes % 5 != 0)
            throw new IllegalArgumentException(SWING_MINUTES + " must be a multiple of 5 from 5 to 120: " + minutes);
        return new EntryGuard(Boolean.parseBoolean(gf), swing, minutes);
    }

    public boolean on() { return gapFilled || maxSwing > 0; }

    /**
     * Why this breakout entry is refused, or null when it may enter.
     *
     * @param day       today's 5-min candles in time order (from 09:15)
     * @param entry     the breakout candle (its close is the entry)
     * @param call      true for a CE entry, false for PE
     * @param prevClose the previous session's close (null when unknown: the gap rule then doesn't apply)
     */
    public String refusal(List<Candle> day, Candle entry, boolean call, Double prevClose) {
        return refusal(day, entry, call, prevClose, Duration.ofMinutes(5));
    }

    /**
     * {@link #refusal(List, Candle, boolean, Double)} for an entry candle of {@code length} (entryCandleMinutes): the
     * rules look at {@code day}'s candles up to the entry candle's close. With 3-minute entries the engines pass the
     * day's 1-minute candles, so nothing after the close is seen.
     */
    public String refusal(List<Candle> day, Candle entry, boolean call, Double prevClose, Duration length) {
        Instant close = entry.timestamp().plus(length);
        if (gapFilled && prevClose != null && !day.isEmpty()) {
            double open = day.get(0).open().doubleValue();
            boolean gapUp = open > prevClose, gapDown = open < prevClose;
            if (call ? gapUp : gapDown) {
                for (Candle c : day) {
                    if (!c.timestamp().isBefore(close)) break;
                    double px = call ? c.low().doubleValue() : c.high().doubleValue();
                    if (call ? px <= prevClose : px >= prevClose)
                        return String.format("Gap filled: the index traded %.2f, %s the previous close %.2f, before the %s breakout",
                                px, call ? "at or below" : "at or above", prevClose, call ? "CE" : "PE");
                }
            }
        }
        if (maxSwing > 0) {
            Instant from = close.minus(Duration.ofMinutes(swingMinutes));
            double extreme = Double.NaN, swing = 0;   // CE: highest high so far; PE: lowest low so far
            for (Candle c : day) {
                if (c.timestamp().isBefore(from)) continue;
                if (!c.timestamp().isBefore(close)) break;
                double hi = c.high().doubleValue(), lo = c.low().doubleValue();
                if (call) {
                    extreme = Double.isNaN(extreme) ? hi : Math.max(extreme, hi);
                    swing = Math.max(swing, extreme - lo);
                } else {
                    extreme = Double.isNaN(extreme) ? lo : Math.min(extreme, lo);
                    swing = Math.max(swing, hi - extreme);
                }
            }
            if (swing >= maxSwing)
                return String.format("V-reversal: the index %s %.2f points in the %d minutes up to the %s breakout (max %s)",
                        call ? "fell" : "rose", swing, swingMinutes, call ? "CE" : "PE", num(maxSwing));
        }
        return null;
    }

    private static String num(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}

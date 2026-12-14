package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;

import com.tradeanalysis.common.dto.PriceSeries;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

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
 *   <li>{@code minRvol} (0 = off, 0.1 to 10) with {@code rvolDays} (20; 5 to 60): no entry when the relative volume of
 *       the 5-min candle the entry closes on is below minRvol. RVOL is that candle's volume over the average volume of
 *       the same 5-min slot (e.g. 09:20) in the previous rvolDays sessions; the time-of-day average keeps the busy open
 *       and close from skewing it. The index has no volume, so the volume is the index future's (NIFTY FUT,
 *       BANKNIFTY FUT), copied onto the 5-min candles by {@link FuturesVolume} and handed over with
 *       {@link #withVolumes}. With 3-minute entries it is the last 5-min candle closed by the entry's close. When the
 *       volume isn't known (no futures candle, or fewer than {@link #MIN_RVOL_SESSIONS} earlier sessions with one) the
 *       rule can't decide and the entry goes ahead, as the VIX filter does.</li>
 * </ul>
 */
public final class EntryGuard {

    static final String GAP_FILLED = "skipIfGapFilled", SWING = "maxSwingPoints", SWING_MINUTES = "swingMinutes";
    static final String MIN_RVOL = "minRvol", RVOL_DAYS = "rvolDays";
    static final int DEFAULT_SWING_MINUTES = 15, DEFAULT_RVOL_DAYS = 20;
    /** Fewer earlier sessions with a volume for the slot than this, and RVOL is unknown. */
    static final int MIN_RVOL_SESSIONS = 5;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Duration FIVE = Duration.ofMinutes(5);

    private final boolean gapFilled;
    private final double maxSwing;
    private final int swingMinutes;
    private final double minRvol;
    private final int rvolDays;
    /** Futures volume of each 5-min slot, by session (oldest first); empty until {@link #withVolumes}. */
    private final NavigableMap<LocalDate, Map<LocalTime, Long>> volumes;

    private EntryGuard(boolean gapFilled, double maxSwing, int swingMinutes, double minRvol, int rvolDays,
                       NavigableMap<LocalDate, Map<LocalTime, Long>> volumes) {
        this.gapFilled = gapFilled; this.maxSwing = maxSwing; this.swingMinutes = swingMinutes;
        this.minRvol = minRvol; this.rvolDays = rvolDays; this.volumes = volumes;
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
        double rvol = p.doubleOr(MIN_RVOL, 0);
        if (rvol != 0 && (rvol < 0.1 || rvol > 10 || Double.isNaN(rvol)))
            throw new IllegalArgumentException(MIN_RVOL + " must be 0 (off) or 0.1 to 10: " + rvol);
        boolean hasDays = !p.stringOr(RVOL_DAYS, "").isBlank();
        if (hasDays && rvol == 0) throw new IllegalArgumentException(RVOL_DAYS + " needs " + MIN_RVOL);
        int days = p.intOr(RVOL_DAYS, DEFAULT_RVOL_DAYS);
        if (days < MIN_RVOL_SESSIONS || days > 60)
            throw new IllegalArgumentException(RVOL_DAYS + " must be " + MIN_RVOL_SESSIONS + " to 60: " + days);
        return new EntryGuard(Boolean.parseBoolean(gf), swing, minutes, rvol, days, new TreeMap<>());
    }

    public boolean on() { return gapFilled || maxSwing > 0 || minRvol > 0; }

    /** Whether the strategy sets minRvol (never throws: a bad value is reported by {@link #validate}). */
    public static boolean rvolOn(Params p) {
        try { return p.doubleOr(MIN_RVOL, 0) > 0; } catch (RuntimeException e) { return false; }
    }

    /** Sessions of history minRvol needs before the first trading day (0 when off; never throws). */
    public static int rvolSessions(Params p) {
        if (!rvolOn(p)) return 0;
        try { return Math.max(MIN_RVOL_SESSIONS, Math.min(60, p.intOr(RVOL_DAYS, DEFAULT_RVOL_DAYS))); }
        catch (RuntimeException e) { return DEFAULT_RVOL_DAYS; }
    }

    /**
     * This guard with the volume of {@code five}'s 5-min candles (the futures volume {@link FuturesVolume} put there),
     * which minRvol compares. Candles with no volume are left out. The same guard when minRvol is off.
     */
    public EntryGuard withVolumes(PriceSeries five) {
        if (minRvol <= 0 || five == null) return this;
        NavigableMap<LocalDate, Map<LocalTime, Long>> v = new TreeMap<>();
        for (Candle c : five.candles()) {
            if (c.volume() <= 0) continue;
            ZonedDateTime z = c.timestamp().atZone(IST);
            v.computeIfAbsent(z.toLocalDate(), d -> new HashMap<>()).put(z.toLocalTime(), c.volume());
        }
        return new EntryGuard(gapFilled, maxSwing, swingMinutes, minRvol, rvolDays, v);
    }

    /**
     * RVOL of the 5-min candle that closed last at {@code close}: its volume over the average of the same slot in the
     * previous rvolDays sessions that have one. Null when it isn't known.
     */
    Double rvol(Instant close) {
        long step = FIVE.getSeconds();
        Instant slot = Instant.ofEpochSecond(Math.floorDiv(close.getEpochSecond(), step) * step).minus(FIVE);
        ZonedDateTime z = slot.atZone(IST);
        LocalDate day = z.toLocalDate();
        LocalTime time = z.toLocalTime();
        Long now = volumes.getOrDefault(day, Map.of()).get(time);
        if (now == null) return null;
        long sum = 0;
        int n = 0;
        for (LocalDate d : volumes.headMap(day, false).descendingKeySet()) {
            Long v = volumes.get(d).get(time);
            if (v == null) continue;
            sum += v;
            if (++n == rvolDays) break;
        }
        if (n < MIN_RVOL_SESSIONS) return null;
        return now / (sum / (double) n);
    }

    /**
     * The gap-fill rule (skipIfGapFilled), shared by {@link #refusal} and the Trading page: on a day that opened at
     * {@code open} beyond {@code prevClose} in {@code call}'s direction (CE: a gap up), the first of {@code candles}
     * starting before {@code until} whose low (CE) / high (PE) reached the previous close; null when none did, the day
     * has no such gap, or the rule is off.
     */
    private Candle filledBy(List<Candle> candles, boolean call, Double prevClose, double open, Instant until) {
        if (!gapFilled || prevClose == null) return null;
        if (call ? !(open > prevClose) : !(open < prevClose)) return null;
        for (Candle c : candles) {
            if (until != null && !c.timestamp().isBefore(until)) break;
            if (call ? c.low().doubleValue() <= prevClose : c.high().doubleValue() >= prevClose) return c;
        }
        return null;
    }

    /**
     * skipIfGapFilled, for the Trading page: why {@code call}'s side is off for the rest of today because today's gap in
     * its direction (from the 09:15 {@code open}) has already filled back to the previous close in {@code daySoFar}
     * (completed candles), or null.
     */
    public String gapFilledOff(List<Candle> daySoFar, boolean call, Double prevClose, double open) {
        if (filledBy(daySoFar, call, prevClose, open, null) == null) return null;
        return "the gap " + (call ? "up" : "down") + " filled back to yesterday's last price "
                + NiftyOpeningBreakoutEngine.DaySides.pts(prevClose) + (call ? ", so no CE for the rest of the day" : ", so no PE for the rest of the day");
    }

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
        Candle fill = day.isEmpty() ? null : filledBy(day, call, prevClose, day.get(0).open().doubleValue(), close);
        if (fill != null) {
            double px = call ? fill.low().doubleValue() : fill.high().doubleValue();
            return String.format("Gap filled: the index traded %.2f, %s yesterday's last price %.2f, before the %s breakout",
                    px, call ? "at or below" : "at or above", prevClose, call ? "CE" : "PE");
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
        if (minRvol > 0) {
            Double r = rvol(close);
            if (r != null && r < minRvol)
                return String.format("Low volume: RVOL %.2f below minRvol %s (futures volume against its %d-session average for the slot) before the %s breakout",
                        r, num(minRvol), rvolDays, call ? "CE" : "PE");
        }
        return null;
    }

    private static String num(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}

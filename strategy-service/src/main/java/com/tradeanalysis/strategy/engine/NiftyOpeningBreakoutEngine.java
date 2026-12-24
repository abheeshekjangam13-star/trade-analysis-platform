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

/**
 * Nifty 50 Opening Range Breakout on the first 5-minute candle (09:15–09:20 IST).
 *
 * Rules encoded:
 * - Reference candle: 09:15 IST 5-min bar → record refHigh, refLow
 * - Bullish entry:  close > refHigh (fresh cross, prev close ≤ refHigh) → buy CE at ATM−50
 * - Bearish entry:  close < refLow  (fresh cross, prev close ≥ refLow)  → buy PE at ATM+50
 * - ATM = round(spot / 50) × 50
 * - Initial SL (both directions) = reference-candle midpoint (refHigh + refLow) / 2, set when the order is placed
 * - Trailing SL after each completed block of {@code trailMinutes} 1-min candles (aligned to 09:15):
 *   CE sl = max(sl, block low), PE sl = min(sl, block high) (see {@link TrailingStopLoss});
 *   the breakout candle itself never feeds the stop
 * - SL hit: CE when spot trades ≤ sl, PE when spot trades ≥ sl, checked against each 1-min candle's
 *   low/high as a stand-in for ticks; filled at the stop, or at the open if the candle gapped through.
 *   If 1-min data is missing for a 5-min window, the hit is checked on the 5-min candle and the stop is not trailed
 * - Optional target: exit when spot moves {@code targetPoints} in favour (SL is checked first within a candle)
 * - Optional gap filter on the 09:15 open vs the previous session's close
 * - Candles still forming at {@code now} are ignored
 * - EOD square-off at 15:20 IST regardless
 * - Max {@code maxTradesPerDay} trades per day, max 1 open position at a time
 * - Second entry only on fresh breakout after position is closed
 *
 * Parameters (defaults reproduce the original rules):
 *   lots (2), directions BOTH|CE|PE (BOTH), maxTradesPerDay (2), trailMinutes (1; 0 = no candle trail, only the breakeven move),
 *   targetPoints (0 = none), gapFilter NONE|GAP_UP|GAP_DOWN|ANY_GAP|FLAT|NOT_GAP_DOWN (NONE; NOT_GAP_DOWN skips
 *   days that open the threshold or more below the previous close, flat and gap-up days trade), gap threshold as gapPct (0.2) in %
 *   of the previous close, or gapPoints in NIFTY points (set one, not both),
 *   costPerTrade in ₹ per round trip for the whole quantity (0),
 *   entryFrom HH:mm IST (unset = no limit): only 5-min candles starting at or after this time may open a
 *   trade; the breakout must still be fresh (previous close ≤ refHigh) on that candle,
 *   entryUntil HH:mm IST (unset = no limit): only 5-min candles starting before this time may open a trade,
 *   maxGapPct (0 = off): skip the day when |gap| ≥ this many %, or maxGapPoints: ≥ this many points (one, not both),
 *   trailAfterPoints (0 = trail from the start): keep the stop at the reference midpoint until spot has
 *   moved this many points in favour of the entry, then trail as usual,
 *   breakevenOnTrail (false): when that happens, also lift the stop to the entry price,
 *   breakevenLockPoints (0): with breakevenOnTrail, put that stop this many points beyond entry in the trade's
 *   favour (CE entry + x, PE entry − x) so a trade that comes back still closes in profit,
 *   failedBreakoutPoints (0 = off; needs trailAfterPoints): before the stop starts trailing, exit at the close of a 5-min candle
 *   that closes back inside the reference range by more than this many points (CE: close < refHigh − x,
 *   PE: close > refLow + x),
 *   earlyExitPoints (0 = off): exit at the close of a 5-min candle, within the first earlyExitCandles candles after entry,
 *   that is at least this many points against the entry price (CE: entry − close, PE: close − entry),
 *   earlyExitCandles (3): how many 5-min candles after entry the early-exit check runs for,
 *   maxStopPoints (0 = off): initial stop is the closer of the reference midpoint and entry ∓ this many points,
 *   referenceTime (09:15): start of the 5-min reference candle (e.g. 10:45); breakouts are looked for after it,
 *   initialStop (MIDPOINT): MIDPOINT of the reference candle, or OPPOSITE side (CE → reference low, PE → reference high),
 *   onlyOn (none): yyyy-MM-dd — trade on this date only,
 *   skipDays (none): comma-separated weekdays not to trade, e.g. "THU" or "MON,FRIDAY" (case-insensitive;
 *   3-letter or full names). A skipped day still supplies the previous close for the next day's gap,
 *   onlyMonthEndExpiry (false): true = trades on the month-end expiry day only (the opposite of skipMonthEndExpiry).
 *   skipMonthEndExpiry (false): true = no trades on the month-end expiry day (last Tuesday, moved earlier for a
 *   holiday; see {@link MonthEndExpiry}), in every reference mode,
 *   referenceMinutes (5): length of the reference range from referenceTime, a multiple of 5 up to 60 (15 = the
 *   first 15-min candle, 09:15–09:30, built from the three 5-min candles); breakouts are looked for after it,
 *   directions WITH_GAP: CE only on a gap-up open, PE only on a gap-down open (pair with gapFilter ANY_GAP),
 *   initialStop BREAKOUT_CANDLE: CE → low of the 5-min breakout candle, PE → its high,
 *   targetR (0 = off; not with targetPoints): target at this multiple of the initial risk |entry − initial stop|,
 *   trailAfterR (0 = off; not with trailAfterPoints): like trailAfterPoints, with the trigger at this multiple of
 *   the initial risk,
 *   breakoutStrength (0 = off, 0–1): the breakout candle must close in this top fraction of its range for CE
 *   ((close − low) / (high − low) ≥ x), or bottom fraction for PE; a weaker breakout is skipped and the next entry
 *   needs a fresh cross,
 *   trendSma (0 = off): CE only when the previous session's close is above the simple average of the last N session
 *   closes, PE only when below (needs N sessions of 5-min history before the day; see {@link #warmupDays}),
 *   narrowRangeDays (0 = off, 2-20) / excludeNarrowRangeDays (0 = off, above narrowRangeDays): trade only after an
 *   NR-N day that is not also an NR-M day, as in the previous-day mode (see {@link NarrowRange}),
 *   openVsPrevRange (off) BELOW | ABOVE | INSIDE | OUTSIDE and prevCandleConfirms (false): day filters on the previous
 *   session (today's 09:15 open against its range; CE only after a green session, PE only after a red one), see
 *   {@link PrevSessionFilter}, prevRangeSweep (false): PE only when the reference range traded above the previous
 *   session's high, CE only when below its low,
 *   followThroughPoints / followThroughMinutes (off; both or neither, minutes a multiple of 5): close a trade whose index
 *   price has not moved that many points in favour within that many minutes of the entry, at that minute's close
 *   (NO_FOLLOW_THROUGH; see {@link FollowThrough}),
 *   minRangePoints (0 = off, up to 2000): skip the day when the reference range (high − low) is narrower than this many points,
 *   prevRangeMaxPoints (0 = off, up to 3000): skip the day when yesterday's session range (high − low) is wider than this many points,
 *   maxRangePoints (0 = off, up to 2000): skip the day when the reference range (high − low) is wider than this many
 *   points, so a wide opening range never sets a stop too big for the target,
 *   skipIfGapFilled (false) and maxSwingPoints / swingMinutes (off / 15): entry guards shared with the previous-day and
 *   CPR modes: no CE once a gap-up has filled (PE: gap-down), no entry straight out of a V-reversal (see {@link EntryGuard})
 */
@Component
public class NiftyOpeningBreakoutEngine {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime REF_CANDLE_TIME  = LocalTime.of(9, 15);
    private static final LocalTime EOD_EXIT_TIME    = LocalTime.of(15, 20);

    public enum GapFilter { NONE, GAP_UP, GAP_DOWN, ANY_GAP, FLAT, NOT_GAP_DOWN }

    /** openTrades: trades still open at {@code now} (live mode only; a backtest squares them off at the end of data). */
    /** Throws IllegalArgumentException with a readable message if the parameters are not valid for this engine. */
    public static void validateParams(Params params) {
        Settings.from(params);
        StrikeChoice.steps(params);         // strike: ITM (default) or ATM, every reference mode
        MonthEndExpiry.validate(params);   // skipMonthEndExpiry / onlyMonthEndExpiry: true or false, not both (every reference mode)
        VixFilter.validate(params);        // vixMin / vixMax: India VIX levels, min below max (every reference mode)
        FollowThrough.validate(params);    // followThroughPoints / followThroughMinutes: both or neither
        PrevSessionFilter.from(params);    // openVsPrevRange / prevCandleConfirms (opening range; prevCandleConfirms also previous day)
        if (EntryGuard.from(params).on()   // skipIfGapFilled / maxSwingPoints / swingMinutes / minRvol / rvolDays: also checks them
                && (GapFillEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("skipIfGapFilled, maxSwingPoints and minRvol work with the opening-range, previous-day and CPR breakouts only");
        if (EntryCandles.minutes(params) != 5   // entryCandleMinutes: 3 or 5
                && (GapFillEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("entryCandleMinutes works with the opening-range, previous-day and CPR breakouts only");
        String bounce = params.stringOr("bounceHourly", "false").trim().toLowerCase(Locale.ROOT);
        if (!bounce.equals("true") && !bounce.equals("false"))
            throw new IllegalArgumentException("bounceHourly must be true or false: " + bounce);
        if (bounce.equals("true") && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("bounceHourly works with the opening-range breakout only");
        if (bounce.equals("true")) {   // two completed hours from 09:15 must exist before the reference candle
            String rt = params.stringOr("referenceTime", "").trim();
            LocalTime ref = rt.isEmpty() ? REF_CANDLE_TIME : LocalTime.parse(rt);
            if (ref.isBefore(LocalTime.of(11, 15)))
                throw new IllegalArgumentException("bounceHourly needs the reference candle at 11:15 or later (two completed hours from 09:15): " + ref);
        }
        String trig = params.stringOr("triggerOnReferenceClose", "false").trim().toLowerCase(Locale.ROOT);
        if (!trig.equals("true") && !trig.equals("false"))
            throw new IllegalArgumentException("triggerOnReferenceClose must be true or false: " + trig);
        if (trig.equals("true") && !PreviousRangeEngine.handles(params) && !CprEngine.handles(params))
            throw new IllegalArgumentException("triggerOnReferenceClose works with the previous-day and CPR breakouts only");
        if (trig.equals("true") && EntryCandles.minutes(params) != 5)
            throw new IllegalArgumentException("triggerOnReferenceClose works with 5-minute entry candles only (entryCandleMinutes 5)");
        if ((minRangePoints(params) > 0 || prevRangeMaxPoints(params) > 0)   // the range and yesterday's range, opening range only
                && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("minRangePoints and prevRangeMaxPoints work with the opening-range breakout only");
        if (maxRangePoints(params) > 0   // also checks the range
                && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("maxRangePoints works with the opening-range breakout only");
        if (!params.stringOr("openVsPrevRange", "").isBlank() && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("openVsPrevRange works with the opening-range breakout only");
        if (Boolean.parseBoolean(params.stringOr("prevRangeSweep", "false").trim()) && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("prevRangeSweep works with the opening-range breakout only");
        if (FollowThrough.enabled(params) && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params)
                || CprEngine.handles(params) || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException("The follow-through exit works with the opening-range breakout only");
        if ((params.doubleOr("earlyExitPoints", 0) > 0 || !params.stringOr("earlyExitCandles", "").isBlank())
                && (PreviousRangeEngine.handles(params) || GapFillEngine.handles(params) || CprEngine.handles(params)
                || EmaCrossEngine.handles(params) || PullbackEngine.handles(params) || CupHandleEngine.handles(params) || SmcCrtEngine.handles(params)))
            throw new IllegalArgumentException(EARLY_EXIT_ONLY);
        // The other reference modes check their own parameters too (saving, the description reader, the live runner).
        if (PreviousRangeEngine.handles(params)) PreviousRangeEngine.validateParams(params);
        if (GapFillEngine.handles(params)) GapFillEngine.validateParams(params);
        if (CprEngine.handles(params)) CprEngine.validateParams(params);
        if (EmaCrossEngine.handles(params)) EmaCrossEngine.validateParams(params);
        if (PullbackEngine.handles(params)) PullbackEngine.validateParams(params);
        if ((params.doubleOr("maxPrevRangeRatio", 0) != 0 || !params.stringOr("prevRangeDays", "").isBlank())
                && !CupHandleEngine.handles(params))
            throw new IllegalArgumentException("maxPrevRangeRatio and prevRangeDays work with the cup and handle only");
        if (CupHandleEngine.handles(params)) CupHandleEngine.validateParams(params);
        if (SmcCrtEngine.handles(params)) SmcCrtEngine.validateParams(params);
    }

    /**
     * Calendar days of 5-min history to load before the first trading day: the previous close, plus the trend average
     * or the sessions the previous-day narrow-range filter compares.
     */
    public static int warmupDays(Params params) {
        // narrowRangeDays / excludeNarrowRangeDays: the previous-day, CPR and opening-range modes (0 when not set).
        boolean narrowRangeMode = !GapFillEngine.handles(params) && !EmaCrossEngine.handles(params) && !PullbackEngine.handles(params)
                && !CupHandleEngine.handles(params) && !SmcCrtEngine.handles(params);
        int n = Math.max(Math.max(Math.max(0, params.intOr("trendSma", 0)),
                narrowRangeMode ? PreviousRangeEngine.sessionsNeeded(params) : 0),
                Math.max(EntryGuard.rvolSessions(params),   // minRvol: the slot averages over rvolDays sessions
                        Math.max(EmaCrossEngine.sessionsNeeded(params),   // SMA_CROSS: the slow average's candles
                                CupHandleEngine.sessionsNeeded(params))));   // CUP_HANDLE maxPrevRangeRatio: prevRangeDays + 1
        if (n == 0) return 7;   // only the previous close is needed
        return Math.max(7, (int) Math.ceil(n * 7 / 5.0) + 10);   // N sessions ≈ 7N/5 calendar days, plus holidays
    }

    /** bounceHourly: on for "true". Skips a day unless the latest completed hour's low is above the previous hour's. */
    static boolean bounceHourly(Params params) {
        return "true".equalsIgnoreCase(params.stringOr("bounceHourly", "false"));
    }

    /**
     * Why the hourly bounce rule blocks this day at the reference candle, or null if it may trade. Hours run from 09:15 IST
     * in 60-minute blocks; the latest completed hour is the block before the reference time, the one before it the block
     * before that. Passes when the latest hour's low is above the earlier hour's low.
     */
    static String bounceBlock(List<Candle> dayCandles, Instant refStart) {
        Instant open = refStart.atZone(IST).toLocalDate().atTime(9, 15).atZone(IST).toInstant();
        long minutesIn = Duration.between(open, refStart).toMinutes();
        long completed = minutesIn / 60;
        if (completed < 2) return "Bounce filter: fewer than two completed hours before the reference candle";
        Instant lastFrom = open.plus(Duration.ofMinutes(60 * (completed - 1))), lastTo = open.plus(Duration.ofMinutes(60 * completed));
        Instant prevFrom = open.plus(Duration.ofMinutes(60 * (completed - 2))), prevTo = lastFrom;
        double lastLow = dayCandles.stream().filter(c -> !c.timestamp().isBefore(lastFrom) && c.timestamp().isBefore(lastTo))
                .mapToDouble(c -> c.low().doubleValue()).min().orElse(Double.NaN);
        double prevLow = dayCandles.stream().filter(c -> !c.timestamp().isBefore(prevFrom) && c.timestamp().isBefore(prevTo))
                .mapToDouble(c -> c.low().doubleValue()).min().orElse(Double.NaN);
        if (Double.isNaN(lastLow) || Double.isNaN(prevLow)) return "Bounce filter: no candles for the last two hours";
        if (lastLow > prevLow) return null;
        return String.format("Bounce filter: hourly low %.2f not above the earlier hour's low %.2f", lastLow, prevLow);
    }

    /** minRangePoints: the narrowest reference range a day may trade on; 0 = off. */
    static double minRangePoints(Params params) {
        double min = params.doubleOr("minRangePoints", 0);
        if (min < 0 || min > 2000) throw new IllegalArgumentException("minRangePoints must be 0 (off) to 2000: " + min);
        return min;
    }

    /** prevRangeMaxPoints: the widest previous session's range (high − low) a day may trade after; 0 = off. */
    static double prevRangeMaxPoints(Params params) {
        double max = params.doubleOr("prevRangeMaxPoints", 0);
        if (max < 0 || max > 3000) throw new IllegalArgumentException("prevRangeMaxPoints must be 0 (off) to 3000: " + max);
        return max;
    }

    /** maxRangePoints: the widest reference range (high − low, in points) a day may trade on; 0 = off. */
    static double maxRangePoints(Params params) {
        double max = params.doubleOr("maxRangePoints", 0);
        if (max < 0 || max > 2000) throw new IllegalArgumentException("maxRangePoints must be 0 (off) to 2000: " + max);
        return max;
    }

    /** Why the trend filter rules a side out, for the Trading page (both engines word it the same). */
    public static String trendOff(boolean call, Double prevClose, int days, double avg) {
        // "last price": the 5-minute candles' last close, which the rules use; the Trading page's PDC line is NSE's official close
        String close = prevClose == null ? "yesterday's last price" : "yesterday's last price " + DaySides.pts(prevClose);
        return close + (call ? " is not above" : " is not below") + " the " + days + "-day average close " + DaySides.pts(avg)
                + (call ? " (CE needs it above)" : " (PE needs it below)");
    }

    /** Refusal for an early exit on any mode but the opening-range breakout (same words wherever it is checked). */
    public static final String EARLY_EXIT_ONLY =
            "Early exit (earlyExitPoints) and its window (earlyExitCandles) work with the opening-range breakout only: clear them";

    /** The underlying a strategy trades, from its parameters (NIFTY unless set to BANKNIFTY). */
    public static com.tradeanalysis.common.market.Underlying underlyingOf(Params params) {
        return com.tradeanalysis.common.market.Underlying.of(params.stringOr("underlying", ""));
    }

    /**
     * {@code sides}: for each day a side filter ruled out a side without ending the day, which sides are left and why the
     * others are off (opening range and previous day only; empty for the other engines). Usually one side is left; with
     * WITH_GAP on a day without a gap both can be off while the day still runs (it then finds no entry). The Trading page
     * draws buy levels from it.
     */
    public record BreakoutResult(List<Signal> signals, List<NiftyTradeLog> tradeLogs, List<DayReport> days,
                                 List<NiftyTradeLog> openTrades, List<DaySides> sides) {
        public BreakoutResult(List<Signal> signals, List<NiftyTradeLog> tradeLogs) { this(signals, tradeLogs, List.of(), List.of()); }
        public BreakoutResult(List<Signal> signals, List<NiftyTradeLog> tradeLogs, List<DayReport> days) {
            this(signals, tradeLogs, days, List.of());
        }
        public BreakoutResult(List<Signal> signals, List<NiftyTradeLog> tradeLogs, List<DayReport> days, List<NiftyTradeLog> openTrades) {
            this(signals, tradeLogs, days, openTrades, List.of());
        }
    }

    /**
     * The sides a strategy may still trade on a day after its side filters (gap direction, previous candle's colour,
     * range sweep, trend, previous close / body): {@code ceOff} / {@code peOff} say why a side is ruled out, null when it
     * is open or was never allowed by {@code directions}.
     */
    public record DaySides(LocalDate date, boolean ce, boolean pe, String ceOff, String peOff) {
        /** An index level for these reasons: whole points, Indian digit grouping like the app ("25,900", "1,02,500"). */
        public static String pts(double v) {
            String d = Long.toString(Math.abs(Math.round(v)));
            if (d.length() > 3)
                d = d.substring(0, d.length() - 3).replaceAll("\\B(?=(\\d{2})+$)", ",") + "," + d.substring(d.length() - 3);
            return (Math.round(v) < 0 ? "-" : "") + d;
        }

        /** The entry for {@code date} in {@code sides}, or null. */
        public static DaySides of(List<DaySides> sides, LocalDate date) {
            return sides == null ? null : sides.stream().filter(s -> date.equals(s.date())).findFirst().orElse(null);
        }
    }

    /** What happened on one trading day from {@code tradeFrom}: TRADED, NO_TRADE, SKIPPED or NO_DATA, and why. */
    public record DayReport(LocalDate date, Double gapPercent, String status, String reason, int trades) {}

    private record Exit(Candle bar, double price, String reason) {}

    enum StopBasis { MIDPOINT, OPPOSITE, BREAKOUT_CANDLE }

    private record Settings(int lots, int lotSize, boolean allowCe, boolean allowPe, int maxTradesPerDay,
                            int trailMinutes, double targetPoints, GapFilter gapFilter, Threshold gap,
                            double costPerTrade, LocalTime entryFrom, LocalTime entryUntil, Threshold maxGap,
                            double trailAfterPoints, boolean breakevenOnTrail,
                            double failedBreakoutPoints, double maxStopPoints, double breakevenLockPoints,
                            Set<DayOfWeek> skipDays, LocalTime referenceTime, StopBasis stopBasis, LocalDate onlyOn,
                            com.tradeanalysis.common.market.Underlying underlying, int referenceMinutes,
                            boolean withGap, double targetR, double trailAfterR, double breakoutStrength, int trendSma,
                            NarrowRange narrowRange, double earlyExitPoints, int earlyExitCandles, double minStopPoints) {
        static Settings from(Params p) {
            com.tradeanalysis.common.market.Underlying u = com.tradeanalysis.common.market.Underlying.of(p.stringOr("underlying", ""));
            String dirs = p.stringOr("directions", "BOTH").toUpperCase();
            if (!Set.of("BOTH", "CE", "PE", "WITH_GAP").contains(dirs))
                throw new IllegalArgumentException("directions must be BOTH, CE, PE or WITH_GAP: " + dirs);
            int refMinutes = p.intOr("referenceMinutes", 5);
            if (refMinutes < 5 || refMinutes > 60 || refMinutes % 5 != 0)
                throw new IllegalArgumentException("referenceMinutes must be a multiple of 5 from 5 to 60: " + refMinutes);
            double targetR = p.doubleOr("targetR", 0), trailAfterR = p.doubleOr("trailAfterR", 0);
            if (targetR < 0 || trailAfterR < 0)
                throw new IllegalArgumentException("targetR and trailAfterR can't be negative");
            if (targetR > 0 && p.doubleOr("targetPoints", 0) > 0)
                throw new IllegalArgumentException("Set targetR or targetPoints, not both");
            if (trailAfterR > 0 && p.doubleOr("trailAfterPoints", 0) > 0)
                throw new IllegalArgumentException("Set trailAfterR or trailAfterPoints, not both");
            double strength = p.doubleOr("breakoutStrength", 0);
            if (strength < 0 || strength > 1)
                throw new IllegalArgumentException("breakoutStrength must be between 0 and 1: " + strength);
            int trendSma = p.intOr("trendSma", 0);
            if (trendSma < 0 || trendSma > 200)
                throw new IllegalArgumentException("trendSma must be from 0 to 200 sessions: " + trendSma);
            double earlyExitPoints = p.doubleOr("earlyExitPoints", 0);
            int earlyExitCandles = p.intOr("earlyExitCandles", 3);
            if (earlyExitPoints < 0)
                throw new IllegalArgumentException("earlyExitPoints can't be negative: " + earlyExitPoints);
            if (earlyExitCandles < 1 || earlyExitCandles > 12)
                throw new IllegalArgumentException("earlyExitCandles must be from 1 to 12: " + earlyExitCandles);
            int trailMinutes = p.intOr("trailMinutes", 1);
            if (trailMinutes < 0 || trailMinutes > 60)
                throw new IllegalArgumentException("trailMinutes must be 0 (no candle trail) to 60: " + trailMinutes);
            boolean trailTrigger = p.doubleOr("trailAfterPoints", 0) > 0 || trailAfterR > 0;
            if (trailMinutes == 0 && trailTrigger && !Boolean.parseBoolean(p.stringOr("breakevenOnTrail", "false").trim()))
                throw new IllegalArgumentException("With trailMinutes 0 (no candle trail), set breakevenOnTrail, or the trail trigger does nothing");
            MinStop.validate(p);
            // The lot size is the index's own (NIFTY 65, Bank Nifty 30), not a parameter: quantity = lots × lot size.
            return new Settings(p.intOr("lots", 2), u.defaultLotSize,
                    !dirs.equals("PE"), !dirs.equals("CE"),
                    p.intOr("maxTradesPerDay", 2), trailMinutes,
                    p.doubleOr("targetPoints", 0), GapFilter.valueOf(p.stringOr("gapFilter", "NONE").toUpperCase()),
                    Threshold.from(p, "gapPct", "gapPoints", 0.2), p.doubleOr("costPerTrade", 0),
                    parseTime("entryFrom", p.stringOr("entryFrom", "")),
                    parseTime("entryUntil", p.stringOr("entryUntil", "")),
                    Threshold.from(p, "maxGapPct", "maxGapPoints", 0), p.doubleOr("trailAfterPoints", 0),
                    Boolean.parseBoolean(p.stringOr("breakevenOnTrail", "false").trim()),
                    p.doubleOr("failedBreakoutPoints", 0), p.doubleOr("maxStopPoints", 0),
                    p.doubleOr("breakevenLockPoints", 0),
                    parseDays(p.stringOr("skipDays", "")),
                    Optional.ofNullable(parseTime("referenceTime", p.stringOr("referenceTime", ""))).orElse(REF_CANDLE_TIME),
                    parseStop(p.stringOr("initialStop", "MIDPOINT")),
                    parseDate("onlyOn", p.stringOr("onlyOn", "")), u, refMinutes,
                    dirs.equals("WITH_GAP"), targetR, trailAfterR, strength, trendSma, NarrowRange.from(p),
                    earlyExitPoints, earlyExitCandles, p.doubleOr("minStopPoints", 0));
        }

        private static StopBasis parseStop(String v) {
            return switch (v.trim().toUpperCase()) {
                case "MIDPOINT", "" -> StopBasis.MIDPOINT;
                case "OPPOSITE" -> StopBasis.OPPOSITE;
                case "BREAKOUT_CANDLE" -> StopBasis.BREAKOUT_CANDLE;
                default -> throw new IllegalArgumentException("initialStop must be MIDPOINT, OPPOSITE or BREAKOUT_CANDLE: " + v);
            };
        }

        private static LocalDate parseDate(String name, String v) {
            if (v == null || v.isBlank()) return null;
            try { return LocalDate.parse(v.trim()); }
            catch (DateTimeException e) { throw new IllegalArgumentException(name + " must be yyyy-MM-dd: " + v); }
        }

        private static Set<DayOfWeek> parseDays(String v) {
            Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
            if (v == null || v.isBlank()) return days;
            for (String raw : v.split(",")) {
                String d = raw.trim().toUpperCase();
                if (d.isEmpty()) continue;
                DayOfWeek match = Arrays.stream(DayOfWeek.values())
                        .filter(w -> w.name().equals(d) || (d.length() == 3 && w.name().startsWith(d)))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "skipDays must be weekdays like MON,TUE or MONDAY: " + raw.trim()));
                days.add(match);
            }
            return days;
        }

        private static LocalTime parseTime(String name, String v) {
            if (v == null || v.isBlank()) return null;
            try { return LocalTime.parse(v.trim()); }
            catch (DateTimeException e) { throw new IllegalArgumentException(name + " must be HH:mm: " + v); }
        }

        boolean entryWindowOpen(LocalTime t) {
            return (entryFrom == null || !t.isBefore(entryFrom)) && (entryUntil == null || t.isBefore(entryUntil));
        }

        /**
         * Why the gap rules keep this day from trading, or null if it may trade. {@code gapPct} is the 09:15 open vs
         * the previous close in %, {@code gapPoints} the same in points; each rule uses the unit it was set in.
         */
        String dayBlockReason(Double gapPct, Double gapPoints) {
            Double big = maxGap.of(gapPct, gapPoints);
            if (maxGap.value() > 0 && big != null && Math.abs(big) >= maxGap.value())
                return String.format("Gap %s beyond max gap %s", maxGap.show(big), maxGap.show(maxGap.value()));
            if (gapFilter == GapFilter.NONE) return null;
            Double g = gap.of(gapPct, gapPoints);
            if (g == null) return "No previous close to measure the gap";
            double t = gap.value();
            boolean ok = switch (gapFilter) {
                case GAP_UP   -> g >= t;
                case GAP_DOWN -> g <= -t;
                case ANY_GAP  -> Math.abs(g) >= t;
                case FLAT     -> Math.abs(g) < t;
                case NOT_GAP_DOWN -> g > -t;
                case NONE     -> true;
            };
            return ok ? null : String.format("Gap %s does not meet %s %s", gap.show(g), gapFilter, gap.show(t));
        }
    }

    /** A gap threshold in % of the previous close or in NIFTY points, from whichever of the two keys is set. */
    record Threshold(double value, boolean points) {
        static Threshold from(Params p, String pctKey, String pointsKey, double defaultPct) {
            boolean hasPct = !p.stringOr(pctKey, "").isBlank();
            boolean hasPts = !p.stringOr(pointsKey, "").isBlank();
            if (hasPct && hasPts)
                throw new IllegalArgumentException("Set " + pctKey + " or " + pointsKey + ", not both");
            double v = hasPts ? p.doubleOr(pointsKey, 0) : p.doubleOr(pctKey, defaultPct);
            if (v < 0) throw new IllegalArgumentException((hasPts ? pointsKey : pctKey) + " can't be negative: " + v);
            return new Threshold(v, hasPts);
        }
        Double of(Double pct, Double pts) { return points ? pts : pct; }
        String show(double v) { return points ? String.format("%.2f pts", v) : String.format("%.2f%%", v); }
    }

    /**
     * @param series   5-minute candles (reference candle, entries, EOD)
     * @param minutes  1-minute candles over the same period (stop-loss hit and trailing)
     */
    public BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId) {
        return run(series, minutes, params, strategyId, Instant.now(), null);
    }

    public BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId, Instant now) {
        return run(series, minutes, params, strategyId, now, null);
    }

    /**
     * @param tradeFrom first date to trade (inclusive); earlier days in {@code series} only supply the
     *                  previous close for the gap filter. Null trades every day.
     */
    public BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                              Instant now, LocalDate tradeFrom) {
        return run(series, minutes, params, strategyId, now, tradeFrom, true);
    }

    /** Live use: the same rules, but a trade still open at {@code now} stays open (in openTrades, with its current stop). */
    public BreakoutResult runLive(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                                  Instant now, LocalDate tradeFrom) {
        // referenceMode=PREVIOUS_DAY: yesterday's high and low are the reference, not today's 09:15 candle.
        if (PreviousRangeEngine.handles(params)) return new PreviousRangeEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        // referenceMode=GAP_FILL: trade back into the opening gap.
        if (GapFillEngine.handles(params)) return new GapFillEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        // referenceMode=CPR: break of yesterday's R1 / S1, stop at the pivot.
        if (CprEngine.handles(params)) return new CprEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        // referenceMode=EMA_CROSS: 5-min fast/slow EMA crossover.
        if (EmaCrossEngine.handles(params)) return new EmaCrossEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        // referenceMode=PULLBACK: leg out of the opening range, measured pullback, roll-over entry.
        if (PullbackEngine.handles(params)) return new PullbackEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        // referenceMode=CUP_HANDLE: break above the morning high after a cup and a shallow handle.
        if (CupHandleEngine.handles(params)) return new CupHandleEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        if (SmcCrtEngine.handles(params)) return new SmcCrtEngine().runLive(series, minutes, params, strategyId, now, tradeFrom);
        return run(series, minutes, params, strategyId, now, tradeFrom, false);
    }

    private BreakoutResult run(PriceSeries series, PriceSeries minutes, Params params, Long strategyId,
                               Instant now, LocalDate tradeFrom, boolean closeAtEnd) {
        Settings cfg = Settings.from(params);
        PrevSessionFilter prevFilter = PrevSessionFilter.from(params);
        double maxRange = maxRangePoints(params);
        double minRange = minRangePoints(params);
        double prevMaxRange = prevRangeMaxPoints(params);
        EntryGuard guard = EntryGuard.from(params).withVolumes(series);   // minRvol reads the futures volume on the 5-min candles
        int entryMinutes = EntryCandles.minutes(params);   // 5, or 3 for 3-minute entry candles
        int strikeSteps = StrikeChoice.steps(params);     // strike: 1 step in the money (ITM, default) or 0 (ATM)

        // Group and sort candles by IST trading date
        Map<LocalDate, List<Candle>> byDay = series.candles().stream()
                .collect(Collectors.groupingBy(
                        c -> c.timestamp().atZone(IST).toLocalDate(),
                        TreeMap::new,
                        Collectors.toList()));

        NavigableMap<Instant, Candle> oneMin = new TreeMap<>();
        minutes.candles().forEach(c -> oneMin.put(c.timestamp(), c));

        List<Signal> signals  = new ArrayList<>();
        List<NiftyTradeLog> logs = new ArrayList<>();
        List<DayReport> days = new ArrayList<>();
        List<DaySides> sides = new ArrayList<>();
        List<NiftyTradeLog> openTrades = new ArrayList<>();
        Double prevSessionClose = null;
        List<Double> sessionCloses = new ArrayList<>();   // every earlier session's close, for trendSma
        List<LocalDate> dates = new ArrayList<>(byDay.keySet());   // for the narrow-range filter
        int dayIndex = -1;

        for (Map.Entry<LocalDate, List<Candle>> entry : byDay.entrySet()) {
            LocalDate date = entry.getKey();
            dayIndex++;
            List<Candle> dayCandles = entry.getValue().stream()
                    .sorted(Comparator.comparing(Candle::timestamp))
                    .toList();
            Double prevClose0 = prevSessionClose;
            prevSessionClose = dayCandles.get(dayCandles.size() - 1).close().doubleValue();
            // Average of the last trendSma closes before this day (null when off or not enough history)
            Double trendAvg = cfg.trendSma() > 0 && sessionCloses.size() >= cfg.trendSma()
                    ? sessionCloses.subList(sessionCloses.size() - cfg.trendSma(), sessionCloses.size()).stream()
                            .mapToDouble(Double::doubleValue).average().orElseThrow()
                    : null;
            sessionCloses.add(prevSessionClose);
            if (tradeFrom != null && date.isBefore(tradeFrom)) continue;

            // The reference candle (09:15 unless referenceTime says otherwise); the gap is always the 09:15 open's.
            Candle refCandle = dayCandles.stream()
                    .filter(c -> c.timestamp().atZone(IST).toLocalTime().equals(cfg.referenceTime()))
                    .findFirst().orElse(null);
            Candle openCandle = dayCandles.stream()
                    .filter(c -> c.timestamp().atZone(IST).toLocalTime().equals(REF_CANDLE_TIME))
                    .findFirst().orElse(refCandle);
            Double gapPoints = openCandle == null || prevClose0 == null ? null : openCandle.open().doubleValue() - prevClose0;
            Double gap = gapPoints == null ? null : gapPoints / prevClose0 * 100;

            if (cfg.onlyOn() != null && !cfg.onlyOn().equals(date)) {
                days.add(new DayReport(date, gap, "SKIPPED", "Strategy trades only on " + cfg.onlyOn(), 0));
                continue;
            }

            if (cfg.skipDays().contains(date.getDayOfWeek())) {   // its close still feeds the next gap
                days.add(new DayReport(date, gap, "SKIPPED", "skipDays includes " + date.getDayOfWeek(), 0));
                continue;
            }
            if (MonthEndExpiry.skips(params, date)) {
                days.add(new DayReport(date, gap, "SKIPPED", MonthEndExpiry.reason(params, date), 0));
                continue;
            }
            if (refCandle == null) {
                days.add(new DayReport(date, null, "NO_DATA", "No " + cfg.referenceTime() + " reference candle", 0));
                continue;
            }
            if (cfg.trendSma() > 0 && trendAvg == null) {
                days.add(new DayReport(date, gap, "NO_DATA", "Fewer than " + cfg.trendSma() + " earlier sessions for the trend average", 0));
                continue;
            }
            String blocked = cfg.dayBlockReason(gap, gapPoints);
            if (blocked != null) {
                days.add(new DayReport(date, gap, "NO_TRADE", blocked, 0));
                continue;
            }
            DayReport narrow = cfg.narrowRange().block(byDay, dates, dayIndex, gap);   // null when off
            if (narrow != null) {
                days.add(narrow);
                continue;
            }
            // openVsPrevRange / prevCandleConfirms: the previous session's range and colour.
            List<Candle> prevSession = dayIndex > 0 ? byDay.get(dates.get(dayIndex - 1)) : null;
            if (prevFilter.on() && prevSession == null) {
                days.add(new DayReport(date, gap, "NO_DATA", "No previous session in the data", 0));
                continue;
            }
            String openBlock = prevFilter.dayBlock(prevSession, (openCandle == null ? refCandle : openCandle).open().doubleValue());
            if (openBlock != null) {
                days.add(new DayReport(date, gap, "NO_TRADE", openBlock, 0));
                continue;
            }

            // The reference range: the 5-min candles from referenceTime spanning referenceMinutes (one candle by default).
            Instant refEnd = refCandle.timestamp().plus(Duration.ofMinutes(cfg.referenceMinutes()));
            List<Candle> refCandles = dayCandles.stream()
                    .filter(c -> !c.timestamp().isBefore(refCandle.timestamp()) && c.timestamp().isBefore(refEnd))
                    .toList();
            if (refCandles.size() < cfg.referenceMinutes() / 5) {
                days.add(new DayReport(date, gap, "NO_DATA", "Incomplete " + cfg.referenceMinutes() + "-min reference range from "
                        + cfg.referenceTime(), 0));
                continue;
            }
            Candle lastRef = refCandles.get(refCandles.size() - 1);
            double refHigh = refCandles.stream().mapToDouble(c -> c.high().doubleValue()).max().orElseThrow();
            double refLow  = refCandles.stream().mapToDouble(c -> c.low().doubleValue()).min().orElseThrow();
            if (maxRange > 0 && refHigh - refLow > maxRange) {
                days.add(new DayReport(date, gap, "NO_TRADE", String.format("Range %.2f points, wider than the max of %s",
                        refHigh - refLow, maxRange == Math.rint(maxRange) ? String.valueOf((long) maxRange) : String.valueOf(maxRange)), 0));
                continue;
            }
            if (minRange > 0 && refHigh - refLow < minRange) {
                days.add(new DayReport(date, gap, "NO_TRADE", String.format("Range %.2f points, narrower than the min of %s",
                        refHigh - refLow, minRange == Math.rint(minRange) ? String.valueOf((long) minRange) : String.valueOf(minRange)), 0));
                continue;
            }
            if (prevMaxRange > 0 && prevSession != null) {   // yesterday's own high-low range
                double prevHigh = prevSession.stream().mapToDouble(c -> c.high().doubleValue()).max().orElse(0);
                double prevLow = prevSession.stream().mapToDouble(c -> c.low().doubleValue()).min().orElse(0);
                if (prevHigh - prevLow > prevMaxRange) {
                    days.add(new DayReport(date, gap, "NO_TRADE", String.format("Yesterday's range %.2f points, wider than the max of %s",
                            prevHigh - prevLow, prevMaxRange == Math.rint(prevMaxRange) ? String.valueOf((long) prevMaxRange) : String.valueOf(prevMaxRange)), 0));
                    continue;
                }
            }
            // bounceHourly: trade only when the last completed hour's low (hours from 09:15) is above the hour before it.
            if (bounceHourly(params)) {
                String bounce = bounceBlock(dayCandles, refCandle.timestamp());
                if (bounce != null) {
                    days.add(new DayReport(date, gap, "NO_TRADE", bounce, 0));
                    continue;
                }
            }
            // WITH_GAP: trade only in the direction of the open's gap.
            // Side filters: each can rule out one side (its first reason is kept for the Trading page) or both (no trade).
            boolean ceToday = cfg.allowCe(), peToday = cfg.allowPe();
            String ceOff = null, peOff = null;
            if (cfg.withGap()) {   // WITH_GAP: trade only in the direction of the open's gap
                if (ceToday && !(gapPoints != null && gapPoints > 0)) { ceToday = false; ceOff = "today didn't gap up (CE trades only on a gap-up day)"; }
                if (peToday && !(gapPoints != null && gapPoints < 0)) { peToday = false; peOff = "today didn't gap down (PE trades only on a gap-down day)"; }
            }
            if (prevFilter.confirms()) {   // CE only after a green session, PE only after a red one
                if (ceToday && !prevFilter.allows(prevSession, true)) { ceToday = false; ceOff = "yesterday didn't close green (CE needs a green day)"; }
                if (peToday && !prevFilter.allows(prevSession, false)) { peToday = false; peOff = "yesterday didn't close red (PE needs a red day)"; }
                if (!ceToday && !peToday) {
                    days.add(new DayReport(date, gap, "NO_TRADE", "The previous session's colour doesn't match the side ("
                            + (cfg.allowCe() && cfg.allowPe() ? "CE needs green, PE needs red" : cfg.allowCe() ? "CE needs a green session" : "PE needs a red session") + ")", 0));
                    continue;
                }
            }
            if (prevFilter.sweep()) {   // PE only after the range took out yesterday's high, CE yesterday's low
                if (ceToday && !prevFilter.sweptFor(prevSession, refHigh, refLow, true)) { ceToday = false; ceOff = "the opening range didn't dip below yesterday's low (CE needs that dip first)"; }
                if (peToday && !prevFilter.sweptFor(prevSession, refHigh, refLow, false)) { peToday = false; peOff = "the opening range didn't push above yesterday's high (PE needs that push first)"; }
                if (!ceToday && !peToday) {
                    days.add(new DayReport(date, gap, "NO_TRADE", "The reference range didn't sweep the previous session's "
                            + (cfg.allowCe() && cfg.allowPe() ? "high (PE) or low (CE)" : cfg.allowCe() ? "low" : "high"), 0));
                    continue;
                }
            }
            if (trendAvg != null) {   // trade only with the trend: CE above the average, PE below it
                if (ceToday && !(prevClose0 != null && prevClose0 > trendAvg)) { ceToday = false; ceOff = trendOff(true, prevClose0, cfg.trendSma(), trendAvg); }
                if (peToday && !(prevClose0 != null && prevClose0 < trendAvg)) { peToday = false; peOff = trendOff(false, prevClose0, cfg.trendSma(), trendAvg); }
                if (!ceToday && !peToday) {
                    days.add(new DayReport(date, gap, "NO_TRADE", String.format("Previous close %.2f is on the wrong side of the %d-day average %.2f",
                            prevClose0, cfg.trendSma(), trendAvg), 0));
                    continue;
                }
            }
            if (ceOff != null || peOff != null) sides.add(new DaySides(date, ceToday, peToday, ceOff, peOff));

            // The candles whose close can open a trade: the 5-min ones after the range, or 3-min ones from its end.
            EntryCandles.Day entries = EntryCandles.of(dayCandles.stream().filter(c -> c.timestamp().isAfter(lastRef.timestamp())).toList(),
                    dayCandles, oneMin, date, lastRef.timestamp().plus(TrailingStopLoss.ENTRY_CANDLE), entryMinutes);
            List<Candle> tradingCandles = entries.candles();
            Duration len = entries.length();

            int tradesThisDay  = 0;
            NiftyTradeLog open = null;
            TrailingStopLoss stop = null;
            double openTarget  = 0;   // target distance in points for the open trade (0 = none)
            FollowThrough follow = null;   // the open trade's follow-through exit (null = off)
            double prevClose   = lastRef.close().doubleValue();
            Instant walkedTo   = null;   // end of the last completed entry candle walked
            String refused     = null;   // the last breakout an entry guard refused, for the day report

            for (Candle candle : tradingCandles) {
                if (candle.timestamp().plus(len).isAfter(now)) break; // still forming
                walkedTo = candle.timestamp().plus(len);
                LocalTime ist = candle.timestamp().atZone(IST).toLocalTime();
                double spot   = candle.close().doubleValue();

                // ── EOD square-off ──────────────────────────────────────────
                if (!ist.isBefore(EOD_EXIT_TIME)) {
                    if (open != null) {
                        open.close(candle.timestamp(), candle.open().doubleValue(), "EOD_SQUAREOFF", stop.currentStop());
                        logs.add(open);
                        signals.add(exitSignal(candle, open, "EOD square-off 15:20 IST"));
                        open = null;
                    }
                    break; // no more entries after EOD
                }

                // ── SL / target: walk the 1-min candles inside this entry candle ─
                if (open != null) {
                    Exit exit = checkExit(stop, open, openTarget, follow, candle, len, oneMin, now);
                    if (exit != null) {
                        open.close(exit.bar().timestamp(), exit.price(), exit.reason(), stop.currentStop());
                        logs.add(open);
                        String why = switch (exit.reason()) {
                            case "TARGET_HIT" -> String.format("Target hit @ %.2f", exit.price());
                            case FollowThrough.EXIT_REASON -> String.format("No follow-through: closed @ %.2f", exit.price());
                            default -> String.format("SL hit @ %.2f", stop.currentStop());
                        };
                        signals.add(exitSignal(exit.bar(), open, why));
                        open = null;
                        stop = null;
                    } else if (failedBreakout(cfg, stop, open, candle)) {
                        double px = candle.close().doubleValue();
                        open.close(candle.timestamp(), px, "FAILED_BREAKOUT", stop.currentStop());
                        logs.add(open);
                        signals.add(exitSignal(candle, open, String.format("Failed breakout: close %.2f back inside reference range", px)));
                        open = null;
                        stop = null;
                    } else if (earlyExit(cfg, open, candle)) {
                        double px = candle.close().doubleValue();
                        open.close(candle.timestamp(), px, "EARLY_EXIT", stop.currentStop());
                        logs.add(open);
                        signals.add(exitSignal(candle, open, String.format("Early exit: close %.2f against entry %.2f", px, open.getEntrySpotPrice())));
                        open = null;
                        stop = null;
                    }
                }

                // ── Entry check ─────────────────────────────────────────────
                if (open == null && tradesThisDay < cfg.maxTradesPerDay() && cfg.entryWindowOpen(ist)) {
                    boolean freshBullish = ceToday && prevClose <= refHigh && spot > refHigh;
                    boolean freshBearish = peToday && prevClose >= refLow  && spot < refLow;
                    if ((freshBullish || freshBearish) && cfg.breakoutStrength() > 0) {
                        double range = candle.high().doubleValue() - candle.low().doubleValue();
                        double pos = range > 0 ? (spot - candle.low().doubleValue()) / range : 1.0;
                        if ((freshBullish ? pos : 1 - pos) < cfg.breakoutStrength()) freshBullish = freshBearish = false;
                    }
                    if ((freshBullish || freshBearish) && guard.on()) {
                        String why = guard.refusal(entries.guardDay(), candle, freshBullish, prevClose0, len);
                        if (why != null) { refused = why; freshBullish = freshBearish = false; }
                    }

                    if (freshBullish || freshBearish) {
                        Candle at = entries.entry(candle);   // timed as the 5-min candle closing with it (EntryCandles)
                        TrailingStopLoss.Direction dir = freshBullish
                                ? TrailingStopLoss.Direction.BULLISH : TrailingStopLoss.Direction.BEARISH;
                        String optType = freshBullish ? "CE" : "PE";
                        int strike = cfg.underlying().strike(freshBullish, spot, strikeSteps);
                        stop = switch (cfg.stopBasis()) {
                            case OPPOSITE -> TrailingStopLoss.openAt(dir, freshBullish ? refLow : refHigh, at.timestamp(), TrailingStopLoss.blockMinutes(cfg.trailMinutes()));
                            case BREAKOUT_CANDLE -> TrailingStopLoss.openAt(dir,
                                    (freshBullish ? candle.low() : candle.high()).doubleValue(), at.timestamp(), TrailingStopLoss.blockMinutes(cfg.trailMinutes()));
                            case MIDPOINT -> TrailingStopLoss.open(dir, refHigh, refLow, at.timestamp(), TrailingStopLoss.blockMinutes(cfg.trailMinutes()));
                        };
                        if (cfg.maxStopPoints() > 0)
                            stop.tightenTo(freshBullish ? spot - cfg.maxStopPoints() : spot + cfg.maxStopPoints());
                        if (cfg.minStopPoints() > 0) {
                            double pushed = MinStop.apply(spot, stop.currentStop(), freshBullish, cfg.minStopPoints());
                            if (pushed != stop.currentStop()) stop.loosenTo(pushed);
                        }
                        // Initial risk in points; floored at 1 so a breakout candle closing on its extreme still gets a target.
                        double risk = Math.max(1, Math.abs(spot - stop.currentStop()));
                        openTarget = cfg.targetR() > 0 ? cfg.targetR() * risk : cfg.targetPoints();
                        double trailAfter = cfg.trailAfterR() > 0 ? cfg.trailAfterR() * risk : cfg.trailAfterPoints();
                        if (trailAfter > 0) stop.trailOnlyAfter(spot, trailAfter, cfg.breakevenOnTrail(),
                                cfg.breakevenLockPoints());
                        follow = FollowThrough.open(params, freshBullish, spot, at.timestamp());
                        open = new NiftyTradeLog(strategyId, series.symbol(), date,
                                ++tradesThisDay, dir.name(), refHigh, refLow,
                                refCandle.timestamp(), at.timestamp(), spot,
                                optType, strike, cfg.lots(), cfg.lotSize(), stop.currentStop());
                        open.setContext(gap, cfg.costPerTrade());
                        signals.add(entrySignal(at, optType, strike, cfg.underlying().atm(spot), refHigh, refLow, stop.currentStop(), gap));
                    }
                }

                prevClose = spot;
            }

            days.add(tradesThisDay > 0
                    ? new DayReport(date, gap, "TRADED", null, tradesThisDay)
                    : new DayReport(date, gap, "NO_TRADE", refused != null ? refused : "No fresh breakout in the entry window", 0));

            // Residual open position that didn't hit EOD candle (data ends before 15:20)
            if (open != null && !closeAtEnd) {
                if (walkedTo != null) trailFormingCandle(stop, open, openTarget, walkedTo, date, oneMin, now);
                open.trackStop(stop.currentStop());
                openTrades.add(open);
                open = null;
            }
            if (open != null) {
                Candle last = tradingCandles.stream()
                        .filter(c -> !c.timestamp().plus(len).isAfter(now))
                        .reduce((a, b) -> b).orElseThrow();
                open.close(last.timestamp(), last.close().doubleValue(), "EOD_SQUAREOFF", stop.currentStop());
                logs.add(open);
                signals.add(exitSignal(last, open, "EOD square-off (end of data)"));
            }
        }

        return new BreakoutResult(signals, logs, days, openTrades, sides);
    }

    /**
     * Checks the stop (then the target, then the follow-through exit) and trails the stop on each 1-min candle of the
     * given entry candle ({@code len} long: 5 minutes, or 3), in order. Returns the exit, or null if the position stays open.
     */
    private Exit checkExit(TrailingStopLoss stop, NiftyTradeLog trade, double targetPoints, FollowThrough follow,
                           Candle fiveMin, Duration len, NavigableMap<Instant, Candle> oneMin, Instant now) {
        Collection<Candle> bars = oneMin.subMap(fiveMin.timestamp(), true, fiveMin.timestamp().plus(len), false).values();
        if (bars.isEmpty()) {
            // No 1-min data for this window: fall back to the 5-min range, keep the stop where it is.
            if (stop.isHitWithin(fiveMin)) return new Exit(fiveMin, stop.fillPrice(fiveMin), "SL_HIT");
            Exit target = targetExit(trade, targetPoints, fiveMin);
            if (target != null) return target;
            if (follow != null && follow.exitOn(fiveMin, len))
                return new Exit(fiveMin, fiveMin.close().doubleValue(), FollowThrough.EXIT_REASON);
            return null;
        }
        for (Candle bar : bars) {
            if (stop.isHitWithin(bar)) return new Exit(bar, stop.fillPrice(bar), "SL_HIT");
            Exit target = targetExit(trade, targetPoints, bar);
            if (target != null) return target;
            if (follow != null && follow.exitOn(bar, TrailingStopLoss.TRAIL_CANDLE))
                return new Exit(bar, bar.close().doubleValue(), FollowThrough.EXIT_REASON);
            if (stop.onCandle(bar, now) == TrailingStopLoss.UpdateOutcome.MISSING_CANDLES) {
                // Historical 1-min data has a hole that cannot be recovered; resume from this bar.
                stop.resyncTo(bar.timestamp().minus(TrailingStopLoss.TRAIL_CANDLE));
                stop.onCandle(bar, now);
            }
        }
        return null;
    }

    /**
     * Live: trails the open trade's stop on the completed 1-min candles of the 5-min candle still forming, so the
     * stop the runner saves (and the exit watcher and Trading page use) moves within a minute instead of at the next
     * 5-min close. Same order as {@link #checkExit}; it never exits: on a bar that reaches the stop or the target it
     * stops there and leaves the exit to the exit watcher and the next 5-min close.
     */
    private void trailFormingCandle(TrailingStopLoss stop, NiftyTradeLog trade, double targetPoints, Instant from,
                                    LocalDate date, NavigableMap<Instant, Candle> oneMin, Instant now) {
        Instant eod = date.atTime(EOD_EXIT_TIME).atZone(IST).toInstant();
        for (Candle bar : oneMin.subMap(from, true, eod, false).values()) {
            if (bar.timestamp().plus(TrailingStopLoss.TRAIL_CANDLE).isAfter(now)) break;   // still forming
            if (stop.isHitWithin(bar) || targetExit(trade, targetPoints, bar) != null) break;
            if (stop.onCandle(bar, now) == TrailingStopLoss.UpdateOutcome.MISSING_CANDLES) {
                stop.resyncTo(bar.timestamp().minus(TrailingStopLoss.TRAIL_CANDLE));
                stop.onCandle(bar, now);
            }
        }
    }

    /**
     * Early exit: within the first {@code earlyExitCandles} completed 5-min candles after entry, a candle closing at least
     * {@code earlyExitPoints} against the entry price ends the trade at that close.
     */
    private static boolean earlyExit(Settings cfg, NiftyTradeLog trade, Candle candle) {
        if (cfg.earlyExitPoints() <= 0) return false;
        long bars = Duration.between(trade.getEntryTimestamp(), candle.timestamp()).toMinutes() / 5;
        if (bars < 1 || bars > cfg.earlyExitCandles()) return false;
        double close = candle.close().doubleValue();
        double against = trade.getOptionType().equals("CE")
                ? trade.getEntrySpotPrice() - close
                : close - trade.getEntrySpotPrice();
        return against >= cfg.earlyExitPoints();
    }

    /** Completed 5-min candle closed back inside the reference range before the stop started trailing. */
    private static boolean failedBreakout(Settings cfg, TrailingStopLoss stop, NiftyTradeLog trade, Candle candle) {
        if (cfg.failedBreakoutPoints() <= 0 || stop.isTrailing()) return false;
        double close = candle.close().doubleValue();
        return trade.getOptionType().equals("CE")
                ? close < trade.getReferenceHigh() - cfg.failedBreakoutPoints()
                : close > trade.getReferenceLow() + cfg.failedBreakoutPoints();
    }

    private Exit targetExit(NiftyTradeLog trade, double targetPoints, Candle bar) {
        if (targetPoints <= 0) return null;
        double open = bar.open().doubleValue();
        if (trade.getOptionType().equals("CE")) {
            double target = trade.getEntrySpotPrice() + targetPoints;
            return bar.high().doubleValue() >= target ? new Exit(bar, Math.max(open, target), "TARGET_HIT") : null;
        }
        double target = trade.getEntrySpotPrice() - targetPoints;
        return bar.low().doubleValue() <= target ? new Exit(bar, Math.min(open, target), "TARGET_HIT") : null;
    }

    private Signal entrySignal(Candle c, String optType, int strike, int atm, double refH, double refL,
                               double sl, Double gap) {
        String reason = String.format("ENTRY %s | ATM %d | Strike %d | RefHigh %.2f | RefLow %.2f | InitialSL %.2f | Gap %s",
                optType, atm, strike, refH, refL, sl, gap == null ? "n/a" : String.format("%.2f%%", gap));
        return new Signal(c.timestamp(), Signal.SignalType.BUY,
                BigDecimal.valueOf(c.close().doubleValue()), reason);
    }

    private Signal exitSignal(Candle c, NiftyTradeLog trade, String reason) {
        String msg = String.format("EXIT %s %d | %s | EntrySpot %.2f | ExitSpot %.2f | InitialSL %.2f | FinalSL %.2f | EstPnL %.2f",
                trade.getOptionType(), trade.getStrikePrice(), reason,
                trade.getEntrySpotPrice(), trade.getExitSpotPrice(),
                trade.getInitialStopLoss(), trade.getFinalStopLoss(), trade.getEstimatedPnl());
        return new Signal(c.timestamp(), Signal.SignalType.SELL,
                BigDecimal.valueOf(c.close().doubleValue()), msg);
    }
}

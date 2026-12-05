package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;

/**
 * {@code entryCandleMinutes} (5 or 3; 5 by default): the length of the candles whose close opens a trade in the
 * opening-range, previous-day and CPR breakouts. With 3, the engines look for the breakout on 3-minute candles built
 * from the 1-minute ones, counted from the start of the 5-minute candles they replace (the end of the reference range,
 * 09:20 for the previous-day and CPR breakouts) and cut at 15:20, the square-off. Everything else stays on its own
 * candles: the reference range, yesterday's levels and the CPR, and the 1-minute walk of stops, targets and trailing.
 * A day without 1-minute candles keeps its 5-minute ones.
 *
 * <p>Backtests only for now: Paper and Live refuse a strategy set to 3 (see TradingService and LiveStrategyRunner).
 *
 * <p>A trade's entry timestamp has always been the start of a 5-minute candle, the entry 5 minutes later (the option
 * prices, the live runner's signal time and the exits read it that way). A trade on a 3-minute candle is therefore
 * recorded with {@link #asFiveMinute}: the same candle, timed as the 5-minute candle that closes when it closes.
 */
public final class EntryCandles {

    public static final String KEY = "entryCandleMinutes";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime EOD = LocalTime.of(15, 20);
    private static final Duration FIVE = Duration.ofMinutes(5);

    private EntryCandles() {}

    /** The entry candle length in minutes: 5 (default) or 3; IllegalArgumentException for anything else. */
    public static int minutes(Params p) {
        String raw = p.stringOr(KEY, "").trim();
        if (raw.isEmpty()) return 5;
        int m;
        try { m = Integer.parseInt(raw); } catch (NumberFormatException e) { m = -1; }
        if (m != 3 && m != 5) throw new IllegalArgumentException(KEY + " must be 3 or 5: " + raw);
        return m;
    }

    /** The length as a Duration. */
    public static Duration length(int minutes) { return Duration.ofMinutes(minutes); }

    /**
     * A day's entry candles and their length in minutes. {@code guardDay}: the candles the entry guards read, up to the
     * entry candle's close (the day's 5-minute candles, or its 1-minute ones with 3-minute entries).
     */
    public record Day(List<Candle> candles, int minutes, List<Candle> guardDay) {
        public Duration length() { return EntryCandles.length(minutes); }
        /** The candle to record a trade on (see {@link #asFiveMinute}). */
        public Candle entry(Candle c) { return asFiveMinute(c, minutes); }
    }

    /**
     * The day's entry candles from {@code from} on: {@code fiveMin} itself when {@code minutes} is 5 or the day has no
     * 1-minute candles from {@code from}, else {@code minutes}-minute candles built from them, counted from
     * {@code from} and again from 15:20 (a candle never spans the square-off). {@code dayFiveMin}: the whole day's
     * 5-minute candles, for the entry guards.
     */
    public static Day of(List<Candle> fiveMin, List<Candle> dayFiveMin, NavigableMap<Instant, Candle> oneMin, LocalDate date,
                         Instant from, int minutes) {
        if (minutes == 5) return new Day(fiveMin, 5, dayFiveMin);
        Instant dayStart = date.atStartOfDay(IST).toInstant(), dayEnd = date.plusDays(1).atStartOfDay(IST).toInstant();
        var bars = oneMin.subMap(from, true, dayEnd, false).values();
        if (bars.isEmpty()) return new Day(fiveMin, 5, dayFiveMin);
        Instant eod = date.atTime(EOD).atZone(IST).toInstant();
        long step = minutes * 60L;
        List<Candle> out = new ArrayList<>();
        Instant slot = null;
        BigDecimal o = null, h = null, l = null, c = null;
        long v = 0;
        for (Candle b : bars) {
            Instant base = b.timestamp().isBefore(eod) ? from : eod;
            Instant s = base.plusSeconds(Math.floorDiv(b.timestamp().getEpochSecond() - base.getEpochSecond(), step) * step);
            if (!s.equals(slot)) {
                if (slot != null) out.add(new Candle(slot, o, h, l, c, v));
                slot = s; o = b.open(); h = b.high(); l = b.low(); v = 0;
            } else {
                h = h.max(b.high()); l = l.min(b.low());
            }
            c = b.close(); v += b.volume();
        }
        out.add(new Candle(slot, o, h, l, c, v));
        return new Day(out, minutes, List.copyOf(oneMin.subMap(dayStart, true, dayEnd, false).values()));
    }

    /**
     * The candle timed as the 5-minute candle that closes when it does (a 3-minute candle starting 09:23 becomes one
     * starting 09:21), so code that reads an entry candle as "the entry is 5 minutes after its start" enters at its close.
     */
    public static Candle asFiveMinute(Candle c, int minutes) {
        if (minutes == 5) return c;
        return new Candle(c.timestamp().plus(length(minutes)).minus(FIVE), c.open(), c.high(), c.low(), c.close(), c.volume());
    }
}

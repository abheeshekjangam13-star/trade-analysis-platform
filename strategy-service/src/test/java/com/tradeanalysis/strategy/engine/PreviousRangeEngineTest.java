package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreviousRangeEngineTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 2);   // Monday: yesterday's range 24000-24200, close 24100
    static final LocalDate DAY = LocalDate.of(2026, 11, 3);    // Tuesday
    static final Instant NOW = LocalDateTime.of(2026, 11, 4, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    static List<Candle> previousDay() {
        return List.of(c(PREV, 9, 15, 24050, 24200, 24000, 24100), c(PREV, 15, 25, 24100, 24150, 24080, 24100));
    }

    static Params params(Map<String, String> extra) {
        java.util.HashMap<String, Object> m = new java.util.HashMap<>();
        m.put("referenceMode", "PREVIOUS_DAY");
        m.put("directions", "PE");
        m.put("entryUntil", "14:00");
        m.put("targetPoints", "30");
        m.putAll(extra);
        return new Params(m);
    }

    @Test
    void opensInsideYesterdaysRangeThenClosesBelowItsLowAndHitsTheTarget() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24120, 24050, 24080));   // opens 24100: inside 24000-24200
        fiveMin.add(c(DAY, 9, 20, 24080, 24090, 24060, 24070));   // still above yesterday's low
        fiveMin.add(c(DAY, 9, 25, 24070, 24075, 23985, 23990));   // closes 23990, below 24000: entry
        fiveMin.add(c(DAY, 9, 30, 23990, 24000, 23960, 23970));
        List<Candle> oneMin = List.of(
                c(DAY, 9, 30, 23990, 23992, 23950, 23955));       // low 23950 <= 23990 - 30 = 23960: target
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin);

        var result = new PreviousRangeEngine().run(series, minutes, params(Map.of()), 7L, NOW, null);

        assertThat(result.tradeLogs()).hasSize(1);
        NiftyTradeLog t = result.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(23990.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(24200.0);     // stop at yesterday's high
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(23960.0);
        assertThat(result.days()).anyMatch(d -> d.date().equals(DAY) && d.status().equals("TRADED"));
    }

    @Test
    void withThreeMinuteEntriesItEntersAtTheFirstThreeMinuteCloseBelowTheLow() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24120, 24050, 24080));
        fiveMin.add(c(DAY, 9, 20, 24080, 24090, 24040, 24060));
        fiveMin.add(c(DAY, 9, 25, 24060, 24060, 23960, 23970));
        // 1-minute: the 09:23–09:26 candle closes 23995, below 24000; the 5-minute close is only at 09:30 (23970).
        List<Candle> oneMin = List.of(
                c(DAY, 9, 20, 24080, 24090, 24070, 24075), c(DAY, 9, 21, 24075, 24080, 24060, 24065), c(DAY, 9, 22, 24065, 24070, 24050, 24060),
                c(DAY, 9, 23, 24060, 24060, 24030, 24040), c(DAY, 9, 24, 24040, 24045, 24010, 24015), c(DAY, 9, 25, 24015, 24020, 23990, 23995),
                c(DAY, 9, 26, 23995, 24000, 23985, 23990), c(DAY, 9, 27, 23990, 23992, 23960, 23962));   // 23960 <= 23995 - 30: target
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin);

        NiftyTradeLog t = new PreviousRangeEngine().run(series, minutes, params(Map.of("entryCandleMinutes", "3")), 7L, NOW, null).tradeLogs().get(0);
        assertThat(t.getEntrySpotPrice()).isEqualTo(23995.0);
        // Recorded as the 5-minute candle closing at 09:26 (EntryCandles): the entry is at 09:26.
        assertThat(t.getEntryTimestamp()).isEqualTo(LocalDateTime.of(DAY, LocalTime.of(9, 21)).atZone(IST).toInstant());
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(23965.0);

        // The same day on 5-minute closes: in at 09:30 at 23970.
        NiftyTradeLog five = new PreviousRangeEngine().run(series, minutes, params(Map.of()), 7L, NOW, null).tradeLogs().get(0);
        assertThat(five.getEntrySpotPrice()).isEqualTo(23970.0);
    }

    @Test
    void aDayThatOpensOutsideYesterdaysRangeIsNotTraded() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 23900, 23950, 23850, 23880));   // opens 23900: below yesterday's low
        fiveMin.add(c(DAY, 9, 25, 23880, 23890, 23800, 23810));
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());

        var result = new PreviousRangeEngine().run(series, minutes, params(Map.of()), 7L, NOW, null);

        assertThat(result.tradeLogs()).isEmpty();
        assertThat(result.days()).anyMatch(d -> d.date().equals(DAY) && d.status().equals("NO_TRADE")
                && d.reason().contains("outside yesterday's range"));
    }

    @Test
    void ceOpensInsideYesterdaysRangeThenClosesAboveItsHighAndHitsTheTarget() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24150, 24090, 24140));   // opens 24100: inside 24000-24200
        fiveMin.add(c(DAY, 9, 20, 24140, 24190, 24130, 24180));   // still below yesterday's high
        fiveMin.add(c(DAY, 9, 25, 24180, 24230, 24175, 24220));   // closes 24220, above 24200: entry
        List<Candle> oneMin = List.of(
                c(DAY, 9, 30, 24220, 24255, 24215, 24250));       // high 24255 >= 24220 + 30: target
        var result = new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin), params(Map.of("directions", "CE")), 7L, NOW, null);

        assertThat(result.tradeLogs()).hasSize(1);
        NiftyTradeLog t = result.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(24220.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(24000.0);     // stop at yesterday's low
        assertThat(t.getReferenceHigh()).isEqualTo(24200.0);       // the reference is yesterday's range, not today's 09:15 candle
        assertThat(t.getReferenceLow()).isEqualTo(24000.0);
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(24250.0);
        assertThat(t.getEstimatedPnl()).isPositive();
    }

    @Test
    void ceStopIsYesterdaysLow() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24150, 24090, 24140));
        fiveMin.add(c(DAY, 9, 20, 24140, 24230, 24130, 24210));   // entry at 24210
        List<Candle> oneMin = List.of(
                c(DAY, 9, 25, 24210, 24212, 24100, 24120),
                c(DAY, 9, 26, 24120, 24125, 23990, 23995));       // low 23990 <= 24000: stop
        var result = new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin), params(Map.of("directions", "CE", "targetPoints", "0")), 7L, NOW, null);

        NiftyTradeLog t = result.tradeLogs().get(0);
        assertThat(t.getExitReason()).isEqualTo("SL_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(24000.0);
    }

    @Test
    void bothTakesTheFirstBreakoutEitherWayOncePerDay() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24120, 24050, 24080));
        fiveMin.add(c(DAY, 9, 20, 24080, 24085, 23980, 23990));   // below the low first: PE
        fiveMin.add(c(DAY, 9, 25, 23990, 24300, 23980, 24250));   // later above the high: ignored (one trade a day)
        var result = new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of()), params(Map.of("directions", "BOTH")), 7L, NOW, null);

        assertThat(result.tradeLogs()).hasSize(1);
        assertThat(result.tradeLogs().get(0).getOptionType()).isEqualTo("PE");
    }

    @Test
    void peOnlyIgnoresABreakoutAboveTheHigh() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24150, 24090, 24140));
        fiveMin.add(c(DAY, 9, 20, 24140, 24230, 24130, 24220));   // above the high: not for PE
        var result = new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of()), params(Map.of()), 7L, NOW, null);
        assertThat(result.tradeLogs()).isEmpty();
    }

    @Test
    void anOptionalStopCapKeepsThePeStopCloseToEntry() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24120, 24050, 24080));
        fiveMin.add(c(DAY, 9, 20, 24080, 24085, 23980, 23990));   // PE entry 23990; yesterday's high 24200 is 210 points away
        List<Candle> oneMin = List.of(c(DAY, 9, 25, 23990, 24095, 23985, 24090));   // rises to 24095
        var series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        var minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin);

        NiftyTradeLog capped = new PreviousRangeEngine().run(series, minutes, params(Map.of("maxStopPoints", "100", "targetPoints", "0")), 7L, NOW, null).tradeLogs().get(0);
        assertThat(capped.getInitialStopLoss()).isEqualTo(24090.0);   // entry + 100, closer than 24200
        assertThat(capped.getExitReason()).isEqualTo("SL_HIT");
        assertThat(capped.getExitSpotPrice()).isEqualTo(24090.0);

        NiftyTradeLog uncapped = new PreviousRangeEngine().run(series, minutes, params(Map.of("targetPoints", "0")), 7L, NOW, null).tradeLogs().get(0);
        assertThat(uncapped.getInitialStopLoss()).isEqualTo(24200.0);   // no cap given: yesterday's high, as before
        assertThat(uncapped.getExitReason()).isEqualTo("EOD_SQUAREOFF");

        NiftyTradeLog wide = new PreviousRangeEngine().run(series, minutes, params(Map.of("maxStopPoints", "500", "targetPoints", "0")), 7L, NOW, null).tradeLogs().get(0);
        assertThat(wide.getInitialStopLoss()).isEqualTo(24200.0);   // a cap wider than the range changes nothing
    }

    @Test
    void anOptionalStopCapKeepsTheCeStopCloseToEntry() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24150, 24090, 24140));
        fiveMin.add(c(DAY, 9, 20, 24140, 24230, 24130, 24220));   // CE entry 24220; yesterday's low 24000 is 220 points away
        List<Candle> oneMin = List.of(c(DAY, 9, 25, 24220, 24225, 24140, 24150));   // dips to 24140
        NiftyTradeLog t = new PreviousRangeEngine().run(new PriceSeries("BANK", Interval.MINUTE_5, fiveMin),
                new PriceSeries("BANK", Interval.MINUTE_1, oneMin),
                params(Map.of("directions", "CE", "underlying", "BANKNIFTY", "maxStopPoints", "80", "targetPoints", "0")), 7L, NOW, null).tradeLogs().get(0);
        assertThat(t.getInitialStopLoss()).isEqualTo(24140.0);   // entry − 80
        assertThat(t.getExitReason()).isEqualTo("SL_HIT");
        assertThat(t.getLotSize()).isEqualTo(30);                 // Bank Nifty
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("maxStopPoints", "-5"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void liveKeepsATradeWithNoExitYetOpen() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24150, 24090, 24140));
        fiveMin.add(c(DAY, 9, 20, 24140, 24230, 24130, 24220));   // CE entry at 24220
        List<Candle> oneMin = List.of(c(DAY, 9, 25, 24220, 24230, 24210, 24225));   // no stop, no target
        Instant tenAm = LocalDateTime.of(DAY, LocalTime.of(10, 0)).atZone(IST).toInstant();
        var live = new NiftyOpeningBreakoutEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin), params(Map.of("directions", "CE")), 7L, tenAm, DAY);
        assertThat(live.openTrades()).hasSize(1);
        assertThat(live.openTrades().get(0).getOptionType()).isEqualTo("CE");
        assertThat(live.openTrades().get(0).getFinalStopLoss()).isEqualTo(24000.0);
        assertThat(live.tradeLogs()).isEmpty();
    }

    @Test
    void directionsCePeOrBoth() {
        PreviousRangeEngine.validateParams(params(Map.of("directions", "CE")));
        PreviousRangeEngine.validateParams(params(Map.of("directions", "BOTH")));
        PreviousRangeEngine.validateParams(params(Map.of("directions", "")));     // empty = PE, as before
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("directions", "WITH_GAP"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PreviousRangeEngine.handles(params(Map.of()))).isTrue();
        assertThat(PreviousRangeEngine.handles(new Params(Map.of("referenceMode", "REFERENCE_CANDLE")))).isFalse();
    }

    // ── Narrow-range filter (NR4 / NR7) ──

    static final LocalDate NR_DAY = LocalDate.of(2026, 10, 28);

    /** Seven sessions before NR_DAY with these high-low ranges, oldest first; each session is centred on 24,100. */
    static List<Candle> sessions(double... ranges) {
        List<Candle> out = new java.util.ArrayList<>();
        for (int k = 0; k < ranges.length; k++) {
            LocalDate d = NR_DAY.minusDays(ranges.length - k);
            double hi = 24100 + ranges[k] / 2, lo = 24100 - ranges[k] / 2;
            out.add(c(d, 9, 15, 24100, hi, lo, 24100));
            out.add(c(d, 15, 25, 24100, 24100, 24100, 24100));
        }
        return out;
    }

    /** NR_DAY opens 24,100 inside yesterday's range and closes above its high at 09:25; the next minute hits +20. */
    static NiftyOpeningBreakoutEngine.BreakoutResult nrRun(List<Candle> history, Map<String, String> extra) {
        double yHigh = history.get(history.size() - 2).high().doubleValue();
        List<Candle> five = new java.util.ArrayList<>(history);
        five.add(c(NR_DAY, 9, 15, 24100, 24105, 24095, 24100));
        five.add(c(NR_DAY, 9, 20, 24100, 24105, 24095, 24100));
        five.add(c(NR_DAY, 9, 25, 24100, yHigh + 6, 24099, yHigh + 5));
        List<Candle> one = List.of(c(NR_DAY, 9, 30, yHigh + 5, yHigh + 30, yHigh + 4, yHigh + 28));
        java.util.HashMap<String, String> p = new java.util.HashMap<>(Map.of("directions", "BOTH", "targetPoints", "20"));
        p.putAll(extra);
        return new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), params(p), 7L, NOW, NR_DAY);
    }

    @Test
    void nr7TradesWhenYesterdaysRangeIsTheSmallestOfTheLastSevenSessions() {
        var r = nrRun(sessions(300, 280, 260, 240, 220, 200, 100), Map.of("narrowRangeDays", "7"));
        assertThat(r.tradeLogs()).hasSize(1);
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(24155.0);       // yesterday's high 24,150 + 5
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
    }

    @Test
    void nr7SkipsTheDayWhenAnEarlierSessionWasNarrower() {
        var r = nrRun(sessions(300, 80, 260, 240, 220, 200, 100), Map.of("narrowRangeDays", "7"));
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days()).anySatisfy(d -> {
            assertThat(d.date()).isEqualTo(NR_DAY);
            assertThat(d.status()).isEqualTo("NO_TRADE");
            assertThat(d.reason()).contains("not NR7");
        });
        // Only the last four sessions count for NR4, so the narrow one six days back does not matter.
        assertThat(nrRun(sessions(300, 80, 260, 240, 220, 200, 100), Map.of("narrowRangeDays", "4")).tradeLogs()).hasSize(1);
    }

    @Test
    void nr4NotNr7LeavesNr7DaysToTheOtherStrategy() {
        var nr7Day = nrRun(sessions(300, 280, 260, 240, 220, 200, 100), Map.of("narrowRangeDays", "4", "excludeNarrowRangeDays", "7"));
        assertThat(nr7Day.tradeLogs()).isEmpty();
        assertThat(nr7Day.days()).anySatisfy(d -> assertThat(d.reason()).contains("also an NR7"));
        var nr4Only = nrRun(sessions(300, 80, 260, 240, 220, 200, 100), Map.of("narrowRangeDays", "4", "excludeNarrowRangeDays", "7"));
        assertThat(nr4Only.tradeLogs()).hasSize(1);
    }

    @Test
    void narrowRangeNeedsEnoughHistoryAndValidSettings() {
        var r = nrRun(sessions(200, 100), Map.of("narrowRangeDays", "7"));
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days()).anySatisfy(d -> assertThat(d.status()).isEqualTo("NO_DATA"));
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("narrowRangeDays", "1"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("excludeNarrowRangeDays", "7"))))
                .hasMessageContaining("needs narrowRangeDays");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("narrowRangeDays", "7", "excludeNarrowRangeDays", "4"))))
                .hasMessageContaining("above narrowRangeDays");
        // Enough calendar days of history are loaded for seven sessions.
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(params(Map.of("narrowRangeDays", "7")))).isGreaterThanOrEqualTo(20);
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(params(Map.of()))).isEqualTo(7);
    }

    @Test
    void entryGuardsAndEntryFromApplyToThePreviousDayBreakout() {
        // Yesterday closed 24100 (range 24000-24200); today opens 24050, a gap-down, inside the range.
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24050, 24100, 24030, 24040));   // high 24100 touches yesterday's close: the gap-down has filled
        fiveMin.add(c(DAY, 9, 20, 24040, 24045, 23985, 23990));   // closes below yesterday's low 24000: PE breakout
        fiveMin.add(c(DAY, 9, 25, 23990, 23995, 23970, 23975));
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());

        assertThat(new PreviousRangeEngine().run(series, minutes, params(Map.of()), 7L, NOW, null).tradeLogs()).hasSize(1);

        var gap = new PreviousRangeEngine().run(series, minutes, params(Map.of("skipIfGapFilled", "true")), 7L, NOW, null);
        assertThat(gap.tradeLogs()).isEmpty();
        assertThat(gap.days()).anyMatch(d -> d.date().equals(DAY) && d.reason().startsWith("Gap filled"));

        // A PE counts rises from a low to a later high: 24030 → 24100 inside the 09:15 candle is 70.
        var swing = new PreviousRangeEngine().run(series, minutes, params(Map.of("maxSwingPoints", "60")), 7L, NOW, null);
        assertThat(swing.tradeLogs()).isEmpty();
        assertThat(swing.days()).anyMatch(d -> d.date().equals(DAY) && d.reason().startsWith("V-reversal: the index rose 70.00"));

        // entryFrom 09:25: the 09:20 cross is too early and the 09:25 candle is no fresh cross.
        var late = new PreviousRangeEngine().run(series, minutes, params(Map.of("entryFrom", "09:25")), 7L, NOW, null);
        assertThat(late.tradeLogs()).isEmpty();
    }

    /** Yesterday 24000-24200. Today's 09:15 candle opens inside and closes at 23990, below the low: the opt-in trigger. */
    static List<Candle> referenceClosesBelowLow() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24050, 24060, 23980, 23990));
        fiveMin.add(c(DAY, 9, 20, 23990, 23995, 23970, 23975));
        return fiveMin;
    }

    @Test
    void theReferenceCandlesCloseBeyondTheLevelIsTheSignalWhenTheOptionIsOn() {
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, referenceClosesBelowLow());
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        var result = new PreviousRangeEngine().run(series, minutes, params(Map.of("triggerOnReferenceClose", "true")), 7L, NOW, null);
        assertThat(result.tradeLogs()).hasSize(1);
        NiftyTradeLog t = result.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getEntryTimestamp()).isEqualTo(LocalDateTime.of(DAY, LocalTime.of(9, 15)).atZone(IST).toInstant());
        assertThat(t.getEntrySpotPrice()).isEqualTo(23990.0);   // the 09:15 candle's close
    }

    @Test
    void withTheOptionOffTheReferenceCloseIsNotASignal() {
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, referenceClosesBelowLow());
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        var result = new PreviousRangeEngine().run(series, minutes, params(Map.of()), 7L, NOW, null);
        assertThat(result.tradeLogs()).isEmpty();
    }

    @Test
    void theReferenceCandleIsExemptFromEntryFrom() {
        // entryFrom 09:30: the 09:15 candle starts before it, but it is the signal, so it still buys.
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, referenceClosesBelowLow());
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        var result = new PreviousRangeEngine().run(series, minutes,
                params(Map.of("triggerOnReferenceClose", "true", "entryFrom", "09:30")), 7L, NOW, null);
        assertThat(result.tradeLogs()).hasSize(1);
    }

    @Test
    void theOptionMustBeTrueOrFalseAndOnlyForPreviousDayAndCpr() {
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(params(Map.of("triggerOnReferenceClose", "maybe"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("true or false");
        Params openingRange = new Params(new java.util.HashMap<String, Object>(Map.of("triggerOnReferenceClose", "true", "directions", "PE")));
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(openingRange))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("previous-day and CPR");
    }

    @Test
    void theCeSideFiresOnTheReferenceCloseAboveTheHighToo() {
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24150, 24250, 24140, 24230));   // closes 24230, above yesterday's high 24200: CE
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        var result = new PreviousRangeEngine().run(series, minutes,
                params(Map.of("directions", "CE", "triggerOnReferenceClose", "true")), 7L, NOW, null);
        assertThat(result.tradeLogs()).hasSize(1);
        assertThat(result.tradeLogs().get(0).getOptionType()).isEqualTo("CE");
    }

    @Test
    void theTriggerDoesNotFireBeforeTheReferenceCandleHasClosed() {
        // At 09:17 the 09:15 candle is still forming: it closes at 09:20, so nothing may be bought yet.
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, referenceClosesBelowLow());
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        Instant at0917 = LocalDateTime.of(DAY, LocalTime.of(9, 17)).atZone(IST).toInstant();
        var result = new PreviousRangeEngine().run(series, minutes,
                params(Map.of("triggerOnReferenceClose", "true")), 7L, at0917, null);
        assertThat(result.tradeLogs()).isEmpty();
    }

    @Test
    void theTriggerNeedsFiveMinuteEntryCandles() {
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params(Map.of(
                "triggerOnReferenceClose", "true", "entryCandleMinutes", "3"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("5-minute");
    }

    @Test
    void theOptionIsValidatedForOpeningRangeStrategiesToo() {
        Params openingRange = new Params(new java.util.HashMap<String, Object>(Map.of("triggerOnReferenceClose", "maybe", "directions", "PE")));
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(openingRange))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("true or false");
    }

    @Test
    void withTheOptionOnAnInsideReferenceCandleLeavesTheNormalCrossToFire() {
        // The 09:15 candle closes inside the range, so the trigger does not fire: the 09:25 cross below the low still buys.
        List<Candle> fiveMin = new java.util.ArrayList<>(previousDay());
        fiveMin.add(c(DAY, 9, 15, 24100, 24120, 24050, 24080));
        fiveMin.add(c(DAY, 9, 20, 24080, 24090, 24060, 24070));
        fiveMin.add(c(DAY, 9, 25, 24070, 24075, 23985, 23990));
        PriceSeries series = new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin);
        PriceSeries minutes = new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of());
        var result = new PreviousRangeEngine().run(series, minutes, params(Map.of("triggerOnReferenceClose", "true")), 7L, NOW, null);
        assertThat(result.tradeLogs()).hasSize(1);
        assertThat(result.tradeLogs().get(0).getOptionType()).isEqualTo("PE");
    }
}

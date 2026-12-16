package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SMC + CRT on hand-made 5-minute candles: the whole setup, one trade a day, and a day with no sweep. */
class SmcCrtEngineTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate DAY = LocalDate.of(2026, 12, 14);
    static final Instant NOW = DAY.atTime(16, 0).atZone(IST).toInstant();

    static Candle c(LocalTime t, double o, double h, double l, double cl) {
        return new Candle(DAY.atTime(t).atZone(IST).toInstant(), BigDecimal.valueOf(o), BigDecimal.valueOf(h), BigDecimal.valueOf(l),
                BigDecimal.valueOf(cl), 0);
    }

    static Params p(String... kv) {
        Map<String, String> m = new HashMap<>();
        m.put("referenceMode", "SMC_CRT");
        m.put("directions", "CE");
        m.put("lots", "2");
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Params(new HashMap<>(m));
    }

    /** One minute candles every minute from 09:15 to 15:25 at {@code price}, so an open trade has nothing to hit. */
    static PriceSeries minutes(double price) {
        List<Candle> out = new ArrayList<>();
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(15, 25)); t = t.plusMinutes(1))
            out.add(c(t, price, price, price, price));
        return new PriceSeries("NIFTY 50", Interval.MINUTE_1, out);
    }

    /**
     * A long setup: the 10:15 range 60–160; a sweep of 60 at 10:15 closing back inside; displacement to 88 at 10:20; a fair
     * value gap 75–80 between the sweep candle and the candle after the displacement; a retest at 10:30; a close above 80
     * at 10:35 (entry 81); stop 53 (the sweep's low less 5); target 160.
     */
    static List<Candle> longDay() {
        List<Candle> bars = new ArrayList<>();
        bars.add(c(LocalTime.of(9, 15), 80, 160, 60, 80));            // the range's wide first candle
        for (LocalTime t = LocalTime.of(9, 20); t.isBefore(LocalTime.of(10, 15)); t = t.plusMinutes(5))
            bars.add(c(t, 80, 90, 70, 80));
        bars.add(c(LocalTime.of(10, 15), 62, 75, 58, 70));            // sweep of the low, closes back inside
        bars.add(c(LocalTime.of(10, 20), 70, 97, 69.5, 88));          // displacement: body 18 of 27.5, above the average range
        bars.add(c(LocalTime.of(10, 25), 88, 93, 80, 92));            // after the displacement: gap 75-80
        bars.add(c(LocalTime.of(10, 30), 92, 92, 78, 77));            // retest into the gap, closes inside
        bars.add(c(LocalTime.of(10, 35), 77, 83, 77, 81));            // closes back out above the gap: entry 81
        for (LocalTime t = LocalTime.of(10, 40); t.isBefore(LocalTime.of(15, 30)); t = t.plusMinutes(5))
            bars.add(c(t, 81, 82, 80.5, 81));
        return bars;
    }

    @Test
    void aFullSetupTradesOnceAtTheCloseOfTheRetestCandle() {
        PriceSeries s = new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay());
        var r = new SmcCrtEngine().run(s, minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getEntrySpotPrice()).isEqualTo(81.0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntryTimestamp()).isEqualTo(DAY.atTime(10, 35).atZone(IST).toInstant());
        assertThat(t.getInitialStopLoss()).isEqualTo(53.0);
        assertThat(r.days()).extracting(NiftyOpeningBreakoutEngine.DayReport::status).containsExactly("TRADED");
    }

    @Test
    void noSweepMeansNoTradeAndAReason() {
        List<Candle> bars = new ArrayList<>(longDay());
        bars.set(bars.indexOf(bars.stream().filter(x -> x.timestamp().equals(DAY.atTime(10, 15).atZone(IST).toInstant())).findFirst().orElseThrow()),
                c(LocalTime.of(10, 15), 80, 85, 78, 82));   // no close back out of the range's low
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("No SMC+CRT setup");
    }

    @Test
    void aTargetCloserThanTwiceTheRiskIsSkipped() {
        // Same day, but the far side of the range is only 100 above the bottom, so the reward (19) is under twice the risk (28).
        List<Candle> bars = new ArrayList<>(longDay());
        bars.set(0, c(LocalTime.of(9, 15), 80, 100, 60, 80));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("reward");
    }

    @Test
    void theSettingsAreChecked() {
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("entryUntil", "15:00")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("entryUntil");
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("targetPoints", "50")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("far side of the range");
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("displacementBody", "0.1")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("displacementBody");
        SmcCrtEngine.validateParams(p());   // the defaults are fine
    }

    /** The long day mirrored around 300: the same setup on the short side (PE). */
    static List<Candle> shortDay() {
        List<Candle> out = new ArrayList<>();
        for (Candle x : longDay())
            out.add(new Candle(x.timestamp(), BigDecimal.valueOf(300 - x.open().doubleValue()), BigDecimal.valueOf(300 - x.low().doubleValue()),
                    BigDecimal.valueOf(300 - x.high().doubleValue()), BigDecimal.valueOf(300 - x.close().doubleValue()), 0));
        return out;
    }

    static List<Candle> replace(List<Candle> bars, LocalTime t, Candle with) {
        List<Candle> out = new ArrayList<>(bars);
        Instant at = DAY.atTime(t).atZone(IST).toInstant();
        out.replaceAll(x -> x.timestamp().equals(at) ? with : x);
        return out;
    }

    @Test
    void theShortSideMirrorsTheLongOne() {
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, shortDay()), minutes(219), p("directions", "BOTH"), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(219.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(247.0);
    }

    @Test
    void theTargetIsTheFarSideOfTheRangeAndExitsThere() throws Exception {
        List<Candle> flat = new ArrayList<>();
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(15, 25)); t = t.plusMinutes(1)) {
            double px = t.equals(LocalTime.of(10, 40)) ? 165 : 81;   // the 10:40 minute trades through the 160 target
            flat.add(c(t, 81, Math.max(px, 81), Math.min(px, 81), px == 165 ? 165 : 81));
        }
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, flat), p(), 1L, NOW, null);
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getExitSpotPrice()).isEqualTo(160.0);
    }

    @Test
    void aFarSideAlreadyReachedBeforeTheEntryIsNoTrade() {
        // The 10:25 candle trades up to 165, through the 160 target, before the retest: the trade is skipped.
        List<Candle> bars = replace(longDay(), LocalTime.of(10, 25), c(LocalTime.of(10, 25), 88, 165, 80, 92));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("far side of the range was reached");
    }

    @Test
    void rangeAndCupSettingsAreRefusedToo() {
        for (String key : List.of("minRangePoints", "maxRangePoints", "targetR", "maxPrevRangeRatio", "cupMinPoints")) {
            assertThatThrownBy(() -> SmcCrtEngine.validateParams(p(key, "60")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(key);
        }
        SmcCrtEngine.validateParams(p("initialStop", "MIDPOINT", "minRangePoints", "0", "targetR", "0"));
    }

    @Test
    void moreSettingsThatThisStrategyDoesNotReadAreRefusedAndOffValuesAreFine() {
        for (String key : List.of("gapFilter", "referenceMinutes", "maxTradesPerDay", "entryFrom", "onlyOn", "breakBufferPoints")) {
            assertThatThrownBy(() -> SmcCrtEngine.validateParams(p(key, "1")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(key);
        }
        SmcCrtEngine.validateParams(p("gapFilter", "NONE", "trendSma", "0", "maxStopPoints", "0", "prevRangeSweep", "false"));
    }

    @Test
    void settingsThatThisStrategyDoesNotReadAreRefused() {
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("narrowRangeDays", "7")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("narrowRangeDays");
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("trendSma", "3")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("trendSma");
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("maxStopPoints", "50")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxRiskPoints");
    }

    @Test
    void aWeakFirstDisplacementIsSkippedAndTheNextOneIsTried() {
        // The first candle is wider, so the range's far side is 220. Displacement 10:20 fails its gap (10:25 does not clear the
        // sweep); displacement 10:25 then has a gap 97-103, a retest at 10:35, a close back out at 10:40 (entry 104).
        List<Candle> bars = longDay();
        bars = replace(bars, LocalTime.of(9, 15), c(LocalTime.of(9, 15), 80, 220, 60, 80));
        bars = replace(bars, LocalTime.of(10, 25), c(LocalTime.of(10, 25), 72, 93, 71, 92));
        bars = replace(bars, LocalTime.of(10, 30), c(LocalTime.of(10, 30), 92, 104, 103, 104));
        bars = replace(bars, LocalTime.of(10, 35), c(LocalTime.of(10, 35), 104, 104, 100, 101));
        bars = replace(bars, LocalTime.of(10, 40), c(LocalTime.of(10, 40), 101, 105, 100.5, 104));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(104),
                p("displacementRange", "0.5"), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        assertThat(r.tradeLogs().get(0).getEntrySpotPrice()).isEqualTo(104.0);
        assertThat(r.tradeLogs().get(0).getInitialStopLoss()).isEqualTo(53.0);
    }

    @Test
    void aFarSideTouchBeforeTheSweepMeansNoTrade() {
        // The 10:15 candle reaches 165, through the 160 far side, without sweeping; the sweep is at 10:20. The reason
        // asserted below is the pre-sweep one, so the check is what makes this no trade.
        List<Candle> bars = new ArrayList<>();
        for (Candle x : longDay()) if (istTimeOf(x).isBefore(LocalTime.of(10, 15))) bars.add(x);
        bars.add(c(LocalTime.of(10, 15), 85, 165, 84, 85));
        bars.add(c(LocalTime.of(10, 20), 62, 75, 58, 70));
        bars.add(c(LocalTime.of(10, 25), 70, 97, 69.5, 88));
        bars.add(c(LocalTime.of(10, 30), 88, 93, 80, 92));
        bars.add(c(LocalTime.of(10, 35), 92, 92, 78, 77));
        bars.add(c(LocalTime.of(10, 40), 77, 83, 77, 81));
        for (LocalTime t = LocalTime.of(10, 45); t.isBefore(LocalTime.of(15, 30)); t = t.plusMinutes(5)) bars.add(c(t, 81, 82, 80.5, 81));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("far side of the range was reached before the sweep");
    }

    static LocalTime istTimeOf(Candle x) { return x.timestamp().atZone(IST).toLocalTime(); }

    @Test
    void aRetestThatTradesThroughTheSweepIsNoTrade() {
        // The retest candle at 10:30 trades down to 55, through the sweep candle's low of 58: the sweep thesis is broken.
        List<Candle> bars = replace(longDay(), LocalTime.of(10, 30), c(LocalTime.of(10, 30), 92, 92, 55, 77));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        // Without the check this day trades (stop 50, reward 79 against risk 31): the no-trade outcome is the rule at work.
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).startsWith("No SMC+CRT setup");
    }

    @Test
    void aTrailSetOnTheStrategyMovesTheStopOnceThePriceHasRunPastIt() {
        // The far side is 260, so the target is out of reach. The price climbs 1 point a minute from 81 to 200 (past
        // 100 points in favour), then falls back to 150. With trailAfterPoints 100 the stop must have moved above 53.
        List<Candle> bars = replace(longDay(), LocalTime.of(9, 15), c(LocalTime.of(9, 15), 80, 260, 60, 80));
        List<Candle> mins = new ArrayList<>();
        double px = 81;
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(15, 25)); t = t.plusMinutes(1)) {
            if (!t.isBefore(LocalTime.of(10, 36))) px = t.isBefore(LocalTime.of(12, 40)) ? Math.min(200, px + 1) : Math.max(150, px - 1);
            mins.add(c(t, px, px + 0.5, px - 0.5, px));
        }
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), new PriceSeries("NIFTY 50", Interval.MINUTE_1, mins),
                p("trailAfterPoints", "100", "trailMinutes", "10", "displacementRange", "0.5"), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        assertThat(r.tradeLogs().get(0).getExitReason()).isEqualTo("SL_HIT");
        assertThat(r.tradeLogs().get(0).getFinalStopLoss()).isGreaterThan(53.0);
    }

    @Test
    void theRetestMustComeBeforeEntryUntil() {
        // The close back out is at 10:35; with entryUntil 10:33 that candle is too late: no trade.
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()), minutes(81), p("entryUntil", "10:33"), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
    }

    @Test
    void aDisplacementOutsideTheSixCandleWindowIsNoSetup() {
        // The only strong candle is at 10:50, seven candles after the 10:15 sweep: outside the window.
        List<Candle> bars = new ArrayList<>(longDay());
        bars = replace(bars, LocalTime.of(10, 20), c(LocalTime.of(10, 20), 70, 71, 69.5, 71));
        bars = replace(bars, LocalTime.of(10, 25), c(LocalTime.of(10, 25), 71, 72, 70.5, 71.5));
        bars = replace(bars, LocalTime.of(10, 30), c(LocalTime.of(10, 30), 71.5, 72, 71, 71.8));
        bars = replace(bars, LocalTime.of(10, 35), c(LocalTime.of(10, 35), 71.8, 72, 71.5, 72));
        bars = replace(bars, LocalTime.of(10, 40), c(LocalTime.of(10, 40), 72, 72.5, 71.8, 72.2));
        bars = replace(bars, LocalTime.of(10, 45), c(LocalTime.of(10, 45), 72.2, 72.5, 72, 72.3));
        bars = replace(bars, LocalTime.of(10, 50), c(LocalTime.of(10, 50), 70, 97, 69.5, 88));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("no strong displacement within 6 candles");
    }

    @Test
    void aGapBelowMinGapPointsIsNoSetup() {
        // The gap is 5 points; a required gap of 50 leaves no setup.
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()), minutes(81), p("minGapPoints", "50"), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("fair value gap");
    }

    @Test
    void aStopWiderThanMaxRiskIsSkipped() {
        // The stop is 28 points from entry; a limit of 20 skips it.
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()), minutes(81), p("maxRiskPoints", "20"), 1L, NOW, null);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("points away");
    }

    @Test
    void bothDirectionsStillTakeTheLongSetup() {
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()), minutes(81), p("directions", "BOTH"), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        assertThat(r.tradeLogs().get(0).getOptionType()).isEqualTo("CE");
    }

    @Test
    void aLiveTradeStillOpenIsReportedAsOpenNotClosed() {
        // Only candles up to 10:46 and no exit yet: the live run keeps the trade open with its current stop.
        Instant liveNow = DAY.atTime(10, 46).atZone(IST).toInstant();
        List<Candle> mins = new ArrayList<>();
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(10, 46)); t = t.plusMinutes(1)) mins.add(c(t, 81, 81, 81, 81));
        var r = new SmcCrtEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, longDay()),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, mins), p(), 1L, liveNow, null);
        assertThat(r.openTrades()).hasSize(1);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.openTrades().get(0).getInitialStopLoss()).isEqualTo(53.0);
    }

    @Test
    void aRetestCandleThatTouchesAndClosesOutIsTheEntry() {
        // Product ruling: a single candle that touches the gap and closes back out is a valid entry. The 10:30 candle
        // trades down to the gap (78, inside 75-80) and closes at 82, above its top: entry at 10:30, not 10:35.
        List<Candle> bars = replace(longDay(), LocalTime.of(10, 30), c(LocalTime.of(10, 30), 92, 92, 78, 82));
        var r = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(82), p(), 1L, NOW, null);
        assertThat(r.tradeLogs()).hasSize(1);
        assertThat(r.tradeLogs().get(0).getEntryTimestamp()).isEqualTo(DAY.atTime(10, 30).atZone(IST).toInstant());
        assertThat(r.tradeLogs().get(0).getEntrySpotPrice()).isEqualTo(82.0);
    }

    @Test
    void theNewRuleSettingsAcceptTheirValuesAndRefuseOthers() {
        SmcCrtEngine.validateParams(p("farSideRule", "CLOSE_BEYOND", "displacementSizeRef", "SWEEP"));
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("farSideRule", "MAYBE")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("farSideRule");
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(p("displacementSizeRef", "CANDLE")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("displacementSizeRef");
    }

    @Test
    void theApprovedDefaultsAreGapThreeAndSizeOne() {
        // Option 2 of the product owner's ruling: gap 3, displacement size 1.0 times the average range, body 0.6, far side on a touch.
        var cfg = SmcCrtEngine.Settings.from(p());
        assertThat(cfg.minGapPoints()).isEqualTo(3.0);
        assertThat(cfg.displacementRange()).isEqualTo(1.0);
        assertThat(cfg.displacementBody()).isEqualTo(0.6);
        assertThat(cfg.farSideCloseOnly()).isFalse();
        assertThat(cfg.sizeFromSweep()).isFalse();
    }

    @Test
    void closeBeyondLetsAWickThroughTheFarSideCountAsNotReached() {
        // The 10:25 candle wicks to 165, through the 160 far side, but closes at 92: STRICT skips it, CLOSE_BEYOND trades.
        List<Candle> bars = replace(longDay(), LocalTime.of(10, 25), c(LocalTime.of(10, 25), 88, 165, 80, 92));
        var strict = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(strict.tradeLogs()).isEmpty();
        var beyond = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p("farSideRule", "CLOSE_BEYOND"), 1L, NOW, null);
        assertThat(beyond.tradeLogs()).hasSize(1);
    }

    @Test
    void theSweepCandleSizeReferenceAcceptsAnDisplacementTheAverageRejects() {
        // The displacement candle is 18.5 points: above the sweep candle's 17, below the 20-candle average (about 26 here).
        List<Candle> bars = replace(longDay(), LocalTime.of(10, 20), c(LocalTime.of(10, 20), 70, 88.5, 70, 84));
        var avg = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p(), 1L, NOW, null);
        assertThat(avg.tradeLogs()).isEmpty();
        var sweep = new SmcCrtEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, bars), minutes(81), p("displacementSizeRef", "SWEEP"), 1L, NOW, null);
        assertThat(sweep.tradeLogs()).hasSize(1);
    }
}

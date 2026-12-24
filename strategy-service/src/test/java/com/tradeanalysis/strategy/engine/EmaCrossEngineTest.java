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

class EmaCrossEngineTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 2), DAY = LocalDate.of(2026, 11, 3);
    static final Instant NOW = LocalDateTime.of(2026, 11, 4, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    /** EMA 2/3 keeps the arithmetic small; the rules are the same as for 9/21. */
    static Params params(String... extra) {
        Map<String, Object> m = new HashMap<>(Map.of("referenceMode", "EMA_CROSS", "fastEma", "2", "slowEma", "3", "targetPoints", "4"));
        for (int i = 0; i < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        return new Params(m);
    }

    /** Flat at 100 yesterday, a dip to 98 from 09:15 (fast EMA under slow), then a jump to 110 on the {@code jumpAt} candle. */
    static List<Candle> bars(LocalTime jumpAt) {
        List<Candle> out = new ArrayList<>();
        for (int m = 0; m < 3; m++) out.add(c(PREV, 15, 10 + 5 * m, 100, 100, 100, 100));
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(10, 0)); t = t.plusMinutes(5)) {
            boolean jump = t.equals(jumpAt), after = t.isAfter(jumpAt);
            double close = after ? 110 : jump ? 110 : t.equals(LocalTime.of(9, 15)) ? 99 : 98;
            double low = t.equals(LocalTime.of(9, 35)) ? 97.5 : Math.min(close, 97.9);
            out.add(c(DAY, t.getHour(), t.getMinute(), 98, Math.max(close, 98.5), low, close));
        }
        return out;
    }

    static NiftyOpeningBreakoutEngine.BreakoutResult run(List<Candle> five, List<Candle> one, Params p) {
        return new EmaCrossEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five), new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), p, 5L, NOW, DAY);
    }

    @Test
    void fastEmaCrossingAboveTheSlowOneAfter0945BuysCeWithASwingStop() {
        var r = run(bars(LocalTime.of(9, 45)), List.of(c(DAY, 9, 50, 110, 114.5, 109, 114)), params());
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(110.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(97.5);       // lowest low of 09:35, 09:40, 09:45
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(114.0);
    }

    /** Dip to 98 until 09:40, a cross on the 09:45 close of 110, then the given candles from 09:50 on. */
    static List<Candle> pullbackBars(Candle... after) {
        List<Candle> out = new ArrayList<>();
        for (int m = 0; m < 3; m++) out.add(c(PREV, 15, 10 + 5 * m, 100, 100, 100, 100));
        for (LocalTime t = LocalTime.of(9, 15); t.isBefore(LocalTime.of(9, 45)); t = t.plusMinutes(5))
            out.add(c(DAY, t.getHour(), t.getMinute(), 98, 98.5, 97.9, 98));
        out.add(c(DAY, 9, 45, 98, 110.5, 98, 110));
        out.addAll(List.of(after));
        return out;
    }

    static final String RETEST = "entryMode", RETEST_ON = "RETEST_BREAKOUT";

    @Test
    void retestOfTheFastEmaThenBreakoutEntersAtTheBreakoutClose() {
        // 09:50 pulls back to 107 (touches the fast EMA, closes above the slow one) and 09:55 breaks above 111.
        var five = pullbackBars(c(DAY, 9, 50, 110, 111, 107, 111), c(DAY, 9, 55, 111, 113, 111, 112.5));
        var one = List.of(c(DAY, 10, 0, 112.5, 117, 112, 116.5));   // exits are checked from the candle after the entry's 5 minutes
        var r = run(five, one, params(RETEST, RETEST_ON));
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(112.5);
        assertThat(t.getInitialStopLoss()).isEqualTo(98.0);       // lowest low of the last 3 candles (09:45 onwards)
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
    }

    @Test
    void noPullbackMeansNoRetestAndNoTrade() {
        // The cross on 09:45 never comes back to the fast EMA, so the cross entry trades and the retest entry doesn't.
        var five = pullbackBars(c(DAY, 9, 50, 110, 112, 110.5, 111.5), c(DAY, 9, 55, 111.5, 114, 111, 113.5));
        var one = List.of(c(DAY, 9, 56, 113, 118, 112, 117));
        assertThat(run(five, one, params(RETEST, RETEST_ON)).tradeLogs()).isEmpty();
        assertThat(run(five, one, params()).tradeLogs()).hasSize(1);
    }

    @Test
    void closingThroughTheSlowEmaBeforeTheBreakoutCancelsTheSetup() {
        var five = pullbackBars(c(DAY, 9, 50, 110, 111, 107, 111), c(DAY, 9, 55, 111, 111.5, 99, 100),
                c(DAY, 10, 0, 100, 114, 100, 113));
        var one = List.of(c(DAY, 9, 56, 100, 101, 99, 100));
        assertThat(run(five, one, params(RETEST, RETEST_ON)).tradeLogs()).isEmpty();
    }

    @Test
    void slowEmaStopSitsAtTheSlowAverageNotTheSwingLow() {
        var five = pullbackBars(c(DAY, 9, 50, 110, 111, 107, 111), c(DAY, 9, 55, 111, 113, 111, 112.5));
        var one = List.of(c(DAY, 10, 0, 112.5, 117, 112, 116.5));
        var r = run(five, one, params(RETEST, RETEST_ON, "stopMode", "SLOW_EMA"));
        double stop = r.tradeLogs().get(0).getInitialStopLoss();
        assertThat(stop).isBetween(100.0, 112.0);   // the 3-EMA sits between the dip and the entry, not at 98
        assertThat(stop).isNotEqualTo(98.0);
    }

    @Test
    void targetRSetsTheTargetFromTheStopDistance() {
        // Stop 98, entry 112.5: 1R is 14.5 points, so the target is 127. A 117 high must not hit it.
        var five = pullbackBars(c(DAY, 9, 50, 110, 111, 107, 111), c(DAY, 9, 55, 111, 113, 111, 112.5));
        var one = List.of(c(DAY, 10, 0, 112.5, 117, 112, 116.5));
        var r = run(five, one, params(RETEST, RETEST_ON, "targetR", "1"));
        assertThat(r.tradeLogs().get(0).getExitReason()).isNotEqualTo("TARGET_HIT");
    }

    @Test
    void retestWindowLimitsHowLateTheRetestCanCome() {
        // The fast EMA is touched two candles after the cross, so a window of 1 gives no trade and 12 trades.
        var five = pullbackBars(c(DAY, 9, 50, 110, 112, 110.5, 111.5), c(DAY, 9, 55, 111.5, 113, 111, 112.5),
                c(DAY, 10, 0, 112.5, 114, 112.5, 113.5));
        var one = List.of(c(DAY, 10, 5, 113.5, 118, 113, 117));
        assertThat(run(five, one, params(RETEST, RETEST_ON, "retestWindow", "1")).tradeLogs()).isEmpty();
        assertThat(run(five, one, params(RETEST, RETEST_ON)).tradeLogs()).hasSize(1);
    }

    @Test
    void retestBreakoutIsTakenOnlyForTheDirectionsAllowed() {
        var five = pullbackBars(c(DAY, 9, 50, 110, 111, 107, 111), c(DAY, 9, 55, 111, 113, 111, 112.5));
        var one = List.of(c(DAY, 10, 0, 112.5, 117, 112, 116.5));
        assertThat(run(five, one, params(RETEST, RETEST_ON, "directions", "PE")).tradeLogs()).isEmpty();
    }

    @Test
    void gapFilterSkipsDaysOutsideTheChosenGap() {
        // The test day opens 2% under the previous close (98 against 100), so it is a gap-down day of 2%.
        var five = bars(LocalTime.of(9, 45));
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params()).tradeLogs()).hasSize(1);                                   // no filter: trades
        assertThat(run(five, one, params("gapFilter", "GAP_UP", "gapPct", "0.3")).tradeLogs()).isEmpty();   // not a gap-up
        assertThat(run(five, one, params("gapFilter", "GAP_DOWN", "gapPct", "1")).tradeLogs()).hasSize(1);  // 2% down, at least 1%
        assertThat(run(five, one, params("gapFilter", "NOT_GAP_DOWN", "gapPct", "1")).tradeLogs()).isEmpty();
        assertThat(run(five, one, params("gapFilter", "FLAT", "gapPct", "0.5")).tradeLogs()).isEmpty();
        assertThat(run(five, one, params("gapFilter", "FLAT", "gapPct", "2.5")).tradeLogs()).hasSize(1);
        assertThat(run(five, one, params("gapFilter", "GAP_UP", "gapPct", "0.3")).days())
                .anySatisfy(d -> assertThat(d.reason()).contains("not a gap-up of 0.3000% or more"));
    }

    @Test
    void gapFilterBoundariesAndAnyGapAreInclusiveAndLiveMatchesBacktest() {
        // The day opens exactly 2% under yesterday's close.
        var five = bars(LocalTime.of(9, 45));
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("gapFilter", "GAP_DOWN", "gapPct", "2")).tradeLogs()).hasSize(1);   // -2 <= -2
        assertThat(run(five, one, params("gapFilter", "NOT_GAP_DOWN", "gapPct", "2")).tradeLogs()).isEmpty(); // -2 is not > -2
        assertThat(run(five, one, params("gapFilter", "FLAT", "gapPct", "2")).tradeLogs()).hasSize(1);       // |-2| <= 2
        assertThat(run(five, one, params("gapFilter", "ANY_GAP", "gapPct", "2")).tradeLogs()).hasSize(1);    // |-2| >= 2
        assertThat(run(five, one, params("gapFilter", "ANY_GAP", "gapPct", "2.5")).tradeLogs()).isEmpty();
        assertThat(run(five, one, params("gapFilter", "NONE")).tradeLogs()).hasSize(1);
        var live = new EmaCrossEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), params("gapFilter", "GAP_UP", "gapPct", "0.3"), 5L, NOW, DAY);
        assertThat(live.tradeLogs()).isEmpty();   // the live path applies the same gap rule
    }

    @Test
    void gapFilterRejectsPointsForTheEmaCross() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(params("gapFilter", "GAP_UP", "gapPoints", "20")))
                .hasMessageContaining("percentage of yesterday's close");
    }

    @Test
    void aGapFilterWithNoSizeUsesTheFormDefaultOfPointTwoPercent() {
        var five = bars(LocalTime.of(9, 45));                  // opens 2% under yesterday's close
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("gapFilter", "GAP_DOWN")).tradeLogs()).hasSize(1);   // -2% is at least 0.2% down
        assertThat(run(five, one, params("gapFilter", "GAP_UP")).tradeLogs()).isEmpty();
    }

    @Test
    void aBlankGapSizeMeansTheDefault() {
        var five = bars(LocalTime.of(9, 45));                       // opens 2% under yesterday's close
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("gapFilter", "GAP_DOWN", "gapPct", "")).tradeLogs()).hasSize(1);
    }

    @Test
    void aGapExactlyAtTheSizeIsNotLostToFloatError() {
        // Yesterday closed 100 and the day opens 100.3: the gap is 0.3%, which must pass a 0.3% gap-up filter.
        var five = new ArrayList<>(List.of(c(PREV, 15, 10, 100, 100, 100, 100), c(PREV, 15, 15, 100, 100, 100, 100),
                c(PREV, 15, 20, 100, 100, 100, 100), c(DAY, 9, 15, 100.3, 101, 100, 100.5)));
        var r = run(five, List.of(), params("gapFilter", "GAP_UP", "gapPct", "0.3"));
        // The gap passes, so the day is not skipped: no crossover is found here, which is the reason given.
        assertThat(r.days()).anySatisfy(d -> assertThat(d.reason()).contains("crossover"));
        assertThat(r.days()).noneSatisfy(d -> assertThat(d.status()).isEqualTo("SKIPPED"));
    }

    @Test
    void emaCrossoverRefusesAMaximumGapInsteadOfIgnoringIt() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(params("gapFilter", "GAP_UP", "gapPct", "0.2", "maxGapPct", "2")))
                .hasMessageContaining("has no maximum gap");
    }

    @Test
    void anyGapAtZeroTradesEveryDay() {
        var five = bars(LocalTime.of(9, 45));                  // opens 2% under yesterday's close
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("gapFilter", "ANY_GAP", "gapPct", "0")).tradeLogs()).hasSize(1);
    }

    @Test
    void aNoPreviousCloseDayIsNotSkippedWithoutAFilter() {
        var five = new ArrayList<>(List.of(c(PREV, 15, 10, 0, 0, 0, 0), c(DAY, 9, 15, 100, 101, 99, 100)));
        var r = run(five, List.of(), params());   // no filter: the gap is not needed, so the reason is not the gap's
        assertThat(r.days()).noneSatisfy(d -> assertThat(d.reason()).contains("No previous close"));
    }

    @Test
    void theLiveRunTradesTheSameDayAsTheBacktestWithoutAFilter() {
        var five = bars(LocalTime.of(9, 45));
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        var live = new EmaCrossEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), params(), 5L, NOW, DAY);
        assertThat(live.tradeLogs()).hasSize(1);   // the same crossover the backtest takes, so the gap-filter test above has a control
    }

    @Test
    void aDayWithNoPreviousCloseIsSkippedNotTraded() {
        // A zero previous close makes the gap infinite (not a number); the day must not trade on it under a flat-open filter.
        var five = new ArrayList<>(List.of(c(PREV, 15, 10, 0, 0, 0, 0), c(DAY, 9, 15, 100, 101, 99, 100)));
        var r = run(five, List.of(), params("gapFilter", "FLAT", "gapPct", "0"));
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days()).anySatisfy(d -> assertThat(d.reason()).contains("No previous close"));
    }

    @Test
    void aStoredStrategyWithRetiredGapKeysStillRuns() {
        var five = bars(LocalTime.of(9, 45));
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("maxGapPct", "2", "gapPoints", "20")).tradeLogs()).hasSize(1);
    }

    @Test
    void anUnknownFilterAtRunTimeSkipsTheDay() {
        var five = bars(LocalTime.of(9, 45));
        var one = List.of(c(DAY, 9, 50, 110, 114.5, 109, 114));
        assertThat(run(five, one, params("gapFilter", "SIDEWAYS")).tradeLogs()).isEmpty();
    }

    @Test
    void aNotANumberGapSizeIsRefused() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(params("gapFilter", "GAP_UP", "gapPct", "NaN")))
                .hasMessageContaining("between 0% and 5%");
    }

    @Test
    void zeroGapSettingsAreStillRefusedOnTheEma() {
        for (String k : List.of("gapPoints", "maxGapPct", "maxGapPoints")) {
            assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(params(k, "0"))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void smaCrossoverRefusesAMaximumGap() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(new Params(Map.of("referenceMode", "SMA_CROSS",
                "fastSma", "9", "slowSma", "21", "maxGapPct", "2"))))
                .hasMessageContaining("no gap settings");
    }

    @Test
    void smaCrossoverRejectsAPointsGapWithItsOwnMessage() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(new Params(Map.of("referenceMode", "SMA_CROSS",
                "fastSma", "9", "slowSma", "21", "gapPoints", "20"))))
                .hasMessageContaining("The SMA crossover has no gap filter");
    }

    @Test
    void smaCrossoverRejectsAGapFilter() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(new Params(Map.of("referenceMode", "SMA_CROSS",
                "fastSma", "9", "slowSma", "21", "gapFilter", "GAP_UP", "gapPct", "0.5"))))
                .hasMessageContaining("The SMA crossover has no gap filter");
    }

    @Test
    void gapFilterRejectsUnknownValues() {
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(params("gapFilter", "SIDEWAYS")))
                .hasMessageContaining("is not available for the EMA crossover");
    }

    @Test
    void stopCapAndSwingLength() {
        var capped = run(bars(LocalTime.of(9, 45)), List.of(), params("maxStopPoints", "5"));
        assertThat(capped.tradeLogs().get(0).getInitialStopLoss()).isEqualTo(105.0);   // 97.5 is more than 5 below 110
        var oneBar = run(bars(LocalTime.of(9, 45)), List.of(), params("swingBars", "1"));
        assertThat(oneBar.tradeLogs().get(0).getInitialStopLoss()).isEqualTo(97.9);     // the entry candle's own low
    }

    @Test
    void aCrossBeforeEntryFromIsNotTaken() {
        var r = run(bars(LocalTime.of(9, 30)), List.of(), params());
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days()).anySatisfy(d -> assertThat(d.reason()).contains("No EMA 2/3 crossover"));
        // With an earlier start the same cross trades.
        assertThat(run(bars(LocalTime.of(9, 30)), List.of(), params("entryFrom", "09:20")).tradeLogs()).hasSize(1);
        // A PE-only strategy ignores the upward cross.
        assertThat(run(bars(LocalTime.of(9, 45)), List.of(), params("directions", "PE")).tradeLogs()).isEmpty();
    }

    @Test
    void validatesItsParameters() {
        assertThat(EmaCrossEngine.handles(params())).isTrue();
        assertThatThrownBy(() -> EmaCrossEngine.validateParams(params("slowEma", "2"))).hasMessageContaining("slowEma");
        assertThatThrownBy(() -> EmaCrossEngine.validateParams(params("swingBars", "0"))).hasMessageContaining("swingBars");
        assertThatThrownBy(() -> EmaCrossEngine.validateParams(params("entryFrom", "14:30"))).hasMessageContaining("entryFrom");
        assertThat(EmaCrossEngine.ema(bars(LocalTime.of(9, 45)), 2)[0]).isEqualTo(100.0);   // seeded with the first close
    }

    @Test
    void theGapSettingARunUsesIsRecordedForTheEmaCrossoverOnly() {
        var ema = new java.util.HashMap<>(Map.of("referenceMode", "EMA_CROSS", "fastEma", "9", "slowEma", "21"));
        assertThat(EmaCrossEngine.gapSettingOf(ema)).isEqualTo(new EmaCrossEngine.GapSetting("NONE", 0));
        ema.put("gapFilter", "gap_up");   // no size: the engine's 0.2% default
        assertThat(EmaCrossEngine.gapSettingOf(ema)).isEqualTo(new EmaCrossEngine.GapSetting("GAP_UP", 0.2));
        ema.put("gapPct", "0.35");
        assertThat(EmaCrossEngine.gapSettingOf(ema)).isEqualTo(new EmaCrossEngine.GapSetting("GAP_UP", 0.35));
        assertThat(EmaCrossEngine.gapSettingOf(Map.of("referenceMode", "SMA_CROSS", "gapFilter", "GAP_UP"))).isNull();
        assertThat(EmaCrossEngine.gapSettingOf(Map.of("referenceMinutes", "15"))).isNull();   // opening range
        assertThat(EmaCrossEngine.gapSettingOf(null)).isNull();
        // A size that is not finite reads as the 0.2% default, the same size the run uses (and the edit form assumes).
        ema.put("gapPct", "NaN");
        assertThat(EmaCrossEngine.gapSettingOf(ema).pct()).isEqualTo(0.2);
    }

    @Test
    void aStoredSizeThatIsNotANumberFailsTheBacktestAsItFailsLive() {
        var p = new Params(new java.util.HashMap<>(Map.of("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21",
                "gapFilter", "GAP_UP", "gapPct", "abc")));
        assertThatThrownBy(() -> EmaCrossEngine.validateParams(p)).isInstanceOf(IllegalArgumentException.class);   // backtest
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(p)).isInstanceOf(IllegalArgumentException.class);   // live runner's check
        // Without a filter, and on the SMA crossover, the live check still fails it, so the backtest does too.
        for (var extra : List.of(Map.of("referenceMode", "EMA_CROSS", "gapFilter", "NONE"), Map.of("referenceMode", "SMA_CROSS", "fastSma", "9", "slowSma", "21"))) {
            var m = new java.util.HashMap<String, Object>(Map.of("directions", "CE", "fastEma", "9", "slowEma", "21", "gapPct", "abc"));
            m.putAll(extra);
            var q = new Params(m);
            assertThatThrownBy(() -> EmaCrossEngine.validateParams(q)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(q)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void anUnreadableGapSizeIsRefusedOnSaveWithAPlainMessage() {
        var p = new Params(new java.util.HashMap<>(Map.of("referenceMode", "EMA_CROSS", "fastEma", "9", "slowEma", "21", "gapFilter", "GAP_UP", "gapPct", "abc")));
        assertThatThrownBy(() -> EmaCrossEngine.checkGapSettingsForSave(p)).hasMessageContaining("Gap must be a number");
    }

    @Test
    void minStopPointsPushesATightStopOutToTheMinimum() {
        // The swing stop is 97.5, 12.5 below the entry at 110: a 15-point minimum moves it to 95; 10 leaves it.
        assertThat(run(bars(LocalTime.of(9, 45)), List.of(), params("minStopPoints", "15")).tradeLogs().get(0).getInitialStopLoss()).isEqualTo(95.0);
        assertThat(run(bars(LocalTime.of(9, 45)), List.of(), params("minStopPoints", "10")).tradeLogs().get(0).getInitialStopLoss()).isEqualTo(97.5);
    }
}

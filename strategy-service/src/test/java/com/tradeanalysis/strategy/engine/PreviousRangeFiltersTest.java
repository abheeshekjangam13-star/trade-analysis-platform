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

/**
 * The previous-day engine's optional filters: yesterday's candle (colour, body, close), the trend average, the clean
 * break, the R-multiple target and the liquidity check.
 */
class PreviousRangeFiltersTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate DAY = LocalDate.of(2026, 11, 20);      // the trading day
    static final LocalDate YDAY = LocalDate.of(2026, 11, 19);     // yesterday: range 24000-24200
    static final Instant NOW = LocalDateTime.of(2026, 11, 21, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    /** A whole session as two 5-min candles: the 09:15 one carries the open, high and low, the 15:25 one the close. */
    static List<Candle> session(LocalDate d, double o, double hi, double lo, double cl) {
        return List.of(c(d, 9, 15, o, hi, lo, o), c(d, 15, 25, cl, cl, cl, cl));
    }

    /** Earlier sessions (oldest first, before yesterday), yesterday's candle, then today's opening and a breakdown. */
    static NiftyOpeningBreakoutEngine.BreakoutResult run(List<double[]> earlier, double[] yday, double breakClose, Map<String, String> extra) {
        List<Candle> five = new ArrayList<>();
        for (int k = 0; k < earlier.size(); k++) {
            double[] s = earlier.get(k);
            five.addAll(session(YDAY.minusDays(earlier.size() - k), s[0], s[1], s[2], s[3]));
        }
        five.addAll(session(YDAY, yday[0], yday[1], yday[2], yday[3]));
        five.add(c(DAY, 9, 15, 24050, 24060, 24030, 24040));                 // opens inside yesterday's range
        five.add(c(DAY, 9, 20, 24040, 24045, breakClose - 5, breakClose));    // the breakdown candle
        List<Candle> one = List.of(c(DAY, 9, 25, breakClose, breakClose + 5, breakClose - 300, breakClose - 290));
        Map<String, Object> p = new HashMap<>(Map.of("referenceMode", "PREVIOUS_DAY", "directions", "PE", "entryUntil", "14:00"));
        p.putAll(extra);
        return new PreviousRangeEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), new Params(p), 7L, NOW, null);
    }

    static final double[] RED = {24150, 24200, 24000, 24020};     // red, closes in the bottom 10%, body 65% of range
    static final double[] GREEN = {24020, 24200, 24000, 24150};
    static final double[] RED_MID_CLOSE = {24190, 24200, 24000, 24100};   // red, but closes mid-range
    static final double[] RED_SMALL_BODY = {24040, 24200, 24000, 24010};  // red, body 30 of 200

    static String todayReason(NiftyOpeningBreakoutEngine.BreakoutResult r) {
        return r.days().stream().filter(d -> d.date().equals(DAY)).findFirst().orElseThrow().reason();
    }

    @Test
    void prevCandleConfirmsTradesPeOnlyAfterARedDay() {
        assertThat(run(List.of(), RED, 23985, Map.of("prevCandleConfirms", "true", "targetPoints", "30")).tradeLogs()).hasSize(1);
        var green = run(List.of(), GREEN, 23985, Map.of("prevCandleConfirms", "true", "targetPoints", "30"));
        assertThat(green.tradeLogs()).isEmpty();
        assertThat(todayReason(green)).contains("not red");
        // Off by default: the green day still trades.
        assertThat(run(List.of(), GREEN, 23985, Map.of("targetPoints", "30")).tradeLogs()).hasSize(1);
    }

    @Test
    void theRuledOutSideIsReportedForTheTradingPage() {
        // Both directions, yesterday green: CE stays, PE is off (colour).
        var s = NiftyOpeningBreakoutEngine.DaySides.of(
                run(List.of(), GREEN, 23985, Map.of("prevCandleConfirms", "true", "directions", "BOTH", "targetPoints", "30")).sides(), DAY);
        assertThat(s.ce()).isTrue();
        assertThat(s.pe()).isFalse();
        assertThat(s.peOff()).contains("PE needs a red day");
        // Close position: green closed at 75% of its range, so not in the bottom 33%: PE off, CE stays.
        var c = NiftyOpeningBreakoutEngine.DaySides.of(
                run(List.of(), GREEN, 23985, Map.of("prevCloseFraction", "0.33", "directions", "BOTH", "targetPoints", "30")).sides(), DAY);
        assertThat(c.ce()).isTrue();
        assertThat(c.peOff()).contains("bottom 33%");
        // No side filter: nothing reported.
        assertThat(run(List.of(), GREEN, 23985, Map.of("directions", "BOTH", "targetPoints", "30")).sides()).isEmpty();
    }

    @Test
    void yesterdaysCloseAndBodyFilters() {
        Map<String, String> close = Map.of("prevCloseFraction", "0.33", "targetPoints", "30");
        assertThat(run(List.of(), RED, 23985, close).tradeLogs()).hasSize(1);
        var mid = run(List.of(), RED_MID_CLOSE, 23985, close);
        assertThat(mid.tradeLogs()).isEmpty();
        assertThat(todayReason(mid)).contains("bottom 33%");

        Map<String, String> body = Map.of("prevBodyMinFraction", "0.5", "targetPoints", "30");
        assertThat(run(List.of(), RED, 23985, body).tradeLogs()).hasSize(1);
        var small = run(List.of(), RED_SMALL_BODY, 23985, body);
        assertThat(small.tradeLogs()).isEmpty();
        assertThat(todayReason(small)).contains("body");
    }

    @Test
    void trendSmaTradesPeOnlyBelowTheAverage() {
        double[] high = {24300, 24350, 24250, 24300}, low = {23800, 23850, 23750, 23800};
        Map<String, String> trend = Map.of("trendSma", "3", "targetPoints", "30");
        // Average of 24300, 24300, 24020 = 24206.67: yesterday's 24020 is below it.
        assertThat(run(List.of(high, high), RED, 23985, trend).tradeLogs()).hasSize(1);
        var up = run(List.of(low, low), RED, 23985, trend);
        assertThat(up.tradeLogs()).isEmpty();
        assertThat(todayReason(up)).contains("not below the 3-day average");
        var few = run(List.of(high), RED, 23985, trend);
        assertThat(few.days()).anySatisfy(d -> { assertThat(d.date()).isEqualTo(DAY); assertThat(d.status()).isEqualTo("NO_DATA"); });
        assertThat(PreviousRangeEngine.sessionsNeeded(new Params(Map.of("trendSma", "20")))).isEqualTo(20);
    }

    @Test
    void breakBufferNeedsAClearCloseBeyondTheLow() {
        Map<String, String> buffer = Map.of("breakBufferPoints", "10", "targetPoints", "30");
        var shallow = run(List.of(), RED, 23995, buffer);   // only 5 points below 24000
        assertThat(shallow.tradeLogs()).isEmpty();
        assertThat(todayReason(shallow)).contains("by 10 points");
        var deep = run(List.of(), RED, 23985, buffer);       // 15 points below
        assertThat(deep.tradeLogs()).hasSize(1);
        assertThat(deep.tradeLogs().get(0).getInitialStopLoss()).isEqualTo(24200.0);   // the stop stays at yesterday's high
    }

    @Test
    void targetRIsAMultipleOfTheCappedRisk() {
        var r = run(List.of(), RED, 23985, Map.of("targetR", "2", "maxStopPoints", "50"));
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getInitialStopLoss()).isEqualTo(24035.0);    // capped 50 above entry
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(23885.0);      // 2 × 50 below entry
    }

    @Test
    void liquidityFilterSkipsABigCandleBetweenEntryAndTarget() {
        Map<String, String> liq = Map.of("targetR", "2", "maxStopPoints", "50", "liquidityLookback", "3", "liquidityBodyPct", "1");
        double[] calm = {24100, 24150, 24050, 24120};
        double[] bigInZone = {24100, 24150, 23650, 23700};      // body 400 (1.66%) over 23700-24100, across 23885-23985
        double[] bigElsewhere = {25000, 25050, 24550, 24600};   // big, but above the zone
        var blocked = run(List.of(calm, bigInZone, calm), RED, 23985, liq);
        assertThat(blocked.tradeLogs()).isEmpty();
        assertThat(todayReason(blocked)).startsWith("Liquidity block");
        assertThat(run(List.of(calm, bigElsewhere, calm), RED, 23985, liq).tradeLogs()).hasSize(1);
        // Only the last three sessions are looked at.
        assertThat(run(List.of(bigInZone, calm, calm, calm), RED, 23985, liq).tradeLogs()).hasSize(1);
        // Not enough history: no judgement.
        assertThat(run(List.of(calm), RED, 23985, liq).days())
                .anySatisfy(d -> { assertThat(d.date()).isEqualTo(DAY); assertThat(d.status()).isEqualTo("NO_DATA"); });
    }

    @Test
    void settingsAreChecked() {
        java.util.function.Function<Map<String, String>, Params> p = extra -> {
            Map<String, Object> m = new HashMap<>(Map.of("referenceMode", "PREVIOUS_DAY", "directions", "PE"));
            m.putAll(extra);
            return new Params(m);
        };
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("targetR", "2", "targetPoints", "50"))))
                .hasMessageContaining("not both");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("liquidityLookback", "20", "targetR", "2"))))
                .hasMessageContaining("both liquidityLookback and liquidityBodyPct");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("liquidityLookback", "20", "liquidityBodyPct", "1"))))
                .hasMessageContaining("needs a target");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("prevCloseFraction", "1.5"))))
                .hasMessageContaining("prevCloseFraction");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("prevCandleConfirms", "yes"))))
                .hasMessageContaining("true or false");
        assertThatThrownBy(() -> PreviousRangeEngine.validateParams(p.apply(Map.of("trendSma", "1"))))
                .hasMessageContaining("trendSma");
        PreviousRangeEngine.validateParams(p.apply(Map.of("prevCandleConfirms", "true", "prevBodyMinFraction", "0.5",
                "prevCloseFraction", "0.33", "trendSma", "20", "breakBufferPoints", "10", "targetR", "2",
                "liquidityLookback", "20", "liquidityBodyPct", "1")));
    }
}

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

class PullbackEngineTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 2), DAY = LocalDate.of(2026, 11, 3);
    static final Instant NOW = LocalDateTime.of(2026, 11, 4, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    /** A 20-point leg keeps the arithmetic small; the rules are the same as for the 80-point default. */
    static Params params(String... extra) {
        Map<String, Object> m = new HashMap<>(Map.of("referenceMode", "PULLBACK", "legMinPoints", "20", "stopBufferPoints", "1"));
        for (int i = 0; i < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        return new Params(m);
    }

    /**
     * Opening range 09:15-09:30: high 103, low 99. 09:30 closes below 99 (leg starts at 103), the leg runs to 83,
     * then pulls back to {@code pullbackHigh} on the 09:50 candle (low 88) and 09:55 closes at 87, below that low.
     */
    static List<Candle> downDay(double pullbackHigh) {
        return List.of(
                c(PREV, 15, 25, 100, 100, 100, 100),
                c(DAY, 9, 15, 100, 102, 99, 101),
                c(DAY, 9, 20, 101, 103, 100, 102),
                c(DAY, 9, 25, 102, 102, 99, 100),
                c(DAY, 9, 30, 100, 100, 96, 97),
                c(DAY, 9, 35, 97, 97, 90, 91),
                c(DAY, 9, 40, 91, 91, 83, 84),
                c(DAY, 9, 45, 84, 90, 84, 89),
                c(DAY, 9, 50, 89, pullbackHigh, 88, 92),
                c(DAY, 9, 55, 92, 92, 86, 87));
    }

    static NiftyOpeningBreakoutEngine.BreakoutResult run(List<Candle> five, List<Candle> one, Params p) {
        return new PullbackEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), p, 7L, NOW, DAY);
    }

    @Test
    void lowerHighInTheZoneRollingOverBuysPeWithTheStopAboveThePullbackAndTargetsTheLegLow() {
        var r = run(downDay(93), List.of(c(DAY, 10, 0, 87, 87.5, 82.5, 83)), params());
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(87.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(94.0);   // pullback high 93 + 1
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(83.0);     // the leg's low
    }

    @Test
    void theStopIsHitWhenPriceGoesBackAboveThePullback() {
        var r = run(downDay(93), List.of(c(DAY, 10, 0, 87, 95, 86, 94.5)), params());
        assertThat(r.tradeLogs().get(0).getExitReason()).isEqualTo("SL_HIT");
        assertThat(r.tradeLogs().get(0).getExitSpotPrice()).isEqualTo(94.0);
    }

    @Test
    void extensionAndRTargets() {
        // EXTENSION: 93 − (103 − 83) = 73.
        var ext = run(downDay(93), List.of(c(DAY, 10, 0, 87, 87, 72, 73)), params("pullbackTarget", "EXTENSION"));
        assertThat(ext.tradeLogs().get(0).getExitSpotPrice()).isEqualTo(73.0);
        // 1R: risk 94 − 87 = 7, so 80.
        var oneR = run(downDay(93), List.of(c(DAY, 10, 0, 87, 87, 79, 80)), params("targetR", "1"));
        assertThat(oneR.tradeLogs().get(0).getExitSpotPrice()).isEqualTo(80.0);
    }

    @Test
    void aShallowPullbackDoesNotTrade() {
        // 09:45 reaches 90 = 35% of the leg; with the 09:50 high also at 90 the pullback stays under 38.2%.
        var r = run(downDay(90), List.of(), params());
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).status()).isEqualTo("NO_TRADE");
        assertThat(r.days().get(0).reason()).contains("No pullback into the 38.2–61.8% zone");
    }

    @Test
    void aPullbackPastTheCancelLevelEndsTheDay() {
        var r = run(downDay(99), List.of(), params());   // (99 − 83) / 20 = 80% > 78.6%
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("setup cancelled");
    }

    @Test
    void aLegShorterThanTheMinimumDoesNotTrade() {
        var r = run(downDay(93), List.of(), params("legMinPoints", "30"));
        assertThat(r.tradeLogs()).isEmpty();
    }

    @Test
    void ceOnlyIgnoresADownBreak() {
        var r = run(downDay(93), List.of(), params("directions", "CE"));
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("didn't break");
    }

    @Test
    void liveKeepsAnOpenTradeOpen() {
        Instant now = LocalDateTime.of(DAY, LocalTime.of(10, 2)).atZone(IST).toInstant();
        var r = new PullbackEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, downDay(93)),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of(c(DAY, 10, 0, 87, 88, 85, 86))), params(), 7L, now, DAY);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.openTrades()).hasSize(1);
    }

    /** The day mirrored around 100 (price p → 200 − p): an up day with the same leg and pullback, for CE. */
    static List<Candle> mirror(List<Candle> day) {
        return day.stream().map(k -> new Candle(k.timestamp(), BigDecimal.valueOf(200 - k.open().doubleValue()),
                BigDecimal.valueOf(200 - k.low().doubleValue()), BigDecimal.valueOf(200 - k.high().doubleValue()),
                BigDecimal.valueOf(200 - k.close().doubleValue()), 0)).toList();
    }

    @Test
    void higherLowInTheZoneRollingOverBuysCe() {
        // Mirror of the PE case: entry 113, stop 200 − 94 = 106, target the leg's high 117.
        var r = run(mirror(downDay(93)), mirror(List.of(c(DAY, 10, 0, 87, 87.5, 82.5, 83))), params());
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(113.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(106.0);
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(117.0);
    }

    @Test
    void aTradeStillOpenAt1520IsSquaredOff() {
        var r = run(downDay(93), List.of(c(DAY, 10, 0, 87, 88, 85, 86), c(DAY, 15, 20, 86, 86, 86, 86)), params());
        assertThat(r.tradeLogs().get(0).getExitReason()).isEqualTo("EOD_SQUAREOFF");
    }

    @Test
    void noEntryAtOrAfterEntryUntil() {
        var r = run(downDay(93), List.of(), params("entryUntil", "09:55"));   // the 09:55 roll-over is too late
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("turned back before 09:55");
    }

    @Test
    void noTradeWhenTheEntryIsAlreadyPastTheTarget() {
        List<Candle> day = new ArrayList<>(downDay(93));
        day.set(day.size() - 1, c(DAY, 9, 55, 92, 92, 81, 82));   // rolls over with a close of 82, past the leg low 83
        var r = run(day, List.of(), params());
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).isEqualTo("Skipped: price was already past the target at entry");
    }

    @Test
    void liveNeverEntersOnACandleStillForming() {
        Instant now = LocalDateTime.of(DAY, LocalTime.of(9, 57)).atZone(IST).toInstant();   // the 09:55 candle closes at 10:00
        var r = new PullbackEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, downDay(93)),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of()), params(), 7L, now, DAY);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.openTrades()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("No pullback");
    }

    @Test
    void aRollOverCandleThatFirstPushedPastTheCancelLevelIsNotAnEntry() {
        List<Candle> day = new ArrayList<>(downDay(93));
        day.set(day.size() - 1, c(DAY, 9, 55, 92, 100, 86, 87));   // high 100 = 85% of the leg, then closes below 88
        var r = run(day, List.of(), params());
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("setup cancelled");
    }

    @Test
    void validation() {
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("pullbackCancel", "1.1"))).hasMessageContaining("at most 1");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("earlyExitCandles", "3")))
                .hasMessage(NiftyOpeningBreakoutEngine.EARLY_EXIT_ONLY);   // same words as when saving
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("stopBufferPoints", "-1"))).hasMessageContaining("Stop buffer must be 0 to 500 points");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("legMinPoints", "0"))).hasMessage("Min leg must be above 0 and at most 3,000 points, not 0");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("entryFrom", "10:00"))).hasMessageStartingWith("Entry from isn");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("targetR", "2", "pullbackTarget", "EXTENSION"))).hasMessage("Pullback target is used only without a Target: clear one of them");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("trendSma", "20"))).hasMessage("Trend filter (trendSma) isn't used by the pullback strategy: clear it");
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("prevCandleConfirms", "true"))).hasMessageContaining("prevCandleConfirms");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("earlyExitPoints", "30"))).hasMessageContaining("earlyExitPoints");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("referenceMode", "PREVIOUS_DAY", "earlyExitPoints", "30"))))
                .hasMessageContaining("opening-range breakout only");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("referenceMode", "CPR", "earlyExitCandles", "4"))))
                .hasMessageContaining("opening-range breakout only");   // the window alone is refused too
        assertThat(PullbackEngine.handles(params())).isTrue();
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("pullbackMin", "0.7"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("pullbackMax", "0.8"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("pullbackTarget", "MOON"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("targetR", "2", "targetPoints", "50"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PullbackEngine.validateParams(params("referenceMinutes", "12"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("maxRangePoints", "100"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("entryCandleMinutes", "3"))).isInstanceOf(IllegalArgumentException.class);
    }
}

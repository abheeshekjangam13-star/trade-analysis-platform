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

class CupHandleEngineTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 2), DAY = LocalDate.of(2026, 11, 3);
    static final Instant NOW = LocalDateTime.of(2026, 11, 4, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    /** A 16-point cup and a 09:45 rim keep the arithmetic small; the rules are the same as for the defaults. */
    static Params params(String... extra) {
        Map<String, Object> m = new HashMap<>(Map.of("referenceMode", "CUP_HANDLE", "rimEnd", "09:45", "cupMinPoints", "10",
                "stopBufferPoints", "1"));
        for (int i = 0; i < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        return new Params(m);
    }

    /**
     * Rim 110 at 09:20, cup low 94 at 09:35 (depth 16), back to 107 at 09:45 (within 30% of 16 under the rim), a handle
     * 09:50-09:55 with low {@code handleLow} and 09:50 close {@code handleClose}, then 10:00 closes at 111, above the rim.
     */
    static List<Candle> cupDay(double handleLow, double handleClose) {
        return List.of(
                c(PREV, 15, 15, 100, 100, 100, 100),
                c(PREV, 15, 20, 100, 100, 100, 100),
                c(PREV, 15, 25, 100, 100, 100, 100),
                c(DAY, 9, 15, 100, 105, 99, 104),
                c(DAY, 9, 20, 104, 110, 103, 108),
                c(DAY, 9, 25, 108, 108, 100, 101),
                c(DAY, 9, 30, 101, 101, 95, 96),
                c(DAY, 9, 35, 96, 97, 94, 95),
                c(DAY, 9, 40, 95, 100, 95, 99),
                c(DAY, 9, 45, 99, 107, 99, 106),
                c(DAY, 9, 50, 106, Math.max(106, handleClose), handleLow, handleClose),
                c(DAY, 9, 55, 104, 105, 103, 105),
                c(DAY, 10, 0, 105, 112, 105, 111));
    }

    static List<Candle> cupDay() { return cupDay(103, 104); }

    /** The same day upside down around 100: an inverted cup, so the PE side. */
    static List<Candle> mirror(List<Candle> in) {
        return in.stream().map(k -> new Candle(k.timestamp(), flip(k.open()), flip(k.low()), flip(k.high()), flip(k.close()), 0)).toList();
    }

    static BigDecimal flip(BigDecimal v) { return BigDecimal.valueOf(200).subtract(v); }

    static NiftyOpeningBreakoutEngine.BreakoutResult run(List<Candle> five, List<Candle> one, Params p) {
        return new CupHandleEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), p, 9L, NOW, DAY);
    }

    @Test
    void aBreakAboveTheRimAfterCupAndHandleBuysCeWithTheStopUnderTheHandle() {
        var r = run(cupDay(), List.of(c(DAY, 10, 5, 111, 116, 110, 115)), params("cupTarget", "0.25"));
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(111.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(102.0);     // handle low 103 − 1
        assertThat(t.getReferenceHigh()).isEqualTo(110.0);        // the rim
        assertThat(t.getReferenceLow()).isEqualTo(94.0);          // the cup's low
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getExitSpotPrice()).isEqualTo(115.0);        // 111 + 0.25 × 16
    }

    @Test
    void withoutATargetItHoldsUntilTheStopOrTheSquareOff() {
        var stop = run(cupDay(), List.of(c(DAY, 10, 5, 111, 112, 101, 101.5)), params());
        assertThat(stop.tradeLogs().get(0).getExitReason()).isEqualTo("SL_HIT");
        assertThat(stop.tradeLogs().get(0).getExitSpotPrice()).isEqualTo(102.0);
        var capped = run(cupDay(), List.of(), params("maxStopPoints", "5"));
        assertThat(capped.tradeLogs().get(0).getInitialStopLoss()).isEqualTo(106.0);   // 102 is more than 5 below 111
    }

    @Test
    void theInvertedCupBuysPeWithTheStopAboveTheHandle() {
        var r = run(mirror(cupDay()), List.of(c(DAY, 10, 5, 89, 90, 84, 85)), params("cupTarget", "0.25"));
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(89.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(98.0);       // handle high 97 + 1
        assertThat(t.getReferenceHigh()).isEqualTo(106.0);        // the cup's high
        assertThat(t.getReferenceLow()).isEqualTo(90.0);          // the rim
        assertThat(t.getExitSpotPrice()).isEqualTo(85.0);         // 89 − 4
        // CE only ignores it.
        assertThat(run(mirror(cupDay()), List.of(), params("directions", "CE")).tradeLogs()).isEmpty();
    }

    @Test
    void aBreakoutWithoutAHandleDoesNotTrade() {
        var r = run(cupDay(103, 111), List.of(), params());   // 09:50 already closes above the rim
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).status()).isEqualTo("NO_TRADE");
        assertThat(r.days().get(0).reason()).contains("CE broke out with no handle");
    }

    @Test
    void aDeepHandleEndsTheDay() {
        var r = run(cupDay(98, 99), List.of(), params());     // handle 107 → 98 = 9 > half of 16
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days().get(0).reason()).contains("handle deeper than 50% of the cup");
        var tight = run(cupDay(), List.of(), params("handleMax", "0.2"));   // 107 → 103 = 4 > 20% of 16
        assertThat(tight.tradeLogs()).isEmpty();
    }

    @Test
    void aShallowCupOrOneThatDoesNotComeBackDoesNotTrade() {
        var shallow = run(cupDay(), List.of(), params("cupMinPoints", "20"));
        assertThat(shallow.tradeLogs()).isEmpty();
        assertThat(shallow.days().get(0).reason()).contains("CE broke out before a cup formed");   // 10:00 clears the rim first
        var none = run(cupDay().subList(0, 12), List.of(), params("cupMinPoints", "20"));                // without the 10:00 candle
        assertThat(none.days().get(0).reason()).contains("CE no cup of 20+ points back to the rim after 09:45");
        var strict = run(cupDay(), List.of(), params("rimTolerance", "0.1"));   // 107 is 3 under the rim, over 10% of 16
        assertThat(strict.tradeLogs()).isEmpty();
    }

    @Test
    void theEmaFilterKeepsAHandleThatHoldsIt() {
        // The 20 EMA is about 101 at the handle; its closes (104, 105) stay above it.
        assertThat(run(cupDay(), List.of(), params("handleEma", "true")).tradeLogs()).hasSize(1);
    }

    @Test
    void liveKeepsAnOpenTradeOpen() {
        Instant now = LocalDateTime.of(DAY, LocalTime.of(10, 7)).atZone(IST).toInstant();
        var r = new CupHandleEngine().runLive(new PriceSeries("NIFTY 50", Interval.MINUTE_5, cupDay()),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, List.of(c(DAY, 10, 5, 111, 112, 110, 111.5))), params(), 9L, now, DAY);
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.openTrades()).hasSize(1);
    }

    /** Three quiet sessions (range 10 each), then a previous session of range {@code prevRange}, then the cup day. */
    static List<Candle> afterSessions(double prevRange) {
        List<Candle> k = new ArrayList<>();
        for (LocalDate d : List.of(LocalDate.of(2026, 10, 28), LocalDate.of(2026, 10, 29), LocalDate.of(2026, 10, 30))) {
            k.add(c(d, 9, 15, 100, 105, 95, 100));
            k.add(c(d, 15, 25, 100, 101, 99, 100));
        }
        k.add(c(PREV, 9, 15, 100, 100 + prevRange / 2, 100, 100));
        k.add(c(PREV, 15, 25, 100, 100, 100 - prevRange / 2, 100));
        k.addAll(cupDay().subList(3, cupDay().size()));
        return k;
    }

    @Test
    void aWideDayBeforeSkipsTheDay() {
        // Previous session 30 points against an average of 10: 3x.
        var skipped = run(afterSessions(30), List.of(), params("maxPrevRangeRatio", "2", "prevRangeDays", "3"));
        assertThat(skipped.tradeLogs()).isEmpty();
        var day = skipped.days().stream().filter(d -> d.date().equals(DAY)).findFirst().orElseThrow();
        assertThat(day.status()).isEqualTo("SKIPPED");
        assertThat(day.reason()).isEqualTo("Wide day before: the previous session's range 30.00 is 3.00x the 3-session average 10.00 (max 2x)");
        // Within the limit, off, or too little history (the default 10 sessions): it trades.
        assertThat(run(afterSessions(30), List.of(), params("maxPrevRangeRatio", "3.5", "prevRangeDays", "3")).tradeLogs()).hasSize(1);
        assertThat(run(afterSessions(30), List.of(), params()).tradeLogs()).hasSize(1);
        assertThat(run(afterSessions(30), List.of(), params("maxPrevRangeRatio", "2")).tradeLogs()).hasSize(1);
    }

    @Test
    void theWideDaySkipNeedsItsSessionsOfHistory() {
        assertThat(CupHandleEngine.sessionsNeeded(params())).isZero();
        assertThat(CupHandleEngine.sessionsNeeded(params("maxPrevRangeRatio", "1.2"))).isEqualTo(11);
        assertThat(CupHandleEngine.sessionsNeeded(params("maxPrevRangeRatio", "1.2", "prevRangeDays", "20"))).isEqualTo(21);
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(params("maxPrevRangeRatio", "1.2"))).isEqualTo(26);   // 11 x 7/5 + 10
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(params())).isEqualTo(7);
    }

    @Test
    void validation() {
        assertThat(CupHandleEngine.handles(params())).isTrue();
        CupHandleEngine.validateParams(new Params(Map.of("referenceMode", "CUP_HANDLE")));   // the defaults are valid
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("rimEnd", "09:20"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("rimEnd", "14:30"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("handleMax", "0.7"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("rimTolerance", "0.9"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("cupMaxPoints", "5"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("handleEma", "maybe"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("cupTarget", "1", "targetPoints", "50"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("maxRangePoints", "100"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("minRvol", "1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("maxPrevRangeRatio", "0.5"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("maxPrevRangeRatio", "6"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CupHandleEngine.validateParams(params("prevRangeDays", "2"))).isInstanceOf(IllegalArgumentException.class);
        NiftyOpeningBreakoutEngine.validateParams(params("maxPrevRangeRatio", "1.2", "prevRangeDays", "10"));
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("referenceMode", "CPR", "maxPrevRangeRatio", "1.2"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cup and handle only");
    }

    @Test
    void minStopPointsPushesATightStopOutToTheMinimum() {
        // The stop is 102, 9 below the entry at 111: a 15-point minimum moves it to 96; a 5-point minimum leaves it.
        assertThat(run(cupDay(), List.of(), params("minStopPoints", "15")).tradeLogs().get(0).getInitialStopLoss()).isEqualTo(96.0);
        assertThat(run(cupDay(), List.of(), params("minStopPoints", "5")).tradeLogs().get(0).getInitialStopLoss()).isEqualTo(102.0);
    }
}

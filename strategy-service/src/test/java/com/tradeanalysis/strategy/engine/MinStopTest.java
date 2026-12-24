package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The minimum stop distance (minStopPoints): a stop placed closer to entry than the minimum is pushed out to the
 * minimum, on the losing side (below a CE entry, above a PE entry). 0 or absent = off, as before.
 */
class MinStopTest {

    // ── the rule ────────────────────────────────────────────────────────────

    @Test
    void aCallStopTooCloseIsPushedBelowEntryToTheMinimum() {
        // Entry 24000, stop 23990 (10 points below): with a 30-point minimum it moves to 23970.
        assertThat(MinStop.apply(24000, 23990, true, 30)).isEqualTo(23970);
    }

    @Test
    void aPutStopTooCloseIsPushedAboveEntryToTheMinimum() {
        // Entry 24000, stop 24010 (10 points above): with a 30-point minimum it moves to 24030.
        assertThat(MinStop.apply(24000, 24010, false, 30)).isEqualTo(24030);
    }

    @Test
    void aStopAlreadyFurtherThanTheMinimumIsLeftAlone() {
        assertThat(MinStop.apply(24000, 23950, true, 30)).isEqualTo(23950);      // 50 away
        assertThat(MinStop.apply(24000, 24050, false, 30)).isEqualTo(24050);     // 50 away
    }

    @Test
    void zeroOrNoMinimumChangesNothing() {
        assertThat(MinStop.apply(24000, 23990, true, 0)).isEqualTo(23990);
        assertThat(MinStop.apply(24000, 24010, false, 0)).isEqualTo(24010);
    }

    @Test
    void theMinimumNeverMovesAStopTheWrongWay() {
        // A CE stop above entry (never a valid stop for a call) is not pulled down to the minimum.
        assertThat(MinStop.apply(24000, 24010, true, 30)).isEqualTo(24010);
    }

    // ── the engine uses it ──────────────────────────────────────────────────

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 2);   // yesterday: high 23855, low 23830
    static final LocalDate DAY = LocalDate.of(2026, 11, 3);
    static final Instant NOW = LocalDateTime.of(2026, 11, 4, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    static Params params(Map<String, String> extra) {
        HashMap<String, Object> m = new HashMap<>();
        m.put("referenceMode", "PREVIOUS_DAY");
        m.put("directions", "PE");
        m.put("entryUntil", "14:00");
        m.put("targetPoints", "0");
        m.putAll(extra);
        return new Params(m);
    }

    /** A PE setup whose range stop (yesterday's high 23855) lies about 23 points above the signal close 23832. */
    static List<PriceSeries> tightPutSetup() {
        List<Candle> prev = List.of(c(PREV, 9, 15, 23840, 23855, 23830, 23840), c(PREV, 15, 25, 23840, 23845, 23835, 23840));
        List<Candle> fiveMin = new ArrayList<>(prev);
        fiveMin.add(c(DAY, 9, 15, 23840, 23845, 23835, 23838));   // opens inside yesterday's 23830-23855
        fiveMin.add(c(DAY, 9, 20, 23838, 23840, 23828, 23832));   // closes 23832, below yesterday's low: PE signal
        fiveMin.add(c(DAY, 9, 25, 23832, 23836, 23815, 23818));
        List<Candle> oneMin = List.of(c(DAY, 9, 25, 23832, 23834, 23810, 23818));
        return List.of(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin));
    }

    @Test
    void previousRangeEnginePushesATightPutStopToTheMinimum() {
        List<PriceSeries> s = tightPutSetup();
        List<NiftyTradeLog> trades = new PreviousRangeEngine()
                .run(s.get(0), s.get(1), params(Map.of("minStopPoints", "40")), 7L, NOW, null).tradeLogs();

        assertThat(trades).hasSize(1);
        NiftyTradeLog t = trades.get(0);
        assertThat(t.getOptionType()).isEqualTo("PE");
        // The range stop (23855) was about 23 points above entry: with a 40-point minimum the stop sits 40 above entry.
        assertThat(t.getInitialStopLoss()).isEqualTo(t.getEntrySpotPrice() + 40);
    }

    @Test
    void previousRangeEngineLeavesTheStopAloneWithoutTheSetting() {
        List<PriceSeries> s = tightPutSetup();
        NiftyTradeLog t = new PreviousRangeEngine()
                .run(s.get(0), s.get(1), params(Map.of()), 7L, NOW, null).tradeLogs().get(0);

        assertThat(t.getInitialStopLoss()).isEqualTo(23855);   // yesterday's high, untouched
    }

    // ── validation (QA findings 3, 4) and the SMC + CRT refusal (finding 1) ───

    static Params raw(Map<String, String> kv) {
        HashMap<String, Object> m = new HashMap<>(kv);
        return new Params(m);
    }

    @Test
    void aNegativeMinimumIsRefused() {
        assertThatThrownBy(() -> MinStop.validate(raw(Map.of("minStopPoints", "-5"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("can't be negative");
    }

    @Test
    void aMinimumAboveTheCapIsRefused() {
        assertThatThrownBy(() -> MinStop.validate(raw(Map.of("minStopPoints", "50", "maxStopPoints", "20"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("can't be more than maxStopPoints");
        MinStop.validate(raw(Map.of("minStopPoints", "20", "maxStopPoints", "50")));   // below the cap: fine
        MinStop.validate(raw(Map.of("minStopPoints", "30")));                          // no cap: fine
    }

    @Test
    void theSmcCrtStrategyRefusesTheSetting() {
        assertThatThrownBy(() -> SmcCrtEngine.validateParams(raw(Map.of("underlying", "NIFTY", "minStopPoints", "30"))))
                .hasMessageContaining("minStopPoints doesn't apply to the SMC + CRT");
    }

    @Test
    void aStopExactlyAtEntryIsPushedOut() {
        assertThat(MinStop.apply(24000, 24000, true, 30)).isEqualTo(23970);
        assertThat(MinStop.apply(24000, 24000, false, 30)).isEqualTo(24030);
    }

    @Test
    void aMinimumOutsideZeroToThousandsIsRefused() {
        assertThatThrownBy(() -> MinStop.validate(raw(Map.of("minStopPoints", "0.005"))))
                .hasMessageContaining("between 0.01 and 3000");
        assertThatThrownBy(() -> MinStop.validate(raw(Map.of("minStopPoints", "NaN"))))
                .hasMessageContaining("not a number");
        assertThatThrownBy(() -> MinStop.validate(raw(Map.of("minStopPoints", "3500"))))
                .hasMessageContaining("between 0.01 and 3000");
        MinStop.validate(raw(Map.of("minStopPoints", "0.5")));
        MinStop.validate(raw(Map.of("minStopPoints", "0")));
    }

    @Test
    void thePreviewFloorsAMaxStopAtTheMinimumOnlyWhenItIsCloser() {
        assertThat(MinStop.floorDistance(10, 30)).isEqualTo(30);      // Max SL 10 under a 30-point minimum: 30
        assertThat(MinStop.floorDistance(40, 30)).isEqualTo(40);      // already further: unchanged
        assertThat(MinStop.floorDistance(10, 0)).isEqualTo(10);       // no minimum: unchanged
        assertThat(MinStop.floorDistance(0, 30)).isEqualTo(0);        // no Max SL: no stop to floor
    }
}

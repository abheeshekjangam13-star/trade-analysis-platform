package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The opening-range engine's previous-session filters: openVsPrevRange and prevCandleConfirms. */
class PrevSessionFilterTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 11, 18), DAY = LocalDate.of(2026, 11, 19);
    static final Instant NOW = LocalDateTime.of(2026, 11, 20, 10, 0).atZone(IST).toInstant();

    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(LocalDateTime.of(d, LocalTime.of(h, m)).atZone(IST).toInstant(),
                BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    /** Yesterday 24000-24200 (red when it closes below its open), today opening at {@code open}, then a PE breakdown. */
    static NiftyOpeningBreakoutEngine.BreakoutResult run(double prevOpen, double prevClose, double open, Map<String, String> extra) {
        List<Candle> five = new ArrayList<>(List.of(
                c(PREV, 9, 15, prevOpen, 24200, 24000, prevOpen), c(PREV, 15, 25, prevClose, prevClose, prevClose, prevClose),
                c(DAY, 9, 15, open, open + 10, open - 20, open - 10),      // reference candle: low open-20
                c(DAY, 9, 20, open - 10, open - 5, open - 40, open - 35)));  // closes below it: PE
        List<Candle> one = List.of(c(DAY, 9, 25, open - 35, open - 30, open - 200, open - 190));
        Map<String, Object> p = new HashMap<>(Map.of("directions", "PE", "targetPoints", "50", "maxTradesPerDay", "1", "trailAfterPoints", "1000"));
        p.putAll(extra);
        return new NiftyOpeningBreakoutEngine().run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, five),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, one), new Params(p), 7L, NOW, DAY);
    }

    static String reason(NiftyOpeningBreakoutEngine.BreakoutResult r) {
        return r.days().stream().filter(d -> d.date().equals(DAY)).findFirst().orElseThrow().reason();
    }

    @Test
    void openVsPrevRange() {
        assertThat(run(24150, 24050, 23950, Map.of("openVsPrevRange", "BELOW")).tradeLogs()).hasSize(1);
        var inside = run(24150, 24050, 24100, Map.of("openVsPrevRange", "BELOW"));
        assertThat(inside.tradeLogs()).isEmpty();
        assertThat(reason(inside)).contains("not below the previous session's low");
        assertThat(run(24150, 24050, 24100, Map.of("openVsPrevRange", "INSIDE")).tradeLogs()).hasSize(1);
        assertThat(run(24150, 24050, 24300, Map.of("openVsPrevRange", "ABOVE")).tradeLogs()).hasSize(1);
        assertThat(run(24150, 24050, 23950, Map.of("openVsPrevRange", "OUTSIDE")).tradeLogs()).hasSize(1);
        assertThat(run(24150, 24050, 24100, Map.of("openVsPrevRange", "OUTSIDE")).tradeLogs()).isEmpty();
        // Off by default.
        assertThat(run(24150, 24050, 24100, Map.of()).tradeLogs()).hasSize(1);
    }

    @Test
    void prevCandleConfirmsTradesPeOnlyAfterARedSession() {
        assertThat(run(24150, 24050, 24100, Map.of("prevCandleConfirms", "true")).tradeLogs()).hasSize(1);   // red
        var green = run(24050, 24150, 24100, Map.of("prevCandleConfirms", "true"));
        assertThat(green.tradeLogs()).isEmpty();
        assertThat(reason(green)).contains("PE needs a red session");
    }

    @Test
    void theRuledOutSideIsReportedForTheTradingPage() {
        // Both directions, yesterday green: CE stays, PE is off with the reason.
        var green = run(24050, 24150, 24100, Map.of("prevCandleConfirms", "true", "directions", "BOTH"));
        var s = NiftyOpeningBreakoutEngine.DaySides.of(green.sides(), DAY);
        assertThat(s).isNotNull();
        assertThat(s.ce()).isTrue();
        assertThat(s.pe()).isFalse();
        assertThat(s.ceOff()).isNull();
        assertThat(s.peOff()).contains("PE needs a red day");
        // No side filter on: nothing reported.
        assertThat(run(24050, 24150, 24100, Map.of("directions", "BOTH")).sides()).isEmpty();
    }

    @Test
    void settingsAreChecked() {
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("openVsPrevRange", "UNDER"))))
                .hasMessageContaining("BELOW, ABOVE, INSIDE or OUTSIDE");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("prevCandleConfirms", "yes"))))
                .hasMessageContaining("true or false");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("referenceMode", "CPR", "openVsPrevRange", "BELOW"))))
                .hasMessageContaining("opening-range breakout only");
    }

    @Test
    void prevRangeSweepNeedsTheReferenceRangeAboveYesterdaysHighForPe() {
        // Reference high = open + 10: 24205 sweeps yesterday's 24200 high, 24160 doesn't.
        assertThat(run(24150, 24100, 24195, Map.of("prevRangeSweep", "true")).tradeLogs()).hasSize(1);
        var none = run(24150, 24100, 24150, Map.of("prevRangeSweep", "true"));
        assertThat(none.tradeLogs()).isEmpty();
        assertThat(none.days().get(none.days().size() - 1).reason()).contains("didn't sweep the previous session's high");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("prevRangeSweep", "yes"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("prevRangeSweep", "true", "referenceMode", "GAP_FILL"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

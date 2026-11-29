package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Signal;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VixFilterTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static Params p(String... kv) {
        Map<String, Object> m = new java.util.HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Params(m);
    }

    @Test
    void offUnlessALimitIsSetAndZeroMeansNoLimit() {
        assertThat(VixFilter.enabled(p())).isFalse();
        assertThat(VixFilter.enabled(p("vixMin", "0", "vixMax", ""))).isFalse();
        assertThat(VixFilter.enabled(p("vixMin", "12.2"))).isTrue();
        assertThat(VixFilter.enabled(p("vixMax", "20"))).isTrue();
        assertThat(VixFilter.min(p("vixMin", "12.2"))).isEqualTo(12.2);
    }

    @Test
    void validatesNumbersRangeAndOrder() {
        assertThatThrownBy(() -> VixFilter.validate(p("vixMin", "abc"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("vixMin");
        assertThatThrownBy(() -> VixFilter.validate(p("vixMax", "150"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("vixMax");
        assertThatThrownBy(() -> VixFilter.validate(p("vixMin", "20", "vixMax", "12")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("vixMin (20) must be below vixMax (12)");
        VixFilter.validate(p("vixMin", "12.2", "vixMax", "20"));
        VixFilter.validate(p());
    }

    @Test
    void refusesOutsideTheRangeAndAllowsWhenVixIsUnknown() {
        Params range = p("vixMin", "12.2", "vixMax", "20");
        assertThat(VixFilter.refusal(range, 11.4)).isEqualTo("India VIX 11.4 below vixMin 12.2");
        assertThat(VixFilter.refusal(range, 21.0)).isEqualTo("India VIX 21 above vixMax 20");
        assertThat(VixFilter.refusal(range, 12.2)).isNull();   // limits are inclusive
        assertThat(VixFilter.refusal(range, 20.0)).isNull();
        assertThat(VixFilter.refusal(range, null)).isNull();
    }

    @Test
    void backtestDropsTradesAndSignalsOnOutOfRangeDays() {
        LocalDate low = LocalDate.of(2026, 11, 2), ok = LocalDate.of(2026, 11, 3), unknown = LocalDate.of(2026, 11, 4),
                skipped = LocalDate.of(2026, 11, 5);
        var days = List.of(
                new NiftyOpeningBreakoutEngine.DayReport(low, 0.1, "TRADED", "CE breakout", 1),
                new NiftyOpeningBreakoutEngine.DayReport(ok, 0.2, "TRADED", "PE breakout", 1),
                new NiftyOpeningBreakoutEngine.DayReport(unknown, 0.0, "NO_TRADE", "", 0),
                new NiftyOpeningBreakoutEngine.DayReport(skipped, null, "SKIPPED", "Skip Thursday", 0));
        var result = new NiftyOpeningBreakoutEngine.BreakoutResult(
                List.of(signal(low), signal(ok)), List.of(trade(low), trade(ok)), days, List.of());

        var r = VixFilter.apply(result, p("vixMin", "12.2"), Map.of(low, 11.4, ok, 14.0, skipped, 9.0));

        assertThat(r.tradeLogs()).extracting(NiftyTradeLog::getTradeDate).containsExactly(ok);
        assertThat(r.signals()).hasSize(1);
        assertThat(r.days().get(0)).isEqualTo(new NiftyOpeningBreakoutEngine.DayReport(low, 0.1, "SKIPPED", "India VIX 11.4 below vixMin 12.2", 0));
        assertThat(r.days().get(1)).isEqualTo(days.get(1));
        assertThat(r.days().get(2).reason()).isEqualTo(VixFilter.UNAVAILABLE);
        assertThat(r.days().get(2).status()).isEqualTo("NO_TRADE");
        assertThat(r.days().get(3)).isEqualTo(days.get(3));   // already skipped for its own reason
    }

    @Test
    void noLimitLeavesTheResultAlone() {
        var result = new NiftyOpeningBreakoutEngine.BreakoutResult(List.of(), List.of(trade(LocalDate.of(2026, 11, 2))));
        assertThat(VixFilter.apply(result, p(), Map.of())).isSameAs(result);
    }

    private static Signal signal(LocalDate d) {
        return new Signal(d.atTime(9, 30).atZone(IST).toInstant(), Signal.SignalType.BUY, BigDecimal.valueOf(24000), "breakout");
    }

    private static NiftyTradeLog trade(LocalDate d) {
        var at = d.atTime(9, 30).atZone(IST).toInstant();
        return new NiftyTradeLog(7L, "NIFTY 50", d, 1, "CE", 24050, 23950, at, at, 24060, "CE", 24050, 1, 65, 23950);
    }
}

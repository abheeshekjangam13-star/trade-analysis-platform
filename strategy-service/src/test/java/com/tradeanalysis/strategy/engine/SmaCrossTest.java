package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.*;

import static com.tradeanalysis.strategy.engine.EmaCrossEngineTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** referenceMode=SMA_CROSS: the crossover engine with simple averages (fastSma / slowSma). */
class SmaCrossTest {

    static Params sma(String... extra) {
        Map<String, Object> m = new HashMap<>(Map.of("referenceMode", "SMA_CROSS", "fastSma", "2", "slowSma", "3", "targetPoints", "4"));
        for (int i = 0; i < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        return new Params(m);
    }

    @Test
    void theSimpleAveragesCrossOnTheJumpAndBuyCe() {
        // 09:40: SMA2 = SMA3 = 98; 09:45 closes at 110: SMA2 104 > SMA3 102.
        var r = run(bars(LocalTime.of(9, 45)), List.of(c(DAY, 9, 50, 110, 114.5, 109, 114)), sma());
        NiftyTradeLog t = r.tradeLogs().get(0);
        assertThat(t.getOptionType()).isEqualTo("CE");
        assertThat(t.getEntrySpotPrice()).isEqualTo(110.0);
        assertThat(t.getInitialStopLoss()).isEqualTo(97.5);
        assertThat(t.getExitReason()).isEqualTo("TARGET_HIT");
        assertThat(t.getReferenceHigh()).isEqualTo(104.0);   // fast SMA at entry
        assertThat(t.getReferenceLow()).isEqualTo(102.0);    // slow SMA at entry
    }

    @Test
    void reasonsNameTheSma() {
        var r = run(bars(LocalTime.of(9, 30)), List.of(), sma());
        assertThat(r.tradeLogs()).isEmpty();
        assertThat(r.days()).anySatisfy(d -> assertThat(d.reason()).contains("No SMA 2/3 crossover"));
    }

    @Test
    void simpleAverage() {
        List<Candle> k = List.of(c(DAY, 9, 15, 0, 0, 0, 10), c(DAY, 9, 20, 0, 0, 0, 20), c(DAY, 9, 25, 0, 0, 0, 30), c(DAY, 9, 30, 0, 0, 0, 40));
        assertThat(EmaCrossEngine.sma(k, 3)).containsExactly(10.0, 15.0, 20.0, 30.0);
    }

    @Test
    void settingsAndWarmup() {
        assertThat(EmaCrossEngine.handles(sma())).isTrue();
        assertThat(EmaCrossEngine.simple(sma())).isTrue();
        assertThat(EmaCrossEngine.simple(params())).isFalse();
        // The EMA keys don't apply to the SMA version: its own defaults (9/21) are used.
        EmaCrossEngine.validateParams(new Params(Map.of("referenceMode", "SMA_CROSS", "fastEma", "50", "slowEma", "10")));
        assertThatThrownBy(() -> EmaCrossEngine.validateParams(sma("fastSma", "30", "slowSma", "20")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("slowSma must be above fastSma");
        // Enough sessions before the first day for the slow average: 300 candles = 4 sessions, plus one.
        assertThat(EmaCrossEngine.sessionsNeeded(sma("slowSma", "300"))).isEqualTo(5);
        assertThat(EmaCrossEngine.sessionsNeeded(params())).isZero();
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(sma("slowSma", "300"))).isGreaterThanOrEqualTo(7 * 5 / 5 + 10);
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(sma("maxRangePoints", "100"))).isInstanceOf(IllegalArgumentException.class);
    }
}

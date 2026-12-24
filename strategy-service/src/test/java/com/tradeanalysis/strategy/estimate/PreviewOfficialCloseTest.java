package com.tradeanalysis.strategy.estimate;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.strategy.engine.MarketDataClient;
import com.tradeanalysis.strategy.model.Strategy;
import com.tradeanalysis.strategy.service.StrategyService;
import com.tradeanalysis.strategy.trading.StrategyStatusService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** "If this strategy trades" prices at NSE's official close after 15:30, the level the Trading page shows then. */
class PreviewOfficialCloseTest {
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final Instant AFTER = LocalDate.of(2026, 12, 14).atTime(17, 0).atZone(IST).toInstant();

    StrategyPreviewController controller(Double official) {
        return controllerWith(Map.of("directions", "CE", "lots", "2"), official);
    }

    StrategyPreviewController controllerWith(Map<String, String> params, Double official) {
        StrategyService strategies = mock(StrategyService.class);
        when(strategies.get(1L)).thenReturn(new Strategy("s", "d", "NIFTY_OPENING_BREAKOUT", params));
        MarketDataClient md = mock(MarketDataClient.class);
        Instant at = LocalDate.of(2026, 12, 14).atTime(15, 25).atZone(IST).toInstant();
        when(md.getSeries(eq("NIFTY 50"), eq(Interval.MINUTE_5), anyInt())).thenReturn(new PriceSeries("NIFTY 50", Interval.MINUTE_5,
                List.of(new Candle(at, bd(25865.1), bd(25887.7), bd(25864), bd(25885.85), 0L))));
        var c = new StrategyPreviewController(strategies, md, Clock.fixed(AFTER, IST));
        StrategyStatusService status = mock(StrategyStatusService.class);
        when(status.officialClose(eq("NIFTY 50"), any())).thenReturn(official);
        c.useStatus(status);
        return c;
    }

    static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }

    @Test
    void afterTheCloseThePreviewUsesTheOfficialClose() {
        var p = controller(25931.5).preview(1L, 50000, null, null);
        assertThat(p.spot()).isEqualTo(25931.5);
        assertThat(p.spotAt()).isEqualTo(AFTER);   // read now, not at the last candle
    }

    @Test
    void aMinimumStopFloorsAMaxSlBelowItOnTheLeg() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2", "minStopPoints", "30"), null).preview(1L, 50000, 10.0, null);
        assertThat(p.legs().get(0).stopPoints()).isEqualTo(30.0);
    }

    @Test
    void aMaxSlAboveTheMinimumIsUnchangedOnTheLeg() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2", "minStopPoints", "30"), null).preview(1L, 50000, 40.0, null);
        assertThat(p.legs().get(0).stopPoints()).isEqualTo(40.0);
    }

    @Test
    void aMaxSlNoteGivesTheCostOfTwoLosingTrades() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2"), null).preview(1L, 50000, 30.0, null);
        assertThat(p.notes()).anyMatch(n -> n.startsWith("Two losing trades at this stop cost about ₹"));
    }

    @Test
    void withoutAnOfficialCloseItUsesTheLastCandle() {
        assertThat(controller(null).preview(1L, 50000, null, null).spot()).isEqualTo(25885.85);
    }

    @Test
    void aRaisedPointsStopSaysItWasRaisedAndFromWhat() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2", "minStopPoints", "30"), null).preview(1L, 50000, 10.0, null);
        assertThat(p.legs().get(0).stopBasis()).startsWith("Max SL of 30 points, stop raised from 10 to the 30-point minimum");
    }

    @Test
    void anRTargetSaysWhatItIsWhenTheStopIsRaised() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2", "minStopPoints", "30", "targetR", "2"), null).preview(1L, 50000, 10.0, null);
        assertThat(p.legs().get(0).stopBasis()).contains("The 2R target is 2 × the raised stop (60 points)");
    }

    @Test
    void theLosingTradeCostUsesTheWorseLegWhenBothSidesAreTraded() {
        var p = controllerWith(Map.of("directions", "BOTH", "lots", "2"), null).preview(1L, 50000, 30.0, null);
        double worst = p.legs().stream().mapToDouble(l -> l.lossAtStop()).max().orElseThrow();
        var m = java.util.regex.Pattern.compile("Two losing trades at this stop cost about ₹([0-9.]+)").matcher(String.join("\n", p.notes()));
        assertThat(m.find()).isTrue();
        assertThat(Double.parseDouble(m.group(1))).isCloseTo(2 * worst, org.assertj.core.data.Offset.offset(1.0));
    }

    @Test
    void aRaisedRupeeMaxSlSaysItsPointsAndTheRaisedStop() {
        var p = controllerWith(Map.of("directions", "CE", "lots", "2", "minStopPoints", "300"), null).preview(1L, 50000, null, 5000.0);
        assertThat(p.legs().get(0).stopBasis()).matches("Max loss ₹5000 ≈ [0-9.]+ points, stop raised from [0-9.]+ to the 300-point minimum.*");
        assertThat(p.legs().get(0).stopPoints()).isEqualTo(300.0);
        assertThat(p.notes()).anyMatch(n -> n.contains("Your ₹5000 is about ") && n.contains("the minimum stop is 300 points"));
    }
}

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
        StrategyService strategies = mock(StrategyService.class);
        when(strategies.get(1L)).thenReturn(new Strategy("s", "d", "NIFTY_OPENING_BREAKOUT", Map.of("directions", "CE", "lots", "2")));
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
    void withoutAnOfficialCloseItUsesTheLastCandle() {
        assertThat(controller(null).preview(1L, 50000, null, null).spot()).isEqualTo(25885.85);
    }
}

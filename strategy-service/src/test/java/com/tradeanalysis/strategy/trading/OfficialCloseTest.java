package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.strategy.engine.MarketDataClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The Trading page shows NSE's official closes: yesterday's from the daily candle, today's from Kite after 15:30. The
 * last 5-minute close is the last trade, which on 14 Dec 2026 was 25,885.85 against an official close of 25,931.50.
 */
class OfficialCloseTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate PREV = LocalDate.of(2026, 12, 11), TODAY = LocalDate.of(2026, 12, 14);

    static Candle c(Instant t, double o, double h, double l, double cl) {
        return new Candle(t, BigDecimal.valueOf(o), BigDecimal.valueOf(h), BigDecimal.valueOf(l), BigDecimal.valueOf(cl), 0);
    }
    static Instant at(LocalDate d, int h, int m) { return d.atTime(h, m).atZone(IST).toInstant(); }

    static StrategyStatusService service(LocalTime time, Double kiteClose, boolean daily) {
        MarketDataClient md = mock(MarketDataClient.class);
        when(md.getRange(eq("NIFTY 50"), eq(Interval.MINUTE_5), any(), any())).thenReturn(new PriceSeries("NIFTY 50", Interval.MINUTE_5, List.of(
                c(at(PREV, 15, 25), 25930, 25945, 25925, 25941.95),            // yesterday's last trade
                c(at(TODAY, 9, 15), 25987.1, 26046.4, 25918.9, 25927.15),
                c(at(TODAY, 15, 25), 25865.1, 25887.7, 25864, 25885.85))));   // today's last trade
        when(md.getRange(eq("NIFTY 50"), eq(Interval.DAY_1), any(), any())).thenReturn(new PriceSeries("NIFTY 50", Interval.DAY_1, daily
                ? List.of(c(PREV.atStartOfDay(IST).toInstant(), 25590.35, 25953.9, 25549.9, 25921.8)) : List.of()));
        StrategyStatusService svc = new StrategyStatusService(null, null, null, md, null,
                Clock.fixed(TODAY.atTime(time).atZone(IST).toInstant(), IST), null, 5);
        QuoteCache quotes = mock(QuoteCache.class);
        when(quotes.get(List.of("NSE:NIFTY 50"))).thenReturn(new QuoteCache.Quotes(
                kiteClose == null ? Map.of() : Map.of("NSE:NIFTY 50", kiteClose), Instant.now()));
        svc.useQuotes(quotes);
        return svc;
    }

    @Test
    void afterTheCloseShowsTodaysAndYesterdaysOfficialCloses() {
        var svc = service(LocalTime.of(17, 0), 25931.5, true);
        var chart = svc.chart("NIFTY 50", svc.clockNow());
        assertThat(chart.spot()).isEqualTo(25931.5);
        assertThat(chart.closeOfficial()).isTrue();
        assertThat(chart.previousClose()).isEqualTo(25921.8);
        assertThat(chart.previousDay().close()).isEqualTo(25921.8);
        assertThat(chart.previousDay().high()).isEqualTo(25945);   // yesterday's high and low stay the 5-minute candles'
    }

    @Test
    void duringTheSessionTheLastTradeIsTheSpot() {
        var svc = service(LocalTime.of(15, 29), 25931.5, true);
        var chart = svc.chart("NIFTY 50", svc.clockNow());
        assertThat(chart.closeOfficial()).isFalse();
        assertThat(chart.previousClose()).isEqualTo(25921.8);   // still yesterday's official close
    }

    @Test
    void withoutTheOfficialFiguresItFallsBackToTheCandles() {
        var svc = service(LocalTime.of(17, 0), null, false);
        var chart = svc.chart("NIFTY 50", svc.clockNow());
        assertThat(chart.spot()).isEqualTo(25885.85);
        assertThat(chart.closeOfficial()).isFalse();
        assertThat(chart.previousClose()).isEqualTo(25941.95);
    }
}

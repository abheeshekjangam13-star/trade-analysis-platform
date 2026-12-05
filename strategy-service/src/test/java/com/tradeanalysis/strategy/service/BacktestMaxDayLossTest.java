package com.tradeanalysis.strategy.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** A backtest's own max day loss: left out = the account's, 0 = none, else the one given (0 to 10 lakh). */
class BacktestMaxDayLossTest {

    private StrategyService service(Double accountLimit) {
        StrategyService s = mock(StrategyService.class);
        when(s.currentMaxDayLoss()).thenReturn(accountLimit);
        when(s.maxDayLossFor(any())).thenCallRealMethod();
        return s;
    }

    @Test
    void usesTheOneGiven() {
        assertThat(service(10_000.0).maxDayLossFor(30_000.0)).isEqualTo(30_000.0);
        assertThat(service(null).maxDayLossFor(20_000.0)).isEqualTo(20_000.0);
    }

    @Test
    void leftOutFallsBackToTheAccountsLimit() {
        assertThat(service(10_000.0).maxDayLossFor(null)).isEqualTo(10_000.0);
        assertThat(service(null).maxDayLossFor(null)).isNull();
    }

    @Test
    void zeroMeansNoLimit() {
        StrategyService s = service(10_000.0);
        assertThat(s.maxDayLossFor(0.0)).isNull();
        verify(s, never()).currentMaxDayLoss();
    }

    @Test
    void outOfRangeIsRejected() {
        for (double bad : new double[]{-1, 1_000_000.01, Double.NaN})
            assertThatThrownBy(() -> service(10_000.0).maxDayLossFor(bad))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("maxDayLoss");
        assertThat(service(null).maxDayLossFor(1_000_000.0)).isEqualTo(1_000_000.0);
    }
}

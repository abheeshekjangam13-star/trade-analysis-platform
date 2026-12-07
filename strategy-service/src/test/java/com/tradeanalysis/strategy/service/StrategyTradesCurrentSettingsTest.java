package com.tradeanalysis.strategy.service;

import com.tradeanalysis.strategy.model.NiftyTradeLog;
import com.tradeanalysis.strategy.model.Strategy;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The by-strategy trades (Trades calendar) come only from backtests run with the strategy's current settings. */
class StrategyTradesCurrentSettingsTest {

    private static final Instant CHANGED = Instant.parse("2026-12-07T07:01:26Z");   // e.g. skipDays=TUE saved

    private static NiftyTradeLog trade(Long backtestId) {
        NiftyTradeLog t = mock(NiftyTradeLog.class);
        when(t.getBacktestResultId()).thenReturn(backtestId);
        return t;
    }

    private static Strategy strategy(Instant changedAt) {
        Strategy s = new Strategy("PE 15m ORB", "", "NIFTY_OPENING_BREAKOUT", new HashMap<>());
        s.setParametersChangedAt(changedAt);
        return s;
    }

    private static final Map<Long, Instant> RUNS = Map.of(
            1L, Instant.parse("2026-12-04T15:06:49Z"),    // before the change: has the old Tuesday trades
            2L, Instant.parse("2026-12-05T10:29:23Z"),    // before the change
            3L, Instant.parse("2026-12-07T07:01:48Z"));   // after the change

    @Test
    void keepsOnlyRunsMadeAfterTheLastSettingsChange() {
        NiftyTradeLog old1 = trade(1L), old2 = trade(2L), fresh = trade(3L);
        List<NiftyTradeLog> kept = StrategyService.currentSettings(strategy(CHANGED), List.of(old1, old2, fresh), ids -> RUNS);
        assertThat(kept).containsExactly(fresh);
    }

    @Test
    void withNoRunSinceTheChangeTheNewestRunStandsIn() {
        NiftyTradeLog old1 = trade(1L), old2 = trade(2L);
        Instant later = Instant.parse("2026-12-08T00:00:00Z");
        Map<Long, Instant> runs = Map.of(1L, RUNS.get(1L), 2L, RUNS.get(2L));
        assertThat(StrategyService.currentSettings(strategy(later), List.of(old1, old2), ids -> runs)).containsExactly(old2);
    }

    @Test
    void aStrategyNeverEditedKeepsEveryRun() {
        List<NiftyTradeLog> all = List.of(trade(1L), trade(2L), trade(3L));
        assertThat(StrategyService.currentSettings(strategy(null), all, ids -> RUNS)).isEqualTo(all);
    }

    @Test
    void aRunAtTheExactMomentOfTheChangeCounts() {
        NiftyTradeLog same = trade(4L), old = trade(1L);
        Map<Long, Instant> runs = Map.of(1L, RUNS.get(1L), 4L, CHANGED);
        assertThat(StrategyService.currentSettings(strategy(CHANGED), List.of(old, same), ids -> runs)).containsExactly(same);
    }
}

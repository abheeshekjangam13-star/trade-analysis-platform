package com.tradeanalysis.strategy.estimate;

import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.util.List;


import static com.tradeanalysis.strategy.estimate.DayLossStopTest.at;
import static com.tradeanalysis.strategy.estimate.DayLossStopTest.trade;
import static org.assertj.core.api.Assertions.assertThat;

/** One side at a time: while a CE is held on an index no PE opens on it, and the reverse. */
class OneSideTest {

    private static NiftyTradeLog of(long strategy, String side, int h1, int m1, int h2, int m2) {
        NiftyTradeLog t = trade(side, at(h1, m1), 25000, at(h2, m2), 25000, "TARGET_HIT");
        t.setBacktestResultId(strategy);   // here a backtest per strategy, numbered as the strategy
        return t;
    }

    private static OneSide.Result apply(NiftyTradeLog... trades) {
        return OneSide.apply(List.of(trades), NiftyTradeLog::getBacktestResultId);
    }

    @Test
    void theOppositeSideIsLeftOutWhileOneIsHeld() {
        NiftyTradeLog ce = of(1, "CE", 9, 20, 10, 0), pe = of(2, "PE", 9, 35, 9, 50);
        OneSide.Result r = apply(pe, ce);
        assertThat(r.kept()).containsExactly(ce);
        assertThat(r.blocked()).containsExactly(pe);
    }

    @Test
    void theSameSideStacksAndTheOtherSideEntersOnceItExits() {
        NiftyTradeLog ce1 = of(1, "CE", 9, 20, 9, 40), ce2 = of(2, "CE", 9, 25, 9, 45);
        NiftyTradeLog atExit = of(3, "PE", 9, 45, 10, 30);   // the last CE exits at 09:45: an exit at the same instant frees it
        NiftyTradeLog early = of(4, "PE", 9, 44, 10, 0);
        OneSide.Result r = apply(ce1, ce2, early, atExit);
        assertThat(r.kept()).containsExactly(ce1, ce2, atExit);
        assertThat(r.blocked()).containsExactly(early);
    }

    @Test
    void inTheSameMinuteTheLowerStrategyIdEntersFirst() {
        NiftyTradeLog pe = of(5, "PE", 9, 20, 9, 50), ce = of(9, "CE", 9, 20, 9, 50);
        OneSide.Result r = apply(ce, pe);
        assertThat(r.kept()).containsExactly(pe);
        assertThat(r.blocked()).containsExactly(ce);
    }

    @Test
    void onePositionPerSideLeavesOutASecondTradeOnTheSameSide() {
        // As on 4 Dec 2026: CE ORB (lower id) and CE Gap-Up bought the same option in the same minute.
        NiftyTradeLog orb = of(492, "CE", 10, 20, 10, 23), gapUp = of(496, "CE", 10, 20, 10, 23);
        NiftyTradeLog afterExit = of(498, "CE", 10, 23, 11, 0), pe = of(499, "PE", 10, 21, 10, 40);
        OneSide.Result r = OneSide.apply(List.of(gapUp, pe, afterExit, orb), NiftyTradeLog::getBacktestResultId, false, true);
        assertThat(r.kept()).containsExactly(orb, pe, afterExit);
        assertThat(r.sameSide()).containsExactly(gapUp);
        assertThat(r.blocked()).isEmpty();

        // Both rules: one position per index; the PE counts as the opposite side.
        OneSide.Result both = OneSide.apply(List.of(gapUp, pe, afterExit, orb), NiftyTradeLog::getBacktestResultId, true, true);
        assertThat(both.kept()).containsExactly(orb, afterExit);
        assertThat(both.blocked()).containsExactly(pe);
        assertThat(both.sameSide()).containsExactly(gapUp);

        OneSide.Result off = OneSide.apply(List.of(gapUp, orb), NiftyTradeLog::getBacktestResultId, false, false);
        assertThat(off.kept()).containsExactlyInAnyOrder(gapUp, orb);
    }

    @Test
    void eachIndexIsSeparateAndUntradedTradesHoldNoSide() {
        NiftyTradeLog ce = of(1, "CE", 9, 20, 10, 0);
        NiftyTradeLog bank = new NiftyTradeLog(2L, "NIFTY BANK", ce.getTradeDate(), 1, "BEARISH", 51000, 50800, at(9, 15),
                at(9, 30), 50800, "PE", 50800, 1, 30, 50900);
        bank.close(at(9, 50), 50700, "TARGET_HIT", 50900);
        bank.setBacktestResultId(2L);
        NiftyTradeLog skipped = of(3, "PE", 9, 10, 11, 0);
        skipped.markSkipped("VIX");
        NiftyTradeLog later = of(4, "CE", 9, 25, 9, 55);
        OneSide.Result r = apply(skipped, ce, bank, later);
        assertThat(r.kept()).containsExactly(skipped, ce, later, bank);
        assertThat(r.blocked()).isEmpty();
    }
}

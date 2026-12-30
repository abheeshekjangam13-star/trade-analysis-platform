package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.strategy.engine.MarketDataClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.*;
import com.tradeanalysis.common.indicator.Params;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The live runner with the real engine and master strategy #56 (CE gap-up) on made-up candles, in PAPER mode,
 * Kite and market data mocked. Tue 3 Nov 2026: +0.42% gap-up, 09:20 candle breaks above the 09:15 high → BUY;
 * the 09:27 one-minute low hits the 24,115 midpoint stop → SELL.
 */
// The schedules are off ("-", an hour's delay): the tests call runAll / check themselves.
@SpringBootTest(properties = {"trading.runner.enabled=true", "trading.runner.cron=-", "trading.exit-watch.initial-delay-ms=3600000"})
@ActiveProfiles("it")
class LiveStrategyRunnerTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate MON = LocalDate.of(2026, 11, 2), TUE = LocalDate.of(2026, 11, 3);
    static final MutableClock CLOCK = new MutableClock(at(TUE, 9, 26));

    @TestConfiguration
    static class Clocks { @Bean @org.springframework.context.annotation.Primary Clock testClock() { return CLOCK; } }

    @Autowired LiveStrategyRunner runner;
    @Autowired com.tradeanalysis.strategy.repository.StrategyRepository strategyRepo;
    @Autowired LiveExitWatcher watcher;
    @Autowired QuoteCache quoteCache;
    @Autowired TradingService trading;
    @Autowired LivePositionRepository positions;
    @Autowired TradeOrderRepository orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired StrategyLiveConfigRepository configs;
    @MockitoBean KiteApi kite;
    @MockitoBean MarketDataClient marketData;

    static Instant at(LocalDate d, int h, int m) { return d.atTime(h, m).atZone(IST).toInstant(); }
    static Candle c(LocalDate d, int h, int m, double o, double hi, double lo, double cl) {
        return new Candle(at(d, h, m), BigDecimal.valueOf(o), BigDecimal.valueOf(hi), BigDecimal.valueOf(lo), BigDecimal.valueOf(cl), 0);
    }

    final List<Candle> five = List.of(
            c(MON, 15, 25, 24000, 24010, 23990, 24000),                 // previous close 24,000
            c(TUE, 9, 15, 24100, 24150, 24080, 24120),                  // gap +0.42%, ref high 24,150 / low 24,080
            c(TUE, 9, 20, 24120, 24200, 24110, 24190),                  // fresh close above 24,150 → CE 24150 (ATM 24,200 − 50)
            c(TUE, 9, 25, 24190, 24195, 24100, 24110));
    final List<Candle> one = List.of(
            c(TUE, 9, 25, 24190, 24195, 24170, 24180), c(TUE, 9, 26, 24180, 24185, 24160, 24170),
            c(TUE, 9, 27, 24170, 24172, 24100, 24110),                  // low 24,100 ≤ stop 24,115
            c(TUE, 9, 28, 24110, 24120, 24100, 24115), c(TUE, 9, 29, 24115, 24120, 24105, 24110));

    @BeforeEach
    void setUp() {
        quoteCache.clear();
        when(kite.positions()).thenReturn(List.of(new KiteApi.BrokerPosition("NIFTY26N0324150CE", "NFO", "MIS", 130, 120.0, 100.0, 0.0)));
        jdbc.update("DELETE FROM live_position");
        jdbc.update("DELETE FROM trade_order");
        jdbc.update("UPDATE trading_control SET kill_switch = FALSE, max_orders_per_day = 10, max_quantity_per_order = 130, daily_loss_limit = 5000");
        when(kite.optionsOf(com.tradeanalysis.common.market.Underlying.NIFTY)).thenReturn(List.of(
                new KiteApi.OptionInstrument("NIFTY26N0324150CE", TUE, 24150, "CE", 65, 0.05),
                new KiteApi.OptionInstrument("NIFTY26N1024150CE", TUE.plusDays(7), 24150, "CE", 65, 0.05)));
        when(marketData.getRange(anyString(), any(), any(), any())).thenAnswer(inv -> {
            Interval iv = inv.getArgument(1);
            Instant to = inv.getArgument(3);
            List<Candle> src = iv == Interval.MINUTE_5 ? five : one;
            List<Candle> upto = new ArrayList<>(src.stream().filter(x -> !x.timestamp().isAfter(to)).toList());
            return new PriceSeries("NIFTY 50", iv, upto);
        });
        jdbc.update("DELETE FROM strategy_user_mode");
        jdbc.update("UPDATE app_user SET max_day_loss = NULL");
        paper(56L, user("runner-a"));
    }

    private long user(String name) {
        jdbc.update("INSERT INTO app_user (username, status, created_at) SELECT ?, 'ACTIVE', CURRENT_TIMESTAMP WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username = ?)", name, name);
        // Gold: paper trading is part of the plan (a Free user's paper entries are skipped, see the test below)
        jdbc.update("UPDATE app_user SET plan = 'GOLD', plan_expires_at = NULL WHERE username = ?", name);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, name);
    }

    private void paper(long strategyId, long userId) {
        StrategyLiveConfig c = new StrategyLiveConfig(strategyId, userId);
        c.set(TradingMode.PAPER, "MIS");
        configs.save(c);
    }

    @Test
    void aPaperStrategyWhoseOwnersPlanEndedTakesNoNewEntriesUntilItIsRenewed() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET plan_expires_at = TIMESTAMP '2000-01-01 00:00:00' WHERE id = ?", a);   // Gold ended: counts as Free
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("entry blocked: plan has no paper trading"));
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE user_id = ?", Integer.class, a)).isZero();   // skipped, not a refused order
        assertThat(configs.findByUserId(a)).allMatch(c -> c.getMode() == TradingMode.PAPER);   // still switched on

        jdbc.update("UPDATE app_user SET plan_expires_at = NULL WHERE id = ?", a);   // renewed
        assertThat(runner.runAll()).anyMatch(l -> l.contains("BUY 130 NIFTY26N0324150CE"));
    }

    @Test
    void theUsersMaxDayLossClosesOpenPositionsAndBlocksNewEntries() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("BUY 130 NIFTY26N0324150CE"));

        // The option falls to 90: (90 − 120) × 130 = −3,900 open loss, past the 3,000 limit → closed.
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 90.0));
        assertThat(runner.enforceDayLoss()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (MAX_DAY_LOSS)"));
        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(p.getExitReason()).isEqualTo("MAX_DAY_LOSS");
        assertThat(p.getPnl()).isEqualTo(-3900.0 - 85);   // minus strategy #56's charges per trade

        // The rest of the day: a new entry for any of the user's strategies is refused.
        positions.deleteAll();
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 130, ?, 24000, 'CLOSED', -3900, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("entry blocked: Your max day loss is reached"));
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE)).hasSize(1);   // only the old closed one
    }

    @Test
    void oneMinuteRunReadsTheIndexCandlesOncePerIntervalForAllItsStrategies() {
        paper(55L, user("runner-b"));   // a second strategy on the same index
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        clearInvocations(marketData);
        runner.runAll();
        verify(marketData, times(1)).getRange(anyString(), eq(Interval.MINUTE_1), any(), any());
        verify(marketData, atMost(2)).getRange(anyString(), eq(Interval.MINUTE_5), any(), any());   // widened once if the warm-ups differ
    }

    @Test
    void anotherUserBelowTheirLimitKeepsTrading() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 50000 WHERE id = ?", a);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 90.0));
        assertThat(runner.enforceDayLoss()).isEmpty();
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0).getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    @Test
    void aStrategySetToThreeMinuteEntriesIsNotTraded() {
        jdbc.update("INSERT INTO strategy_param (strategy_id, param_key, param_value) VALUES (56, 'entryCandleMinutes', '3')");
        try {
            when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
            CLOCK.set(at(TUE, 9, 26));
            assertThat(runner.runAll()).anyMatch(l -> l.contains("#56: not traded, 3-minute entry candles (entryCandleMinutes=3) are for backtests only"))
                    .noneMatch(l -> l.contains("BUY"));
            assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE)).isEmpty();
        } finally {
            jdbc.update("DELETE FROM strategy_param WHERE strategy_id = 56 AND param_key = 'entryCandleMinutes'");
        }
    }

    @Test
    void opensOnTheBreakoutAndClosesOnTheStopWithRealOptionPnl() {
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("BUY 130 NIFTY26N0324150CE"));

        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.OPEN);
        assertThat(p.getQuantity()).isEqualTo(130);                   // 2 lots × 65 (from the instrument list)
        assertThat(p.getEntryPrice()).isEqualTo(120.0);
        assertThat(p.getTradingsymbol()).isEqualTo("NIFTY26N0324150CE");   // nearest expiry, not next week's

        assertThat(runner.runAll()).anyMatch(l -> l.contains("no change"));    // nothing new: no duplicate entry

        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 100.0));
        CLOCK.set(at(TUE, 9, 31));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (SL_HIT)"));
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(p.getExitReason()).isEqualTo("SL_HIT");
        assertThat(p.getPnl()).isEqualTo((100.0 - 120.0) * 130 - 85);    // real option prices minus charges
        assertThat(orders.findByTradeDateOrderByCreatedAtDesc(TUE)).extracting(TradeOrder::getTransactionType).containsExactly("SELL", "BUY");
    }

    /** Kite prices: the option, and the index the exit watcher reads. */
    private void prices(double option, double nifty) {
        when(kite.ltp(anyList())).thenAnswer(inv -> {
            Map<String, Double> out = new java.util.HashMap<>();
            for (String sym : inv.<List<String>>getArgument(0))
                if (sym.startsWith("NFO:")) out.put(sym, option); else if (sym.equals("NSE:NIFTY 50")) out.put(sym, nifty);
            return out;
        });
    }

    @Test
    void theExitWatcherSellsTheMomentTheIndexTouchesTheStopAndTheMinuteRunDoesNotSellAgain() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("BUY 130 NIFTY26N0324150CE"));   // CE from 24,190, stop 24,115

        assertThat(watcher.check()).isEmpty();                                     // 24,180: between stop and target

        prices(100.0, 24112);                                                      // 09:26:40 the index trades through the stop
        CLOCK.set(at(TUE, 9, 26).plusSeconds(40));
        assertThat(watcher.check()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (SL_HIT)"));
        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(p.getExitReason()).isEqualTo("SL_HIT");
        assertThat(p.getExitSpot()).isEqualTo(24112.0);
        assertThat(p.getPnl()).isEqualTo((100.0 - 120.0) * 130 - 85);

        CLOCK.set(at(TUE, 9, 26).plusSeconds(42));
        assertThat(watcher.check()).isEmpty();                                     // closed: nothing more to watch
        CLOCK.set(at(TUE, 9, 31));                                                 // the minute run sees the engine's stop too
        runner.runAll();
        assertThat(orders.findByTradeDateOrderByCreatedAtDesc(TUE)).extracting(TradeOrder::getTransactionType).containsExactly("SELL", "BUY");
    }

    @Test
    void theExitWatcherCatchesATouchOnlyTheMinuteCandleSaw() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();                                                           // CE from 24,190, stop 24,115; entered 09:25
        watcher.readCandlesNextCheck();
        // Every price the watcher saw was 24,180, but the forming 09:26 candle dipped to 24,114 between two of them.
        // The 09:25 candle went lower still, but that was the entry minute: it doesn't count.
        when(kite.minuteBars(eq("NIFTY 50"), any(), any())).thenReturn(List.of(
                new KiteApi.MinuteBar(at(TUE, 9, 25), 24195, 24100),
                new KiteApi.MinuteBar(at(TUE, 9, 26), 24185, 24114)));
        CLOCK.set(at(TUE, 9, 26).plusSeconds(20));
        assertThat(watcher.check()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (SL_HIT)"));
        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getExitReason()).isEqualTo("SL_HIT");
        assertThat(p.getExitSpot()).isEqualTo(24115.0);                            // at the stop, as the backtests do
    }

    @Test
    void theEntryMinutesCandleNeverClosesAPosition() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        watcher.readCandlesNextCheck();
        when(kite.minuteBars(eq("NIFTY 50"), any(), any())).thenReturn(List.of(new KiteApi.MinuteBar(at(TUE, 9, 25), 24195, 24100)));
        CLOCK.set(at(TUE, 9, 26).plusSeconds(20));
        assertThat(watcher.check()).isEmpty();
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0).getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    /** Strategy #56 with breakeven after +30 points (the engine never arms it: the candles' best is 24,200, +10). */
    private void withBreakeven(Runnable test) {
        String keys = "('trailAfterPoints', 'breakevenOnTrail', 'breakevenLockPoints', 'trailAfterR')";
        List<Map<String, Object>> saved = jdbc.queryForList("SELECT param_key, param_value FROM strategy_param WHERE strategy_id = 56 AND param_key IN " + keys);
        jdbc.update("DELETE FROM strategy_param WHERE strategy_id = 56 AND param_key IN " + keys);
        jdbc.update("INSERT INTO strategy_param (strategy_id, param_key, param_value) VALUES (56, 'trailAfterPoints', '30'), (56, 'breakevenOnTrail', 'true')");
        try { test.run(); }
        finally {   // #56 as seeded for the other tests
            jdbc.update("DELETE FROM strategy_param WHERE strategy_id = 56 AND param_key IN " + keys);
            for (Map<String, Object> r : saved)
                jdbc.update("INSERT INTO strategy_param (strategy_id, param_key, param_value) VALUES (56, ?, ?)", r.get("param_key"), r.get("param_value"));
        }
    }

    @Test
    void theExitWatcherMovesTheStopToBreakevenTheMomentThePriceReachesTheTrigger() {
        withBreakeven(() -> {
            prices(120.0, 24180);
            CLOCK.set(at(TUE, 9, 26));
            runner.runAll();                                                       // CE from 24,190, stop 24,115

            prices(130.0, 24221);                                                  // +31: past the +30 trigger
            CLOCK.set(at(TUE, 9, 26).plusSeconds(20));
            assertThat(watcher.check()).isEmpty();
            LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
            assertThat(p.getCurrentStop()).isEqualTo(24190.0);                     // at once, not at the next minute run
            assertThat(p.getStopFrom()).isEqualTo(at(TUE, 9, 27));                 // candles from the next minute on

            CLOCK.set(at(TUE, 9, 27).plusSeconds(3));                              // the minute run hasn't armed it: it never loosens it
            runner.runAll();
            assertThat(positions.findById(p.getId()).orElseThrow().getCurrentStop()).isEqualTo(24190.0);

            prices(118.0, 24189);                                                  // back below the entry
            CLOCK.set(at(TUE, 9, 27).plusSeconds(20));
            assertThat(watcher.check()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (SL_HIT)"));
            p = positions.findById(p.getId()).orElseThrow();
            assertThat(p.getExitSpot()).isEqualTo(24189.0);
            assertThat(p.getCurrentStop()).isEqualTo(24190.0);                     // the closed trade keeps the stop it exited at
        });
    }

    @Test
    void aBreakevenStopIsNeverHitByTheEarlierLowOfTheMinuteThatArmedIt() {
        withBreakeven(() -> {
            prices(120.0, 24180);
            CLOCK.set(at(TUE, 9, 26));
            runner.runAll();
            // The 09:26 candle went down to 24,170 and then up to 24,225 (+35): breakeven, but not hit by that low.
            watcher.readCandlesNextCheck();
            when(kite.minuteBars(eq("NIFTY 50"), any(), any())).thenReturn(List.of(new KiteApi.MinuteBar(at(TUE, 9, 26), 24225, 24170)));
            CLOCK.set(at(TUE, 9, 26).plusSeconds(50));
            assertThat(watcher.check()).isEmpty();
            LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
            assertThat(p.getStatus()).isEqualTo(LivePosition.Status.OPEN);
            assertThat(p.getCurrentStop()).isEqualTo(24190.0);

            // The 09:27 candle dips to 24,185: that one counts.
            prices(118.0, 24195);
            watcher.readCandlesNextCheck();
            when(kite.minuteBars(eq("NIFTY 50"), any(), any())).thenReturn(List.of(
                    new KiteApi.MinuteBar(at(TUE, 9, 26), 24225, 24170), new KiteApi.MinuteBar(at(TUE, 9, 27), 24200, 24185)));
            CLOCK.set(at(TUE, 9, 27).plusSeconds(20));
            assertThat(watcher.check()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (SL_HIT)"));
            assertThat(positions.findById(p.getId()).orElseThrow().getExitSpot()).isEqualTo(24190.0);   // at the stop
        });
    }

    @Test
    void theMinuteRunRecordsTheStopATradeExitedAt() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        CLOCK.set(at(TUE, 9, 31));
        prices(100.0, 24110);
        assertThat(runner.runAll()).anyMatch(l -> l.contains("(SL_HIT)"));
        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getCurrentStop()).isNotNull().isGreaterThanOrEqualTo(24115.0);   // the engine's stop at the exit, never looser
    }

    @Test
    void theExitWatcherTakesTheTargetToo() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        prices(175.0, 24271);                                                      // entry 24,190 + 80 target points = 24,270
        CLOCK.set(at(TUE, 9, 26).plusSeconds(30));
        assertThat(watcher.check()).anyMatch(l -> l.contains("(TARGET_HIT)"));
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0).getPnl()).isEqualTo((175.0 - 120.0) * 130 - 85);
    }

    @Test
    void theExitWatcherClosesOnTheMaxDayLossWithinSecondsWithoutWaitingForTheMinuteRun() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        assertThat(runner.runAll()).anyMatch(l -> l.contains("BUY 130 NIFTY26N0324150CE"));
        watcher.checkDayLossNextCheck();
        prices(110.0, 24180);
        CLOCK.set(at(TUE, 9, 26).plusSeconds(10));
        assertThat(watcher.check()).isEmpty();                                     // (110 − 120) × 130 = −1,300: under the limit

        // 2 s later the option is at 90 while the index is still between stop and target: −3,900, past the 3,000 limit.
        prices(90.0, 24180);
        CLOCK.set(at(TUE, 9, 26).plusSeconds(12));
        assertThat(watcher.check()).anyMatch(l -> l.contains("SELL 130 NIFTY26N0324150CE (MAX_DAY_LOSS)"));
        LivePosition p = positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0);
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(p.getExitReason()).isEqualTo("MAX_DAY_LOSS");

        CLOCK.set(at(TUE, 9, 27).plusSeconds(3));                                  // the minute run doesn't sell again
        runner.runAll();
        assertThat(orders.findByTradeDateOrderByCreatedAtDesc(TUE)).extracting(TradeOrder::getTransactionType).containsExactly("SELL", "BUY");
    }

    @Test
    void theExitWatcherLeavesAUserWithoutAMaxDayLossAlone() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        watcher.checkDayLossNextCheck();
        prices(10.0, 24180);                                                       // a huge open loss, but no limit set
        CLOCK.set(at(TUE, 9, 26).plusSeconds(10));
        assertThat(watcher.check()).isEmpty();
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0).getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    @Test
    void theExitWatcherDoesNothingWithoutAnIndexPrice() {
        prices(120.0, 24180);
        CLOCK.set(at(TUE, 9, 26));
        runner.runAll();
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 100.0));   // Kite gives no index price
        CLOCK.set(at(TUE, 9, 26).plusSeconds(30));
        assertThat(watcher.check()).isEmpty();
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE).get(0).getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    @Test
    void doesNotEnterAStaleSignalOrWhileTheKillSwitchIsOn() {
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        five.size();
        CLOCK.set(at(TUE, 9, 26));
        jdbc.update("UPDATE trading_control SET kill_switch = TRUE");
        assertThat(runner.runAll()).anyMatch(l -> l.contains("kill switch"));
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE)).isEmpty();
        jdbc.update("UPDATE trading_control SET kill_switch = FALSE");
        // Same trade but seen at 09:31 is gone by then; a breakout seen 6+ minutes late is skipped:
        CLOCK.set(at(TUE, 9, 32));
        runner.runAll();
        assertThat(positions.findByTradeDateOrderByOpenedAtDesc(TUE)).isEmpty();
    }

    @Test
    void runsThreeSecondsAfterEachMinuteClosesInIst() throws Exception {
        var scheduled = LiveStrategyRunner.class.getMethod("tick").getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        assertThat(scheduled.cron()).isEqualTo("${trading.runner.cron:3 * * * * *}");
        assertThat(scheduled.zone()).isEqualTo("Asia/Kolkata");
        var next = org.springframework.scheduling.support.CronExpression.parse("3 * * * * *").next(at(TUE, 10, 5).atZone(IST));
        assertThat(next.toLocalTime()).isEqualTo(LocalTime.of(10, 5, 3));   // the 10:00 candle closed at 10:05:00
    }

    @Test
    void marketHours() {
        assertThat(LiveStrategyRunner.marketOpen(at(TUE, 9, 19))).isFalse();
        assertThat(LiveStrategyRunner.marketOpen(at(TUE, 9, 20))).isTrue();
        assertThat(LiveStrategyRunner.marketOpen(at(TUE, 15, 32))).isFalse();
        assertThat(LiveStrategyRunner.marketOpen(at(LocalDate.of(2026, 11, 7), 11, 0))).isFalse();   // Saturday
    }

    @Test
    void exchangeHoursShownToUsersStartAt915NotTheRunners920() {
        TradingDays days = new TradingDays("2026-11-24");
        assertThat(LiveStrategyRunner.exchangeOpen(at(TUE, 9, 14), days)).isFalse();
        assertThat(LiveStrategyRunner.exchangeOpen(at(TUE, 9, 15), days)).isTrue();
        assertThat(LiveStrategyRunner.exchangeOpen(at(TUE, 9, 18), days)).isTrue();   // runner window still closed here
        assertThat(LiveStrategyRunner.exchangeOpen(at(TUE, 15, 29), days)).isTrue();
        assertThat(LiveStrategyRunner.exchangeOpen(at(TUE, 15, 30), days)).isFalse();
        assertThat(LiveStrategyRunner.exchangeOpen(at(LocalDate.of(2026, 11, 7), 11, 0), days)).isFalse();    // Saturday
        assertThat(LiveStrategyRunner.exchangeOpen(at(LocalDate.of(2026, 11, 24), 11, 0), days)).isFalse();   // listed holiday
        assertThat(LiveStrategyRunner.exchangeOpen(at(LocalDate.of(2026, 11, 24), 11, 0), null)).isTrue();    // no list: weekdays only
    }

    @Test
    void nextExchangeOpenSkipsWeekendsAndHolidays() {
        TradingDays days = new TradingDays("2026-11-24");
        assertThat(LiveStrategyRunner.nextExchangeOpen(at(TUE, 9, 0), days).toLocalDateTime()).isEqualTo(TUE.atTime(9, 15));
        assertThat(LiveStrategyRunner.nextExchangeOpen(at(TUE, 16, 0), days).toLocalDate()).isEqualTo(TUE.plusDays(1));
        assertThat(LiveStrategyRunner.nextExchangeOpen(at(LocalDate.of(2026, 11, 20), 16, 0), days).toLocalDate())
                .isEqualTo(LocalDate.of(2026, 11, 23));   // Friday evening -> Monday
        assertThat(LiveStrategyRunner.nextExchangeOpen(at(LocalDate.of(2026, 11, 23), 16, 0), days).toLocalDate())
                .isEqualTo(LocalDate.of(2026, 11, 25));   // Monday evening, Tuesday is a holiday -> Wednesday
    }

    @Test
    void everyUserTradesTheirOwnCopyOfAStrategy() {
        long a = user("runner-a"), b = user("runner-b");
        paper(56L, b);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 120.0));
        CLOCK.set(at(TUE, 9, 26));
        List<String> report = runner.runAll();
        assertThat(report).anyMatch(l -> l.contains("user " + a) && l.contains("BUY 130"))
                          .anyMatch(l -> l.contains("user " + b) && l.contains("BUY 130"));
        assertThat(positions.findByTradeDateAndUserIdOrderByOpenedAtDesc(TUE, a)).hasSize(1);
        assertThat(positions.findByTradeDateAndUserIdOrderByOpenedAtDesc(TUE, b)).hasSize(1);
        assertThat(orders.findByTradeDateAndUserIdOrderByCreatedAtDesc(TUE, a)).extracting(TradeOrder::getTransactionType).containsExactly("BUY");
        assertThat(orders.findByTradeDateAndUserIdOrderByCreatedAtDesc(TUE, b)).extracting(TradeOrder::getTransactionType).containsExactly("BUY");
    }

    // ---- live fills and rejections that arrive after the order was sent ------------------------------------------

    @Autowired OrderService orderService;

    /** A LIVE position (platform account, no user) whose BUY went to the broker as brokerId and is still OPEN here. */
    private LivePosition liveEntry(String brokerId) {
        OrderRequest r = new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "LIMIT", 123.6, null);
        TradeOrder o = new TradeOrder(TUE, TradingMode.LIVE, "STRATEGY", 56L, r, null);
        o.placed(brokerId, "Sent to Kite");
        o = orders.save(o);
        LivePosition p = new LivePosition(56L, null, TUE, TradingMode.LIVE, "CE", "NIFTY26N0324150CE", 130,
                at(TUE, 9, 20), 24190, 24115.0);
        p.entered(o);
        return positions.save(p);
    }

    private static KiteApi.BrokerOrder broker(String id, String status, String side, int filled, double avg, String msg) {
        return new KiteApi.BrokerOrder(id, status, "NIFTY26N0324150CE", "NFO", side, 130, filled, avg, 123.6, "LIMIT", "MIS", msg, "TAP56", null);
    }

    @Test
    void anEntryTheBrokerRejectedAfterAcceptingItIsNeverSold() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-1");
        when(kite.order("K-1")).thenReturn(broker("K-1", "REJECTED", "BUY", 0, 0, "Insufficient margin"));

        // The stop is touched before the minute sync saw the rejection: no SELL (it would open a short).
        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains("no sell: entry was rejected by the broker");
        verify(kite, never()).placeOrder(any());
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(p.getExitReason()).isEqualTo("ENTRY_NOT_FILLED");
        assertThat(p.getPnl()).isZero();
        assertThat(p.getMessage()).contains("Insufficient margin");
    }

    @Test
    void theMinuteSyncMarksAPositionWithARejectedEntryFailedSoTheWatcherLeavesIt() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-1");
        when(kite.order("K-1")).thenReturn(broker("K-1", "REJECTED", "BUY", 0, 0, "Insufficient margin"));
        orderService.syncLiveOrders();
        runner.refreshLivePrices();
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getStatus()).isEqualTo(LivePosition.Status.FAILED);
        assertThat(p.getMessage()).isEqualTo("Entry was rejected by the broker: Insufficient margin");

        prices(100.0, 24110);   // through the stop
        assertThat(watcher.check()).isEmpty();
        verify(kite, never()).placeOrder(any());
    }

    @Test
    void anExitRightAfterTheEntryFillsSellsWhatWasBoughtAndGetsTheRealPnlOnceTheSellFills() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-2");
        prices(100.0, 24110);
        when(kite.order("K-2")).thenReturn(broker("K-2", "COMPLETE", "BUY", 130, 120.0, null));   // filled, not yet synced here
        when(kite.placeOrder(any())).thenReturn("K-3");

        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains("SELL 130 NIFTY26N0324150CE (SL_HIT)");
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getEntryPrice()).isEqualTo(120.0);
        assertThat(p.getExitPrice()).isNull();   // the SELL's fill comes later
        assertThat(p.getPnl()).isNull();

        when(kite.order("K-3")).thenReturn(broker("K-3", "COMPLETE", "SELL", 130, 100.0, null));
        orderService.syncLiveOrders();
        runner.refreshLivePrices();
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getExitPrice()).isEqualTo(100.0);
        assertThat(p.getPnl()).isEqualTo((100.0 - 120.0) * 130 - 85);   // real fills minus strategy #56's charges
    }

    @Test
    void anExitSellThatFillsAtOnceIsPricedRightAwayNotAtTheNextMinuteSync() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-4");
        prices(100.0, 24110);
        when(kite.order("K-4")).thenReturn(broker("K-4", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenReturn("K-5");
        when(kite.order("K-5")).thenReturn(broker("K-5", "COMPLETE", "SELL", 130, 100.0, null));

        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains("SELL 130 NIFTY26N0324150CE (SL_HIT)");
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getExitPrice()).isEqualTo(100.0);
        assertThat(p.getPnl()).isEqualTo((100.0 - 120.0) * 130 - 85);   // set at the exit, no minute sync needed
        assertThat(orderService.hasUnpricedExit(TradingMode.LIVE, null)).isFalse();
    }

    @Test
    void aSellWithoutAFillPriceBlocksNewEntriesUntilItIsPriced() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-6");
        prices(100.0, 24110);
        when(kite.order("K-6")).thenReturn(broker("K-6", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenReturn("K-7");
        when(kite.order("K-7")).thenReturn(broker("K-7", "OPEN", "SELL", 0, 0, null));   // not filled yet

        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains("SELL 130 NIFTY26N0324150CE (SL_HIT)");
        assertThat(positions.findById(p.getId()).orElseThrow().getPnl()).isNull();
        assertThat(orderService.hasUnpricedExit(TradingMode.LIVE, null)).isTrue();
        assertThat(orderService.entryDayLossRefusal(TradingMode.LIVE, null)).contains("not final yet");

        when(kite.order("K-7")).thenReturn(broker("K-7", "COMPLETE", "SELL", 130, 100.0, null));
        orderService.syncLiveOrders();
        runner.refreshLivePrices();
        assertThat(positions.findById(p.getId()).orElseThrow().getPnl()).isEqualTo((100.0 - 120.0) * 130 - 85);
        assertThat(orderService.hasUnpricedExit(TradingMode.LIVE, null)).isFalse();
        assertThat(orderService.entryDayLossRefusal(TradingMode.LIVE, null)).isNull();
    }

    @Test
    void aManualSellThatClosesAHeldPositionGoesOutEvenAtTheDayLossLimitButAnUnheldSellDoesNot() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        CLOCK.set(at(TUE, 9, 40));
        OrderRequest buy = new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "MARKET", null, null);
        TradeOrder held = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null, buy, a);
        held.placed("P-1", "Filled");
        held.update(TradeOrder.Status.COMPLETE, 130, 120.0, null);
        orders.save(held);
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 130, ?, 24000, 'CLOSED', -3900, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));
        assertThat(orderService.entryDayLossRefusal(TradingMode.PAPER, a)).contains("max day loss");   // a new buy is refused

        TradeOrder closing = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(closing.getMessage()).as("closing sell refusal").doesNotContain("max day loss");   // closes the held 130: goes out

        TradeOrder refused = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150PE", "SELL", 130, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(refused.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // nothing held: an ordinary sell, refused at the limit
        assertThat(refused.getMessage()).contains("max day loss");
    }

    @Test
    void aSecondManualSellWhileTheFirstIsStillPendingIsNotCountedAsHeld() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder held = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "MARKET", null, null), a);
        held.placed("P-2", "Filled");
        held.update(TradeOrder.Status.COMPLETE, 130, 120.0, null);
        orders.save(held);
        TradeOrder firstSell = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null), a);
        firstSell.placed("P-3", "Pending");
        firstSell.update(TradeOrder.Status.OPEN, 0, null, null);   // still pending at the broker
        orders.save(firstSell);
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 130, ?, 24000, 'CLOSED', -3900, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));

        TradeOrder second = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(second.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // the first sell already reserves the 130: no second exit
        assertThat(second.getMessage()).contains("max day loss");
    }

    @Test
    void aSellCancelledAfterAPartialFillReleasesOnlyTheShareThatSold() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder held = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 75, "MIS", "MARKET", null, null), a);
        held.placed("P-6", "Filled");
        held.update(TradeOrder.Status.COMPLETE, 75, 120.0, null);
        orders.save(held);
        TradeOrder partSold = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 75, "MIS", "MARKET", null, null), a);
        partSold.placed("P-7", "Cancelled");
        partSold.update(TradeOrder.Status.CANCELLED, 30, 100.0, null);   // 30 sold, the rest cancelled
        orders.save(partSold);
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 75, ?, 24000, 'CLOSED', -3900, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));

        // 75 − 30 = 45 still held: a sell of 75 is more than the holding, so it gets the loss checks and is refused
        TradeOrder beyond = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 75, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(beyond.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);
        assertThat(beyond.getMessage()).contains("max day loss");

        // the 45 that is still held is an exit: it goes out
        TradeOrder exit = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 45, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(exit.getStatus()).isNotEqualTo(TradeOrder.Status.REJECTED);
    }

    @Test
    void anotherUsersHoldingDoesNotMakeASellOfOursAnExit() {
        long a = user("runner-a");
        long b = user("runner-b");
        jdbc.update("UPDATE app_user SET max_day_loss = 3000 WHERE id = ?", a);
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder bHolds = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "MARKET", null, null), b);
        bHolds.placed("P-8", "Filled");
        bHolds.update(TradeOrder.Status.COMPLETE, 130, 120.0, null);
        orders.save(bHolds);
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 130, ?, 24000, 'CLOSED', -3900, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));

        TradeOrder sell = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null),
                TradingMode.PAPER, "MANUAL", null, a, false);
        assertThat(sell.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // user b's 130 is not a's holding
        assertThat(sell.getMessage()).contains("max day loss");
    }

    @Test
    void onceTheDayLossLimitClosedAPositionNoNewEntriesUntilTomorrowEvenIfPnlRecovers() {
        long a = user("runner-a");
        CLOCK.set(at(TUE, 9, 40));
        jdbc.update("INSERT INTO live_position (strategy_id, user_id, trade_date, mode, option_type, tradingsymbol, quantity, entry_candle, entry_spot, status, pnl, exit_reason, opened_at, closed_at) "
                + "VALUES (56, ?, ?, 'PAPER', 'CE', 'X', 130, ?, 24000, 'CLOSED', 1000, 'MAX_DAY_LOSS', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a, TUE, at(TUE, 9, 0));
        // the P&L is now above the limit again (+1,000), but the limit was reached earlier today: still no new entries
        assertThat(orderService.entryDayLossRefusal(TradingMode.PAPER, a)).contains("until tomorrow");
        // another user is not affected
        long b = user("runner-b");
        assertThat(orderService.entryDayLossRefusal(TradingMode.PAPER, b)).isNull();
    }

    @Test
    void aManualExitGoesOutWhileTheKillSwitchIsOnButANewSellDoesNot() {
        long a = user("runner-a");
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder held = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "MARKET", null, null), a);
        held.placed("P-9", "Filled");
        held.update(TradeOrder.Status.COMPLETE, 130, 120.0, null);
        orders.save(held);
        jdbc.update("UPDATE trading_control SET kill_switch = TRUE");
        try {
            TradeOrder exit = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null),
                    TradingMode.PAPER, "MANUAL", null, a, false);
            assertThat(exit.getStatus()).isNotEqualTo(TradeOrder.Status.REJECTED);   // closes the held 130 while the kill switch is on: goes out

            TradeOrder fresh = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150PE", "SELL", 130, "MIS", "MARKET", null, null),
                    TradingMode.PAPER, "MANUAL", null, a, false);
            assertThat(fresh.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // nothing held: a new sell is refused by the kill switch
            assertThat(fresh.getMessage()).contains("Kill switch");
        } finally {
            jdbc.update("UPDATE trading_control SET kill_switch = FALSE");
        }
    }

    @Test
    void aSellThatIsLargerOrInAnotherProductThanTheHoldingIsNotAnExitWhileTheKillSwitchIsOn() {
        long a = user("runner-a");
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder held = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "MARKET", null, null), a);
        held.placed("P-10", "Filled");
        held.update(TradeOrder.Status.COMPLETE, 130, 120.0, null);
        orders.save(held);
        jdbc.update("UPDATE trading_control SET kill_switch = TRUE");
        try {
            TradeOrder more = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 131, "MIS", "MARKET", null, null),
                    TradingMode.PAPER, "MANUAL", null, a, false);
            assertThat(more.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // 131 against a held 130 opens a short: refused
            assertThat(more.getMessage()).contains("Kill switch");

            TradeOrder nrml = orderService.place(new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "NRML", "MARKET", null, null),
                    TradingMode.PAPER, "MANUAL", null, a, false);
            assertThat(nrml.getStatus()).isEqualTo(TradeOrder.Status.REJECTED);   // an NRML sell is not the MIS holding
            assertThat(nrml.getMessage()).contains("Kill switch");
        } finally {
            jdbc.update("UPDATE trading_control SET kill_switch = FALSE");
        }
    }

    @Test
    void cancellingALiveOrderKeepsTheFillTheBrokerReportedAfterTheLastSync() {
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder open = new TradeOrder(TUE, TradingMode.LIVE, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 75, "MIS", "LIMIT", 120.0, null), null);
        open.placed("K-20", "Sent to Kite");
        open = orders.save(open);
        // the DB never saw the 30-share fill (last sync was before it); the broker shows 30 filled, then cancels the rest
        when(kite.order("K-20")).thenReturn(broker("K-20", "OPEN", "BUY", 30, 120.0, null),
                broker("K-20", "CANCELLED", "BUY", 30, 120.0, null));

        TradeOrder cancelled = orderService.cancel(open.getId());
        assertThat(cancelled.getStatus()).isEqualTo(TradeOrder.Status.CANCELLED);
        assertThat(cancelled.getFilledQuantity()).isEqualTo(30);   // not the stale 0
        verify(kite).cancelOrder("K-20");
    }

    @Test
    void aManualSellCancelledAfterAPartialFillCountsItsFilledPartInTheDayLoss() {
        long a = user("runner-a");
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder buy = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 75, "MIS", "MARKET", null, null), a);
        buy.placed("P-11", "Filled");
        buy.update(TradeOrder.Status.COMPLETE, 75, 120.0, null);
        orders.save(buy);
        TradeOrder sell = new TradeOrder(TUE, TradingMode.PAPER, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 75, "MIS", "MARKET", null, null), a);
        sell.placed("P-12", "Cancelled");
        sell.update(TradeOrder.Status.CANCELLED, 30, 100.0, null);   // 30 sold at 100, the rest cancelled
        orders.save(sell);
        // 30 × (100 − 120) = −600: the part that sold is in today's loss; the cancelled rest is not
        assertThat(orderService.realizedToday(TradingMode.PAPER, a)).isEqualTo(-600.0, org.assertj.core.data.Offset.offset(0.001));
    }

    @Test
    void aSellThatTimedOutBeforeTheBrokerAnsweredIsNotResentAutomatically() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-40");
        prices(100.0, 24110);
        when(kite.order("K-40")).thenReturn(broker("K-40", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenThrow(new RuntimeException("Read timed out"));   // it may have reached the broker

        runner.exitOnTouch(p.getId(), 24110, "SL_HIT");
        runner.retryRejectedExits();
        runner.retryRejectedExits();
        verify(kite, times(1)).placeOrder(any());   // no second sell: the user checks the broker
        assertThat(positions.findById(p.getId()).orElseThrow().getMessage()).startsWith(LiveStrategyRunner.EXIT_UNCERTAIN);
    }

    @Test
    void aSellTheBrokerTurnsDownRightAwayIsRetriedAndGivesUpAfterThreeRefusals() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-50");
        prices(100.0, 24110);
        when(kite.order("K-50")).thenReturn(broker("K-50", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenThrow(new BrokerRefusal("Kite: Margin shortfall"));   // 4xx: not placed

        runner.exitOnTouch(p.getId(), 24110, "SL_HIT");   // refusal 1
        runner.retryRejectedExits();                        // refusal 2: retried, not treated as unconfirmed
        runner.retryRejectedExits();                        // refusal 3: retried
        runner.retryRejectedExits();                        // three refusals: gives up, no more sells

        verify(kite, times(3)).placeOrder(any());
        assertThat(positions.findById(p.getId()).orElseThrow().getMessage()).startsWith(LiveStrategyRunner.EXIT_GAVE_UP);
    }

    @Test
    void theSquareOffSafetyNetClosesAnOpenLivePositionAt1520AndNotBefore() {
        LivePosition p = liveEntry("K-60");
        prices(100.0, 24110);
        when(kite.order("K-60")).thenReturn(broker("K-60", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenReturn("K-61");
        when(kite.order("K-61")).thenReturn(broker("K-61", "COMPLETE", "SELL", 130, 100.0, null));

        runner.squareOffLive(at(TUE, 15, 19).plusSeconds(50));   // before 15:20: nothing happens
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));   // the square-off: sold at market
        org.mockito.ArgumentCaptor<KiteApi.PlaceOrder> sent = org.mockito.ArgumentCaptor.forClass(KiteApi.PlaceOrder.class);
        verify(kite).placeOrder(sent.capture());
        assertThat(sent.getValue().orderType()).isEqualTo("MARKET");   // not a marketable limit
        assertThat(sent.getValue().price()).isNull();
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(after.getExitReason()).isEqualTo("EOD_SQUAREOFF");
        runner.squareOffLive(at(TUE, 15, 21));                    // a later tick: already sold, so no second sell
        verify(kite, times(1)).placeOrder(any());
        assertThat(orders.findByTradeDateOrderByCreatedAtDesc(TUE)).extracting(TradeOrder::getTransactionType).containsExactly("SELL", "BUY");
    }

    @Test
    void theSquareOffCancelsAnEntryStillOpenAtTheSquareOffWithoutSellingAnything() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-70");
        prices(100.0, 24110);
        // open at 15:20, open when exit() looks, open when the cancel is sent, then cancelled
        when(kite.order("K-70")).thenReturn(broker("K-70", "OPEN", "BUY", 0, 0, null), broker("K-70", "OPEN", "BUY", 0, 0, null),
                broker("K-70", "OPEN", "BUY", 0, 0, null), broker("K-70", "CANCELLED", "BUY", 0, 0, null));

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite).cancelOrder("K-70");   // the cancel is really sent
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(after.getExitReason()).isEqualTo("ENTRY_NOT_FILLED");
        verify(kite, never()).placeOrder(any());   // nothing held: no sell
    }

    @Test
    void anEntryTheBrokerKeepsOpenIsNotClosedAndIsTriedAgain() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-71");
        prices(100.0, 24110);
        when(kite.order("K-71")).thenReturn(broker("K-71", "OPEN", "BUY", 0, 0, null));   // the cancel does not go through

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite).cancelOrder("K-71");
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);   // not closed
        verify(kite, never()).placeOrder(any());
    }

    @Test
    void theSquareOffDoesNotSellAPositionWhoseSellIsAlreadyPlaced() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-80");
        prices(100.0, 24110);
        when(kite.order("K-80")).thenReturn(broker("K-80", "COMPLETE", "BUY", 130, 120.0, null));
        TradeOrder earlier = new TradeOrder(TUE, TradingMode.LIVE, "STRATEGY", 56L,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null), null);
        earlier.placed("K-81", "Sent to Kite");
        orders.save(earlier);   // this position's sell, placed earlier and still pending

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite, never()).placeOrder(any());
    }

    @Test
    void theSquareOffDoesNotSellWhatTheBrokerNoLongerHolds() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-82");
        prices(100.0, 24110);
        when(kite.order("K-82")).thenReturn(broker("K-82", "COMPLETE", "BUY", 130, 120.0, null));
        TradeOrder soldOnApp = new TradeOrder(TUE, TradingMode.LIVE, "MANUAL", null,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null), null);
        soldOnApp.placed("K-83", "Sent to Kite");
        soldOnApp.update(TradeOrder.Status.COMPLETE, 130, 100.0, null);   // sold from the broker app, not by this position
        orders.save(soldOnApp);
        when(kite.positions()).thenReturn(List.of());   // the broker shows nothing held

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite, never()).placeOrder(any());   // held is 0: nothing to sell
        assertThat(positions.findById(p.getId()).orElseThrow().getMessage()).contains("nothing was sold");
    }

    @Test
    void theSquareOffLeavesPaperPositionsAloneAndDoesNothingAfter1530() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition paper = positions.save(new LivePosition(56L, null, TUE, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130,
                at(TUE, 9, 20), 24190, 24115.0));
        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        assertThat(positions.findById(paper.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);
        assertThat(orders.findByTradeDateOrderByCreatedAtDesc(TUE)).isEmpty();

        LivePosition live = liveEntry("K-84");
        runner.squareOffLive(at(TUE, 15, 30).plusSeconds(1));   // after the session ends: nothing
        assertThat(positions.findById(live.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    @Test
    void aPartlyFilledEntryTheBrokerKeepsOpenIsNotSoldOrClosed() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-91");
        prices(100.0, 24110);
        when(kite.order("K-91")).thenReturn(broker("K-91", "OPEN", "BUY", 40, 120.0, null));   // 40 filled, the rest open, cancel does not go through

        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains(LiveStrategyRunner.PENDING_ENTRY);
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(LivePosition.Status.OPEN);
        verify(kite).cancelOrder("K-91");
        verify(kite, never()).placeOrder(any());   // the 40 are not sold while the rest may still fill
    }

    @Test
    void aWaitingExitIsRetriedOnTheNextTickUntilTheEntryIsCancelled() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-92");
        prices(100.0, 24110);
        when(kite.order("K-92")).thenReturn(broker("K-92", "OPEN", "BUY", 0, 0, null));
        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains(LiveStrategyRunner.PENDING_ENTRY);

        when(kite.order("K-92")).thenReturn(broker("K-92", "CANCELLED", "BUY", 0, 0, null));   // the next tick: cancelled
        runner.retryRejectedExits();
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(after.getExitReason()).isEqualTo("ENTRY_NOT_FILLED");
        verify(kite, never()).placeOrder(any());
    }

    @Test
    void aSquareOffSellThatTimedOutIsResentOnlyWhenTheBrokerBookHasNoSuchSell() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-93");
        prices(100.0, 24110);
        when(kite.order("K-93")).thenReturn(broker("K-93", "COMPLETE", "BUY", 130, 120.0, null));
        TradeOrder timedOut = new TradeOrder(TUE, TradingMode.LIVE, "STRATEGY", 56L,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null), null);
        timedOut.reject("Read timed out");   // no broker id: it may or may not have reached the broker
        orders.save(timedOut);
        when(kite.orders()).thenReturn(List.of());   // the order book has no such sell: resend
        when(kite.placeOrder(any())).thenReturn("K-94");
        when(kite.order("K-94")).thenReturn(broker("K-94", "COMPLETE", "SELL", 130, 100.0, null));

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite).placeOrder(any());
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.CLOSED);
    }

    @Test
    void aSquareOffSellThatTimedOutIsNotResentWhenTheBrokerBookHasIt() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        LivePosition p = liveEntry("K-95");
        prices(100.0, 24110);
        when(kite.order("K-95")).thenReturn(broker("K-95", "COMPLETE", "BUY", 130, 120.0, null));
        TradeOrder timedOut = new TradeOrder(TUE, TradingMode.LIVE, "STRATEGY", 56L,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "SELL", 130, "MIS", "MARKET", null, null), null);
        timedOut.reject("Read timed out");
        orders.save(timedOut);
        when(kite.orders()).thenReturn(List.of(new KiteApi.BrokerOrder("K-96", "COMPLETE", "NIFTY26N0324150CE", "NFO", "SELL",
                130, 130, 100.0, null, "MARKET", "MIS", null, "TAP56",
                java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))));

        runner.squareOffLive(at(TUE, 15, 20).plusSeconds(10));
        verify(kite, never()).placeOrder(any());   // the broker has the sell: adopted, not sent again
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        List<TradeOrder> sells = orders.findByTradeDateAndMode(TUE, TradingMode.LIVE).stream()
                .filter(o -> "SELL".equals(o.getTransactionType())).toList();
        assertThat(sells).hasSize(1);
        assertThat(sells.get(0).getBrokerOrderId()).isEqualTo("K-96");
    }

    @Test
    void aBuyThatTimedOutButIsInTheBrokerBookIsReopenedNotLeftFailed() {
        CLOCK.set(at(TUE, 9, 40));
        TradeOrder timedOut = new TradeOrder(TUE, TradingMode.LIVE, "STRATEGY", 56L,
                new OrderRequest("NFO", "NIFTY26N0324150CE", "BUY", 130, "MIS", "LIMIT", 123.6, null), null);
        timedOut.reject("Read timed out");   // no broker id: it may have reached the broker
        orders.save(timedOut);
        LivePosition p = new LivePosition(56L, null, TUE, TradingMode.LIVE, "CE", "NIFTY26N0324150CE", 130,
                at(TUE, 9, 20), 24190, 24115.0);
        p.entered(timedOut);   // marked failed: nothing would have managed it
        positions.save(p);
        when(kite.orders()).thenReturn(List.of(new KiteApi.BrokerOrder("K-99", "COMPLETE", "NIFTY26N0324150CE", "NFO", "BUY",
                130, 130, 120.0, 123.6, "LIMIT", "MIS", null, "TAP56",
                java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))));
        when(kite.order("K-99")).thenReturn(broker("K-99", "COMPLETE", "BUY", 130, 120.0, null));

        runner.refreshLivePrices();
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(LivePosition.Status.OPEN);   // it is at the broker: managed again
    }

    @Test
    void theEnginesEodTradeNeverSellsFromTheRunnerAt1520() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        var s = strategyRepo.findById(56L).orElseThrow();
        LivePosition p = positions.save(new LivePosition(56L, null, TUE, TradingMode.LIVE, "PE", "NIFTY26N0324150CE", 130,
                at(TUE, 12, 45), 24145.7, 25205.7));
        com.tradeanalysis.strategy.model.NiftyTradeLog t = new com.tradeanalysis.strategy.model.NiftyTradeLog(56L, "NIFTY 50", TUE, 1,
                "BREAKOUT_DOWN", 24100, 24000, at(TUE, 9, 15), at(TUE, 12, 45), 24145.7, "PE", 24200, 2, 65, 25205.7);
        t.close(at(TUE, 15, 20), 25099.05, "EOD_SQUAREOFF", 25205.7);
        StrategyLiveConfig cfg = new StrategyLiveConfig(56L, null);
        cfg.set(TradingMode.LIVE, "MIS");
        prices(100.0, 25099);
        runner.reconcile(cfg, s, null,
                new com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine.BreakoutResult(List.of(), List.of(t)), TUE, CLOCK.instant());
        verify(kite, never()).placeOrder(any());   // the square-off safety net sells, with its checks; the engine's EOD trade does not
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }

    @Test
    void thePaperEngineEodTradeStillClosesAPaperPositionAt1520() {
        CLOCK.set(at(TUE, 15, 20).plusSeconds(10));
        var s = strategyRepo.findById(56L).orElseThrow();
        LivePosition p = positions.save(new LivePosition(56L, null, TUE, TradingMode.PAPER, "PE", "NIFTY26N0324150CE", 130,
                at(TUE, 12, 45), 24145.7, 25205.7));
        com.tradeanalysis.strategy.model.NiftyTradeLog t = new com.tradeanalysis.strategy.model.NiftyTradeLog(56L, "NIFTY 50", TUE, 1,
                "BREAKOUT_DOWN", 24100, 24000, at(TUE, 9, 15), at(TUE, 12, 45), 24145.7, "PE", 24200, 2, 65, 25205.7);
        t.close(at(TUE, 15, 20), 25099.05, "EOD_SQUAREOFF", 25205.7);
        StrategyLiveConfig cfg = new StrategyLiveConfig(56L, null);
        cfg.set(TradingMode.PAPER, "MIS");
        prices(100.0, 25099);
        runner.reconcile(cfg, s, null,
                new com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine.BreakoutResult(List.of(), List.of(t)), TUE, CLOCK.instant());
        assertThat(positions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.CLOSED);   // as before
    }

    @Test
    void aRefusedExitOfAPartlyFilledEntryIsStillRetried() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-30");
        prices(100.0, 24110);
        when(kite.order("K-30")).thenReturn(broker("K-30", "COMPLETE", "BUY", 75, 120.0, null));   // only 75 of the 130 filled
        when(kite.placeOrder(any())).thenReturn("K-31", "K-32");
        when(kite.order("K-31")).thenReturn(broker("K-31", "REJECTED", "SELL", 0, 0, "Margin shortfall"));
        when(kite.order("K-32")).thenReturn(broker("K-32", "REJECTED", "SELL", 0, 0, "Margin shortfall"));

        runner.exitOnTouch(p.getId(), 24110, "SL_HIT");   // sells the 75 that filled: refused
        runner.retryRejectedExits();                        // the 75 are still held: retried, not skipped
        verify(kite, times(2)).placeOrder(any());
    }

    @Test
    void aRefusedStopExitIsRetriedAndAfterThreeRefusalsTheUserIsAlertedAndNothingMoreIsSold() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-10");
        prices(100.0, 24110);
        when(kite.order("K-10")).thenReturn(broker("K-10", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenReturn("K-11", "K-12", "K-13", "K-14");
        for (String id : List.of("K-11", "K-12", "K-13", "K-14"))
            when(kite.order(id)).thenReturn(broker(id, "REJECTED", "SELL", 0, 0, "Margin shortfall"));

        assertThat(runner.exitOnTouch(p.getId(), 24110, "SL_HIT")).contains("SELL 130 NIFTY26N0324150CE (SL_HIT)");   // refusal 1
        runner.retryRejectedExits();   // refusal 2: retried
        runner.retryRejectedExits();   // refusal 3: retried
        runner.retryRejectedExits();   // three refusals: the user is alerted, no more sells
        runner.retryRejectedExits();   // and only once

        verify(kite, times(3)).placeOrder(any());
        LivePosition after = positions.findById(p.getId()).orElseThrow();
        assertThat(after.getMessage()).startsWith(LiveStrategyRunner.EXIT_GAVE_UP);
    }

    @Test
    void anExitTheBrokerRejectsIsShownOnThePosition() {
        CLOCK.set(at(TUE, 9, 40));
        LivePosition p = liveEntry("K-2");
        prices(100.0, 24110);
        when(kite.order("K-2")).thenReturn(broker("K-2", "COMPLETE", "BUY", 130, 120.0, null));
        when(kite.placeOrder(any())).thenReturn("K-3");
        runner.exitOnTouch(p.getId(), 24110, "SL_HIT");

        when(kite.order("K-3")).thenReturn(broker("K-3", "REJECTED", "SELL", 0, 0, "Margin exceeds"));
        orderService.syncLiveOrders();
        runner.refreshLivePrices();
        p = positions.findById(p.getId()).orElseThrow();
        assertThat(p.getMessage()).startsWith(LiveStrategyRunner.EXIT_REJECTED).contains("Margin exceeds");
        runner.refreshLivePrices();   // noted once, not appended every minute
        assertThat(positions.findById(p.getId()).orElseThrow().getMessage()).isEqualTo(p.getMessage());
    }

    @Test
    void muhuratTradingOnSunday8Nov2026CountsAsMarketHours() {
        LocalDate muhurat = LocalDate.of(2026, 11, 8);
        assertThat(LiveStrategyRunner.marketOpen(at(muhurat, 14, 4))).isFalse();
        assertThat(LiveStrategyRunner.marketOpen(at(muhurat, 14, 20))).isTrue();
        assertThat(LiveStrategyRunner.marketOpen(at(muhurat, 15, 39))).isTrue();
        assertThat(LiveStrategyRunner.marketOpen(at(muhurat, 15, 40))).isFalse();
        assertThat(LiveStrategyRunner.marketOpen(at(LocalDate.of(2026, 11, 15), 14, 30))).isFalse();   // a normal Sunday

        // The banner's lookup: the whole day has the session, with its trading hours
        var s = com.tradeanalysis.common.market.SpecialSessions.on(muhurat).orElseThrow();
        assertThat(s.name()).isEqualTo("Muhurat trading");
        assertThat(s.tradingFrom()).hasToString("14:20");
        assertThat(s.tradingTo()).hasToString("15:30");
        assertThat(com.tradeanalysis.common.market.SpecialSessions.on(LocalDate.of(2026, 11, 9))).isEmpty();
        assertThat(com.tradeanalysis.common.market.SpecialSessions.at(at(muhurat, 12, 16))).isEmpty();   // before pre-open
    }

    @Test
    void oneSideAtATimeRefusesTheOppositeSideOnTheSameIndexAndModeOnly() {
        long a = user("runner-a"), b = user("runner-b");
        CLOCK.set(at(TUE, 9, 40));
        positions.save(new LivePosition(56L, a, TUE, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130, at(TUE, 9, 20), 24190, 24115.0));
        StrategyLiveConfig paperA = new StrategyLiveConfig(55L, a), liveA = new StrategyLiveConfig(55L, a), paperB = new StrategyLiveConfig(55L, b);
        paperA.set(TradingMode.PAPER, "MIS");
        liveA.set(TradingMode.LIVE, "MIS");
        paperB.set(TradingMode.PAPER, "MIS");
        Params nifty = new Params(new HashMap<>(Map.of("underlying", "NIFTY")));

        jdbc.update("UPDATE app_user SET one_side_at_a_time = FALSE");
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "PE", TUE)).isNull();                  // off: no change

        jdbc.update("UPDATE app_user SET one_side_at_a_time = TRUE WHERE id IN (?, ?)", a, b);
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "PE", TUE))
                .isEqualTo("opposite side open (#56 holds a CE; one side at a time is on)");
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "CE", TUE)).isNull();                  // same side stacks
        assertThat(runner.oppositeSideRefusal(liveA, nifty, "PE", TUE)).isNull();                   // live doesn't see paper
        assertThat(runner.oppositeSideRefusal(paperB, nifty, "PE", TUE)).isNull();                  // another user's
        Params bank = new Params(new HashMap<>(Map.of("underlying", "BANKNIFTY")));
        assertThat(runner.oppositeSideRefusal(paperA, bank, "PE", TUE)).isNull();                   // another index

        LivePosition held = positions.findAll().get(0);
        held.closed(null, 24200.0, "TARGET_HIT", 0.0, "done");   // package-private, same package
        positions.save(held);
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "PE", TUE)).isNull();                  // free once it exits
        jdbc.update("UPDATE app_user SET one_side_at_a_time = FALSE");
    }

    @Test
    void onePositionPerSideRefusesASecondPositionOnTheSameSideAndIndex() {
        long a = user("runner-same");
        CLOCK.set(at(TUE, 9, 40));
        positions.save(new LivePosition(56L, a, TUE, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130, at(TUE, 9, 20), 24190, 24115.0));
        StrategyLiveConfig paperA = new StrategyLiveConfig(55L, a), own = new StrategyLiveConfig(56L, a);
        paperA.set(TradingMode.PAPER, "MIS");
        own.set(TradingMode.PAPER, "MIS");
        Params nifty = new Params(new HashMap<>(Map.of("underlying", "NIFTY")));

        jdbc.update("UPDATE app_user SET one_position_per_side = FALSE, one_side_at_a_time = FALSE");
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "CE", TUE)).isNull();                  // off: same side stacks

        jdbc.update("UPDATE app_user SET one_position_per_side = TRUE WHERE id = ?", a);
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "CE", TUE))
                .isEqualTo("same side open (#56 holds a CE; one position per side is on)");
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "PE", TUE)).isNull();                  // the other side may enter
        assertThat(runner.oppositeSideRefusal(own, nifty, "CE", TUE)).isNull();                     // its own position isn't another's
        // Both settings: the opposite side is refused too, and named as such.
        jdbc.update("UPDATE app_user SET one_side_at_a_time = TRUE WHERE id = ?", a);
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "PE", TUE)).startsWith("opposite side open (#56 holds a CE");

        LivePosition held = positions.findAll().stream().filter(p -> p.getUserId().equals(a)).findFirst().orElseThrow();
        held.closed(null, 24200.0, "TARGET_HIT", 0.0, "done");
        positions.save(held);
        assertThat(runner.oppositeSideRefusal(paperA, nifty, "CE", TUE)).isNull();                  // free once it exits
        jdbc.update("UPDATE app_user SET one_position_per_side = FALSE, one_side_at_a_time = FALSE");
    }

    /** Two strategies of one user holding the same option from the same signal candle (no entry orders: paper). */
    private List<LivePosition> pair(long userId) {
        List<LivePosition> out = new ArrayList<>();
        for (long strategyId : List.of(56L, 55L))
            out.add(positions.save(new LivePosition(strategyId, userId, TUE, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130,
                    at(TUE, 9, 20), 24190, 24115.0)));
        return out;
    }

    @Test
    void thePairStopClosesTheOtherStrategyOnTheSameOptionWhenOneIsStoppedAtALoss() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET pair_stop_points = 0 WHERE id = ?", a);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 100.0));
        CLOCK.set(at(TUE, 9, 40));
        List<LivePosition> two = pair(a);

        assertThat(runner.exitOnTouch(two.get(0).getId(), 24110, "SL_HIT"))
                .contains("SELL 130 NIFTY26N0324150CE (SL_HIT)").contains("pair stop #55: SELL 130 NIFTY26N0324150CE (PAIR_STOP)");
        LivePosition partner = positions.findById(two.get(1).getId()).orElseThrow();
        assertThat(partner.getStatus()).isEqualTo(LivePosition.Status.CLOSED);
        assertThat(partner.getExitReason()).isEqualTo("PAIR_STOP");
        assertThat(partner.getExitSpot()).isEqualTo(24110);
        assertThat(partner.getMessage()).startsWith("Pair stop: #56").contains("bought the same option on the same minute and was stopped out at a loss at 24110");
        jdbc.update("UPDATE app_user SET pair_stop_points = NULL");
    }

    @Test
    void withAWaitThePairStopMovesThePartnersStopAndItsTouchIsAPairStop() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET pair_stop_points = 20 WHERE id = ?", a);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 100.0));
        CLOCK.set(at(TUE, 9, 40));
        List<LivePosition> two = pair(a);
        LivePosition wide = two.get(1);   // the partner's own stop is further away: 24,050
        positions.delete(wide);
        two.set(1, positions.save(new LivePosition(55L, a, TUE, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130,
                at(TUE, 9, 20), 24190, 24050.0)));

        assertThat(runner.exitOnTouch(two.get(0).getId(), 24110, "SL_HIT")).contains("pair stop #55: stop moved to 24090.0");
        LivePosition partner = positions.findById(two.get(1).getId()).orElseThrow();
        assertThat(partner.getStatus()).isEqualTo(LivePosition.Status.OPEN);
        assertThat(partner.getCurrentStop()).isEqualTo(24090.0);
        assertThat(partner.getStopFrom()).isEqualTo(at(TUE, 9, 41));

        assertThat(runner.exitOnTouch(partner.getId(), 24090, "SL_HIT")).contains("(PAIR_STOP)");
        partner = positions.findById(partner.getId()).orElseThrow();
        assertThat(partner.getExitReason()).isEqualTo("PAIR_STOP");
        assertThat(partner.getMessage()).startsWith("Pair stop: #56").contains("stop moved 20 points further, to 24090.0");
        jdbc.update("UPDATE app_user SET pair_stop_points = NULL");
    }

    @Test
    void withThePairStopOffThePartnerKeepsTrading() {
        long a = user("runner-a");
        jdbc.update("UPDATE app_user SET pair_stop_points = NULL WHERE id = ?", a);
        when(kite.ltp(anyList())).thenReturn(Map.of("NFO:NIFTY26N0324150CE", 100.0));
        CLOCK.set(at(TUE, 9, 40));
        List<LivePosition> two = pair(a);
        assertThat(runner.exitOnTouch(two.get(0).getId(), 24110, "SL_HIT")).doesNotContain("pair stop");
        assertThat(positions.findById(two.get(1).getId()).orElseThrow().getStatus()).isEqualTo(LivePosition.Status.OPEN);
    }
}

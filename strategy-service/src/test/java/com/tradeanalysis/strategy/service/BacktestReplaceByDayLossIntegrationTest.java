package com.tradeanalysis.strategy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.engine.BacktestEngine;
import com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine.DayReport;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * One stored backtest / portfolio report per capital and max day loss: re-running the same combination replaces the
 * old one, while another capital or max day loss is kept beside it to compare.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:bt-replace-mdl;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@ActiveProfiles("it")
@DirtiesContext
class BacktestReplaceByDayLossIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BacktestEngine engine;

    private static final LocalDate MON = LocalDate.of(2026, 11, 2);

    private static NiftyTradeLog trade() {
        Instant t = MON.atTime(4, 0).toInstant(java.time.ZoneOffset.UTC);
        NiftyTradeLog log = new NiftyTradeLog(1L, "NIFTY 50", MON, 1, "BULLISH", 23308.15, 23288.15, t.minusSeconds(900), t,
                23298.15, "CE", 23250, 2, 65, 23258.15);
        log.setContext(0.5, 85);
        log.close(t.plusSeconds(600), 23330.35, "EOD_SQUAREOFF", 23330.35);
        return log;
    }

    private void cannedBacktest() {
        when(engine.run(any(), anyString(), anyInt(), anyDouble(), any())).thenAnswer(inv -> {
            NiftyTradeLog t = trade();
            Double limit = inv.getArgument(4);   // the engine reports the max day loss it applied
            return new BacktestEngine.BacktestOutput((double) inv.getArgument(3) + t.getEstimatedPnl(), 0.1, 1.0, 1, 1, 0,
                    List.of(), List.of(t), List.of(new DayReport(MON, 0.7, "TRADED", null, 1)), 0, limit, 0);
        });
        when(engine.minuteCandles(any(), any(), any())).thenReturn(Map.of());
    }

    private JsonNode call(MockHttpServletRequestBuilder req, int expected) throws Exception {
        String body = mvc.perform(req.header("X-User", "mdl-user").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    private int count(String sql, Object... args) { return jdbc.queryForObject(sql, Integer.class, args); }

    private JsonNode backtest(long strategy, String capital, String maxDayLoss) throws Exception {
        return call(post("/api/backtests").param("strategyId", String.valueOf(strategy)).param("symbol", "NIFTY 50")
                .param("lookbackDays", "30").param("capital", capital).param("maxDayLoss", maxDayLoss), 201);
    }

    @Test
    void backtestsAreKeptPerCapitalAndMaxDayLoss() throws Exception {
        cannedBacktest();
        long s = call(post("/api/strategies").content("""
                {"name":"MDL CE","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE"}}"""), 201)
                .get("id").asLong();

        JsonNode first = backtest(s, "100000", "6000");
        JsonNode again = backtest(s, "100000", "6000");   // same combination: replaces the first
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE id = ?", first.get("id").asLong())).isZero();
        assertThat(count("SELECT COUNT(*) FROM nifty_trade_log WHERE backtest_result_id = ?", first.get("id").asLong())).isZero();
        assertThat(again.get("maxDayLoss").asDouble()).isEqualTo(6000.0);

        List<JsonNode> kept = List.of(again,
                backtest(s, "100000", "10000"),   // another max day loss: kept beside it
                backtest(s, "100000", "0"),       // no limit: kept too
                backtest(s, "200000", "6000"));   // another capital: kept too
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE strategy_id = ?", s)).isEqualTo(4);

        // The trades say which capital and max day loss their backtest ran with, so the Trades page can pick one.
        List<String> setups = new java.util.ArrayList<>();
        for (JsonNode b : kept) {
            JsonNode t = call(get("/api/nifty-trades/backtest/" + b.get("id").asText()), 200).get(0);
            JsonNode limit = t.get("backtestMaxDayLoss");
            setups.add(t.get("backtestCapital").asDouble() + "|" + (limit == null || limit.isNull() ? "none" : limit.asDouble()));
        }
        assertThat(setups).containsExactly("100000.0|6000.0", "100000.0|10000.0", "100000.0|none", "200000.0|6000.0");
    }

    @Test
    void portfolioReportsAreKeptPerCapitalAndMaxDayLoss() throws Exception {
        cannedBacktest();
        long s = call(post("/api/strategies").content("""
                {"name":"MDL PF","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE"}}"""), 201)
                .get("id").asLong();
        long p = call(post("/api/portfolios").content("{\"name\":\"MDL portfolio\",\"strategyIds\":[" + s + "]}"), 201)
                .get("id").asLong();
        var run = (java.util.function.BiFunction<String, String, JsonNode>) (capital, limit) -> {
            try {
                return call(post("/api/portfolios/" + p + "/reports").param("windows", "30").param("capital", capital)
                        .param("maxDayLoss", limit), 201).get(0);
            } catch (Exception e) { throw new RuntimeException(e); }
        };

        JsonNode first = run.apply("100000", "6000");
        JsonNode again = run.apply("100000", "6000");   // same combination: replaces the first
        run.apply("100000", "10000");                   // another max day loss: kept
        run.apply("100000", "0");                       // no limit: kept
        JsonNode stored = call(get("/api/portfolios/" + p + "/reports"), 200);
        assertThat(stored).hasSize(3);
        assertThat(stored.findValuesAsText("id")).contains(again.get("id").asText()).doesNotContain(first.get("id").asText());
        assertThat(stored.findValues("maxDayLoss").stream().map(n -> n.isNull() ? null : n.asDouble()).toList())
                .containsExactlyInAnyOrder(6000.0, 10000.0, null);
    }

    private JsonNode callAs(String user, MockHttpServletRequestBuilder req, int expected) throws Exception {
        String body = mvc.perform(req.header("X-User", user).contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    @Test
    void aRunMadeBeforeTheStrategyChangedIsKept() throws Exception {
        cannedBacktest();
        long s = call(post("/api/strategies").content("""
                {"name":"MDL edit","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE"}}"""), 201)
                .get("id").asLong();
        JsonNode before = backtest(s, "100000", "6000");
        // The trader edits the strategy after that run (StrategyService stamps parameters_changed_at).
        jdbc.update("UPDATE strategy SET parameters_changed_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().plusSeconds(1)), s);
        Thread.sleep(1100);
        JsonNode after = backtest(s, "100000", "6000");    // same combination, new settings: the "before" run stays
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE id = ?", before.get("id").asLong())).isEqualTo(1);
        JsonNode again = backtest(s, "100000", "6000");    // re-run under the same new settings: replaces "after" only
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE id = ?", after.get("id").asLong())).isZero();
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE strategy_id = ?", s)).isEqualTo(2);
        assertThat(again.get("id").asLong()).isNotEqualTo(before.get("id").asLong());
    }

    @Test
    void reportBacktestsAreFlaggedAndStoredRunsCanBeDeleted() throws Exception {
        cannedBacktest();
        long s = call(post("/api/strategies").content("""
                {"name":"MDL del","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE"}}"""), 201)
                .get("id").asLong();
        long p = call(post("/api/portfolios").content("{\"name\":\"MDL del portfolio\",\"strategyIds\":[" + s + "]}"), 201)
                .get("id").asLong();
        JsonNode own = backtest(s, "100000", "6000");
        JsonNode report = call(post("/api/portfolios/" + p + "/reports").param("windows", "30").param("capital", "100000")
                .param("maxDayLoss", "6000"), 201).get(0);
        long reportBacktest = report.get("items").get(0).get("backtestResultId").asLong();

        // The strategy's list and the trade rows say which backtests a portfolio report ran.
        JsonNode list = call(get("/api/backtests/" + s), 200);
        for (JsonNode b : list) {
            boolean fromReport = b.get("id").asLong() == reportBacktest;
            assertThat(b.get("fromReport").asBoolean()).as("backtest %s", b.get("id")).isEqualTo(fromReport);
            // A report's backtest carries the max day loss the report applied; the user's own run has none here.
            if (fromReport) assertThat(b.get("reportMaxDayLoss").asDouble()).isEqualTo(6000.0);
            else assertThat(b.get("reportMaxDayLoss").isNull()).isTrue();
        }
        assertThat(call(get("/api/nifty-trades/backtest/" + reportBacktest), 200).get(0).get("backtestFromReport").asBoolean()).isTrue();
        assertThat(call(get("/api/nifty-trades/backtest/" + own.get("id").asText()), 200).get(0).get("backtestFromReport").asBoolean()).isFalse();

        // Someone else can't delete them; a report's backtest goes only with its report.
        callAs("mdl-other", delete("/api/backtests/" + own.get("id").asText()), 404);
        callAs("mdl-other", delete("/api/portfolios/" + p + "/reports/" + report.get("id").asText()), 404);
        call(delete("/api/backtests/" + reportBacktest), 409);

        call(delete("/api/backtests/" + own.get("id").asText()), 204);
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE id = ?", own.get("id").asLong())).isZero();
        assertThat(count("SELECT COUNT(*) FROM nifty_trade_log WHERE backtest_result_id = ?", own.get("id").asLong())).isZero();

        call(delete("/api/portfolios/" + p + "/reports/" + report.get("id").asText()), 204);
        assertThat(call(get("/api/portfolios/" + p + "/reports"), 200)).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM backtest_result WHERE id = ?", reportBacktest)).isZero();
        call(delete("/api/portfolios/" + p + "/reports/" + report.get("id").asText()), 404);
    }

    @Test
    void aBacktestRecordsTheGapSettingItRanWith() throws Exception {
        cannedBacktest();
        long ema = call(post("/api/strategies").content("""
                {"name":"Gap EMA","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"referenceMode":"EMA_CROSS",
                 "directions":"CE","fastEma":"9","slowEma":"21","gapFilter":"GAP_UP","gapPct":"0.3"}}"""), 201).get("id").asLong();
        JsonNode run = backtest(ema, "100000", "6000");
        assertThat(run.get("gapFilter").asText()).isEqualTo("GAP_UP");
        assertThat(run.get("gapPct").asDouble()).isEqualTo(0.3);
        assertThat(jdbc.queryForObject("SELECT gap_filter FROM backtest_result WHERE id = ?", String.class, run.get("id").asLong())).isEqualTo("GAP_UP");

        long opening = call(post("/api/strategies").content("""
                {"name":"Gap ORB","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE","gapFilter":"GAP_UP"}}"""), 201)
                .get("id").asLong();
        JsonNode orb = backtest(opening, "100000", "6000");
        assertThat(orb.get("gapFilter") == null || orb.get("gapFilter").isNull()).isTrue();   // only the EMA crossover records it
    }
}


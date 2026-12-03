package com.tradeanalysis.strategy.portfolio;

import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A report's or backtest's own max day loss is checked up front and never touches the account's limit. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.datasource.url=jdbc:h2:mem:report-mdl-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@DirtiesContext
class ReportMaxDayLossIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;

    private String call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        var res = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected)).andReturn().getResponse();
        return res.getContentAsString().isEmpty() && res.getErrorMessage() != null ? res.getErrorMessage() : res.getContentAsString();
    }

    private long id(String username) { return users.findByUsernameIgnoreCase(username).orElseThrow().getId(); }

    private long idIn(String body) { return Long.parseLong(body.replaceAll("(?s).*?\"id\"\\s*:\\s*(\\d+).*", "$1")); }

    @Test
    void outOfRangeIsRejectedAndTheAccountLimitStays() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\"}"), null, 200);
        call(post("/api/users").content("{\"username\":\"ravi\",\"password\":\"Pass1234\"}"), "admin", 201);
        call(put("/api/users/" + id("ravi") + "/plan").content("{\"plan\":\"GOLD\"}"), "admin", 200);
        jdbc.update("UPDATE app_user SET max_day_loss = 10000 WHERE id = ?", id("ravi"));
        long s = idIn(call(post("/api/strategies").content(
                "{\"name\":\"A\",\"type\":\"SMA_CROSSOVER\",\"parameters\":{\"fast\":\"10\",\"slow\":\"30\"}}"), "ravi", 201));
        long p = idIn(call(post("/api/portfolios").content("{\"name\":\"P\",\"strategyIds\":[" + s + "]}"), "ravi", 201));

        for (String bad : new String[]{"-1", "1000001"}) {
            String msg = call(post("/api/portfolios/" + p + "/reports?windows=30&capital=50000&maxDayLoss=" + bad), "ravi", 400);
            assertThat(msg).contains("maxDayLoss");
            call(post("/api/backtests?strategyId=" + s + "&symbol=NIFTY%2050&lookbackDays=30&maxDayLoss=" + bad), "ravi", 400);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portfolio_report WHERE portfolio_id = ?", Integer.class, p)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM backtest_result WHERE strategy_id = ?", Integer.class, s)).isZero();
        assertThat(jdbc.queryForObject("SELECT max_day_loss FROM app_user WHERE id = ?", Double.class, id("ravi"))).isEqualTo(10000.0);
    }
}

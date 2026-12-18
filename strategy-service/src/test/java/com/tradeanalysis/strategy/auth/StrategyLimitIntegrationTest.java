package com.tradeanalysis.strategy.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.TestPan;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An admin's per-user strategy limit: it replaces the plan's limit for that user only, is enforced when creating
 * strategies, is shown in the usage response, and clearing it restores the plan's limit.
 */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.datasource.url=jdbc:h2:mem:limit-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class StrategyLimitIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;

    private JsonNode call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        var res = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected)).andReturn().getResponse();
        String body = res.getContentAsString();
        if (body.isEmpty() && res.getErrorMessage() != null) return json.createObjectNode().put("message", res.getErrorMessage());
        return body.isEmpty() ? null : json.readTree(body);
    }

    private long id(String username) { return users.findByUsernameIgnoreCase(username).orElseThrow().getId(); }

    private long strategy(String name, int expected) throws Exception {
        JsonNode r = call(post("/api/strategies").content("""
                {"name":"%s","type":"NIFTY_OPENING_BREAKOUT","description":"d","parameters":{"directions":"CE"}}""".formatted(name)),
                "ravi", expected);
        return expected == 201 ? r.get("id").asLong() : -1;
    }

    @Test @Order(1)
    void setUp() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\"}"), null, 200);
        call(post("/api/auth/signup").content("{\"username\":\"ravi\",\"password\":\"Pass1234\",\"email\":\"ravi@example.com\","
                + "\"phone\":\"9876511111\"," + TestPan.fields("ravi") + "\"acceptTerms\":true,\"plan\":\"GOLD\"}"), null, 201);
        call(post("/api/users/" + id("ravi") + "/approve").content("{}"), "admin", 200);
    }

    @Test @Order(2)
    void overrideLowersTheLimitForThatUserAndIsEnforced() throws Exception {
        JsonNode set = call(put("/api/users/" + id("ravi") + "/strategy-limit").content("{\"limit\":2}"), "admin", 200);
        assertThat(set.get("strategyLimitOverride").asInt()).isEqualTo(2);
        // The user is told about the change by email (PO-4).
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM email_notification WHERE kind = 'STRATEGY_LIMIT_CHANGED'", Integer.class)).isEqualTo(1);

        strategy("limit one", 201);
        strategy("limit two", 201);
        JsonNode blocked = call(post("/api/strategies").content("""
                {"name":"limit three","type":"NIFTY_OPENING_BREAKOUT","parameters":{"directions":"CE"}}"""), "ravi", 403);
        assertThat(blocked.get("message").asText()).contains("2 strategies");

        assertThat(call(get("/api/users/me/usage"), "ravi", 200).get("maxStrategies").asInt()).isEqualTo(2);
    }

    @Test @Order(3)
    void nonAdminCannotSetTheLimitAndBadValuesAreRefused() throws Exception {
        call(put("/api/users/" + id("ravi") + "/strategy-limit").content("{\"limit\":50}"), "ravi", 403);
        call(put("/api/users/" + id("ravi") + "/strategy-limit").content("{\"limit\":0}"), "admin", 400);
        call(put("/api/users/" + id("ravi") + "/strategy-limit").content("{\"limit\":1001}"), "admin", 400);
    }

    @Test @Order(4)
    void clearingTheOverrideRestoresThePlanLimit() throws Exception {
        JsonNode cleared = call(put("/api/users/" + id("ravi") + "/strategy-limit").content("{\"limit\":null}"), "admin", 200);
        assertThat(cleared.get("strategyLimitOverride").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM email_notification WHERE kind = 'STRATEGY_LIMIT_CHANGED'", Integer.class)).isEqualTo(2);

        strategy("limit three", 201);   // GOLD allows 6 strategies, so the third is fine again
        assertThat(call(get("/api/users/me/usage"), "ravi", 200).get("maxStrategies").asInt()).isEqualTo(6);
    }
}

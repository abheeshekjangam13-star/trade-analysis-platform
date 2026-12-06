package com.tradeanalysis.strategy.user;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.auth.TokenService;
import org.junit.jupiter.api.*;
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

/** An admin sets plan prices and discounts; they apply at once (plan list, charged amount) and survive a reload. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.datasource.url=jdbc:h2:mem:plan-pricing-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class PlanPricingIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired PlanPricing pricing;
    @Autowired JdbcTemplate jdbc;

    private JsonNode call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        String body = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    private JsonNode plan(String name) throws Exception {
        for (JsonNode p : call(get("/api/auth/plans"), null, 200)) if (p.get("plan").asText().equals(name)) return p;
        throw new AssertionError(name);
    }

    @AfterAll
    static void backToTheDefaults() { Plan.clearPrices(); }   // other test classes in this JVM see the plan's defaults

    @Test @Order(1)
    void theMigrationsPricesApply() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\",\"email\":\"admin@test.local\"}"), null, 200);
        call(post("/api/users").content("{\"username\":\"ravi\",\"email\":\"ravi@example.com\",\"password\":\"TopSecret99\",\"roles\":[\"VIEWER\"]}"), "admin", 201);
        JsonNode list = call(get("/api/payments/plan-prices"), "admin", 200);
        assertThat(list).extracting(p -> p.get("plan").asText() + "=" + p.get("pricePerMonth").asInt() + "/" + p.get("listPricePerMonth").asInt())
                .containsExactly("GOLD=1999/1999", "PREMIUM=2999/2999", "PREMIUM_PLUS=4999/4999", "PREMIUM_PRO=8499/8499");
        assertThat(plan("GOLD").get("discountPercent").asInt()).isZero();
    }

    @Test @Order(2)
    void anAdminsDiscountAppliesAtOnce() throws Exception {
        JsonNode r = call(put("/api/payments/plan-prices/GOLD").content("{\"pricePerMonth\":1799,\"listPricePerMonth\":1999}"), "admin", 200);
        assertThat(r.get("discountPercent").asInt()).isEqualTo(10);
        assertThat(r.get("updatedBy").asText()).isEqualTo("admin");
        JsonNode gold = plan("GOLD");
        assertThat(gold.get("pricePerMonth").asInt()).isEqualTo(1799);
        assertThat(gold.get("listPricePerMonth").asInt()).isEqualTo(1999);
        assertThat(gold.get("discountPercent").asInt()).isEqualTo(10);
        assertThat(Plan.GOLD.pricePerMonth()).isEqualTo(1799);   // what Razorpay orders charge
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM compliance_audit WHERE action = 'PLAN_PRICE'", Integer.class)).isEqualTo(1);

        call(put("/api/payments/plan-prices/GOLD").content("{\"pricePerMonth\":2199}"), "admin", 200);   // no list price: no discount
        assertThat(plan("GOLD").get("discountPercent").asInt()).isZero();
        assertThat(plan("GOLD").get("listPricePerMonth").asInt()).isEqualTo(2199);
    }

    @Test @Order(3)
    void pricesSurviveAReload() {
        Plan.clearPrices();
        assertThat(Plan.GOLD.pricePerMonth()).isEqualTo(1999);    // the default in Plan
        pricing.load();
        assertThat(Plan.GOLD.pricePerMonth()).isEqualTo(2199);    // the admin's price from plan_price
    }

    @Test @Order(4)
    void onlyAdminsChangePricesAndOnlySensibleOnes() throws Exception {
        call(put("/api/payments/plan-prices/GOLD").content("{\"pricePerMonth\":1}"), "ravi", 403);
        call(get("/api/payments/plan-prices"), "ravi", 403);
        call(put("/api/payments/plan-prices/FREE").content("{\"pricePerMonth\":100}"), "admin", 400);
        call(put("/api/payments/plan-prices/GOLD").content("{\"pricePerMonth\":0}"), "admin", 400);
        call(put("/api/payments/plan-prices/GOLD").content("{\"pricePerMonth\":2000,\"listPricePerMonth\":1500}"), "admin", 400);
        assertThat(Plan.GOLD.pricePerMonth()).isEqualTo(2199);
    }
}

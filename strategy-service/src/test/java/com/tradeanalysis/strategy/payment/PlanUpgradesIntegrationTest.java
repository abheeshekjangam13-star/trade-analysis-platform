package com.tradeanalysis.strategy.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.TestPan;
import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.PlanSales;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sign-up offers Free and Gold only, while existing users can upgrade to Premium plans on My account. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false", "plans.on-sale=FREE,GOLD", "plans.upgradable=PREMIUM,PREMIUM_PLUS,PREMIUM_PRO",
        "razorpay.key-id=rzp_test_key", "razorpay.key-secret=test_secret", "razorpay.webhook-secret=hook_secret",
        "notifications.email.dispatch-ms=3600000",
        "spring.datasource.url=jdbc:h2:mem:plan-upgrades-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class PlanUpgradesIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean RazorpayApi razorpay;

    private static final AtomicInteger SEQ = new AtomicInteger();

    @BeforeEach
    void razorpayCreatesOrders() {
        when(razorpay.createOrder(anyLong(), eq("INR"), anyString(), anyMap()))
                .thenAnswer(inv -> new RazorpayApi.Order("order_" + SEQ.incrementAndGet(), inv.getArgument(0), "INR", "created"));
    }

    private JsonNode call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        var res = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected)).andReturn().getResponse();
        String body = res.getContentAsString();
        if (body.isEmpty() && res.getErrorMessage() != null) return json.createObjectNode().put("message", res.getErrorMessage());
        return body.isEmpty() ? null : json.readTree(body);
    }

    private long id(String u) { return users.findByUsernameIgnoreCase(u).orElseThrow().getId(); }

    private static String signup(String user, String phone, String plan) {
        return "{\"username\":\"" + user + "\",\"password\":\"Pass1234\",\"email\":\"" + user + "@example.com\",\"phone\":\"" + phone
                + "\"," + TestPan.fields(user) + "\"acceptTerms\":true,\"plan\":\"" + plan + "\"}";
    }

    @Test @Order(1)
    void theCatalogOpensPremiumForUpgradesOnly() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\"}"), null, 200);
        for (JsonNode p : call(get("/api/auth/plans"), null, 200)) {
            String plan = p.get("plan").asText();
            boolean open = plan.equals("FREE") || plan.equals("GOLD");
            assertThat(p.get("available").asBoolean()).as(plan).isEqualTo(open);
            assertThat(p.get("upgradable").asBoolean()).as(plan + " upgradable").isTrue();
        }
    }

    @Test @Order(2)
    void signUpStillOffersFreeAndGoldOnly() throws Exception {
        JsonNode no = call(post("/api/auth/signup").content(signup("newprem", "9876500011", "PREMIUM")), null, 400);
        assertThat(no.get("message").asText()).isEqualTo(PlanSales.COMING_SHORTLY);
        call(post("/api/auth/signup").content(signup("oldgold", "9876500012", "FREE")), null, 201);
    }

    @Test @Order(3)
    void existingUsersCanUpgradeToPremium() throws Exception {
        call(post("/api/users/" + id("oldgold") + "/approve").content("{\"plan\":\"FREE\"}"), "admin", 200);
        call(post("/api/payments/orders").content("{\"plan\":\"PREMIUM\"}"), "oldgold", 201);
        call(post("/api/payments/orders").content("{\"plan\":\"PREMIUM_PRO\"}"), "oldgold", 201);
    }

    @Test @Order(4)
    void aFreeSignUpWithoutPanOrPhoneAddsThemBeforeUpgrading() throws Exception {
        call(post("/api/auth/signup").content("{\"username\":\"quickfree\",\"password\":\"Pass1234\",\"email\":\"qf@example.com\",\"acceptTerms\":true,\"plan\":\"FREE\"}"), null, 201);
        call(post("/api/users/" + id("quickfree") + "/approve").content("{\"plan\":\"FREE\"}"), "admin", 200);
        JsonNode no = call(post("/api/payments/orders").content("{\"plan\":\"GOLD\"}"), "quickfree", 400);
        assertThat(no.get("message").asText()).isEqualTo(PaymentService.NEEDS_DETAILS);
        call(put("/api/users/me/kyc").content("{\"pan\":\"" + TestPan.of("quickfree") + "\",\"nameOnPan\":\"Quick Free\",\"phone\":\"9876500013\"}"), "quickfree", 200);
        call(post("/api/payments/orders").content("{\"plan\":\"GOLD\"}"), "quickfree", 201);
    }
}

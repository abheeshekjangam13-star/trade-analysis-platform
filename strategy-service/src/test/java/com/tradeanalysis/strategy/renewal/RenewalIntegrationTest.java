package com.tradeanalysis.strategy.renewal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.notify.EmailNotification;
import com.tradeanalysis.strategy.notify.EmailNotificationRepository;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.Plan;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Admin Renewals page: plans ending, upkeep items (stored and generated), money, reminders and the daily alerts. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false", "spring.mail.host=",
        "notifications.email.dispatch-ms=3600000", "notifications.app-url=https://app.test",
        "egress.health.initial-delay-ms=3600000",
        "spring.datasource.url=jdbc:h2:mem:renewal-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class RenewalIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired EmailNotificationRepository emails;
    @Autowired JdbcTemplate jdbc;
    @Autowired RenewalService renewals;

    private JsonNode call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        String body = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    private long id(String username) { return users.findByUsernameIgnoreCase(username).orElseThrow().getId(); }

    private static JsonNode find(JsonNode list, String field, String value) {
        return StreamSupport.stream(list.spliterator(), false).filter(n -> value.equals(n.path(field).asText())).findFirst().orElse(null);
    }

    private long emailsOf(String username, EmailNotification.Kind kind) {
        return emails.findByUserIdOrderByCreatedAtDesc(id(username), PageRequest.of(0, 50)).stream().filter(e -> e.getKind() == kind).count();
    }

    @Test @Order(1)
    void adminSeesPlansEndingAndTheUpkeepCards() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\",\"email\":\"admin@test.local\"}"), null, 200);
        for (String n : new String[]{"usha", "gold"})
            call(post("/api/users").content("{\"username\":\"" + n + "\",\"email\":\"" + n + "@example.com\",\"password\":\"TopSecret99\",\"roles\":[\"VIEWER\"]}"), "admin", 201);
        AppUser usha = users.findByUsernameIgnoreCase("usha").orElseThrow();
        usha.setPlan(Plan.PREMIUM, Instant.now().plus(10, ChronoUnit.DAYS));
        usha.setLiveAccess(true);
        users.save(usha);
        AppUser gold = users.findByUsernameIgnoreCase("gold").orElseThrow();
        gold.setPlan(Plan.GOLD, Instant.now().plus(60, ChronoUnit.DAYS));
        users.save(gold);
        jdbc.update("INSERT INTO payment_order (user_id, plan, days, amount_paise, currency, razorpay_order_id, status, created_at, paid_at) "
                + "VALUES (?, 'PREMIUM', 30, 249900, 'INR', 'order_r1', 'PAID', ?, ?)", usha.getId(), Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));

        JsonNode r = call(get("/api/renewals"), "admin", 200);
        JsonNode plans = r.get("plans");
        assertThat(plans).hasSize(2);
        assertThat(plans.get(0).get("username").asText()).isEqualTo("usha");          // soonest first
        assertThat(plans.get(0).get("pricePaise").asLong()).isEqualTo(299900);   // the plan's price now
        assertThat(plans.get(0).get("live").asBoolean()).isFalse();                       // live access but no LIVE strategy
        assertThat(r.get("expectedPaise").asLong()).isEqualTo(299900);                    // only plans ending within 30 days
        assertThat(r.at("/money/earnedThisMonthPaise").asLong()).isEqualTo(249900);
        assertThat(r.at("/money/months")).hasSize(6);

        JsonNode upkeep = r.get("upkeep");
        JsonNode cloud = find(upkeep, "name", "Google Cloud billing");
        assertThat(cloud.get("id").isNull()).isFalse();
        assertThat(cloud.get("status").asText()).isEqualTo("Add cost");
        JsonNode kite = find(upkeep, "key", "kite-user-" + usha.getId());
        assertThat(kite.get("needsDate").asBoolean()).isTrue();
        assertThat(kite.get("id").isNull()).isTrue();
        assertThat(kite.get("costPeriod").asText()).isEqualTo("MONTH");      // Kite Connect is billed monthly
        assertThat(kite.get("repeat").asText()).isEqualTo("MONTHLY");
        assertThat(find(upkeep, "key", "trading-ips").get("status").asText()).isEqualTo("All up");
    }

    @Test @Order(2)
    void onlyAdminsSeeIt() throws Exception {
        call(get("/api/renewals"), "usha", 403);
        call(post("/api/renewals/items").content("{\"name\":\"x\"}"), "usha", 403);
    }

    @Test @Order(3)
    void itemsAreAddedChangedRenewedAndRemoved() throws Exception {
        long cloud = jdbc.queryForObject("SELECT id FROM app_renewal WHERE kind = 'CLOUD'", Long.class);
        call(put("/api/renewals/items/" + cloud).content("{\"kind\":\"CLOUD\",\"name\":\"Google Cloud billing\",\"repeat\":\"MONTHLY\",\"costPaise\":600000,\"costPeriod\":\"MONTH\"}"), "admin", 200);
        LocalDate due = LocalDate.now(RenewalService.IST).plusDays(40);
        JsonNode created = call(post("/api/renewals/items").content("{\"kind\":\"KITE_APP\",\"name\":\"Kite Connect app: usha\",\"userId\":" + id("usha")
                + ",\"dueDate\":\"" + due + "\",\"repeat\":\"YEARLY\",\"costPaise\":240000,\"costPeriod\":\"YEAR\"}"), "admin", 201);
        long kite = created.get("id").asLong();

        JsonNode r = call(get("/api/renewals"), "admin", 200);
        assertThat(r.at("/money/costsThisMonthPaise").asLong()).isEqualTo(600000 + 20000);   // a yearly cost counts 1/12 a month
        assertThat(find(r.get("upkeep"), "key", "kite-user-" + id("usha"))).isNull();         // replaced by the stored card
        assertThat(find(r.get("upkeep"), "key", "item-" + kite).get("daysLeft").asLong()).isEqualTo(40);

        JsonNode next = call(post("/api/renewals/items/" + kite + "/renewed"), "admin", 200);
        assertThat(next.get("dueDate").asText()).isEqualTo(due.plusYears(1).toString());

        call(post("/api/renewals/items").content("{\"name\":\"\"}"), "admin", 400);
        call(post("/api/renewals/items").content("{\"name\":\"x\",\"repeat\":\"WEEKLY\"}"), "admin", 400);
        long other = call(post("/api/renewals/items").content("{\"name\":\"Old thing\"}"), "admin", 201).get("id").asLong();
        call(delete("/api/renewals/items/" + other), "admin", 204);
        call(delete("/api/renewals/items/" + other), "admin", 404);
    }

    @Test @Order(4)
    void adminsAreAlertedOncePerStep() throws Exception {
        call(post("/api/renewals/items").content("{\"kind\":\"DOMAIN\",\"name\":\"example.org\",\"dueDate\":\""
                + LocalDate.now(RenewalService.IST).plusDays(5) + "\",\"repeat\":\"YEARLY\"}"), "admin", 201);
        long before = emailsOf("admin", EmailNotification.Kind.RENEWAL_DUE);
        assertThat(renewals.sendAlerts()).isEqualTo(1);      // due in 5 days → the 7-day step; the Kite app (a year off) isn't due
        assertThat(emailsOf("admin", EmailNotification.Kind.RENEWAL_DUE)).isEqualTo(before + 1);
        assertThat(renewals.sendAlerts()).isZero();           // never twice for the same step
    }

    @Test @Order(5)
    void remindEmailsTheUser() throws Exception {
        call(post("/api/renewals/users/" + id("usha") + "/remind"), "admin", 200);
        assertThat(emailsOf("usha", EmailNotification.Kind.PLAN_EXPIRING)).isEqualTo(1);
        call(post("/api/renewals/users/" + id("admin") + "/remind"), "admin", 400);   // no paid plan with an end date
    }
}

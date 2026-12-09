package com.tradeanalysis.strategy.trading;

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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Admin emails picked users that live trading is open: plan box, setup steps, their own trading IP, the new address. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false", "spring.mail.host=",
        "notifications.email.dispatch-ms=3600000", "notifications.app-url=https://app.test",
        "egress.groups=nagu=10.0.0.9:8888@34.180.21.47", "egress.default-public-ip=34.93.182.13",
        "egress.health.initial-delay-ms=3600000",
        "spring.datasource.url=jdbc:h2:mem:live-announce-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class LiveTradingAnnouncementIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired EmailNotificationRepository emails;

    private JsonNode call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        String body = mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    private long id(String username) { return users.findByUsernameIgnoreCase(username).orElseThrow().getId(); }

    private EmailNotification announcementFor(String username) {
        return emails.findByUserIdOrderByCreatedAtDesc(id(username), PageRequest.of(0, 50)).stream()
                .filter(e -> e.getKind() == EmailNotification.Kind.LIVE_TRADING_OPEN).findFirst().orElseThrow();
    }

    private void set(String username, Plan plan, String group) {
        AppUser u = users.findByUsernameIgnoreCase(username).orElseThrow();
        u.setPlan(plan, Instant.now().plus(30, ChronoUnit.DAYS));
        u.setEgressGroup(group);
        users.save(u);
    }

    @Test @Order(1)
    void adminSendsTheEmailWithEachUsersPlanAndTradingIp() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\",\"email\":\"admin@test.local\"}"), null, 200);
        for (String n : new String[]{"nagu", "prem", "nomail"})
            call(post("/api/users").content("{\"username\":\"" + n + "\"" + (n.equals("nomail") ? "" : ",\"email\":\"" + n + "@example.com\"")
                    + ",\"password\":\"TopSecret99\",\"roles\":[\"VIEWER\"]}"), "admin", 201);
        set("nagu", Plan.GOLD, "nagu");
        set("prem", Plan.PREMIUM, null);

        JsonNode r = call(post("/api/trading/live-announcement").content("{\"userIds\":[" + id("nagu") + "," + id("prem") + ","
                + id("nomail") + "],\"note\":\"Thank you for waiting\"}"), "admin", 200);
        assertThat(r.get("sent")).extracting(JsonNode::asText).containsExactly("nagu", "prem");
        assertThat(r.get("skipped").get(0).asText()).contains("nomail", "no email");

        EmailNotification nagu = announcementFor("nagu");
        assertThat(nagu.getSubject()).isEqualTo("Live trading is now open for your SysGrow account");
        assertThat(nagu.getBody()).contains("we're sorry for keeping live trading on hold for so long",
                "Your current plan, GOLD, doesn't include live trading", "upgrade to PREMIUM (₹2999/month) or higher on our current site, https://sysgrow.in",
                "log in at https://sysgrow.in, open My account → Subscription, choose PREMIUM or higher and pay",
                "Your upgraded plan becomes available at our new address, https://sysgrowapp.com, within 1–2 hours",
                "please use it only to upgrade your plan",
                "Your dedicated trading IP is 34.180.21.47", "https://sysgrowapp.com/kite/callback",
                "The old address (sysgrow.in) still works for now (please use it only to upgrade your plan) but will be retired", "Your account, strategies, backtests, trades and settings are all safe",
                "New sign-ups stay on paper trading", "Email us at support@sysgrowapp.com", "Thank you for waiting",
                "https://sysgrowapp.com/account");
        assertThat(nagu.getBody()).doesNotContain("https://app.test");

        EmailNotification prem = announcementFor("prem");
        assertThat(prem.getBody()).contains("Your current plan, PREMIUM, includes live trading", "up to 8 strategies trading live",
                "To get your dedicated trading IP, email support@sysgrowapp.com");
        assertThat(prem.getBody()).contains("Log in at our new address, https://sysgrowapp.com");
        assertThat(prem.getBody()).doesNotContain("Upgrade your plan on our current site", "34.93.182.13");
    }

    @Test @Order(2)
    void onlyAdminsSendIt() throws Exception {
        call(post("/api/trading/live-announcement").content("{\"userIds\":[" + id("prem") + "]}"), "prem", 403);
        call(post("/api/trading/live-announcement").content("{\"userIds\":[]}"), "admin", 400);
    }

    @Test @Order(3)
    void theUpgradeEmailGoesToUsersBelowPremiumOnly() throws Exception {
        JsonNode r = call(post("/api/trading/live-announcement").content("{\"userIds\":[" + id("nagu") + "," + id("prem")
                + "],\"template\":\"UPGRADE\"}"), "admin", 200);
        assertThat(r.get("sent")).extracting(JsonNode::asText).containsExactly("nagu");
        assertThat(r.get("skipped").get(0).asText()).contains("prem", "already on PREMIUM");

        EmailNotification e = emails.findByUserIdOrderByCreatedAtDesc(id("nagu"), PageRequest.of(0, 50)).stream()
                .filter(x -> x.getKind() == EmailNotification.Kind.PREMIUM_UPGRADE_OPEN).findFirst().orElseThrow();
        assertThat(e.getSubject()).isEqualTo("Premium is open: upgrade now to start live trading");
        assertThat(e.getBody()).contains("we're sorry for keeping live trading on hold for so long",
                "Your current plan: GOLD", "Live trading comes with PREMIUM (₹2999/month)", "PREMIUM_PLUS (₹4999/month)",
                "Log in at https://sysgrow.in", "Open My account → Subscription, choose PREMIUM, PREMIUM_PLUS or PREMIUM_PRO, and pay",
                "Within 1–2 hours of your payment, we'll email you the new SysGrow address for live trading",
                "Please upgrade only at sysgrow.in", "New sign-ups stay on hold", "Email us at support@sysgrowapp.com",
                "Upgrade now: https://sysgrow.in/account");
        assertThat(e.getBody()).doesNotContain("https://sysgrowapp.com");
    }

    @Test @Order(5)
    void myTradingIpShowsOnlyADedicatedIp() throws Exception {
        // nagu has a group of their own: their IP, nothing pending.
        JsonNode nagu = call(get("/api/trading/my-ip"), "nagu", 200);
        assertThat(nagu.get("publicIp").asText()).isEqualTo("34.180.21.47");
        assertThat(nagu.get("pending").asBoolean()).isFalse();

        // prem is new (no group = the default group, this server's IP): no IP shown, pending.
        JsonNode prem = call(get("/api/trading/my-ip"), "prem", 200);
        assertThat(prem.get("group").asText()).isEqualTo("default");
        assertThat(prem.get("publicIp").isNull()).isTrue();
        assertThat(prem.get("pending").asBoolean()).isTrue();
        assertThat(prem.toString()).doesNotContain("34.93.182.13");

        // Put in "default" by name, or in a group this server doesn't have: still pending, no IP.
        for (String group : new String[]{"default", "ghost"}) {
            set("prem", Plan.PREMIUM, group);
            JsonNode r = call(get("/api/trading/my-ip"), "prem", 200);
            assertThat(r.get("publicIp").isNull()).isTrue();
            assertThat(r.get("pending").asBoolean()).isTrue();
        }
        // On the live-access allowlist in the default group (Usha on sysgrow.in): the server's IP is their family's.
        set("prem", Plan.PREMIUM, null);
        AppUser p = users.findByUsernameIgnoreCase("prem").orElseThrow();
        p.setLiveAccess(true);
        users.save(p);
        JsonNode allowed = call(get("/api/trading/my-ip"), "prem", 200);
        assertThat(allowed.get("publicIp").asText()).isEqualTo("34.93.182.13");
        assertThat(allowed.get("pending").asBoolean()).isFalse();
        p.setLiveAccess(false);
        users.save(p);
    }

    @Test @Order(4)
    void theWeveMovedEmailGoesToEveryPickedUserWithTheNewAddress() throws Exception {
        JsonNode r = call(post("/api/trading/live-announcement").content("{\"userIds\":[" + id("nagu") + "," + id("prem")
                + "],\"template\":\"SITE_MOVED\"}"), "admin", 200);
        assertThat(r.get("sent")).extracting(JsonNode::asText).containsExactly("nagu", "prem");

        EmailNotification e = emails.findByUserIdOrderByCreatedAtDesc(id("prem"), PageRequest.of(0, 50)).stream()
                .filter(x -> x.getKind() == EmailNotification.Kind.SITE_MOVED).findFirst().orElseThrow();
        assertThat(e.getSubject()).isEqualTo("SysGrow has moved: please use our new address from today");
        assertThat(e.getBody()).contains("we're retiring our old site, https://sysgrow.in",
                "Our new address: https://sysgrowapp.com", "Your account, plan, strategies, backtests, trades and settings are all there",
                "The old site is retired from today", "Email us at support@sysgrowapp.com and we'll help you as a priority",
                "SysGrow is growing rapidly: our community has now reached about 2,000 traders", "Open SysGrow: https://sysgrowapp.com");
    }
}

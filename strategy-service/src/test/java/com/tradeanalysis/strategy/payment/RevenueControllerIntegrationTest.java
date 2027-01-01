package com.tradeanalysis.strategy.payment;

import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.mail.host=smtp.test", "notifications.email.from=alerts@test.local",
        "notifications.email.dispatch-ms=3600000", "notifications.app-url=https://app.test",
        "spring.datasource.url=jdbc:h2:mem:revenue-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RevenueControllerIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired PaymentOrderRepository orders;
    @Autowired JdbcTemplate jdbc;

    @Test
    void adminSeesNetRevenueAndPayingUsersAndOthersDoNot() throws Exception {
        mvc.perform(post("/api/auth/setup").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"Secret123\",\"email\":\"admin@test.local\"}")).andExpect(status().is(200));
        long admin = users.findByUsernameIgnoreCase("admin").orElseThrow().getId();
        String token = tokens.issue(users.findByUsernameIgnoreCase("admin").orElseThrow()).token();

        // two paid orders (a plan and credits) and one failed order that must not count
        PaymentOrder plan = new PaymentOrder(admin, null, 30, 199_900, "INR", "rz_plan");
        plan.paid("pay_1", Instant.now(), Instant.now().plusSeconds(86400));
        orders.save(plan);
        PaymentOrder credits = PaymentOrder.credits(admin, 10_000, "INR", "rz_credits");
        credits.paid("pay_2", Instant.now(), null);
        orders.save(credits);
        orders.save(new PaymentOrder(admin, null, 30, 50_000, "INR", "rz_failed"));
        // a rejected live order returned its ₹100 of credits: a REFUND row is positive (LiveOrderBilling.refund writes -charge)
        jdbc.update("INSERT INTO live_order_charge (user_id, trade_order_id, source, orders, amount_paise, note, created_at) "
                + "VALUES (?, NULL, 'REFUND', 0, 10000, 'rejected', CURRENT_TIMESTAMP)", admin);

        mvc.perform(get("/api/admin/revenue").header("Authorization", "Bearer " + token))
                .andExpect(status().is(200))
                .andExpect(jsonPath("$.netRupees").value(1999.0))            // (1,999 + 100) − 100 returned
                .andExpect(jsonPath("$.planRupees").value(1999.0))
                .andExpect(jsonPath("$.creditRupees").value(100.0))
                .andExpect(jsonPath("$.creditsReturnedRupees").value(100.0))
                .andExpect(jsonPath("$.payingUsers").value(1));
        mvc.perform(get("/api/admin/revenue")).andExpect(status().is(401));   // no token: refused
        // an ordinary user with a valid token is refused too
        AppUser trader = new AppUser("trader9", "trader9@test.local", "Trader Nine");
        users.save(trader);
        String traderToken = tokens.issue(users.findByUsernameIgnoreCase("trader9").orElseThrow()).token();
        mvc.perform(get("/api/admin/revenue").header("Authorization", "Bearer " + traderToken)).andExpect(status().is(403));
    }
}

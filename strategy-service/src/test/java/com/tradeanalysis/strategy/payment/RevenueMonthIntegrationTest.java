package com.tradeanalysis.strategy.payment;

import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.mail.host=smtp.test", "notifications.email.from=alerts@test.local",
        "notifications.email.dispatch-ms=3600000", "notifications.app-url=https://app.test",
        "spring.datasource.url=jdbc:h2:mem:revenue-month-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RevenueMonthIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired PaymentOrderRepository orders;
    @Autowired JdbcTemplate jdbc;

    @Test
    void thisMonthCountsOnlyWhatHappenedFromTheFirstOfTheIstMonth() throws Exception {
        mvc.perform(post("/api/auth/setup").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"Secret123\",\"email\":\"admin@test.local\"}")).andExpect(status().is(200));
        long admin = users.findByUsernameIgnoreCase("admin").orElseThrow().getId();
        String token = tokens.issue(users.findByUsernameIgnoreCase("admin").orElseThrow()).token();
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        Instant monthStart = LocalDate.now(ist).withDayOfMonth(1).atStartOfDay(ist).toInstant();
        // paid the second before the month began: counts all time, not this month
        PaymentOrder before = new PaymentOrder(admin, null, 30, 100_000, "INR", "rz_before");
        before.paid("pay_b", monthStart.minusSeconds(1), null);
        orders.save(before);
        // paid exactly at the month's start: counts this month
        PaymentOrder atStart = new PaymentOrder(admin, null, 30, 50_000, "INR", "rz_start");
        atStart.paid("pay_s", monthStart, null);
        orders.save(atStart);
        // a refund from last month: reduces all time, not this month
        jdbc.update("INSERT INTO live_order_charge (user_id, trade_order_id, source, orders, amount_paise, note, created_at) "
                + "VALUES (?, NULL, 'REFUND', 0, 20000, 'old', ?)", admin, Timestamp.from(monthStart.minusSeconds(60)));
        mvc.perform(get("/api/admin/revenue").header("Authorization", "Bearer " + token))
                .andExpect(status().is(200))
                .andExpect(jsonPath("$.netRupees").value(1300.0))           // (1,000 + 500) − 200
                .andExpect(jsonPath("$.thisMonthNetRupees").value(500.0));  // only the order paid from the month's first second
    }
}

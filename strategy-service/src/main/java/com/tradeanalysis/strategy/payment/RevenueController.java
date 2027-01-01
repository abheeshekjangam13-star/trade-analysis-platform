package com.tradeanalysis.strategy.payment;

import com.tradeanalysis.strategy.user.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/revenue")
@Tag(name = "Admin revenue", description = "ADMIN: what the platform has earned")
public class RevenueController {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final PaymentOrderRepository orders;
    private final UserService users;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RevenueController(PaymentOrderRepository orders, UserService users, JdbcTemplate jdbc, Clock clock) {
        this.orders = orders; this.users = users; this.jdbc = jdbc; this.clock = clock;
    }

    /**
     * Rupees from paid orders (all-time and this month, IST), less the credits returned for rejected live orders (the
     * REFUND rows, which are positive in live_order_charge (the credits given back)). No cash refunds are recorded in the app.
     */
    @GetMapping
    @Operation(summary = "ADMIN: platform revenue in rupees (paid orders less credits returned), and how many users have paid")
    public Map<String, Object> revenue() {
        users.requireAdmin();
        Instant monthStart = LocalDate.now(clock.withZone(IST)).withDayOfMonth(1).atStartOfDay(IST).toInstant();
        List<PaymentOrder> paid = orders.findAll().stream().filter(p -> p.getStatus() == PaymentOrder.Status.PAID).toList();
        long gross = paise(paid.stream());
        long planGross = paise(paid.stream().filter(p -> p.getKind() == PaymentOrder.Kind.PLAN));
        long creditGross = paise(paid.stream().filter(p -> p.getKind() == PaymentOrder.Kind.CREDITS));
        long monthGross = paise(paid.stream().filter(p -> p.getPaidAt() != null && !p.getPaidAt().isBefore(monthStart)));
        long returned = jdbc.queryForObject("SELECT COALESCE(SUM(amount_paise), 0) FROM live_order_charge WHERE source = 'REFUND'", Long.class);
        long monthReturned = jdbc.queryForObject("SELECT COALESCE(SUM(amount_paise), 0) FROM live_order_charge WHERE source = 'REFUND' AND created_at >= ?",
                Long.class, java.sql.Timestamp.from(monthStart));
        long payingUsers = paid.stream().map(PaymentOrder::getUserId).distinct().count();
        return Map.of(
                "netRupees", rupees(gross - returned),
                "thisMonthNetRupees", rupees(monthGross - monthReturned),
                "planRupees", rupees(planGross),
                "creditRupees", rupees(creditGross),
                "creditsReturnedRupees", rupees(returned),
                "payingUsers", payingUsers);
    }

    private static long paise(java.util.stream.Stream<PaymentOrder> s) {
        return s.mapToLong(PaymentOrder::getAmountPaise).sum();
    }

    private static double rupees(long paise) {
        return paise / 100.0;
    }
}

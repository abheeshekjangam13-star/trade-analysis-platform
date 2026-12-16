package com.tradeanalysis.strategy.user;

import com.tradeanalysis.strategy.compliance.ComplianceAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Plan prices an admin sets on the Users page (table plan_price). Saving one applies at once everywhere a price is used
 * (Razorpay orders, the plan list, emails, upgrade hints): no restart and no code change. A list price above the price
 * shows a discount; equal means none. Free stays ₹0.
 */
@Service
public class PlanPricing {

    private static final Logger log = LoggerFactory.getLogger(PlanPricing.class);
    static final int MAX_PRICE = 1_000_000;

    public record Price(Plan plan, String label, int pricePerMonth, int listPricePerMonth, int discountPercent,
                        Instant updatedAt, String updatedBy) {}

    private final JdbcTemplate jdbc;
    private final ComplianceAudit audit;
    private final AppUserRepository users;

    public PlanPricing(JdbcTemplate jdbc, ComplianceAudit audit, AppUserRepository users) {
        this.jdbc = jdbc; this.audit = audit; this.users = users;
    }

    /** Loads the admin's prices once the database is migrated. */
    @EventListener(ApplicationReadyEvent.class)
    public void load() {
        jdbc.query("SELECT plan, price_per_month, list_price_per_month FROM plan_price", rs -> {
            try {
                Plan.setPrice(Plan.valueOf(rs.getString(1)), rs.getInt(2), rs.getInt(3));
            } catch (IllegalArgumentException e) {
                log.warn("PLAN_PRICE unknown plan {} in plan_price: ignored", rs.getString(1));
            }
        });
        log.info("PLAN_PRICE loaded {}", Arrays.stream(Plan.values()).filter(p -> p != Plan.FREE)
                .map(p -> p + "=" + p.pricePerMonth()).toList());
    }

    /** Every paid plan's price now, with who last changed it. */
    public List<Price> list() {
        Map<String, Object[]> meta = new HashMap<>();
        jdbc.query("SELECT plan, updated_at, updated_by FROM plan_price",
                rs -> { meta.put(rs.getString(1), new Object[]{rs.getTimestamp(2), rs.getString(3)}); });
        return Arrays.stream(Plan.values()).filter(p -> p != Plan.FREE).map(p -> {
            Object[] m = meta.get(p.name());
            return new Price(p, p.label(), p.pricePerMonth(), p.listPricePerMonth(), p.discountPercent(),
                    m == null || m[0] == null ? null : ((Timestamp) m[0]).toInstant(), m == null ? null : (String) m[1]);
        }).toList();
    }

    /** ADMIN: sets a plan's price (and list price, for a discount; null = no discount). Applies at once. */
    @Transactional
    public Price update(Plan plan, Integer price, Integer listPrice) {
        if (!CurrentUser.admin()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an ADMIN can change plan prices");
        if (plan == null || plan == Plan.FREE) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick a paid plan: Free is always ₹0");
        if (price == null || price < 1 || price > MAX_PRICE)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a price from ₹1 to ₹" + MAX_PRICE);
        int list = listPrice == null ? price : listPrice;
        if (list < price || list > MAX_PRICE)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The price before discount must be at least the price (leave it empty for no discount)");
        String by = CurrentUser.id().flatMap(users::findById).map(AppUser::getUsername).orElse("admin");
        Instant now = Instant.now();
        int updated = jdbc.update("UPDATE plan_price SET price_per_month = ?, list_price_per_month = ?, updated_at = ?, updated_by = ? WHERE plan = ?",
                price, list, Timestamp.from(now), by, plan.name());
        if (updated == 0)
            jdbc.update("INSERT INTO plan_price (plan, price_per_month, list_price_per_month, updated_at, updated_by) VALUES (?, ?, ?, ?, ?)",
                    plan.name(), price, list, Timestamp.from(now), by);
        int oldPrice = plan.pricePerMonth(), oldList = plan.listPricePerMonth();
        Plan.setPrice(plan, price, list);
        String change = plan + " ₹" + oldPrice + (oldList > oldPrice ? " (list ₹" + oldList + ")" : "") + " → ₹" + price
                + (list > price ? " (list ₹" + list + ", " + plan.discountPercent() + "% off)" : "");
        audit.record("PLAN_PRICE", change + " by " + by);
        log.info("PLAN_PRICE {} by {}", change, by);
        return new Price(plan, plan.label(), price, list, plan.discountPercent(), now, by);
    }
}

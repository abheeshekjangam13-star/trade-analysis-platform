package com.tradeanalysis.strategy.renewal;

import com.tradeanalysis.strategy.compliance.ComplianceAudit;
import com.tradeanalysis.strategy.notify.EmailService;
import com.tradeanalysis.strategy.trading.TradingException;
import com.tradeanalysis.strategy.trading.TradingService;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

@RestController
@RequestMapping("/api/renewals")
@Tag(name = "Renewals", description = "ADMIN: earnings against running costs, users' plans ending, and what the application needs renewed")
public class RenewalController {

    private final RenewalService renewals;
    private final TradingService trading;
    private final AppUserRepository users;
    private final EmailService email;
    private final ComplianceAudit audit;

    public RenewalController(RenewalService renewals, TradingService trading, AppUserRepository users, EmailService email,
                             ComplianceAudit audit) {
        this.renewals = renewals; this.trading = trading; this.users = users; this.email = email; this.audit = audit;
    }

    @GetMapping
    @Operation(summary = "Money in and out, users' plans ending, and the upkeep items with their due dates (ADMIN)")
    public RenewalService.Overview overview() {
        trading.requireAdmin("see renewals");
        return renewals.overview();
    }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add an upkeep item: kind KITE_APP/CLOUD/DOMAIN/OTHER, due date, repeat, cost (ADMIN)")
    public Map<String, Long> create(@RequestBody RenewalService.ItemRequest r) {
        trading.requireAdmin("add renewal items");
        long id = renewals.create(r);
        audit.record("RENEWAL_ITEM_ADDED", "item " + id + " " + r.name());
        return Map.of("id", id);
    }

    @PutMapping("/items/{id}")
    @Operation(summary = "Change an upkeep item (every field is replaced) (ADMIN)")
    public void update(@PathVariable long id, @RequestBody RenewalService.ItemRequest r) {
        trading.requireAdmin("change renewal items");
        renewals.update(id, r);
        audit.record("RENEWAL_ITEM_CHANGED", "item " + id + " due " + (r == null ? null : r.dueDate()));
    }

    @PostMapping("/items/{id}/renewed")
    @Operation(summary = "Mark a monthly or yearly item renewed: its due date moves on one period (ADMIN)")
    public Map<String, LocalDate> renewed(@PathVariable long id) {
        trading.requireAdmin("mark renewals done");
        LocalDate next = renewals.renewed(id);
        audit.record("RENEWAL_ITEM_RENEWED", "item " + id + " next due " + next);
        return Map.of("dueDate", next);
    }

    @DeleteMapping("/items/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove an upkeep item (ADMIN)")
    public void delete(@PathVariable long id) {
        trading.requireAdmin("remove renewal items");
        renewals.delete(id);
        audit.record("RENEWAL_ITEM_REMOVED", "item " + id);
    }

    @PostMapping("/users/{userId}/remind")
    @Operation(summary = "Email a user that their paid plan ends soon (or has ended) (ADMIN)")
    public Map<String, Boolean> remind(@PathVariable Long userId) {
        trading.requireAdmin("remind users about renewals");
        AppUser u = users.findById(userId).orElseThrow(() -> new TradingException(HttpStatus.NOT_FOUND, "No user " + userId));
        boolean sent = email.remindPlan(u, Instant.now());
        if (!sent) throw new TradingException(u.getEmail() == null || u.getEmail().isBlank()
                ? u.getUsername() + " has no email address" : u.getUsername() + " has no paid plan with an end date");
        audit.record(userId, "RENEWAL_REMINDER_SENT", "plan " + u.getPlan() + " ends " + u.getPlanExpiresAt());
        return Map.of("sent", true);
    }
}

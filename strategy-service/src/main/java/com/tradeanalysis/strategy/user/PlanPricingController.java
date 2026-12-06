package com.tradeanalysis.strategy.user;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** ADMIN: plan prices and discounts, applied at once (see {@link PlanPricing}). */
@RestController
@Tag(name = "Plan prices", description = "ADMIN: set plan prices and discounts without a restart")
public class PlanPricingController {

    public record PriceRequest(Integer pricePerMonth, Integer listPricePerMonth) {}

    private final PlanPricing pricing;

    public PlanPricingController(PlanPricing pricing) { this.pricing = pricing; }

    @GetMapping("/api/payments/plan-prices")
    @Operation(summary = "ADMIN: every paid plan's price, list price (before discount) and who last changed it")
    public List<PlanPricing.Price> list() {
        if (!CurrentUser.admin()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an ADMIN can see plan prices here");
        return pricing.list();
    }

    @PutMapping("/api/payments/plan-prices/{plan}")
    @Operation(summary = "ADMIN: set a plan's price; listPricePerMonth above it shows a discount (empty = no discount). Applies at once")
    public PlanPricing.Price update(@PathVariable Plan plan, @RequestBody PriceRequest r) {
        return pricing.update(plan, r.pricePerMonth(), r.listPricePerMonth());
    }
}

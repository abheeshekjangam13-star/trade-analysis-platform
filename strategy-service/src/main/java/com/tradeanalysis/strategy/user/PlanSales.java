package com.tradeanalysis.strategy.user;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which plans users can pick themselves at sign-up or buy online ({@code plans.on-sale}, default FREE,GOLD). The others
 * show as "coming shortly"; an admin can still give any plan, and a user already on a plan can renew it.
 * {@code plans.upgradable} (default: the same as on-sale) lets existing users upgrade on My account to plans that new
 * sign-ups can't pick yet.
 */
@Component
public class PlanSales {

    public static final String COMING_SHORTLY = "Premium coming shortly. You can choose Free or Gold for now.";

    private final Set<Plan> onSale;
    private final Set<Plan> upgradable;

    public PlanSales(@Value("${plans.on-sale:FREE,GOLD}") String onSale, @Value("${plans.upgradable:}") String upgradable) {
        this.onSale = parse(onSale);
        Set<Plan> up = parse(upgradable);
        up.addAll(this.onSale);
        this.upgradable = up;
    }

    private static Set<Plan> parse(String list) {
        EnumSet<Plan> s = EnumSet.of(Plan.FREE);
        Arrays.stream(list.split(",")).map(String::trim).filter(x -> !x.isEmpty())
                .map(x -> Plan.valueOf(x.toUpperCase(Locale.ROOT))).forEach(s::add);
        return s;
    }

    /** Whether new users can pick it at sign-up (and buy it online). */
    public boolean onSale(Plan p) { return p == null || onSale.contains(p); }

    /** Whether an existing user can upgrade to it on My account. */
    public boolean upgradable(Plan p) { return p == null || upgradable.contains(p); }

    /** The catalog with each plan marked available (sign-up) and upgradable (My account). */
    public List<Plan.Info> catalog() {
        return Arrays.stream(Plan.values()).map(p -> p.info(onSale(p), upgradable(p))).toList();
    }
}

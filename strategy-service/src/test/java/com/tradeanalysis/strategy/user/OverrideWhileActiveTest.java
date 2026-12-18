package com.tradeanalysis.strategy.user;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class OverrideWhileActiveTest {

    @Test
    void overrideAppliesWhileThePaidPlanIsActive() {
        AppUser u = new AppUser("bnt", null, null);
        u.setPlan(Plan.PREMIUM, Instant.parse("2027-06-01T00:00:00Z"));
        u.setStrategyLimitOverride(100);
        assertThat(u.activeStrategyLimitOverride(Instant.parse("2026-12-18T00:00:00Z"))).isEqualTo(100);
    }

    @Test
    void overrideIsIgnoredOnceThePaidPlanHasLapsed() {
        AppUser u = new AppUser("bnt", null, null);
        u.setPlan(Plan.PREMIUM, Instant.parse("2026-12-01T00:00:00Z"));
        u.setStrategyLimitOverride(100);
        assertThat(u.activeStrategyLimitOverride(Instant.parse("2026-12-18T00:00:00Z"))).isNull();
        assertThat(Plan.strategyLimit(u.effectivePlan(Instant.parse("2026-12-18T00:00:00Z")),
                u.activeStrategyLimitOverride(Instant.parse("2026-12-18T00:00:00Z")))).isEqualTo(Plan.FREE.maxStrategies());
    }

    @Test
    void overrideIsIgnoredForAFreeUser() {
        AppUser u = new AppUser("free", null, null);
        u.setStrategyLimitOverride(100);
        assertThat(u.activeStrategyLimitOverride(Instant.parse("2026-12-18T00:00:00Z"))).isNull();
    }
}

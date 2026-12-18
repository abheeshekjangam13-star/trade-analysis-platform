package com.tradeanalysis.strategy.user;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StrategyLimitOverrideTest {

    @Test
    void planLimitWhenNoOverride() {
        assertThat(Plan.strategyLimit(Plan.PREMIUM, null)).isEqualTo(12);
        assertThat(Plan.strategyLimit(Plan.FREE, null)).isEqualTo(Plan.FREE.maxStrategies());
    }

    @Test
    void overrideReplacesThePlanLimitForThatUserOnly() {
        assertThat(Plan.strategyLimit(Plan.PREMIUM, 100)).isEqualTo(100);
        // Another user on the same plan keeps the plan's limit.
        assertThat(Plan.strategyLimit(Plan.PREMIUM, null)).isEqualTo(12);
    }

    @Test
    void overrideCanLowerTheLimitToo() {
        assertThat(Plan.strategyLimit(Plan.PREMIUM_PRO, 5)).isEqualTo(5);
    }
}

package com.tradeanalysis.strategy.engine;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChargesTest {

    @Test
    void fillsInEightyRupeesOnlyWhenTheStrategySetsNone() {
        assertThat(Charges.withDefault(Map.of("lots", "1"))).containsEntry("costPerTrade", "80").containsEntry("lots", "1");
        assertThat(Charges.withDefault(Map.of("costPerTrade", " "))).containsEntry("costPerTrade", "80");
        assertThat(Charges.withDefault(Map.of("costPerTrade", "0"))).containsEntry("costPerTrade", "0");
        assertThat(Charges.withDefault(Map.of("costPerTrade", "45"))).containsEntry("costPerTrade", "45");
        assertThat(Charges.withDefault(null)).containsEntry("costPerTrade", "80");
    }
}

package com.tradeanalysis.strategy.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Strategies are checked before they are saved, so the live runner never meets parameters it cannot run. */
class StrategyParamsValidationTest {

    @Test
    void invalidSkipDaysAreRefusedOnSave() {
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", Map.of("skipDays", "2")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("skipDays must be weekdays");
    }

    @Test
    void emptyValuesMeanDefaultsSoNoSkipDaysTradesEveryDay() {
        Map<String, String> in = new HashMap<>(Map.of("skipDays", " ", "lots", "3", "targetPoints", ""));
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", in)).isEqualTo(Map.of("lots", "3"));
    }

    @Test
    void validWeekdaysAreKept() {
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", Map.of("skipDays", "MON,THU"))).containsEntry("skipDays", "MON,THU");
    }

    private static final Map<String, String> EMA = Map.of("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "lots", "2");

    @Test
    void aNewRetiredGapSettingIsRefusedOnSave() {
        var withMax = new HashMap<>(EMA); withMax.put("maxGapPct", "2");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", withMax))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("no maximum gap");
        var withPts = new HashMap<>(EMA); withPts.put("gapPoints", "20");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", withPts))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("percentage");
        var sma = Map.of("referenceMode", "SMA_CROSS", "fastSma", "9", "slowSma", "21", "gapFilter", "GAP_UP", "gapPct", "0.5");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", sma))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("no gap filter");
    }

    @Test
    void aGapFilterAtZeroPercentIsRefusedButNoFilterAtZeroIsKept() {
        var up = new HashMap<>(EMA); up.put("gapFilter", "GAP_UP"); up.put("gapPct", "0");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", up))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("above 0%");
        var none = new HashMap<>(EMA); none.put("gapFilter", "NONE"); none.put("gapPct", "0");
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", none)).containsEntry("gapFilter", "NONE");
        var small = new HashMap<>(EMA); small.put("gapFilter", "FLAT"); small.put("gapPct", "0.05");
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", small)).containsEntry("gapPct", "0.05");
    }

    @Test
    void anUnreadableGapSizeGetsThePlainMessageOnSave() {
        var bad = new HashMap<>(EMA); bad.put("gapFilter", "GAP_UP"); bad.put("gapPct", "abc");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", bad))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Gap must be a number");
    }

    @Test
    void aLeftoverRetiredGapSettingIsDroppedNotRefused() {
        var stored = new HashMap<>(EMA); stored.put("maxGapPct", "2");
        var edited = new HashMap<>(EMA); edited.put("maxGapPct", "2");   // the edit form sends what is stored
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", edited, stored)).doesNotContainKey("maxGapPct");
    }

    @Test
    void aChangedRetiredGapSettingIsStillRefused() {
        var stored = new HashMap<>(EMA); stored.put("maxGapPct", "2");
        var edited = new HashMap<>(EMA); edited.put("maxGapPct", "3");
        assertThatThrownBy(() -> StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", edited, stored))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("no maximum gap");
    }

    @Test
    void aCleanEmaGapFilterIsSaved() {
        var ok = new HashMap<>(EMA); ok.put("gapFilter", "GAP_UP"); ok.put("gapPct", "0.5");
        assertThat(StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", ok)).containsEntry("gapFilter", "GAP_UP").containsEntry("gapPct", "0.5");
    }

    @Test
    void anUnchangedSaveWithAStoredLeftoverIsNotAChange() {
        var stored = new HashMap<>(EMA); stored.put("maxGapPct", "2");
        var edited = new HashMap<>(EMA); edited.put("maxGapPct", "2");   // the form sends back what is stored
        var clean = StrategyService.cleanParams("NIFTY_OPENING_BREAKOUT", edited, stored);
        var comparable = new HashMap<>(stored);
        for (String k : StrategyService.leftoverKeys("NIFTY_OPENING_BREAKOUT", stored)) if (!clean.containsKey(k)) comparable.remove(k);
        assertThat(clean).isEqualTo(comparable);
    }
}

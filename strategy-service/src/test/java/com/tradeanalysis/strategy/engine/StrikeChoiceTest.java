package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.common.market.Underlying;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StrikeChoiceTest {

    @Test
    void itmIsTheDefaultAndAtmIsZeroSteps() {
        assertThat(StrikeChoice.steps(new Params(Map.of()))).isEqualTo(1);
        assertThat(StrikeChoice.steps(new Params(Map.of("strike", "itm")))).isEqualTo(1);
        assertThat(StrikeChoice.steps(new Params(Map.of("strike", " ATM ")))).isZero();
        assertThatThrownBy(() -> StrikeChoice.steps(new Params(Map.of("strike", "OTM"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ITM").hasMessageContaining("ATM");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("strike", "OTM"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void strikesPerUnderlying() {
        assertThat(Underlying.NIFTY.strike(true, 24_112, 0)).isEqualTo(24_100);
        assertThat(Underlying.NIFTY.strike(false, 24_112, 0)).isEqualTo(24_100);
        assertThat(Underlying.NIFTY.strike(true, 24_112)).isEqualTo(24_050);
        assertThat(Underlying.NIFTY.strike(false, 24_112)).isEqualTo(24_150);
        assertThat(Underlying.BANKNIFTY.strike(true, 61_740, 0)).isEqualTo(61_700);
        assertThat(Underlying.BANKNIFTY.strike(false, 61_740, 1)).isEqualTo(61_800);
    }
}

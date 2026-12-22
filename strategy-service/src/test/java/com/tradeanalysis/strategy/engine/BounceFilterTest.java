package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static com.tradeanalysis.strategy.engine.Candles.bar;
import static com.tradeanalysis.strategy.engine.Candles.at;
import static org.assertj.core.api.Assertions.assertThat;

/** bounceHourly: the day is blocked unless the latest completed hour's low is above the hour before it. */
class BounceFilterTest {

    private static final Instant REF = at(12, 45);   // hours from 09:15: 10:15–11:15, then 11:15–12:15 (the latest completed)

    @Test
    void passesWhenTheLatestHourLowIsAboveTheHourBefore() {
        List<Candle> day = List.of(
                bar(10, 20, 24100, 24110, 24000, 24050),   // earlier hour low 24000
                bar(11, 20, 24050, 24080, 24050, 24070),   // latest hour low 24050
                bar(12, 20, 24070, 24090, 24060, 24080));
        assertThat(NiftyOpeningBreakoutEngine.bounceBlock(day, REF)).isNull();
    }

    @Test
    void blocksWhenTheLatestHourLowIsNotAboveTheHourBefore() {
        List<Candle> day = List.of(
                bar(10, 20, 24100, 24110, 24000, 24050),   // earlier hour low 24000
                bar(11, 20, 24050, 24060, 23950, 23990),   // latest hour low 23950
                bar(12, 20, 23990, 24000, 23960, 23980));
        assertThat(NiftyOpeningBreakoutEngine.bounceBlock(day, REF)).contains("not above");
    }

    @Test
    void blocksBeforeTwoHoursHaveCompleted() {
        assertThat(NiftyOpeningBreakoutEngine.bounceBlock(List.of(), at(10, 30))).contains("fewer than two completed hours");
    }
}

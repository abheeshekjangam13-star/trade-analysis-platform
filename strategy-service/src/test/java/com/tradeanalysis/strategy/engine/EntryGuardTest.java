package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.tradeanalysis.strategy.engine.Candles.bar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** skipIfGapFilled and maxSwingPoints / swingMinutes on their own (the engines' use is tested with each engine). */
class EntryGuardTest {

    private static EntryGuard guard(String... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return EntryGuard.from(new Params(m));
    }

    // Previous close 24000; the day opens 24050 (gap-up).
    private static final Candle OPEN = bar(9, 15, 24050, 24100, 24020, 24060);

    @Test
    void offWhenNothingIsSet() {
        assertThat(guard().on()).isFalse();
        assertThat(guard("skipIfGapFilled", "false").on()).isFalse();
        assertThat(guard("skipIfGapFilled", "true").on()).isTrue();
        assertThat(guard("maxSwingPoints", "150").on()).isTrue();
    }

    @Test
    void aGapUpThatHasFilledRefusesTheCeButNotThePe() {
        Candle dip = bar(9, 20, 24060, 24070, 23995, 24010);       // trades below the previous close 24000: filled
        Candle breakout = bar(9, 25, 24010, 24130, 24005, 24120);
        List<Candle> day = List.of(OPEN, dip, breakout);
        EntryGuard g = guard("skipIfGapFilled", "true");
        assertThat(g.refusal(day, breakout, true, 24000.0)).startsWith("Gap filled: the index traded 23995.00, at or below yesterday's last price 24000.00");
        assertThat(g.refusal(day, breakout, false, 24000.0)).isNull();   // a PE on a gap-up day: not this rule
        assertThat(g.refusal(day, breakout, true, null)).isNull();       // no previous close: no gap to fill
        // Not filled yet at the breakout: a later fill doesn't count.
        Candle laterDip = bar(9, 30, 24120, 24125, 23990, 24000);
        assertThat(g.refusal(List.of(OPEN, bar(9, 20, 24060, 24070, 24010, 24010), breakout, laterDip), breakout, true, 24000.0)).isNull();
    }

    @Test
    void aGapDownThatHasFilledRefusesThePe() {
        Candle open = bar(9, 15, 23950, 23980, 23900, 23920);       // previous close 24000: gap-down
        Candle pop = bar(9, 20, 23920, 24000, 23910, 23990);        // touches the previous close: filled
        Candle breakdown = bar(9, 25, 23990, 23995, 23880, 23890);
        List<Candle> day = List.of(open, pop, breakdown);
        EntryGuard g = guard("skipIfGapFilled", "true");
        assertThat(g.refusal(day, breakdown, false, 24000.0)).contains("at or above yesterday's last price 24000.00").contains("PE");
        assertThat(g.refusal(List.of(open, bar(9, 20, 23920, 23999, 23910, 23990), breakdown), breakdown, false, 24000.0)).isNull();
    }

    @Test
    void aFallBeforeACeBreakoutCountsFromAHighToALaterLow() {
        Candle flush = bar(9, 20, 24060, 24090, 23900, 23950);      // from 24100 (09:15 high) down to 23900: 200 points
        Candle breakout = bar(9, 25, 23950, 24130, 23940, 24120);   // its own range 190
        List<Candle> day = List.of(OPEN, flush, breakout);
        assertThat(guard("maxSwingPoints", "150").refusal(day, breakout, true, null))
                .isEqualTo("V-reversal: the index fell 200.00 points in the 15 minutes up to the CE breakout (max 150)");
        assertThat(guard("maxSwingPoints", "201").refusal(day, breakout, true, null)).isNull();
        // Only the breakout candle in a 5-minute window: its own high to low, 190.
        assertThat(guard("maxSwingPoints", "195", "swingMinutes", "5").refusal(day, breakout, true, null)).isNull();
        assertThat(guard("maxSwingPoints", "190", "swingMinutes", "5").refusal(day, breakout, true, null)).contains("fell 190.00");
    }

    @Test
    void aPeLooksAtRisesNotFalls() {
        Candle open = bar(9, 15, 24050, 24060, 24000, 24010);
        Candle rally = bar(9, 20, 24010, 24180, 24005, 24170);      // from 24000 up to 24180: 180 points
        Candle breakdown = bar(9, 25, 24170, 24170, 24100, 24110);   // its own range 70; 24000 → 24170 is 170
        List<Candle> day = List.of(open, rally, breakdown);
        assertThat(guard("maxSwingPoints", "150").refusal(day, breakdown, false, null)).contains("rose 180.00").contains("PE");
        // A plain fall into the breakdown is not a swing against a PE: only rises from a low to a later high count (60 here).
        Candle steady = bar(9, 20, 24010, 24030, 24000, 24005);
        Candle quietBreak = bar(9, 25, 24005, 24010, 23980, 23990);
        assertThat(guard("maxSwingPoints", "150").refusal(List.of(open, steady, quietBreak), quietBreak, false, null)).isNull();
    }

    @Test
    void settingsAreChecked() {
        assertThatThrownBy(() -> guard("maxSwingPoints", "-1")).hasMessageContaining("maxSwingPoints must be 0 (off) to 2000");
        assertThatThrownBy(() -> guard("maxSwingPoints", "2001")).hasMessageContaining("maxSwingPoints must be 0 (off) to 2000");
        assertThatThrownBy(() -> guard("maxSwingPoints", "100", "swingMinutes", "7")).hasMessageContaining("multiple of 5 from 5 to 120");
        assertThatThrownBy(() -> guard("maxSwingPoints", "100", "swingMinutes", "125")).hasMessageContaining("multiple of 5 from 5 to 120");
        assertThatThrownBy(() -> guard("swingMinutes", "15")).hasMessageContaining("swingMinutes needs maxSwingPoints");
        assertThatThrownBy(() -> guard("skipIfGapFilled", "yes")).hasMessageContaining("skipIfGapFilled must be true or false");
    }
}

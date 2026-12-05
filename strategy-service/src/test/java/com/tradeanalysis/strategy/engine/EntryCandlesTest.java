package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;
import org.junit.jupiter.api.Test;

import java.util.*;

import static com.tradeanalysis.strategy.engine.Candles.DAY;
import static com.tradeanalysis.strategy.engine.Candles.at;
import static com.tradeanalysis.strategy.engine.Candles.bar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** entryCandleMinutes on its own (each engine's use is tested with the engine). */
class EntryCandlesTest {

    private static Params p(String... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Params(m);
    }

    private static NavigableMap<java.time.Instant, Candle> minutes(Candle... bars) {
        NavigableMap<java.time.Instant, Candle> m = new TreeMap<>();
        for (Candle b : bars) m.put(b.timestamp(), b);
        return m;
    }

    @Test
    void fiveByDefaultAndOnlyThreeOrFive() {
        assertThat(EntryCandles.minutes(p())).isEqualTo(5);
        assertThat(EntryCandles.minutes(p("entryCandleMinutes", "3"))).isEqualTo(3);
        assertThat(EntryCandles.minutes(p("entryCandleMinutes", " 5 "))).isEqualTo(5);
        assertThatThrownBy(() -> EntryCandles.minutes(p("entryCandleMinutes", "1"))).hasMessageContaining("entryCandleMinutes must be 3 or 5: 1");
        assertThatThrownBy(() -> EntryCandles.minutes(p("entryCandleMinutes", "three"))).hasMessageContaining("must be 3 or 5");
    }

    @Test
    void buildsThreeMinuteCandlesFromTheStartAndAgainFrom1520() {
        var one = minutes(bar(9, 20, 100, 101, 99, 100), bar(9, 21, 100, 105, 100, 104), bar(9, 22, 104, 104, 98, 99),
                bar(9, 23, 99, 99, 97, 98),
                bar(15, 18, 50, 51, 49, 50), bar(15, 19, 50, 52, 50, 51), bar(15, 20, 51, 51, 40, 41));
        List<Candle> five = List.of(bar(9, 20, 1, 1, 1, 1));
        EntryCandles.Day d = EntryCandles.of(five, five, one, DAY, at(9, 20), 3);
        assertThat(d.minutes()).isEqualTo(3);
        assertThat(d.candles()).extracting(Candle::timestamp).containsExactly(at(9, 20), at(9, 23), at(15, 17), at(15, 20));
        Candle first = d.candles().get(0);
        assertThat(List.of(first.open(), first.high(), first.low(), first.close()))
                .extracting(java.math.BigDecimal::doubleValue).containsExactly(100.0, 105.0, 98.0, 99.0);
        // 15:17 holds only 15:18 and 15:19: a candle never spans the 15:20 square-off.
        assertThat(d.candles().get(2).close().doubleValue()).isEqualTo(51.0);
        assertThat(d.guardDay()).hasSize(7);
    }

    @Test
    void keepsTheFiveMinuteCandlesWhenAskedOrWithoutMinuteData() {
        List<Candle> five = List.of(bar(9, 20, 1, 1, 1, 1));
        assertThat(EntryCandles.of(five, five, minutes(bar(9, 20, 1, 1, 1, 1)), DAY, at(9, 20), 5)).isEqualTo(new EntryCandles.Day(five, 5, five));
        EntryCandles.Day none = EntryCandles.of(five, five, minutes(), DAY, at(9, 20), 3);
        assertThat(none.minutes()).isEqualTo(5);
        assertThat(none.candles()).isSameAs(five);
    }

    @Test
    void aThreeMinuteEntryIsRecordedAsTheFiveMinuteCandleClosingWithIt() {
        Candle c = bar(9, 23, 100, 105, 99, 104);
        assertThat(EntryCandles.asFiveMinute(c, 3).timestamp()).isEqualTo(at(9, 21));   // closes 09:26 either way
        assertThat(EntryCandles.asFiveMinute(c, 3).close()).isEqualTo(c.close());
        assertThat(EntryCandles.asFiveMinute(c, 5)).isSameAs(c);
    }

    @Test
    void theGuardsLookOnlyUpToTheThreeMinuteClose() {
        // 1-minute candles: a flush at 09:24, then a deeper dip at 09:27, after the 3-minute close, that must not count.
        List<Candle> day = List.of(bar(9, 15, 24050, 24100, 24020, 24060), bar(9, 24, 24060, 24090, 23900, 23950),
                bar(9, 25, 23950, 24130, 23940, 24120), bar(9, 27, 24120, 24125, 23850, 23900));
        Candle entry = bar(9, 23, 24060, 24130, 23900, 24120);   // 09:23–09:26
        EntryGuard swing = EntryGuard.from(p("maxSwingPoints", "150", "swingMinutes", "5"));
        assertThat(swing.refusal(day, entry, true, null, EntryCandles.length(3))).contains("fell 190.00");   // 09:21–09:26: from 24090 down to 23900
        EntryGuard gap = EntryGuard.from(p("skipIfGapFilled", "true"));
        assertThat(gap.refusal(day, entry, true, 23995.0, EntryCandles.length(3))).startsWith("Gap filled: the index traded 23900.00");
        assertThat(gap.refusal(day, entry, true, 23880.0, EntryCandles.length(3))).isNull();   // only 09:27 (after the close) reaches 23880
    }
}

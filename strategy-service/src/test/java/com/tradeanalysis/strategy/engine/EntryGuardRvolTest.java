package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** minRvol / rvolDays: the futures volume of the entry's 5-min slot against that slot's average in earlier sessions. */
class EntryGuardRvolTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);

    private static Params params(String... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Params(m);
    }

    private static Candle bar(LocalDate d, int h, int min, long volume) {
        BigDecimal p = BigDecimal.valueOf(25000);
        return new Candle(d.atTime(h, min).atZone(IST).toInstant(), p, p, p, p, volume);
    }

    /** {@code sessions} earlier weekdays with 09:20 volume 1000 (and 09:15 volume 5000), then today's 09:15 and 09:20. */
    private static PriceSeries series(int sessions, long today0920) {
        List<Candle> c = new ArrayList<>();
        LocalDate d = TODAY.minusDays(1);
        List<LocalDate> days = new ArrayList<>();
        while (days.size() < sessions) {
            if (d.getDayOfWeek().getValue() <= 5) days.add(0, d);
            d = d.minusDays(1);
        }
        for (LocalDate day : days) { c.add(bar(day, 9, 15, 5000)); c.add(bar(day, 9, 20, 1000)); }
        c.add(bar(TODAY, 9, 15, 5000));
        c.add(bar(TODAY, 9, 20, today0920));
        return new PriceSeries("NIFTY 50", Interval.MINUTE_5, c);
    }

    @Test
    void refusesALowVolumeBreakoutAndAllowsAHighVolumeOne() {
        EntryGuard g = EntryGuard.from(params("minRvol", "1.2")).withVolumes(series(20, 1100));
        Candle entry = bar(TODAY, 9, 20, 0);
        // 1100 / 1000 = 1.1: below 1.2. The busy 09:15 slot (5000) is not in the average.
        assertThat(g.refusal(List.of(entry), entry, true, null)).startsWith("Low volume: RVOL 1.10 below minRvol 1.2");
        EntryGuard high = EntryGuard.from(params("minRvol", "1.2")).withVolumes(series(20, 1500));
        assertThat(high.refusal(List.of(entry), entry, true, null)).isNull();
    }

    @Test
    void averagesOnlyTheLastRvolDaysSessions() {
        PriceSeries s = series(20, 1000);
        List<Candle> c = new ArrayList<>(s.candles());
        c.set(1, bar(c.get(1).timestamp().atZone(IST).toLocalDate(), 9, 20, 100_000));   // the oldest session's 09:20: a spike
        PriceSeries spiked = new PriceSeries(s.symbol(), s.interval(), c);
        Candle entry = bar(TODAY, 9, 20, 0);
        Duration five = Duration.ofMinutes(5);
        assertThat(EntryGuard.from(params("minRvol", "1", "rvolDays", "10")).withVolumes(spiked).rvol(entry.timestamp().plus(five))).isEqualTo(1.0);
        assertThat(EntryGuard.from(params("minRvol", "1", "rvolDays", "20")).withVolumes(spiked).rvol(entry.timestamp().plus(five))).isLessThan(0.5);
    }

    @Test
    void threeMinuteEntriesUseTheLastClosedFiveMinuteCandle() {
        EntryGuard g = EntryGuard.from(params("minRvol", "1.2")).withVolumes(series(20, 600));
        // A 3-min entry candle 09:22–09:25 closes at 09:25: the 09:20 five-minute candle has just closed.
        Candle threeMin = bar(TODAY, 9, 22, 0);
        assertThat(g.refusal(List.of(threeMin), threeMin, false, null, Duration.ofMinutes(3))).contains("RVOL 0.60").contains("PE");
    }

    @Test
    void unknownVolumeLetsTheEntryThrough() {
        Candle entry = bar(TODAY, 9, 20, 0);
        // Too few earlier sessions.
        assertThat(EntryGuard.from(params("minRvol", "1.2")).withVolumes(series(4, 1)).refusal(List.of(entry), entry, true, null)).isNull();
        // No volume at all (index candles without futures volume).
        assertThat(EntryGuard.from(params("minRvol", "1.2")).withVolumes(series(20, 0)).refusal(List.of(entry), entry, true, null)).isNull();
        // Never given volumes.
        assertThat(EntryGuard.from(params("minRvol", "1.2")).refusal(List.of(entry), entry, true, null)).isNull();
    }

    @Test
    void settingsAreChecked() {
        assertThat(EntryGuard.from(params("minRvol", "1.5")).on()).isTrue();
        assertThat(EntryGuard.from(params("minRvol", "0")).on()).isFalse();
        assertThatThrownBy(() -> EntryGuard.from(params("minRvol", "20"))).hasMessageContaining("minRvol must be 0 (off) or 0.1 to 10");
        assertThatThrownBy(() -> EntryGuard.from(params("rvolDays", "20"))).hasMessageContaining("rvolDays needs minRvol");
        assertThatThrownBy(() -> EntryGuard.from(params("minRvol", "1.2", "rvolDays", "2"))).hasMessageContaining("rvolDays must be 5 to 60");
        assertThat(EntryGuard.rvolSessions(params())).isZero();
        assertThat(EntryGuard.rvolSessions(params("minRvol", "1.2"))).isEqualTo(20);
        assertThat(EntryGuard.rvolSessions(params("minRvol", "oops"))).isZero();   // never throws (warm-up runs before validation)
        assertThat(NiftyOpeningBreakoutEngine.warmupDays(params("minRvol", "1.2", "rvolDays", "30"))).isGreaterThanOrEqualTo(42);
    }

    @Test
    void onlyTheBreakoutModesTakeIt() {
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(params("referenceMode", "GAP_FILL", "minRvol", "1.2")))
                .hasMessageContaining("minRvol work with the opening-range, previous-day and CPR breakouts only");
    }
}

package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.model.NiftyTradeLog;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.tradeanalysis.strategy.engine.Candles.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** followThroughPoints / followThroughMinutes on the opening-range breakout. */
class FollowThroughTest {

    private final NiftyOpeningBreakoutEngine engine = new NiftyOpeningBreakoutEngine();

    // Reference 09:15 candle 24000–24100; stop at the opposite side, a 60-min trail that never completes here, so only the new rule can exit.
    private static final Candle REF = bar(9, 15, 24050, 24100, 24000, 24060);

    private static Params params(String... extra) {
        Map<String, Object> p = new HashMap<>(Map.of("lots", "2", "initialStop", "OPPOSITE", "trailMinutes", "60",
                "followThroughPoints", "10", "followThroughMinutes", "10"));
        for (int i = 0; i < extra.length; i += 2) p.put(extra[i], extra[i + 1]);
        return new Params(p);
    }

    private List<NiftyTradeLog> run(Params p, List<Candle> fiveMin, List<Candle> oneMin, Instant now) {
        return engine.run(new PriceSeries("NIFTY 50", Interval.MINUTE_5, fiveMin),
                new PriceSeries("NIFTY 50", Interval.MINUTE_1, oneMin), p, 1L, now).tradeLogs();
    }

    /** CE bought at the 09:25 candle's close, 24120 (order at 09:30): needs 24130 by 09:40. */
    private static List<Candle> fiveMin() {
        return List.of(REF,
                bar(9, 20, 24060, 24090, 24040, 24080),
                bar(9, 25, 24080, 24125, 24070, 24120),
                bar(9, 30, 24120, 24128, 24110, 24118),
                bar(9, 35, 24118, 24128, 24110, 24115),
                bar(9, 40, 24115, 24140, 24110, 24135));
    }

    /** 1-min bars 09:30–09:44 that stay below 24130, except {@code hiAt} (if set) reaches 24130. */
    private static List<Candle> oneMin(int hiAt) {
        List<Candle> out = new ArrayList<>();
        for (int m = 30; m < 45; m++) out.add(bar(9, m, 24118, m == hiAt ? 24130 : 24128, 24110, 24115 + (m == 39 ? 1 : 0)));
        return out;
    }

    @Test
    void closesAtTheDeadlineMinuteWhenItNeverGotThere() {
        List<NiftyTradeLog> trades = run(params(), fiveMin(), oneMin(-1), closeOf(9, 40));

        assertThat(trades).hasSize(1);
        NiftyTradeLog t = trades.get(0);
        assertThat(t.getEntrySpotPrice()).isEqualTo(24120.0);
        assertThat(t.getExitReason()).isEqualTo(FollowThrough.EXIT_REASON);
        assertThat(t.getExitTimestamp()).isEqualTo(at(9, 39));   // the minute ending 09:40
        assertThat(t.getExitSpotPrice()).isEqualTo(24116.0);      // its close
    }

    @Test
    void reachingThePointsInTheLastMinuteKeepsTheTrade() {
        List<NiftyTradeLog> trades = run(params(), fiveMin(), oneMin(39), closeOf(9, 40));

        assertThat(trades).hasSize(1);
        assertThat(trades.get(0).getExitReason()).isNotEqualTo(FollowThrough.EXIT_REASON);   // held to the end of data
    }

    @Test
    void reachingThePointsEarlyEndsTheRuleForThatTrade() {
        List<NiftyTradeLog> trades = run(params(), fiveMin(), oneMin(31), closeOf(9, 40));

        assertThat(trades.get(0).getExitReason()).isEqualTo("EOD_SQUAREOFF");   // end of data, not the deadline
    }

    @Test
    void offWhenNotSet() {
        Params p = new Params(new HashMap<String, Object>(Map.of("lots", "2", "initialStop", "OPPOSITE", "trailMinutes", "60")));
        assertThat(run(p, fiveMin(), oneMin(-1), closeOf(9, 40)).get(0).getExitReason()).isEqualTo("EOD_SQUAREOFF");
    }

    @Test
    void putsNeedThePointsBelowTheEntry() {
        List<Candle> five = List.of(REF,
                bar(9, 20, 24060, 24065, 23980, 23990),   // PE at 23990 (order at 09:25): needs 23980 by 09:35
                bar(9, 25, 23990, 23995, 23982, 23988),
                bar(9, 30, 23988, 23995, 23982, 23990));
        List<Candle> one = new ArrayList<>();
        for (int m = 25; m < 35; m++) one.add(bar(9, m, 23988, 23995, 23982, 23989));

        NiftyTradeLog t = run(params(), five, one, closeOf(9, 30)).get(0);

        assertThat(t.getOptionType()).isEqualTo("PE");
        assertThat(t.getExitReason()).isEqualTo(FollowThrough.EXIT_REASON);
        assertThat(t.getExitTimestamp()).isEqualTo(at(9, 34));
    }

    @Test
    void settingsAreChecked() {
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("followThroughPoints", "15"))))
                .hasMessageContaining("both");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("followThroughPoints", "15", "followThroughMinutes", "32"))))
                .hasMessageContaining("multiple of 5");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("followThroughPoints", "0", "followThroughMinutes", "30"))))
                .hasMessageContaining("from 1 to 1000");
        assertThatThrownBy(() -> NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("referenceMode", "CPR",
                "followThroughPoints", "15", "followThroughMinutes", "30"))))
                .hasMessageContaining("opening-range breakout only");
        NiftyOpeningBreakoutEngine.validateParams(new Params(Map.of("followThroughPoints", "15", "followThroughMinutes", "30")));
    }
}

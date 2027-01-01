package com.tradeanalysis.strategy.trading;

import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.BEFORE_WINDOW;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.INSIDE;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.NOT_ARMED;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.UNKNOWN;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.WAITING_REFERENCE;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StrategyStatusServiceTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate YDAY = LocalDate.of(2026, 11, 11), TODAY = LocalDate.of(2026, 11, 12);

    static Candle bar(LocalDate d, int h, int m, double o, double hi, double lo, double c) {
        return new Candle(d.atTime(h, m).atZone(IST).toInstant(), BigDecimal.valueOf(o), BigDecimal.valueOf(hi),
                BigDecimal.valueOf(lo), BigDecimal.valueOf(c), 0);
    }

    static Params p(String... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Params(m);
    }

    // Yesterday: high 26,000, low 25,800, close 25,900. Today: 09:15 candle 25,920-25,880, then 25,950.
    final List<Candle> bars = List.of(
            bar(YDAY, 9, 15, 25850, 26000, 25800, 25950), bar(YDAY, 15, 25, 25950, 25960, 25890, 25900),
            bar(TODAY, 9, 15, 25900, 25920, 25880, 25910), bar(TODAY, 9, 20, 25910, 25955, 25905, 25950));

    static LivePosition position() {
        return new LivePosition(131L, 7L, TODAY, TradingMode.LIVE, "CE", "NIFTY26N1725250CE", 130,
                TODAY.atTime(9, 50).atZone(IST).toInstant(), 25254.6, 25200.0);
    }

    @Test
    void previousDayIsTheLatestEarlierDaysOpenHighLowClose() {
        List<Candle> withOlder = new ArrayList<>(List.of(bar(YDAY.minusDays(1), 9, 15, 1, 99999, 1, 1)));
        withOlder.addAll(bars);
        assertThat(StrategyStatusService.previousDay(withOlder, TODAY))
                .isEqualTo(new StrategyStatusService.PreviousDay(25850, 26000, 25800, 25900));
        assertThat(StrategyStatusService.previousDay(bars.subList(2, 4), TODAY)).isNull();
    }

    @Test
    void minuteBarsAreTodaysClosedOnes() {
        // 09:17:30: the 09:15 and 09:16 one-minute candles have closed; 09:17 is still forming; yesterday's is left out.
        List<Candle> ones = List.of(bar(TODAY, 9, 17, 3, 3, 3, 3), bar(YDAY, 15, 29, 9, 9, 9, 9),
                bar(TODAY, 9, 15, 1, 1, 1, 1), bar(TODAY, 9, 16, 2, 2, 2, 2));
        Instant now = TODAY.atTime(9, 17, 30).atZone(IST).toInstant();
        assertThat(StrategyStatusService.closedToday(ones, TODAY, now, Duration.ofMinutes(1)))
                .extracting(StrategyStatusService.Bar::c).containsExactly(1.0, 2.0);
        // 09:18:00 exactly: 09:17 has closed too.
        assertThat(StrategyStatusService.closedToday(ones, TODAY, now.plusSeconds(30), Duration.ofMinutes(1))).hasSize(3);
    }

    @Test
    void minuteBarsAreCachedUntilJustAfterTheNextMinuteClose() {
        Instant at = TODAY.atTime(10, 1, 10).atZone(IST).toInstant();
        assertThat(StrategyStatusService.freshMinute(at, at.plusSeconds(50))).isTrue();    // 10:02:00: within the grace
        assertThat(StrategyStatusService.freshMinute(at, at.plusSeconds(54))).isTrue();    // 10:02:04
        assertThat(StrategyStatusService.freshMinute(at, at.plusSeconds(56))).isFalse();   // 10:02:06: the 10:01 candle closed
        Instant late = TODAY.atTime(10, 1, 59).atZone(IST).toInstant();
        assertThat(StrategyStatusService.freshMinute(late, late.plusSeconds(4))).isTrue(); // 10:02:03: still in the grace
    }

    @Test
    void minuteBarsAreForTheTwoIndexesOnly() {
        assertThat(StrategyStatusService.indexSymbol("NIFTY 50")).isEqualTo("NIFTY 50");
        assertThat(StrategyStatusService.indexSymbol(" nifty bank ")).isEqualTo("NIFTY BANK");
        assertThatThrownBy(() -> StrategyStatusService.indexSymbol("RELIANCE")).hasMessageContaining("Unknown index: RELIANCE");
        assertThatThrownBy(() -> StrategyStatusService.indexSymbol(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDoneNoteSaysWhenTheBrokerRefusedAnOrder() {
        // 16 Nov 2026: one strategy's BUY was rejected for margin, another's stop exit was rejected after it.
        LivePosition normal = position();
        normal.closed(null, 25200.0, "SL_HIT", -3985.0, "Sent to Kite");
        assertThat(StrategyStatusService.doneNote(normal)).isEqualTo("Stop hit · done for today");

        LivePosition entryRejected = position();
        entryRejected.failed("Entry was rejected by the broker: Insufficient funds");
        assertThat(StrategyStatusService.doneNote(entryRejected)).isEqualTo("Entry rejected by the broker · no trade today");

        LivePosition notFilled = position();
        notFilled.closed(null, 25200.0, "ENTRY_NOT_FILLED", 0.0, "Entry was not filled; cancelled");
        assertThat(StrategyStatusService.doneNote(notFilled)).isEqualTo("Entry not filled · no trade today");

        LivePosition exitRejected = position();
        exitRejected.closed(null, 25200.0, "SL_HIT", null, "Sent to Kite");
        exitRejected.note(LiveStrategyRunner.EXIT_REJECTED + ": Insufficient funds. Check the position at the broker.");
        assertThat(StrategyStatusService.doneNote(exitRejected)).isEqualTo("Exit rejected by the broker · check this position in Kite");
    }

    @Test
    void missingCandlesSayMarketClosedOutsideMarketHours() {
        TradingDays days = new TradingDays("2026-11-24");
        java.util.function.Function<LocalDateTime, String> at = t -> StrategyStatusService.dataProblem(t.atZone(IST).toInstant(), days);
        assertThat(at.apply(LocalDate.of(2026, 11, 27).atTime(8, 40))).isEqualTo("Market closed");                      // Friday, before 09:15
        assertThat(at.apply(LocalDate.of(2026, 11, 27).atTime(15, 45))).isEqualTo("Market closed");                     // after 15:30
        assertThat(at.apply(LocalDate.of(2026, 11, 28).atTime(11, 0))).isEqualTo("Market closed");                      // Saturday
        assertThat(at.apply(LocalDate.of(2026, 11, 24).atTime(11, 0))).isEqualTo("Market closed");                      // listed holiday
        assertThat(at.apply(LocalDate.of(2026, 11, 27).atTime(11, 0))).isEqualTo("Market data unavailable right now");  // trading hours
    }

    @Test
    void cachedStatusExpiresAtEachFiveMinuteCloseOrAfterAMinute() {
        Instant at = TODAY.atTime(10, 1, 10).atZone(IST).toInstant();
        assertThat(StrategyStatusService.fresh(at, at.plusSeconds(50))).isTrue();                          // 10:02:00: same candle
        assertThat(StrategyStatusService.fresh(at, at.plusSeconds(61))).isFalse();                         // a minute old
        Instant beforeClose = TODAY.atTime(10, 4, 40).atZone(IST).toInstant();
        assertThat(StrategyStatusService.fresh(beforeClose, beforeClose.plusSeconds(22))).isTrue();        // 10:05:02: within the grace
        assertThat(StrategyStatusService.fresh(beforeClose, beforeClose.plusSeconds(26))).isFalse();       // 10:05:06: the 10:00 candle closed
    }

    @Test
    void triggersCarryTheStopAndTargetTheTradeWouldStartWith() {
        // Previous day: stop on the other side of yesterday's range, pulled to 100 points by the cap; target 50 points.
        var t = StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "maxStopPoints", "100", "targetPoints", "50"), bars, TODAY, 25950.0);
        assertThat(t).containsExactly(new StrategyStatusService.Trigger("CE", 26000, 50, 25900.0, 26050.0, INSIDE, "09:20", 25950.0),
                new StrategyStatusService.Trigger("PE", 25800, 150, 25900.0, 25750.0, INSIDE, "09:20", 25950.0));
        // Opening range (09:15 candle 25,920-25,880): midpoint stop; 2R target. The 09:20 close (25,950) is already past
        // the 25,920 high, so that CE line is not armed.
        var o = StrategyStatusService.triggers(p("targetR", "2"), bars, TODAY, 25950.0);
        assertThat(o.get(0)).isEqualTo(new StrategyStatusService.Trigger("CE", 25920, -30, 25900.0, 25960.0, NOT_ARMED, "09:20", 25950.0));
        // Breakout-candle stop without a cap: not known until the candle; no stop, no R target.
        var b = StrategyStatusService.triggers(p("initialStop", "BREAKOUT_CANDLE", "targetR", "2"), bars, TODAY, 25950.0);
        assertThat(b.get(0).stop()).isNull();
        assertThat(b.get(0).target()).isNull();
        // CPR: stop at the pivot (26000 + 25800 + 25900) / 3 = 25,900.
        var c = StrategyStatusService.triggers(p("referenceMode", "CPR"), bars, TODAY, 25950.0);
        assertThat(c.get(0).stop()).isEqualTo(25900.0);
    }

    @Test
    void previousDayTriggersAreYesterdaysHighAndLow() {
        var t = StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH"), bars, TODAY, 25950.0);
        assertThat(t).containsExactly(new StrategyStatusService.Trigger("CE", 26000, 50, 25800.0, null, INSIDE, "09:20", 25950.0), new StrategyStatusService.Trigger("PE", 25800, 150, 26000.0, null, INSIDE, "09:20", 25950.0));   // stop: the other side
        // With directions empty the previous-day engine trades PE only, so there is no CE line.
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY"), bars, TODAY, 25950.0))
                .extracting(StrategyStatusService.Trigger::side).containsExactly("PE");
    }

    @Test
    void cprTriggersAreR1AndS1AndFollowTheDirections() {
        // P = (26000 + 25800 + 25900) / 3 = 25900; R1 = 2P − L = 26000; S1 = 2P − H = 25800
        var t = StrategyStatusService.triggers(p("referenceMode", "CPR", "directions", "CE"), bars, TODAY, 25950.0);
        assertThat(t).containsExactly(new StrategyStatusService.Trigger("CE", 26000, 50, 25900.0, null, INSIDE, "09:20", 25950.0));   // stop: the pivot
    }

    @Test
    void openingRangeTriggersWaitForTheRangeToForm() {
        assertThat(StrategyStatusService.triggers(p(), bars, TODAY, 25950.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 25920, -30, 25900.0, null, NOT_ARMED, "09:20", 25950.0), new StrategyStatusService.Trigger("PE", 25880, 70, 25900.0, null, INSIDE, "09:20", 25950.0));   // stop: the midpoint
        assertThat(StrategyStatusService.triggers(p("referenceMinutes", "15"), bars, TODAY, 25950.0)).isEmpty();   // 09:15-09:30 not complete
    }

    @Test
    void aLevelWhoseLastFiveMinuteCloseIsAlreadyPastItIsNotArmed() {
        // 22 Dec: yesterday's low 25,533. The 09:15 candle closed at 25,500, below it, so the engine has no fresh cross
        // (it needs a close back above first). Price 25,504 is still under the level, but the PE is not armed.
        List<Candle> b = List.of(bar(YDAY, 9, 15, 25580, 25600, 25533, 25560), bar(YDAY, 15, 25, 25560, 25600, 25550, 25563),
                bar(TODAY, 9, 15, 25530, 25579, 25488, 25500));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "PE"), b, TODAY, 25504.0))
                .containsExactly(new StrategyStatusService.Trigger("PE", 25533, -29, 25600.0, null, NOT_ARMED, "09:15", 25500.0));
    }

    @Test
    void aLevelStaysArmedWhileTheLastFiveMinuteCloseIsStillInside() {
        // The 09:20 candle closed at 25,540, still above the PE level 25,533, so a close below it buys.
        List<Candle> b = List.of(bar(YDAY, 9, 15, 25580, 25600, 25533, 25560), bar(YDAY, 15, 25, 25560, 25600, 25550, 25563),
                bar(TODAY, 9, 15, 25530, 25579, 25488, 25500), bar(TODAY, 9, 20, 25500, 25560, 25530, 25540));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "PE"), b, TODAY, 25540.0))
                .containsExactly(new StrategyStatusService.Trigger("PE", 25533, 7, 25600.0, null, INSIDE, "09:20", 25540.0));
    }

    @Test
    void theStateIsUnknownForEntryCandlesThatAreNotFiveMinute() {
        // With 3-minute entry candles the engine looks at other candles than these, so no state is claimed.
        List<Candle> b = List.of(bar(YDAY, 9, 15, 25580, 25600, 25533, 25560), bar(YDAY, 15, 25, 25560, 25600, 25550, 25563),
                bar(TODAY, 9, 15, 25530, 25579, 25488, 25500));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "PE", "entryCandleMinutes", "3"), b, TODAY, 25504.0))
                .containsExactly(new StrategyStatusService.Trigger("PE", 25533, -29, 25600.0, null, UNKNOWN, null, null));
    }

    @Test
    void aCloseExactlyOnTheLevelStillCountsAsInside() {
        // The engines test <= and >= against the level: a 09:20 close of exactly 26,000 (CE) or 25,800 (PE) is still inside.
        List<Candle> b = List.of(bar(YDAY, 9, 15, 25850, 26000, 25800, 25950), bar(YDAY, 15, 25, 25950, 25960, 25890, 25900),
                bar(TODAY, 9, 15, 25900, 25920, 25880, 25910), bar(TODAY, 9, 20, 25910, 26000, 25800, 26000));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH"), b, TODAY, 26000.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 26000, 0, 25800.0, null, INSIDE, "09:20", 26000.0),
                        new StrategyStatusService.Trigger("PE", 25800, 200, 26000.0, null, INSIDE, "09:20", 26000.0));
        List<Candle> onLow = List.of(bar(YDAY, 9, 15, 25850, 26000, 25800, 25950), bar(YDAY, 15, 25, 25950, 25960, 25890, 25900),
                bar(TODAY, 9, 15, 25900, 25920, 25880, 25910), bar(TODAY, 9, 20, 25910, 25920, 25800, 25800));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "PE"), onLow, TODAY, 25800.0))
                .containsExactly(new StrategyStatusService.Trigger("PE", 25800, 0, 26000.0, null, INSIDE, "09:20", 25800.0));
    }

    @Test
    void theBreakBufferIsTheLevelTheStateIsCheckedAgainst() {
        // breakBufferPoints 10: CE needs a close above 26,010. A 09:20 close of 26,015 is past it, so not armed.
        List<Candle> b = List.of(bar(YDAY, 9, 15, 25850, 26000, 25800, 25950), bar(YDAY, 15, 25, 25950, 25960, 25890, 25900),
                bar(TODAY, 9, 15, 25900, 25920, 25880, 25910), bar(TODAY, 9, 20, 25910, 26020, 25900, 26015));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "CE", "breakBufferPoints", "10"), b, TODAY, 26015.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 26010, -5, 25800.0, null, NOT_ARMED, "09:20", 26015.0));
    }

    @Test
    void theOpeningRangeBaselineMovesToTheLatestClosedCandleOfTheDay() {
        // referenceMinutes 15: the range is 09:15-09:30, but the engine keeps walking the day's candles after it, so the
        // baseline is the latest closed candle: 09:25 while the 09:30 candle is not in yet, 09:30 once it is.
        List<Candle> b = List.of(bar(TODAY, 9, 15, 25900, 25920, 25880, 25910), bar(TODAY, 9, 20, 25905, 25930, 25900, 25925),
                bar(TODAY, 9, 25, 25925, 25928, 25890, 25900));
        assertThat(StrategyStatusService.triggers(p("referenceMinutes", "15"), b, TODAY, 25900.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 25930, 30, 25905.0, null, INSIDE, "09:25", 25900.0),
                        new StrategyStatusService.Trigger("PE", 25880, 20, 25905.0, null, INSIDE, "09:25", 25900.0));
        List<Candle> later = new java.util.ArrayList<>(b);
        later.add(bar(TODAY, 9, 30, 25900, 25910, 25890, 25895));
        assertThat(StrategyStatusService.triggers(p("referenceMinutes", "15"), later, TODAY, 25895.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 25930, 35, 25905.0, null, INSIDE, "09:30", 25895.0),
                        new StrategyStatusService.Trigger("PE", 25880, 15, 25905.0, null, INSIDE, "09:30", 25895.0));
    }

    @Test
    void referenceTimeOnlyMovesTheOpeningRangeNotPreviousDayOrCpr() {
        // The previous-day and CPR engines always use the 09:15 candle, so a referenceTime there is ignored.
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "PE", "referenceTime", "10:45"), bars, TODAY, 25950.0))
                .containsExactly(new StrategyStatusService.Trigger("PE", 25800, 150, 26000.0, null, INSIDE, "09:20", 25950.0));
    }

    @Test
    void beforeTheReferenceCandleClosesTheStateIsWaitingNotPastIt() {
        List<Candle> yesterdayOnly = List.of(bar(YDAY, 9, 15, 25850, 26000, 25800, 25950), bar(YDAY, 15, 25, 25950, 25960, 25890, 25900));
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH"), yesterdayOnly, TODAY, 25850.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 26000, 150, 25800.0, null, WAITING_REFERENCE, null, null),
                        new StrategyStatusService.Trigger("PE", 25800, 50, 26000.0, null, WAITING_REFERENCE, null, null));
    }

    @Test
    void cprWithThreeMinuteEntriesIsUnknownAndClaimsNoBaseline() {
        assertThat(StrategyStatusService.triggers(p("referenceMode", "CPR", "directions", "CE", "entryCandleMinutes", "3"), bars, TODAY, 25950.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 26000, 50, 25900.0, null, UNKNOWN, null, null));
    }

    @Test
    void theClosedNoteSaysWhyALevelNeverArmed() {
        var notArmed = new StrategyStatusService.Trigger("PE", 25533, -29, 25600.0, null, NOT_ARMED, "09:15", 25500.0);
        assertThat(StrategyStatusService.closedNote(java.time.LocalTime.of(14, 0), List.of(notArmed)))
                .isEqualTo("Entry window closed at 14:00. Not armed today: the 09:15 candle closed at 25,500, below 25,533.");
        assertThat(StrategyStatusService.closedNote(java.time.LocalTime.of(14, 0), List.of()))
                .isEqualTo("Entry window closed at 14:00");
    }

    @Test
    void aLevelInsideButBeforeTheEntryWindowIsNotYetBuyable() {
        // entryFrom 09:30: the 09:20 candle closes at 09:25, and the next candle starts at 09:25, before the window.
        // A close through the level on that candle would not buy, so the state is BEFORE_WINDOW, not INSIDE.
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "entryFrom", "09:30"), bars, TODAY, 25950.0))
                .containsExactly(new StrategyStatusService.Trigger("CE", 26000, 50, 25800.0, null, BEFORE_WINDOW, null, null),
                        new StrategyStatusService.Trigger("PE", 25800, 150, 26000.0, null, BEFORE_WINDOW, null, null));
    }

    @Test
    void triggersLeaveOutTheSideTheEnginesFiltersRuleOut() {
        // #697 on 14 Dec: yesterday green, prevCandleConfirms → the engine allows CE only; no PE line.
        var ceOnly = new NiftyOpeningBreakoutEngine.DaySides(TODAY, true, false, null, "yesterday didn't close red (PE needs a red day)");
        assertThat(StrategyStatusService.triggers(p(), bars, TODAY, 25950.0, ceOnly))
                .extracting(StrategyStatusService.Trigger::side).containsExactly("CE");
        var peOnly = new NiftyOpeningBreakoutEngine.DaySides(TODAY, false, true, "yesterday didn't close green (CE needs a green day)", null);
        assertThat(StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY"), bars, TODAY, 25950.0, peOnly))
                .extracting(StrategyStatusService.Trigger::side).containsExactly("PE");
        // No side filter ruled anything out: both lines.
        assertThat(StrategyStatusService.triggers(p(), bars, TODAY, 25950.0, null)).hasSize(2);
    }

    @Test
    void sidesOffSayWhichSideIsOffAndWhy() {
        var ceOnly = new NiftyOpeningBreakoutEngine.DaySides(TODAY, true, false, null, "yesterday didn't close red (PE needs a red day)");
        assertThat(StrategyStatusService.sidesOff(ceOnly)).containsExactly("PE off today: yesterday didn't close red (PE needs a red day)");
        assertThat(StrategyStatusService.sidesOff(null)).isEmpty();
        // A side never allowed by directions (no reason) isn't reported as off.
        assertThat(StrategyStatusService.sidesOff(new NiftyOpeningBreakoutEngine.DaySides(TODAY, true, false, null, null))).isEmpty();
    }

    @Test
    void aGapThatHasFilledDropsThatSidesBuyLine() {
        LocalDate prev = TODAY.minusDays(1);
        com.tradeanalysis.common.indicator.Params p = new com.tradeanalysis.common.indicator.Params(Map.of("skipIfGapFilled", "true"));
        // Gap up: yesterday closed 25,900, today opened 26,000; the 09:20 candle traded back down to 25,890.
        List<Candle> filled = List.of(bar(prev, 15, 25, 25900, 25900, 25900, 25900), bar(TODAY, 9, 15, 26000, 26020, 25950, 25960),
                bar(TODAY, 9, 20, 25960, 25970, 25890, 25920));
        var s = StrategyStatusService.withGapFilled(null, p, filled, TODAY);
        assertThat(s.ce()).isFalse();
        assertThat(s.pe()).isTrue();
        assertThat(StrategyStatusService.sidesOff(s))
                .containsExactly("CE off today: the gap up filled back to yesterday's last price 25,900, so no CE for the rest of the day");
        // Seen on 1-minute candles before the 5-minute one closes (as the engine does with 3-minute entries).
        var early = StrategyStatusService.withGapFilled(null, p, filled.subList(0, 2),
                List.of(bar(TODAY, 9, 20, 25960, 25965, 25895, 25910)), TODAY);
        assertThat(early.ce()).isFalse();
        // A previous-day strategy with no directions trades PE only: a gap-down fill leaves it no side.
        var prevDay = new com.tradeanalysis.common.indicator.Params(Map.of("skipIfGapFilled", "true", "referenceMode", "PREVIOUS_DAY"));
        List<Candle> down = List.of(bar(prev, 15, 25, 25900, 25900, 25900, 25900), bar(TODAY, 9, 15, 25800, 25910, 25790, 25880));
        var none = StrategyStatusService.withGapFilled(null, prevDay, down, TODAY);
        assertThat(none.ce()).isFalse();
        assertThat(none.pe()).isFalse();
        // A lagging 1-minute feed (no fill in it yet, and missing 09:15): the 5-minute candles still show the fill,
        // and the gap's direction comes from their 09:15 open.
        var lagging = StrategyStatusService.withGapFilled(null, p, filled, List.of(bar(TODAY, 9, 16, 25990, 26000, 25980, 25985)), TODAY);
        assertThat(lagging.ce()).isFalse();
        // Before 09:20 with no 5-minute candle and a 1-minute feed that starts late, the gap's direction isn't known: sides unchanged.
        var noOpen = List.of(bar(TODAY, 9, 16, 25990, 26000, 25880, 25885));
        assertThat(StrategyStatusService.withGapFilled(null, p, List.of(filled.get(0)), noOpen, TODAY)).isNull();
        // Not filled yet: nothing changes; without the setting, nothing changes either.
        assertThat(StrategyStatusService.withGapFilled(null, p, filled.subList(0, 2), TODAY)).isNull();
        assertThat(StrategyStatusService.withGapFilled(null, new com.tradeanalysis.common.indicator.Params(Map.of()), filled, TODAY)).isNull();
        // An earlier side filter's reason is kept.
        var peOff = new NiftyOpeningBreakoutEngine.DaySides(TODAY, true, false, null, "yesterday didn't close red (PE needs a red day)");
        assertThat(StrategyStatusService.sidesOff(StrategyStatusService.withGapFilled(peOff, p, filled, TODAY))).hasSize(2);
    }

    @Test
    void noSideLeftWhenEverySideTheStrategyTradesIsRuledOut() {
        var both = new com.tradeanalysis.common.indicator.Params(Map.of());
        var ceOnly = new com.tradeanalysis.common.indicator.Params(Map.of("directions", "CE"));
        var prevDay = new com.tradeanalysis.common.indicator.Params(Map.of("referenceMode", "PREVIOUS_DAY"));   // PE only
        // WITH_GAP on a day without a gap: both sides off.
        var noGap = new NiftyOpeningBreakoutEngine.DaySides(TODAY, false, false,
                "today didn't gap up (CE trades only on a gap-up day)", "today didn't gap down (PE trades only on a gap-down day)");
        assertThat(StrategyStatusService.noSideLeft(both, noGap)).isTrue();
        // One side off, the other still open.
        var peOff = new NiftyOpeningBreakoutEngine.DaySides(TODAY, true, false, null, "yesterday didn't close red (PE needs a red day)");
        assertThat(StrategyStatusService.noSideLeft(both, peOff)).isFalse();
        // A CE-only strategy whose CE is off has nothing left, even though PE (never traded) reads as open.
        var ceOff = new NiftyOpeningBreakoutEngine.DaySides(TODAY, false, true, "yesterday didn't close green (CE needs a green day)", null);
        assertThat(StrategyStatusService.noSideLeft(ceOnly, ceOff)).isTrue();
        // The PE-only previous-day default: PE off is everything.
        assertThat(StrategyStatusService.noSideLeft(prevDay, peOff)).isTrue();
        assertThat(StrategyStatusService.noSideLeft(both, null)).isFalse();
    }

    @Test
    void theDaysMaxLossStopsTheStrategyAndClearsItsLevels() {
        Instant now = TODAY.atTime(10, 2).atZone(IST).toInstant();
        StrategyStatusService svc = new StrategyStatusService(null, null, null, null, null, Clock.fixed(now, IST), null, 5);
        com.tradeanalysis.strategy.model.Strategy s = org.mockito.Mockito.mock(com.tradeanalysis.strategy.model.Strategy.class);
        org.mockito.Mockito.when(s.getId()).thenReturn(142L);
        org.mockito.Mockito.when(s.getName()).thenReturn("ORB");
        org.mockito.Mockito.when(s.getParameters()).thenReturn(Map.of());
        svc.cache.put(142L, new StrategyStatusService.Engine(now, 25900.0, List.of(), null, null, null, List.of(), List.of(), false));
        var waiting = svc.status(s, TradingMode.LIVE, List.of(), now, null, false);
        assertThat(waiting.state()).isEqualTo(StrategyStatusService.State.WAITING);
        var stopped = svc.status(s, TradingMode.LIVE, List.of(), now, null, true);
        assertThat(stopped.state()).isEqualTo(StrategyStatusService.State.STOPPED);
        assertThat(stopped.triggers()).isEmpty();   // no level is live for the rest of the day
        assertThat(stopped.note()).isEqualTo("Max day loss reached: stopped for the day");
    }

    @Test
    void theMaxDayLossStopsOnlyTheModeItClosedIn() {
        LivePosition paper = new LivePosition(1L, 7L, TODAY, TradingMode.PAPER, "CE", "NIFTY26N0324150CE", 130,
                TODAY.atTime(9, 20).atZone(IST).toInstant(), 24190, 24115.0);
        paper.closed(null, 24100.0, "MAX_DAY_LOSS", -3900.0, null);
        assertThat(StrategyStatusService.maxDayLossHit(List.of(paper), TradingMode.PAPER)).isTrue();
        assertThat(StrategyStatusService.maxDayLossHit(List.of(paper), TradingMode.LIVE)).isFalse();   // a paper stop does not stop live
        LivePosition open = new LivePosition(1L, 7L, TODAY, TradingMode.LIVE, "CE", "NIFTY26N0324150CE", 130,
                TODAY.atTime(9, 20).atZone(IST).toInstant(), 24190, 24115.0);
        assertThat(StrategyStatusService.maxDayLossHit(List.of(open), TradingMode.LIVE)).isFalse();   // an open position is not a stop
        LivePosition byStop = new LivePosition(1L, 7L, TODAY, TradingMode.LIVE, "CE", "NIFTY26N0324150CE", 130,
                TODAY.atTime(9, 20).atZone(IST).toInstant(), 24190, 24115.0);
        byStop.closed(null, 24100.0, "SL_HIT", -1000.0, null);
        assertThat(StrategyStatusService.maxDayLossHit(List.of(byStop), TradingMode.LIVE)).isFalse();   // an ordinary stop is not the day's max loss
    }

    @Test
    void noSideLeftReadsNoTradeToday() {
        Instant now = TODAY.atTime(10, 2).atZone(IST).toInstant();
        StrategyStatusService svc = new StrategyStatusService(null, null, null, null, null, Clock.fixed(now, IST), null, 5);
        com.tradeanalysis.strategy.model.Strategy s = org.mockito.Mockito.mock(com.tradeanalysis.strategy.model.Strategy.class);
        org.mockito.Mockito.when(s.getId()).thenReturn(141L);
        org.mockito.Mockito.when(s.getName()).thenReturn("ORB");
        org.mockito.Mockito.when(s.getParameters()).thenReturn(Map.of("skipIfGapFilled", "true"));
        List<String> off = List.of("CE off today: the gap up filled back to yesterday's last price 25,900, so no CE for the rest of the day",
                "PE off today: yesterday didn't close red (PE needs a red day)");
        svc.cache.put(141L, new StrategyStatusService.Engine(now, 25900.0, List.of(), null, null, null, List.of(), off, true));
        var st = svc.status(s, TradingMode.PAPER, List.of(), now, null);
        assertThat(st.state()).isEqualTo(StrategyStatusService.State.NO_TRADE_TODAY);
        assertThat(st.note()).isEqualTo("No trade today. CE: the gap up filled back to yesterday's last price 25,900. "
                + "PE: yesterday didn't close red (PE needs a red day).");
        // With a side still open it keeps waiting.
        svc.cache.put(141L, new StrategyStatusService.Engine(now, 25900.0, List.of(), null, null, null, List.of(), off.subList(1, 2), false));
        assertThat(svc.status(s, TradingMode.PAPER, List.of(), now, null).state()).isEqualTo(StrategyStatusService.State.WAITING);
    }

    @Test
    void aZeroTargetOrTrailIsAbsentNotZero() {
        LivePosition p = new LivePosition(131L, 7L, TODAY, TradingMode.LIVE, "PE", "NIFTY26N1725250PE", 130,
                TODAY.atTime(9, 25).atZone(IST).toInstant(), 25145.7, 25205.7);
        p.closed(null, 25099.05, "EOD_SQUAREOFF", 2600.0, null);
        var c = StrategyStatusService.closedTrades(List.of(p), Map.of("targetPoints", "0", "trailAfterPoints", "0", "trailMinutes", "0"));
        assertThat(c.get(0).targetPoints()).isNull();
        assertThat(c.get(0).trailAfterPoints()).isNull();
    }

    @Test
    void aClosedTradeCarriesItsPremiumsStopsAndTheStrategysTargetAndTrail() {
        LivePosition p = new LivePosition(131L, 7L, TODAY, TradingMode.LIVE, "PE", "NIFTY26N1725250PE", 130,
                TODAY.atTime(9, 25).atZone(IST).toInstant(), 25145.7, 25205.7);   // opened with the 25,205.7 stop
        p.tightenStop(25175.0, TODAY.atTime(10, 0).atZone(IST).toInstant());   // then trailed
        p.closed(null, 25099.05, "TARGET_HIT", 2600.0, "Target hit");
        var c = StrategyStatusService.closedTrades(List.of(p), Map.of("targetPoints", "100", "trailAfterPoints", "80", "trailMinutes", "15"));
        assertThat(c.get(0).initialStop()).isEqualTo(25205.7);
        assertThat(c.get(0).trailedStop()).isEqualTo(25175.0);
        assertThat(c.get(0).targetPoints()).isEqualTo(100.0);
        assertThat(c.get(0).trailAfterPoints()).isEqualTo(80.0);
        assertThat(c.get(0).trailMinutes()).isEqualTo(15);
    }

    @Test
    void closedTradesAreTodaysClosedPositionsOldestFirst() {
        LivePosition open = position();
        LivePosition later = new LivePosition(131L, 7L, TODAY, TradingMode.PAPER, "CE", "NIFTY26N1725250CE", 130,
                TODAY.atTime(11, 0).atZone(IST).toInstant(), 25330.0, 25300.0);
        later.closed(null, 25300.0, "SL_HIT", -3900.0, null);
        LivePosition earlier = new LivePosition(131L, 7L, TODAY, TradingMode.PAPER, "PE", "NIFTY26N1725250PE", 130,
                TODAY.atTime(9, 35).atZone(IST).toInstant(), 25300.0, 25350.0);
        earlier.closed(null, 25260.0, "TARGET_HIT", 2600.0, null);
        LivePosition refused = new LivePosition(131L, 7L, TODAY, TradingMode.PAPER, "PE", null, 0,
                TODAY.atTime(10, 0).atZone(IST).toInstant(), 25280.0, 25330.0);
        refused.failed("rejected");
        var c = StrategyStatusService.closedTrades(List.of(open, later, refused, earlier));
        assertThat(c).extracting(StrategyStatusService.ClosedTrade::optionType).containsExactly("PE", "CE");   // oldest first, no FAILED
        assertThat(c.get(0).entrySpot()).isEqualTo(25300.0);
        assertThat(c.get(0).exitSpot()).isEqualTo(25260.0);
        assertThat(c.get(0).exitReason()).isEqualTo("TARGET_HIT");
        assertThat(c.get(0).exitText()).isEqualTo("Target hit");
        assertThat(c.get(0).mode()).isEqualTo(TradingMode.PAPER);   // the trade's own mode
    }

    @Test
    void aPaperTradeClosedBeforeASwitchToLiveStillShows() {
        Instant now = TODAY.atTime(11, 2).atZone(IST).toInstant();
        var configs = org.mockito.Mockito.mock(StrategyLiveConfigRepository.class);
        var positions = org.mockito.Mockito.mock(LivePositionRepository.class);
        var strategies = org.mockito.Mockito.mock(com.tradeanalysis.strategy.service.StrategyService.class);
        StrategyLiveConfig cfg = new StrategyLiveConfig(131L, 7L);
        cfg.set(TradingMode.LIVE, null);   // switched to live after the paper trade
        com.tradeanalysis.strategy.model.Strategy s = org.mockito.Mockito.mock(com.tradeanalysis.strategy.model.Strategy.class);
        org.mockito.Mockito.when(s.getId()).thenReturn(131L);
        org.mockito.Mockito.when(s.getName()).thenReturn("Continuation");
        org.mockito.Mockito.when(s.getParameters()).thenReturn(Map.of("entryUntil", "14:00"));
        LivePosition paper = new LivePosition(131L, 7L, TODAY, TradingMode.PAPER, "CE", "NIFTY26N1725250CE", 130,
                TODAY.atTime(9, 35).atZone(IST).toInstant(), 25300.0, 25250.0);
        paper.closed(null, 25360.0, "TARGET_HIT", 3000.0, null);
        org.mockito.Mockito.when(configs.findByUserId(7L)).thenReturn(List.of(cfg));
        org.mockito.Mockito.when(positions.findByTradeDateAndUserIdOrderByOpenedAtDesc(TODAY, 7L)).thenReturn(List.of(paper));
        org.mockito.Mockito.when(strategies.load(131L)).thenReturn(s);
        StrategyStatusService svc = new StrategyStatusService(configs, positions, strategies, null, null, Clock.fixed(now, IST), null, 5);
        svc.cache.put(131L, new StrategyStatusService.Engine(now, 25900.0, List.of(), null, null, null, List.of()));
        var st = svc.forUser(7L).get(0);
        assertThat(st.state()).isEqualTo(StrategyStatusService.State.WAITING);   // the paper trade doesn't end the live day
        assertThat(st.closed()).extracting(StrategyStatusService.ClosedTrade::mode).containsExactly(TradingMode.PAPER);
    }

    @Test
    void aPullbackStrategyWaitsUntilItsSetupIsFinal() {
        Instant now = TODAY.atTime(11, 2).atZone(IST).toInstant();
        StrategyStatusService svc = new StrategyStatusService(null, null, null, null, null, Clock.fixed(now, IST), null, 5);
        com.tradeanalysis.strategy.model.Strategy s = org.mockito.Mockito.mock(com.tradeanalysis.strategy.model.Strategy.class);
        org.mockito.Mockito.when(s.getId()).thenReturn(140L);
        org.mockito.Mockito.when(s.getName()).thenReturn("Pullback");
        org.mockito.Mockito.when(s.getParameters()).thenReturn(Map.of("referenceMode", "PULLBACK", "entryUntil", "14:00"));
        for (String still : List.of("Waiting for the opening range to complete", "The opening range didn't break before 14:00",
                "No pullback into the 38–62% zone turned back before 14:00")) {
            svc.cache.put(140L, new StrategyStatusService.Engine(now, 25900.0, List.of(), "NO_TRADE", still, null, List.of()));
            assertThat(svc.status(s, TradingMode.PAPER, List.of(), now, null).state()).as(still).isEqualTo(StrategyStatusService.State.WAITING);
        }
        svc.cache.put(140L, new StrategyStatusService.Engine(now, 25900.0, List.of(), "NO_TRADE",
                "The pullback went past 80% of the leg: setup cancelled", null, List.of()));
        assertThat(svc.status(s, TradingMode.PAPER, List.of(), now, null).state()).isEqualTo(StrategyStatusService.State.NO_TRADE_TODAY);
    }

    @Test
    void sideNotesShowOnlyWhileWaiting() {
        Instant now = TODAY.atTime(11, 2).atZone(IST).toInstant();
        StrategyStatusService svc = new StrategyStatusService(null, null, null, null, null, Clock.fixed(now, IST), null, 5);
        com.tradeanalysis.strategy.model.Strategy s = org.mockito.Mockito.mock(com.tradeanalysis.strategy.model.Strategy.class);
        org.mockito.Mockito.when(s.getId()).thenReturn(131L);
        org.mockito.Mockito.when(s.getName()).thenReturn("10:00-11:00 continuation");
        org.mockito.Mockito.when(s.getParameters()).thenReturn(Map.of("entryUntil", "14:00"));
        List<String> off = List.of("PE off today: yesterday didn't close red (PE needs a red day)");
        svc.cache.put(131L, new StrategyStatusService.Engine(now, 25900.0, List.of(new StrategyStatusService.Trigger("CE", 25948, 48)),
                null, null, null, List.of(), off));
        var waiting = svc.status(s, TradingMode.LIVE, List.of(), now, null);
        assertThat(waiting.state()).isEqualTo(StrategyStatusService.State.WAITING);
        assertThat(waiting.sidesOff()).isEqualTo(off);
        var inTrade = svc.status(s, TradingMode.LIVE, List.of(position()), now, null);
        assertThat(inTrade.state()).isEqualTo(StrategyStatusService.State.IN_TRADE);
        assertThat(inTrade.sidesOff()).isEmpty();
    }

    @Test
    void emaCrossAndGapFillHaveNoFixedLevel() {
        assertThat(StrategyStatusService.triggers(p("referenceMode", "EMA_CROSS"), bars, TODAY, 25950.0)).isEmpty();
        assertThat(StrategyStatusService.triggers(p("referenceMode", "GAP_FILL"), bars, TODAY, 25950.0)).isEmpty();
    }

    @Test
    void exitReasonsReadAsSentences() {
        assertThat(StrategyStatusService.readable("TARGET_HIT")).isEqualTo("Target hit");
        assertThat(StrategyStatusService.readable("STOPPED_BY_USER")).isEqualTo("Closed by you");
        // A stop's P&L says how it ended: in profit, at cost (₹0 after rounding), or a plain loss.
        LivePosition trailed = position();
        trailed.closed(null, 25300.0, "SL_HIT", 1200.0, null);
        assertThat(StrategyStatusService.readable(trailed)).isEqualTo("Stop hit in profit");
        LivePosition atCost = position();
        atCost.closed(null, 25254.6, "SL_HIT", 0.3, null);
        assertThat(StrategyStatusService.readable(atCost)).isEqualTo("Stopped at cost");
        assertThat(StrategyStatusService.readable("FAILED_BREAKOUT")).isEqualTo("Failed breakout");   // no "Closed:" prefix
        LivePosition stopped = position();
        stopped.closed(null, 25200.0, "SL_HIT", -1500.0, null);
        assertThat(StrategyStatusService.readable(stopped)).isEqualTo("Stop hit");
    }

    static Instant at(int h, int m) { return TODAY.atTime(h, m).atZone(IST).toInstant(); }

    @Test
    void aSignalBeforeTheStrategyWasSwitchedOnEndsItsDayInsteadOfWaiting() {
        Duration delay = Duration.ofMinutes(5);
        // #161 on 18 Nov: the 09:35 candle closed below yesterday's low at 09:40; switched on at 11:35; now 11:41.
        assertThat(StrategyStatusService.missedSignals(List.of(at(9, 40)), 1, delay, at(11, 41), at(11, 35)))
                .isEqualTo("Today’s signal came at 09:40, before this strategy was switched on at 11:35. "
                        + "It takes one trade a day, so it trades again on the next trading day.");
        // Switched on before the signal, but no order went out (kill switch, day-loss limit...).
        assertThat(StrategyStatusService.missedSignals(List.of(at(9, 40)), 1, delay, at(11, 41), at(9, 0)))
                .startsWith("Today’s signal came at 09:40, and no order went out for it then.");
    }

    @Test
    void aFreshSignalOrATradeStillToComeKeepsItWaiting() {
        Duration delay = Duration.ofMinutes(5);
        assertThat(StrategyStatusService.missedSignals(List.of(), 1, delay, at(11, 41), at(11, 35))).isNull();          // no signal yet
        assertThat(StrategyStatusService.missedSignals(List.of(at(11, 40)), 1, delay, at(11, 43), at(11, 35))).isNull(); // runner can still enter
        assertThat(StrategyStatusService.missedSignals(List.of(at(9, 40)), 2, delay, at(11, 41), at(11, 35))).isNull();  // a 2nd trade may come
        assertThat(StrategyStatusService.missedSignals(List.of(at(9, 40), at(10, 30)), 2, delay, at(11, 41), at(11, 35)))
                .startsWith("Today’s 2 signals came at 09:40, 10:30, before this strategy was switched on at 11:35. It takes up to 2 trades a day");
    }

    @Test
    void fixedStopModesTakeOneTradeADayTheOpeningRangeItsMaxTradesPerDay() {
        assertThat(StrategyStatusService.maxTradesPerDay(p("referenceMode", "PREVIOUS_DAY", "maxTradesPerDay", "3"))).isEqualTo(1);
        assertThat(StrategyStatusService.maxTradesPerDay(p("referenceMode", "CPR"))).isEqualTo(1);
        assertThat(StrategyStatusService.maxTradesPerDay(p())).isEqualTo(2);
        assertThat(StrategyStatusService.maxTradesPerDay(p("maxTradesPerDay", "1"))).isEqualTo(1);
    }

    @Test
    void triggersPushATightStopOutToTheMinimum() {
        // Previous day: the uncapped stops are yesterday's other side, 200 points from the trigger levels (25800 for the
        // CE at 26000, 26000 for the PE at 25800). A 250-point minimum moves them to 25750 and 26050; targets unchanged.
        var t = StrategyStatusService.triggers(p("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "minStopPoints", "250", "targetPoints", "50"), bars, TODAY, 25950.0);
        assertThat(t).hasSize(2);
        assertThat(t.get(0).level()).isEqualTo(26000);
        assertThat(t.get(0).stop()).isEqualTo(25750.0);
        assertThat(t.get(0).target()).isEqualTo(26050.0);
        assertThat(t.get(1).level()).isEqualTo(25800);
        assertThat(t.get(1).stop()).isEqualTo(26050.0);
        assertThat(t.get(1).target()).isEqualTo(25750.0);
    }
}

package com.tradeanalysis.strategy.describe;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** A description written by StrategyDescriber reads back to exactly the same parameters. */
class StrategyDescriberTest {

    private final StrategyDescriptionParser parser = new StrategyDescriptionParser();

    private static Map<String, String> m(String... kv) {
        Map<String, String> p = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) p.put(kv[i], kv[i + 1]);
        return p;
    }

    @Test
    void theEmaAnyGapSentenceSaysEitherWay() {
        Map<String, String> p = m("referenceMode", "EMA_CROSS", "directions", "BOTH", "fastEma", "9", "slowEma", "21", "gapFilter", "ANY_GAP", "gapPct", "0.5");
        assertThat(StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p)).contains("Opens at least 0.5% away from the previous close, either way.");
    }

    @Test
    void anEmaGapWithAPointsSettingOfZeroIsStillDescribedInPercent() {
        Map<String, String> p = m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "gapFilter", "GAP_UP", "gapPct", "0.5", "gapPoints", "0");
        String text = StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p);
        assertThat(text).contains("Only on gap-up days of 0.5% or more.").doesNotContain("points");
    }

    @Test
    void aSizeWithNoFilterIsNotDescribed() {
        Map<String, String> p = m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "gapFilter", "NONE", "gapPct", "0.5");
        assertThat(StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p)).doesNotContain("Gap size");
    }

    @Test
    void aFilterWithNoSizeComesBackWithTheDefaultSize() {
        // Normalisation, not a behaviour change: the text says 0.2%, and reading it back stores that size explicitly.
        String text = StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "gapFilter", "GAP_UP"));
        assertThat(text).contains("of 0.2% or more");
    }

    @Test
    void anOpeningGapFilterWithNoSizeAlsoReadsAsTheDefaultPointTwoPercent() {
        Map<String, String> p = m("directions", "CE", "gapFilter", "GAP_UP");
        assertThat(StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p)).contains("Only on gap-up days of 0.2% or more.");
    }

    @Test
    void anEmaGapFilterWithNoSizeReadsAsTheDefaultPointTwoPercent() {
        Map<String, String> p = m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "gapFilter", "GAP_UP");
        assertThat(StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p)).contains("Only on gap-up days of 0.2% or more.");
        Map<String, String> blank = m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "gapFilter", "GAP_UP", "gapPct", " ");
        assertThat(StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", blank)).contains("of 0.2% or more");
    }

    private void roundTrip(String type, Map<String, String> p) {
        String d = StrategyDescriber.describe(type, p);
        var r = parser.parse(d);
        assertThat(r.type()).as(d).isEqualTo(type);
        assertThat(r.parameters()).as(d).isEqualTo(p);
        assertThat(r.warnings()).as(d).isEmpty();
    }

    static final String B = "NIFTY_OPENING_BREAKOUT";

    @Test
    void smcCrtFarSideAndSizeReferenceRoundTrip() {
        roundTrip(B, m("referenceMode", "SMC_CRT", "directions", "BOTH", "farSideRule", "CLOSE_BEYOND", "displacementSizeRef", "SWEEP"));
    }

    @Test
    void smcCrtSettingsRoundTripThroughTheDescription() {
        roundTrip(B, m("referenceMode", "SMC_CRT", "directions", "BOTH", "entryUntil", "13:00", "minGapPoints", "5",
                "displacementBody", "0.6", "displacementRange", "1", "stopBufferPoints", "5", "maxRiskPoints", "60", "minRewardRisk", "2"));
        assertThat(StrategyDescriber.describe(B, m("referenceMode", "SMC_CRT", "directions", "CE")))
                .contains("SMC + CRT: sweep of the 09:15–10:15 range").contains("Stop beyond the sweep.");
    }

    @Test
    void rangeFiltersAreDescribedAndReadBack() {
        // #592's settings: a 12:00 reference range of 45 minutes, at least 60 points wide, after a session of at most 350.
        Map<String, String> p = m("referenceTime", "12:00", "referenceMinutes", "45", "directions", "BOTH", "initialStop", "MIDPOINT",
                "minRangePoints", "60", "prevRangeMaxPoints", "350", "failedBreakoutPoints", "20", "maxStopPoints", "60", "lots", "2");
        String d = StrategyDescriber.describe(B, p);
        assertThat(d).contains("Reference range 45 minutes.").contains("Skip ranges under 60 points.")
                .contains("Skip the day after a session wider than 350 points.");
        roundTrip(B, p);
        roundTrip(B, m("directions", "PE", "referenceMinutes", "15", "maxRangePoints", "120", "minRangePoints", "40", "targetR", "2"));
        // 0 switches them off and isn't written.
        assertThat(StrategyDescriber.describe(B, m("directions", "CE", "minRangePoints", "0", "prevRangeMaxPoints", "0")))
                .doesNotContain("Skip ranges under").doesNotContain("Skip the day after");
    }

    @Test
    void entryGuards() {
        roundTrip(B, m("directions", "CE", "gapFilter", "GAP_UP", "gapPct", "0.1", "skipIfGapFilled", "true", "maxSwingPoints", "150",
                "targetPoints", "100", "lots", "2"));
        roundTrip(B, m("directions", "CE", "maxSwingPoints", "120.5", "swingMinutes", "20", "entryFrom", "09:30"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "PE", "skipIfGapFilled", "true", "maxSwingPoints", "150",
                "swingMinutes", "15", "targetPoints", "60", "entryFrom", "09:30"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "BOTH", "maxCprWidthPct", "0.2", "maxSwingPoints", "100", "targetPoints", "100"));
        roundTrip(B, m("directions", "CE", "minRvol", "1.2", "targetPoints", "100"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "minRvol", "1.5", "rvolDays", "30", "maxSwingPoints", "150",
                "targetPoints", "60"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "PE", "maxCprWidthPct", "0.2", "minRvol", "2", "rvolDays", "10", "targetPoints", "100"));
    }

    @Test
    void threeMinuteEntries() {
        roundTrip(B, m("referenceMode", "CPR", "directions", "BOTH", "maxCprWidthPct", "0.2", "targetPoints", "100", "entryCandleMinutes", "3"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "CE", "targetPoints", "60", "maxStopPoints", "100", "entryCandleMinutes", "3"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "narrowRangeDays", "7", "targetPoints", "80", "entryCandleMinutes", "3"));
        roundTrip(B, m("directions", "PE", "initialStop", "OPPOSITE", "referenceMinutes", "15", "targetR", "2", "maxRangePoints", "120",
                "prevCandleConfirms", "true", "trailAfterPoints", "100", "trailMinutes", "10", "entryCandleMinutes", "3"));
        roundTrip(B, m("gapPct", "0.1", "gapFilter", "GAP_UP", "directions", "CE", "initialStop", "MIDPOINT", "targetPoints", "100",
                "trailAfterPoints", "20", "trailMinutes", "10", "breakevenOnTrail", "true", "entryCandleMinutes", "3"));
        assertThat(StrategyDescriber.describe(B, m("referenceMode", "CPR", "directions", "CE", "entryCandleMinutes", "3")))
                .contains("CE only, on a 3-minute close above R1").doesNotContain("5-minute");
    }

    @Test
    void openingRangeStrategies() {
        roundTrip(B, m("gapPct", "0.1", "initialStop", "OPPOSITE", "maxStopPoints", "100", "entryUntil", "14:00", "underlying", "NIFTY",
                "gapFilter", "NOT_GAP_DOWN", "referenceMinutes", "5", "maxTradesPerDay", "1", "breakevenLockPoints", "10", "skipDays", "MON",
                "lots", "4", "breakevenOnTrail", "true", "skipMonthEndExpiry", "true", "trailAfterPoints", "40", "directions", "CE",
                "trailMinutes", "60", "costPerTrade", "85"));
        roundTrip(B, m("gapPct", "0.1", "initialStop", "OPPOSITE", "maxStopPoints", "100", "entryUntil", "11:00", "underlying", "NIFTY",
                "gapFilter", "FLAT", "referenceMinutes", "15", "maxTradesPerDay", "1", "breakevenLockPoints", "10", "breakevenOnTrail", "true",
                "lots", "4", "skipMonthEndExpiry", "true", "trailAfterPoints", "40", "directions", "BOTH", "trailMinutes", "60", "costPerTrade", "85"));
        roundTrip(B, m("initialStop", "OPPOSITE", "maxStopPoints", "250", "entryUntil", "14:00", "targetPoints", "250", "underlying", "BANKNIFTY",
                "referenceMinutes", "5", "maxTradesPerDay", "1", "breakevenLockPoints", "25", "skipDays", "WED", "trendSma", "20",
                "breakevenOnTrail", "true", "lots", "1", "trailAfterPoints", "100", "directions", "CE", "trailMinutes", "60", "costPerTrade", "85"));
        roundTrip(B, m("directions", "CE", "gapFilter", "GAP_UP", "gapPct", "0.2", "targetPoints", "100", "maxStopPoints", "60", "lots", "4",
                "referenceTime", "09:15", "trailAfterPoints", "20", "skipMonthEndExpiry", "true"));
        roundTrip(B, m("directions", "PE", "gapFilter", "GAP_DOWN", "gapPct", "0.1", "targetPoints", "80", "maxStopPoints", "40", "lots", "4"));
        roundTrip(B, m("referenceTime", "10:15", "referenceMinutes", "15", "targetPoints", "40", "failedBreakoutPoints", "10",
                "gapFilter", "GAP_DOWN", "gapPct", "0.2", "maxGapPct", "2", "skipDays", "THU,TUE", "initialStop", "MIDPOINT", "entryFrom", "10:00"));
        roundTrip(B, m("directions", "PE", "narrowRangeDays", "4", "targetPoints", "40", "maxStopPoints", "100", "trailMinutes", "0",
                "breakevenOnTrail", "true", "underlying", "NIFTY"));
        roundTrip(B, m("underlying", "BANKNIFTY", "directions", "PE", "referenceMinutes", "15", "initialStop", "OPPOSITE", "maxStopPoints", "250",
                "targetPoints", "200", "entryUntil", "14:00", "trailMinutes", "5", "trailAfterPoints", "1000", "maxTradesPerDay", "1",
                "onlyMonthEndExpiry", "true", "lots", "1", "costPerTrade", "85"));
        roundTrip(B, m("directions", "WITH_GAP", "gapFilter", "ANY_GAP", "gapPct", "0.3", "targetPoints", "0", "slippagePoints", "2"));
        // Filters on the previous session: where today opens against its range, and its colour.
        roundTrip(B, m("directions", "PE", "underlying", "NIFTY", "referenceMinutes", "30", "openVsPrevRange", "BELOW", "skipDays", "MON",
                "maxStopPoints", "60", "targetPoints", "80", "entryUntil", "12:30", "maxTradesPerDay", "1", "trailAfterPoints", "1000",
                "lots", "2", "costPerTrade", "85"));
        roundTrip(B, m("directions", "PE", "referenceMinutes", "30", "initialStop", "OPPOSITE", "prevCandleConfirms", "true", "skipDays", "MON",
                "maxStopPoints", "80", "targetPoints", "80", "entryUntil", "12:30", "maxTradesPerDay", "1", "trailAfterPoints", "1000", "lots", "2"));
        roundTrip(B, m("directions", "BOTH", "prevCandleConfirms", "true", "openVsPrevRange", "OUTSIDE", "targetPoints", "40"));
        roundTrip(B, m("directions", "CE", "prevCandleConfirms", "true", "openVsPrevRange", "ABOVE"));
        roundTrip(B, m("directions", "CE", "openVsPrevRange", "INSIDE", "gapFilter", "FLAT", "gapPct", "0.2"));
        // The widest opening range to trade on.
        roundTrip(B, m("directions", "PE", "referenceMinutes", "15", "initialStop", "OPPOSITE", "targetR", "2", "maxTradesPerDay", "1",
                "entryUntil", "14:00", "trailAfterPoints", "1000", "prevCandleConfirms", "true", "maxRangePoints", "120", "lots", "1",
                "costPerTrade", "85"));
        roundTrip(B, m("directions", "BOTH", "maxRangePoints", "87.5"));
    }

    @Test
    void cprStrategies() {
        roundTrip(B, m("lots", "4", "skipMonthEndExpiry", "true", "maxStopPoints", "60", "referenceMode", "CPR", "entryUntil", "12:30",
                "maxCprWidthPct", "0.2", "costPerTrade", "85", "targetPoints", "100"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "BOTH", "minCprWidthPct", "0.15", "maxCprWidthPct", "0.3", "maxStopPoints", "100",
                "breakevenOnTrail", "true", "trailAfterPoints", "30", "trailMinutes", "0", "skipDays", "TUE"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "CE", "minCprWidthPct", "0.1", "narrowRangeDays", "4", "excludeNarrowRangeDays", "7"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "PE", "underlying", "BANKNIFTY", "lots", "1", "skipDays", "MON"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "BOTH", "maxStopPoints", "40", "targetPoints", "80", "onlyMonthEndExpiry", "true", "lots", "4"));
    }

    @Test
    void previousDayGapFillAndEma() {
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "PE", "targetPoints", "60", "maxStopPoints", "150", "lots", "4",
                "underlying", "NIFTY", "skipMonthEndExpiry", "true", "maxTradesPerDay", "1", "skipDays", "THU"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "narrowRangeDays", "4", "excludeNarrowRangeDays", "7",
                "targetPoints", "80", "maxStopPoints", "40", "breakevenOnTrail", "true", "trailAfterPoints", "32", "trailMinutes", "0"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "CE", "underlying", "BANKNIFTY", "entryUntil", "11:00", "targetPoints", "0", "skipDays", "MON"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "lots", "2"));
        // The red-candle breakdown: yesterday's candle, trend, clean break, 2R target and the liquidity filter.
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "PE", "underlying", "NIFTY", "prevCandleConfirms", "true",
                "prevBodyMinFraction", "0.5", "prevCloseFraction", "0.33", "trendSma", "20", "breakBufferPoints", "10",
                "liquidityLookback", "20", "liquidityBodyPct", "1", "targetR", "2", "maxStopPoints", "80", "entryUntil", "12:30",
                "breakevenOnTrail", "true", "trailAfterPoints", "80", "trailMinutes", "0", "lots", "1"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "BOTH", "prevCandleConfirms", "true", "prevCloseFraction", "0.25",
                "targetR", "1.5", "liquidityLookback", "30", "liquidityBodyPct", "0.75"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "CE", "prevCandleConfirms", "true", "prevCloseFraction", "0.4",
                "breakBufferPoints", "15", "trendSma", "50", "targetPoints", "100"));
        roundTrip(B, m("referenceMode", "GAP_FILL", "directions", "PE", "underlying", "BANKNIFTY", "gapPct", "0.5", "maxGapPct", "2", "gapFillTarget", "0.5",
                "lots", "1", "skipMonthEndExpiry", "true"));
        roundTrip(B, m("referenceMode", "GAP_FILL", "directions", "CE", "gapFillTarget", "1"));
        roundTrip(B, m("referenceMode", "EMA_CROSS", "directions", "BOTH", "fastEma", "9", "slowEma", "21", "swingBars", "3", "entryFrom", "10:00",
                "breakevenOnTrail", "true", "trailAfterPoints", "20", "trailMinutes", "0", "lots", "4"));
        roundTrip(B, m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "swingBars", "3", "entryFrom", "10:00",
                "entryMode", "RETEST_BREAKOUT", "retestWindow", "12", "stopMode", "SLOW_EMA", "targetR", "2", "lots", "2"));
        for (String f : List.of("GAP_DOWN", "NOT_GAP_DOWN", "FLAT", "ANY_GAP")) {
            roundTrip(B, m("referenceMode", "EMA_CROSS", "directions", "BOTH", "fastEma", "9", "slowEma", "21", "swingBars", "3",
                    "entryFrom", "10:00", "gapFilter", f, "gapPct", "0.5", "lots", "2"));
        }
        roundTrip(B, m("referenceMode", "EMA_CROSS", "directions", "CE", "fastEma", "9", "slowEma", "21", "swingBars", "3", "entryFrom", "10:00",
                "gapFilter", "GAP_UP", "gapPct", "0.5", "lots", "2"));
        roundTrip(B, m("referenceMode", "SMA_CROSS", "directions", "BOTH", "fastSma", "20", "slowSma", "50", "swingBars", "5", "entryFrom", "09:45",
                "entryUntil", "13:00", "trailAfterPoints", "60", "trailMinutes", "15", "lots", "2"));
        roundTrip(B, m("referenceMode", "SMA_CROSS", "directions", "PE", "maxStopPoints", "40", "targetPoints", "80"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "BOTH", "rimEnd", "11:00", "cupMinPoints", "40", "cupMaxPoints", "250",
                "rimTolerance", "0.3", "handleMax", "0.5", "handleEma", "true", "stopBufferPoints", "5", "cupTarget", "1",
                "entryUntil", "14:30", "lots", "2"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "CE", "rimEnd", "10:30", "handleMax", "0.382", "targetPoints", "60",
                "maxStopPoints", "50", "trailAfterPoints", "40", "breakevenOnTrail", "true", "skipDays", "MON"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "PE", "cupMaxPoints", "0", "cupTarget", "0", "vixMin", "12"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "BOTH", "rimEnd", "11:30", "cupMinPoints", "60", "cupMaxPoints", "200",
                "rimTolerance", "0.2", "stopBufferPoints", "10", "maxPrevRangeRatio", "1.2", "prevRangeDays", "10", "lots", "2"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "CE", "maxPrevRangeRatio", "1.5"));
        roundTrip(B, m("referenceMode", "CUP_HANDLE", "directions", "PE", "maxPrevRangeRatio", "0", "prevRangeDays", "20"));
        roundTrip(B, m("referenceMode", "PULLBACK", "directions", "PE", "referenceMinutes", "15", "legMinPoints", "80",
                "pullbackMin", "0.382", "pullbackMax", "0.618", "pullbackCancel", "0.786", "stopBufferPoints", "5",
                "pullbackTarget", "LEG_LOW", "maxStopPoints", "50", "entryUntil", "14:00", "lots", "1"));
        roundTrip(B, m("referenceMode", "PULLBACK", "directions", "BOTH", "pullbackTarget", "EXTENSION", "trailAfterPoints", "40",
                "breakevenOnTrail", "true", "skipMonthEndExpiry", "true"));
        roundTrip(B, m("referenceMode", "PULLBACK", "directions", "CE", "pullbackMin", "0.5", "targetR", "2", "vixMax", "20"));
        roundTrip(B, m("directions", "PE", "referenceMinutes", "15", "initialStop", "OPPOSITE", "prevRangeSweep", "true", "targetR", "2",
                "maxStopPoints", "60", "entryUntil", "11:00", "maxTradesPerDay", "1"));
        roundTrip(B, m("directions", "BOTH", "prevRangeSweep", "true"));
    }

    @Test
    void indicatorStrategies() {
        roundTrip("SMA_CROSSOVER", m("fast", "10", "slow", "30"));
        roundTrip("RSI_THRESHOLD", m("period", "14", "oversold", "30", "overbought", "70"));
        roundTrip("MACD_SIGNAL", m("fast", "12", "slow", "26", "signal", "9"));
    }

    @Test
    void vixRange() {
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "CE", "vixMin", "12.2", "vixMax", "20", "lots", "4"));
        roundTrip(B, m("directions", "BOTH", "vixMin", "12.2", "targetPoints", "60"));
        roundTrip(B, m("referenceMode", "GAP_FILL", "directions", "BOTH", "gapPct", "0.6", "vixMax", "18"));
        roundTrip(B, m("referenceMode", "CPR", "directions", "PE", "vixMin", "11", "vixMax", "22.5", "skipDays", "THU"));
        assertThat(StrategyDescriber.describe(B, m("vixMin", "12.2", "vixMax", "20"))).contains("Only when India VIX is between 12.2 and 20.");
        assertThat(StrategyDescriber.describe(B, m("vixMin", "0"))).doesNotContain("VIX");
    }

    @Test
    void followThroughExit() {
        roundTrip(B, m("directions", "CE", "gapFilter", "NOT_GAP_DOWN", "gapPct", "0.2", "initialStop", "OPPOSITE", "maxStopPoints", "100", "skipDays", "MON",
                "trailAfterPoints", "40", "breakevenOnTrail", "true", "breakevenLockPoints", "10", "followThroughPoints", "15",
                "followThroughMinutes", "30", "lots", "4"));
        roundTrip(B, m("directions", "BOTH", "targetPoints", "60", "followThroughPoints", "12.5", "followThroughMinutes", "45"));
        assertThat(StrategyDescriber.describe(B, m("followThroughPoints", "15", "followThroughMinutes", "30")))
                .contains("Exit if not 15 points in favour within 30 minutes.");
        assertThat(parser.parse("Nifty opening range breakout. CE only. Close if it hasn't moved 20 pts in its favor in 25 mins.").parameters())
                .containsEntry("followThroughPoints", "20").containsEntry("followThroughMinutes", "25");
    }

    @Test
    void readsLikePlainEnglish() {
        assertThat(StrategyDescriber.describe(B, m("referenceMode", "CPR", "maxCprWidthPct", "0.2", "targetPoints", "100", "lots", "4")))
                .isEqualTo("Nifty CPR breakout: pivot, R1 and S1 from yesterday's high, low and close; the day must open between S1 and R1. "
                        + "CE on a 5-minute close above R1, PE below S1, once a day. CPR width at most 0.2%. Stop at the pivot. "
                        + "Target 100 points. Square-off at 15:20. 4 lots.");
    }

    @Test
    void atmStrike() {
        roundTrip(B, m("directions", "CE", "strike", "ATM", "targetPoints", "60"));
        roundTrip(B, m("referenceMode", "PREVIOUS_DAY", "directions", "PE", "strike", "ATM", "targetPoints", "60", "lots", "2"));
        assertThat(parser.parse("Nifty 15m ORB, buy ATM strike itself, target 60 points").parameters()).containsEntry("strike", "ATM");
        assertThat(parser.parse("Nifty 15m ORB, use ITM strike, target 60 points").parameters()).containsEntry("strike", "ITM");
        // Prose that only mentions the ATM strike doesn't choose it.
        assertThat(parser.parse("Nifty 15m ORB, CE one step below the ATM strike, target 60 points").parameters()).doesNotContainKey("strike");
        assertThat(parser.parse("Nifty 15m ORB, strike one step ITM of the ATM strike, target 60 points").parameters()).doesNotContainKey("strike");
    }

    @Test
    void minStopPointsRoundTripsAndIsSaidInWords() {
        // Stop at least 30 points from entry, with the cap alongside it: both settings round-trip.
        roundTrip(B, m("initialStop", "OPPOSITE", "maxStopPoints", "250", "minStopPoints", "30", "entryUntil", "14:00", "targetPoints", "250", "underlying", "BANKNIFTY"));
        assertThat(StrategyDescriber.describe(B, m("initialStop", "OPPOSITE", "maxStopPoints", "250", "minStopPoints", "30",
                "entryUntil", "14:00", "targetPoints", "250", "underlying", "NIFTY"))).contains("Stop at least 30 points from entry.");
    }

    @Test
    void zeroIsOffAndIsNotSaidAndAFractionRoundTrips() {
        String zero = StrategyDescriber.describe(B, m("initialStop", "OPPOSITE", "maxStopPoints", "250", "minStopPoints", "0",
                "entryUntil", "14:00", "targetPoints", "250", "underlying", "NIFTY"));
        assertThat(zero).doesNotContain("Stop at least");
        roundTrip(B, m("initialStop", "OPPOSITE", "maxStopPoints", "250", "minStopPoints", "0.5", "entryUntil", "14:00",
                "targetPoints", "250", "underlying", "BANKNIFTY"));
    }

    @Test
    void commonWordingsOfTheMinimumStopParse() {
        var r = parser.parse("Bank Nifty opening range breakout. Reference candle at 09:15. Both sides. Minimum stop 30 points. Square-off at 15:20. 1 lot.");
        assertThat(r.parameters()).containsEntry("minStopPoints", "30");
    }

    @Test
    void describesTheBounceFilterAndReadsItBack() {
        Map<String, String> p = new HashMap<>(Map.of("bounceHourly", "true", "referenceTime", "12:45", "referenceMinutes", "15"));
        String text = StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT", p);
        assertThat(text).contains("Bounce filter");
        assertThat(new StrategyDescriptionParser().parse(text).parameters()).containsEntry("bounceHourly", "true");
    }
}

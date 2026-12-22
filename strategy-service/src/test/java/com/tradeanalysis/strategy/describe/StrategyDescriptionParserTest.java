package com.tradeanalysis.strategy.describe;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StrategyDescriptionParserTest {

    private final StrategyDescriptionParser parser = new StrategyDescriptionParser();

    private StrategyDescriptionParser.Result parse(String d) { return parser.parse(d); }

    @Test
    void oneLotIsSingular() {
        assertThat(StrategyDescriptionParser.lots("1")).isEqualTo("1 lot");
        assertThat(StrategyDescriptionParser.lots("3")).isEqualTo("3 lots");
    }

    @Test
    void freeFormCeGapUpStrategy() {
        var r = parse("CE only on gap-up days above 0.2%, 3 lots, lot size 65, max 1 trade per day. "
                + "Trail SL on 5-min candle lows, target 80 points, no entry after 14:00, skip Thursdays, charges Rs 85 per trade.");
        assertThat(r.type()).isEqualTo("NIFTY_OPENING_BREAKOUT");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of(
                "directions", "CE", "gapFilter", "GAP_UP", "gapPct", "0.2", "lots", "3",
                "maxTradesPerDay", "1", "trailMinutes", "5", "targetPoints", "80", "entryUntil", "14:00",
                "skipDays", "THU"));
        assertThat(r.parameters()).containsEntry("costPerTrade", "85").doesNotContainKey("lotSize");
        assertThat(r.warnings()).isEmpty();
        assertThat(r.notUnderstood()).isEmpty();
        assertThat(r.suggestedName()).isEqualTo("Nifty CE Gap-Up Breakout 80 Target - 3 lots");
        assertThat(r.findings()).anySatisfy(f -> {
            assertThat(f.key()).isEqualTo("entryUntil");
            assertThat(f.text()).isEqualTo("no entry after 14:00");
        });
    }

    @Test
    void indiaVixRangeInFreeForm() {
        assertThat(parse("CE only, previous day breakout, only when VIX is between 12.2 and 20, target 60 points.").parameters())
                .containsEntry("vixMin", "12.2").containsEntry("vixMax", "20");
        assertThat(parse("Both sides. Trade if India VIX above 13. Target 60 points.").parameters())
                .containsEntry("vixMin", "13").doesNotContainKey("vixMax");
        assertThat(parse("Gap fill, both sides, gaps above 0.6%, VIX below 18.").parameters())
                .containsEntry("vixMax", "18").doesNotContainKey("vixMin");
    }

    @Test
    void peGapDownWithStopRules() {
        var r = parse("PE only when NIFTY gaps down by 0.3%. 2 lots. Trail after 20 points, breakeven on trail, lock 5 points. "
                + "Failed breakdown exit 10 points, 40pt stop cap. Skip gaps above 2%. Entries from 10:00 until 2 pm.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of(
                "directions", "PE", "gapFilter", "GAP_DOWN", "gapPct", "0.3", "lots", "2", "trailAfterPoints", "20",
                "breakevenOnTrail", "true", "breakevenLockPoints", "5", "failedBreakoutPoints", "10",
                "maxStopPoints", "40", "maxGapPct", "2"));
        assertThat(r.parameters()).containsEntry("entryFrom", "10:00").containsEntry("entryUntil", "14:00");
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void earlyExitPointsAndWindowAreRead() {
        var r = parse("Nifty midday range breakout. Both sides. Early exit 20 points against entry. Early exit window 3 candles.");
        assertThat(r.parameters()).containsEntry("earlyExitPoints", "20").containsEntry("earlyExitCandles", "3");
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void originalStrategy34DescriptionReadsBuiltInRules() {
        var r = parse("Nifty 50 first 5-min candle breakout. Ref candle 09:15-09:20 IST. Bullish close > refHigh: buy CE at ATM-50. "
                + "Bearish close < refLow: buy PE at ATM+50. ATM rounded to nearest 50. EOD square-off 15:20 IST. "
                + "Max 1 open position. Max 2 trades/day. Fresh breakout only.");
        assertThat(r.type()).isEqualTo("NIFTY_OPENING_BREAKOUT");
        assertThat(r.parameters()).containsEntry("maxTradesPerDay", "2").doesNotContainKey("directions");   // both sides = default
        assertThat(r.findings()).anySatisfy(f -> assertThat(f.note()).contains("Square-off at 15:20"));
        assertThat(r.findings()).anySatisfy(f -> assertThat(f.note()).contains("One open position"));
    }

    @Test
    void outOfRangeValuesAreWarningsNotParameters() {
        var r = parse("CE only, 500 lots, target 5000 points, no entry after 18:00");
        assertThat(r.parameters()).containsEntry("directions", "CE")
                .doesNotContainKeys("lots", "targetPoints", "entryUntil");
        assertThat(r.warnings()).hasSize(3);
        assertThat(String.join(" ", r.warnings())).contains("lots 500", "targetPoints 5000", "market hours");
    }

    @Test
    void unknownSentencesAreReturnedForTheUserToCheck() {
        var r = parse("CE only, 2 lots. Use RSI divergence from the hourly chart to confirm.");
        // "RSI" switches the type: the description mixes ideas the parser can't combine, so it is flagged
        assertThat(r.type()).isEqualTo("RSI_THRESHOLD");
        var b = parse("CE only, 2 lots. Only trade when VIX is calm and FII flows are positive.");
        assertThat(b.notUnderstood()).containsExactly("Only trade when VIX is calm and FII flows are positive");
    }

    @Test
    void conflictingValuesWarnAndKeepTheLastOne() {
        var r = parse("2 lots on Monday, 4 lots otherwise, CE only");
        assertThat(r.parameters()).containsEntry("lots", "4");
        assertThat(r.warnings()).anySatisfy(w -> assertThat(w).contains("lots was described twice"));
    }

    @Test
    void gapSizesInPoints() {
        var up = parse("CE only, gap up above 50 points, skip gaps above 300 points, 2 lots");
        assertThat(up.parameters()).containsEntry("gapFilter", "GAP_UP").containsEntry("gapPoints", "50")
                .containsEntry("maxGapPoints", "300").doesNotContainKeys("gapPct", "maxGapPct");
        var opens = parse("PE only when nifty opens 40 pts below the previous close");
        assertThat(opens.parameters()).containsEntry("gapFilter", "GAP_DOWN").containsEntry("gapPoints", "40");
        var mixed = parse("Gap up above 0.3%, gap < 250 points");
        assertThat(mixed.parameters()).containsEntry("gapPct", "0.3").containsEntry("maxGapPoints", "250");
    }

    @Test
    void opensAbovePreviousCloseIsAGapUp() {
        var r = parse("Buy calls only when nifty opens 0.25% above the previous close, 1 lot");
        assertThat(r.parameters()).containsEntry("gapFilter", "GAP_UP").containsEntry("gapPct", "0.25")
                .containsEntry("directions", "CE").containsEntry("lots", "1");
    }

    @Test
    void indicatorStrategies() {
        assertThat(parse("10/30 SMA crossover").parameters()).containsEntry("fast", "10").containsEntry("slow", "30");
        assertThat(parse("SMA crossover fast 10 slow 30").type()).isEqualTo("SMA_CROSSOVER");
        var rsi = parse("RSI 14, buy when oversold 25 recovers, sell overbought 75");
        assertThat(rsi.type()).isEqualTo("RSI_THRESHOLD");
        assertThat(rsi.parameters()).containsEntry("period", "14").containsEntry("oversold", "25").containsEntry("overbought", "75");
        assertThat(parse("MACD 12,26,9 signal crossover").parameters())
                .containsEntry("fast", "12").containsEntry("slow", "26").containsEntry("signal", "9");
        assertThat(parse("30/10 SMA crossover").warnings()).anySatisfy(w -> assertThat(w).contains("fast SMA should be shorter"));
    }

    @Test
    void emptyDescription() {
        var r = parse("  ");
        assertThat(r.parameters()).isEmpty();
        assertThat(r.typeDetected()).isFalse();
        assertThat(r.warnings()).containsExactly("Describe the strategy first");
    }

    @Test
    void masterStrategyNamesParse() {
        var ce = parse("Nifty CE Gap-Up Breakout 80 Target - delayed trail, no entry after 14:00, gap < 2% - skip THU");
        assertThat(ce.parameters()).containsAllEntriesOf(Map.of("directions", "CE", "gapFilter", "GAP_UP",
                "targetPoints", "80", "entryUntil", "14:00", "maxGapPct", "2", "skipDays", "THU"));
        assertThat(ce.findings()).anySatisfy(f -> assertThat(f.note()).contains("trail after N points"));
    }

    /** Text the UI's diagram reader produced (real Tesseract OCR) from a flowchart: one box per line. */
    @Test
    void flowDiagramInstructionsOnePerLine() {
        var r = parse("Gap up above 0.2%.\nBuy CE only, 3 lots 1 trade per day.\nTrail on 5-min lows.\nTarget 80 points.\nNo entry after 14:00.");
        assertThat(r.type()).isEqualTo("NIFTY_OPENING_BREAKOUT");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of(
                "directions", "CE", "gapFilter", "GAP_UP", "gapPct", "0.2", "lots", "3", "maxTradesPerDay", "1",
                "trailMinutes", "5", "targetPoints", "80", "entryUntil", "14:00"));
        assertThat(r.warnings()).isEmpty();
        assertThat(r.notUnderstood()).isEmpty();
    }

    static final String STEP_BY_STEP = """
            Here's the 9:20 strategy step by step:
            Step 1 — Market opens (9:15) Wait for the first 5-min candle to form. Note its low — this will be your initial SL.
            Step 2 — Check the 9:20 candle gapAt 9:20, see if the candle has gapped up. There must be a minimum gap up to proceed.
            Step 3 — Is the gap too big?If the gap is very large → skip the trade entirely (not applicable). Only proceed if it's a minimum/modest gap.
            Step 4 — Observe the 9:25 candleWatch if the 9:25 candle barely crosses above the 9:20 candle. A strong breakout doesn't qualify — it should be a marginal cross.
            If it doesn't cross → no trade.
            Step 5 — Check resistance / supportIs the price sitting near a key resistance or support level?
            If yes → avoid the trade.
            If no → conditions are met.
            Step 6 — Enter the trade (buy)All 3 conditions passed. Enter long.
            Step 7 — Set initial SL Place stop loss at the low of the first 5-min candle (9:15 candle low).
            Step 8 — Trail the SLAfter every new 5-min candle closes, move your SL up to the low of that just-closed candle. Repeat this until you hit target or get stopped out.
            """;

    /** A step-by-step write-up (pasted from a web page, so some words are glued together). */
    @Test
    void stepByStepWriteUp() {
        var r = parse(STEP_BY_STEP);
        assertThat(r.type()).isEqualTo("NIFTY_OPENING_BREAKOUT");
        assertThat(r.parameters()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "initialStop", "OPPOSITE", "directions", "CE", "trailMinutes", "5", "gapFilter", "GAP_UP"));
        assertThat(r.notUnderstood()).isEmpty();
        // Rules the engine cannot follow are warnings, once each, not "not understood".
        assertThat(r.warnings()).hasSize(3)
                .anySatisfy(w -> assertThat(w).startsWith("Breakout size is not checked"))
                .anySatisfy(w -> assertThat(w).startsWith("Support/resistance is not part"))
                .anySatisfy(w -> assertThat(w).startsWith("Large-gap skip needs a number"));
        assertThat(r.findings()).anySatisfy(f -> assertThat(f.note()).contains("Gap % keeps its default 0.2%"));
    }

    @Test
    void muhuratSessionReferenceCandleAndDate() {
        var r = parse("CE only. Reference candle at 14:20. Entries from 14:25 until 15:10. Max 2 trades per day. "
                + "SL at the low of the first candle. Max SL 20 points. Target 35 points. Trail on 1-min lows. "
                + "Trail after 20 points in profit. 1 lot. Only on 2026-11-08.");
        assertThat(r.parameters()).containsEntry("referenceTime", "14:20").containsEntry("onlyOn", "2026-11-08")
                .containsEntry("entryFrom", "14:25").containsEntry("entryUntil", "15:10")
                .containsEntry("initialStop", "OPPOSITE").containsEntry("directions", "CE")
                .containsEntry("maxTradesPerDay", "2").containsEntry("maxStopPoints", "20")
                .containsEntry("targetPoints", "35").containsEntry("trailMinutes", "1")
                .containsEntry("trailAfterPoints", "20").containsEntry("lots", "1");
        assertThat(r.notUnderstood()).isEmpty();
        assertThat(r.warnings()).isEmpty();
        assertThat(parse("CE only. First candle at 2:20 pm. Trade only on 8 Nov 2026.").parameters())
                .containsEntry("referenceTime", "14:20").containsEntry("onlyOn", "2026-11-08");
    }

    @Test
    void bankNiftyPreviousDayBreakdownWithAStopCap() {
        var r = parse("Bank Nifty PE Breakdown 50 Target - stop cap 150 - 2 lots. PE only, on days that open inside yesterday's high-low range. "
                + "Enter PE when a 5-minute candle closes below yesterday's low (fresh cross, from the 09:20 candle), no entry after 14:00, "
                + "1 trade per day, skip Thursdays. Stop at yesterday's high, but never more than 150 points above entry. Target 50 points. "
                + "Square-off at 15:20. 2 lots, lot size 65, charges Rs 85 per trade.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of(
                "underlying", "BANKNIFTY", "referenceMode", "PREVIOUS_DAY", "directions", "PE", "maxStopPoints", "150",
                "targetPoints", "50", "entryUntil", "14:00", "maxTradesPerDay", "1", "skipDays", "THU", "lots", "2", "costPerTrade", "85"));
        assertThat(r.warnings()).singleElement().asString().contains("Bank Nifty uses 30");   // lot size 65 is NIFTY's
        assertThat(r.notUnderstood()).isEmpty();
        assertThat(r.suggestedName()).isEqualTo("Bank Nifty PE Prev-Day Breakdown 50 Target - stop cap 150 - 2 lots");
    }

    @Test
    void previousDayCeOnNiftyWithoutACap() {
        var r = parse("CE only when the day opens inside the previous day's range. Buy CE on a close above yesterday's high. "
                + "Stop at yesterday's low. Target 60 points. 1 trade per day.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("referenceMode", "PREVIOUS_DAY", "directions", "CE", "targetPoints", "60"))
                .doesNotContainKeys("maxStopPoints", "underlying");
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void fifteenMinuteGapDirectionStrategyWithEveryNewSetting() {
        var r = parse("Trades only when NIFTY opens >= 0.2% and < 1% away from the previous close, in the direction of the 20-day trend: "
                + "gap up -> CE only if the previous close is above its 20-session average; gap down -> PE only if below. "
                + "Reference = first 15-min candle 09:15-09:30 IST. Entry on a fresh 5-min close beyond the 15-min high/low, on candles "
                + "starting before 13:00, only if the breakout candle closes in its strong half. Initial SL = breakout candle low (CE) / high (PE). "
                + "Max 1 trade/day. EOD square-off 15:20. Rs 85 charges per trade. No target: at 1R the stop moves to entry, then trails on "
                + "completed 5-min lows (CE) / highs (PE).");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of(
                "referenceMinutes", "15", "directions", "WITH_GAP", "trendSma", "20", "breakoutStrength", "0.5",
                "initialStop", "BREAKOUT_CANDLE", "trailAfterR", "1", "breakevenOnTrail", "true", "trailMinutes", "5",
                "maxTradesPerDay", "1", "costPerTrade", "85"));
        assertThat(r.parameters()).containsEntry("targetPoints", "0").containsEntry("entryUntil", "13:00")
                .containsEntry("gapFilter", "ANY_GAP").containsEntry("gapPct", "0.2").containsEntry("maxGapPct", "1");
        assertThat(r.warnings()).isEmpty();
        assertThat(r.suggestedName()).startsWith("Nifty CE/PE");
    }

    @Test
    void targetsAndTrailsInMultiplesOfRisk() {
        assertThat(parse("CE only. Target 2R.").parameters()).containsEntry("targetR", "2").doesNotContainKey("targetPoints");
        assertThat(parse("CE only. Risk reward 1:2.5").parameters()).containsEntry("targetR", "2.5");
        assertThat(parse("PE only. 1:2 target").parameters()).containsEntry("targetR", "2");
        assertThat(parse("PE only. Target at 1.5x the risk").parameters()).containsEntry("targetR", "1.5");
        assertThat(parse("CE only. Trail after 1.5R in profit.").parameters()).containsEntry("trailAfterR", "1.5");
        assertThat(parse("CE only. No new entries after 1:30 pm").parameters()).containsEntry("entryUntil", "13:30").doesNotContainKey("targetR");
    }

    @Test
    void breakoutStrengthAndReferenceRanges() {
        assertThat(parse("CE only, breakout candle closes in the top 30% of its range").parameters()).containsEntry("breakoutStrength", "0.7");
        assertThat(parse("CE only, 30-minute opening range").parameters()).containsEntry("referenceMinutes", "30");
        assertThat(parse("PE only, reference candle 09:15-09:45").parameters()).containsEntry("referenceMinutes", "30");
        assertThat(parse("CE only. Reference candle 09:15-09:20 IST.").parameters()).doesNotContainKey("referenceMinutes");
        var bad = parse("CE only, first 7-min candle");
        assertThat(bad.parameters()).doesNotContainKey("referenceMinutes");
        assertThat(bad.warnings()).anySatisfy(w -> assertThat(w).contains("multiple of 5"));
        assertThat(parse("Bank Nifty CE only, trail after 300 points, target 600 points, stop cap 900 points").parameters())
                .containsAllEntriesOf(Map.of("trailAfterPoints", "300", "targetPoints", "600", "maxStopPoints", "900"));
    }

    @Test
    void aStopCapNextToAGapFilterIsNotReadAsAGapSize() {
        var r = parse("CE only on gap-up days above 0.1%, skip gaps above 2%. Initial SL at the midpoint of the reference candle, "
                + "but never more than 60 points below entry. Trail only after +30 points in profit: move SL to breakeven, then trail on completed 10-min lows.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("gapFilter", "GAP_UP", "gapPct", "0.1", "maxGapPct", "2",
                "maxStopPoints", "60", "initialStop", "MIDPOINT", "trailAfterPoints", "30", "trailMinutes", "10"))
                .doesNotContainKey("gapPoints");
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void bankNiftyGapFillOnGapUpDays() {
        var r = parse("Bank Nifty PE only on gap-up days above 0.2%, skip gaps above 2%. Once the price falls back below today's open "
                + "(a 5-min close back into the gap), buy PE. Target half the gap. Stop at the 09:15 candle's high. "
                + "No new entries after 14:00. 1 trade per day. Skip Thursday. 2 lots. Charges Rs 85 per trade.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("underlying", "BANKNIFTY", "referenceMode", "GAP_FILL", "directions", "PE",
                "gapPct", "0.2", "maxGapPct", "2", "gapFillTarget", "0.5", "entryUntil", "14:00", "maxTradesPerDay", "1", "skipDays", "THU"))
                .doesNotContainKeys("gapFilter", "initialStop", "targetPoints");
        assertThat(r.warnings()).isEmpty();
        assertThat(r.suggestedName()).isEqualTo("Bank Nifty PE Gap-Up Fill 50% - 2 lots");
    }

    @Test
    void gapFillTargetsAndSidesFromTheGap() {
        assertThat(parse("Gap fill on gap-down days above 0.3%: CE back into the gap, target the full gap fill, max stop distance 100 points.").parameters())
                .containsAllEntriesOf(Map.of("referenceMode", "GAP_FILL", "directions", "CE", "gapPct", "0.3", "gapFillTarget", "1", "maxStopPoints", "100"));
        assertThat(parse("Gap fill both ways, target 75% of the gap").parameters())
                .containsEntry("gapFillTarget", "0.75").doesNotContainKey("targetPoints");
        assertThat(parse("CE only, target 50 points").parameters()).doesNotContainKey("referenceMode");   // no gap-fill words
    }

    @Test
    void nr7AndNr4PreviousDayBreakouts() {
        var nr7 = parse("Nifty, both CE and PE, after an NR7 day (yesterday's high-low range was the smallest of the last 7 sessions), "
                + "on days that open inside yesterday's high-low range. Enter CE when a 5-minute candle closes above yesterday's high, "
                + "PE when it closes below yesterday's low (fresh cross, from the 09:20 candle). No new entries after 14:00. 1 trade per day. "
                + "Stop at yesterday's low (CE) / high (PE), but never more than 30 points from entry. Target 80 points. "
                + "Square-off at 15:20. 2 lots. Charges Rs 85 per trade.");
        assertThat(nr7.parameters()).containsAllEntriesOf(Map.of("referenceMode", "PREVIOUS_DAY", "directions", "BOTH",
                "narrowRangeDays", "7", "maxStopPoints", "30", "targetPoints", "80", "lots", "2"));
        assertThat(nr7.warnings()).isEmpty();
        assertThat(nr7.notUnderstood()).isEmpty();
        assertThat(nr7.suggestedName()).isEqualTo("Nifty CE/PE Prev-Day NR7 Breakout 80 Target - stop cap 30 - 2 lots");

        var nr4 = parse("Nifty, both CE and PE, after an NR4 day but not an NR7 day, on days that open inside yesterday's high-low range. "
                + "Stop at yesterday's low (CE) / high (PE), but never more than 30 points from entry. Target 50 points.");
        assertThat(nr4.parameters()).containsAllEntriesOf(Map.of("narrowRangeDays", "4", "excludeNarrowRangeDays", "7"));
        assertThat(nr4.warnings()).isEmpty();
        // Both sides named on a previous-day strategy: BOTH, not the engine's PE default.
        assertThat(parse("CE above yesterday's high, PE below yesterday's low").parameters()).containsEntry("directions", "BOTH");
    }

    @Test
    void narrowCprBreakout() {
        var r = parse("Nifty narrow-CPR breakout, both CE and PE. Pivot levels from the previous session; trade only when the CPR is "
                + "narrower than 0.15% and the day opens between S1 and R1. Enter CE when a 5-minute candle closes above R1, PE when it "
                + "closes below S1 (fresh cross). No new entries after 14:00. 1 trade per day. Stop at the pivot, but never more than "
                + "40 points from entry. Target 80 points. Square-off at 15:20. 2 lots. Charges Rs 85 per trade.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("referenceMode", "CPR", "directions", "BOTH", "maxCprWidthPct", "0.15",
                "maxStopPoints", "40", "targetPoints", "80", "entryUntil", "14:00"));
        assertThat(r.warnings()).isEmpty();
        assertThat(r.notUnderstood()).isEmpty();
        assertThat(r.suggestedName()).isEqualTo("Nifty CE/PE Narrow-CPR Breakout 80 Target - stop cap 40 - 2 lots");
    }

    @Test
    void wideCprBandAndNarrowRangeOnCpr() {
        var band = parse("Nifty CPR breakout, both CE and PE, only when the CPR width is between 0.15% and 0.3%. Stop at the pivot, "
                + "but never more than 100 points from entry. No new entries after 11:00. 4 lots.");
        assertThat(band.parameters()).containsAllEntriesOf(Map.of("referenceMode", "CPR", "minCprWidthPct", "0.15", "maxCprWidthPct", "0.3",
                "maxStopPoints", "100", "entryUntil", "11:00"));
        assertThat(band.warnings()).isEmpty();
        assertThat(band.suggestedName()).startsWith("Nifty CE/PE CPR-Band Breakout");

        var wide = parse("Nifty CPR breakout, both CE and PE, CPR wider than 0.15%. Target 80 points. 4 lots.");
        assertThat(wide.parameters()).containsEntry("minCprWidthPct", "0.15").doesNotContainKey("maxCprWidthPct");
        assertThat(wide.suggestedName()).startsWith("Nifty CE/PE Wide-CPR Breakout");

        var nr = parse("Nifty CPR breakout, both CE and PE, after an NR4 day but not NR7. Target 80 points. 4 lots.");
        assertThat(nr.parameters()).containsAllEntriesOf(Map.of("referenceMode", "CPR", "narrowRangeDays", "4", "excludeNarrowRangeDays", "7"));
        assertThat(nr.suggestedName()).startsWith("Nifty CE/PE CPR Breakout NR4 not NR7");
    }

    @Test
    void narrowRangeOnTheOpeningRange() {
        var r = parse("Nifty PE breakdown of the first 5-min candle, only after an NR4 day. Target 40 points. 4 lots.");
        assertThat(r.parameters()).containsEntry("narrowRangeDays", "4").doesNotContainKey("referenceMode");
        assertThat(r.suggestedName()).isEqualTo("Nifty PE Breakdown NR4 40 Target - 4 lots");
    }

    @Test
    void emaPointsGapDropsTheWholeGapFilterRatherThanRunningAtZero() {
        var r = parse("Nifty 50 9/21 EMA crossover on 5-minute closes. CE only. Only on gap-up days of 20 points or more.");
        assertThat(r.parameters()).doesNotContainKeys("gapFilter", "gapPct", "gapPoints");
        assertThat(r.warnings()).anySatisfy(w -> assertThat(w).contains("points gap was dropped"));
    }

    @Test
    void aPointsGapOnAnEmaStrategyWarnsOnce() {
        var r = parse("Nifty 50 9/21 EMA crossover on 5-minute closes. CE only. Only on gap-up days of 20 points or more.");
        assertThat(r.warnings()).filteredOn(w -> w.contains("gap")).hasSize(1);
    }

    @Test
    void aGapFilterIsDroppedForTheSmaCrossoverWithAWarning() {
        var r = parse("Nifty 50 SMA 20/50 crossover on 5-minute closes. CE only. Only on gap-up days above 0.5%.");
        assertThat(r.parameters()).doesNotContainKeys("gapFilter", "gapPct");
        assertThat(r.warnings()).anySatisfy(w -> assertThat(w).contains("\"gapFilter\" is not used by the SMA crossover"));
    }

    @Test
    void retestBreakoutSlowEmaStopAndTargetRAreRead() {
        // The exact sentences StrategyDescriber writes for these settings.
        var r = parse("Nifty 50 9/21 EMA crossover on 5-minute closes. CE only. Enter on a retest of the fast EMA, then a breakout "
                + "above the retest candle's high. Retest within 12 candles of the cross. Stop at the slow EMA. Target 2 R.");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("referenceMode", "EMA_CROSS", "fastEma", "9", "slowEma", "21",
                "directions", "CE", "entryMode", "RETEST_BREAKOUT", "retestWindow", "12", "stopMode", "SLOW_EMA", "targetR", "2"));
    }

    @Test
    void emaCrossoverBuysOptionsAndReadsAStartTime() {
        var r = parse("Nifty 5-min EMA 9/21 crossover, both CE and PE. Buy CE when the 9 EMA crosses above the 21 EMA, PE when it crosses "
                + "below. No entries before 09:45 and no new entries after 14:00. 1 trade per day. Stop at the low (CE) / high (PE) of the "
                + "last 3 candles, but never more than 40 points from entry. Target 80 points. Square-off at 15:20. 2 lots. "
                + "Charges Rs 85 per trade.");
        assertThat(r.type()).isEqualTo("NIFTY_OPENING_BREAKOUT");
        assertThat(r.parameters()).containsAllEntriesOf(Map.of("referenceMode", "EMA_CROSS", "fastEma", "9", "slowEma", "21",
                "swingBars", "3", "entryFrom", "09:45", "entryUntil", "14:00", "maxStopPoints", "40", "targetPoints", "80"));
        assertThat(r.warnings()).isEmpty();
        assertThat(r.notUnderstood()).isEmpty();
        assertThat(r.suggestedName()).isEqualTo("Nifty CE/PE EMA 9/21 Cross 80 Target - stop cap 40 - 2 lots");
        // "No entries before" is a start time on the opening breakout too, not a cut-off.
        assertThat(parse("CE only, no entries before 09:30").parameters()).containsEntry("entryFrom", "09:30").doesNotContainKey("entryUntil");
        // The equity SMA strategy is untouched.
        assertThat(parse("10/30 SMA crossover").type()).isEqualTo("SMA_CROSSOVER");
    }

    @Test
    void maxRangePointsFromEverydayWording() {
        for (String d : List.of(
                "Nifty 15-min opening range breakdown, PE only. Skip ranges over 120 points. Target 2R.",
                "Nifty 15-min opening range breakdown, PE only, skip days when the opening range is wider than 120 points. Target 2R.",
                "Nifty 15-min opening range breakdown, PE only, opening range at most 120 points. Target 2R.")) {
            var r = parse(d);
            assertThat(r.parameters()).as(d).containsEntry("maxRangePoints", "120").containsEntry("targetR", "2");
            assertThat(r.parameters()).as(d).doesNotContainKey("targetPoints");
        }
        var tooWide = parse("Nifty 15-min opening range breakdown, PE only. Skip ranges over 5000 points.");
        assertThat(tooWide.parameters()).doesNotContainKey("maxRangePoints");
        assertThat(tooWide.warnings()).anySatisfy(w -> assertThat(w).contains("maxRangePoints 5000 is outside"));
        // The CPR width ("wider than 0.15%") is a different setting.
        assertThat(parse("Nifty CPR breakout, both CE and PE, CPR wider than 0.15%. Target 80 points. 4 lots.").parameters())
                .doesNotContainKey("maxRangePoints");
    }

    @Test
    void rangeFiltersFromEverydayWording() {
        var r = parse("Nifty opening range breakout at 12:00, 45 minutes, both sides. Skip ranges under 60 points. "
                + "Skip if yesterday's range was over 350 points. Target 2R.");
        assertThat(r.parameters()).containsEntry("minRangePoints", "60").containsEntry("prevRangeMaxPoints", "350")
                .containsEntry("targetR", "2").doesNotContainKey("maxRangePoints").doesNotContainKey("targetPoints");
        assertThat(parse("Nifty 15-min opening range breakdown, PE only, opening range at least 50 points.").parameters())
                .containsEntry("minRangePoints", "50").doesNotContainKey("maxRangePoints");
        assertThat(parse("Nifty 15-min opening range breakdown, PE only. Skip the day after a day wider than 5000 points.").warnings())
                .anySatisfy(w -> assertThat(w).contains("prevRangeMaxPoints 5000 is outside"));
    }

    @Test
    void entryGuardsFromEverydayWording() {
        for (String d : List.of(
                "Nifty opening range breakout, CE only on gap-up days above 0.1%. Skip the breakout once the gap has filled. Target 100 points.",
                "Nifty opening range breakout, CE only on gap-up days above 0.1%, no trades if the gap gets filled. Target 100 points.")) {
            var r = parse(d);
            assertThat(r.parameters()).as(d).containsEntry("skipIfGapFilled", "true").containsEntry("targetPoints", "100")
                    .doesNotContainEntry("referenceMode", "GAP_FILL");
        }
        for (String d : List.of(
                "Nifty opening range breakout, CE only. Skip breakouts after a swing of 150 points against them within 20 minutes. Target 100 points.",
                "Nifty opening range breakout, CE only, avoid entries right after a V-reversal of 150 points in the last 20 minutes. Target 100 points.")) {
            var r = parse(d);
            assertThat(r.parameters()).as(d).containsEntry("maxSwingPoints", "150").containsEntry("swingMinutes", "20")
                    .containsEntry("targetPoints", "100");
        }
        for (String d : List.of(
                "Nifty opening range breakout, CE only. Skip breakouts with relative volume below 1.2 (20-session average). Target 100 points.",
                "Nifty opening range breakout, CE only, avoid entries when RVOL is under 1.2x over the last 20 days. Target 100 points.",
                "Nifty opening range breakout, CE only, only enter when relative volume is at least 1.2 over 20 sessions. Target 100 points.")) {
            assertThat(parse(d).parameters()).as(d).containsEntry("minRvol", "1.2").containsEntry("rvolDays", "20").containsEntry("targetPoints", "100");
        }
        assertThat(parse("Nifty opening range breakout, CE only. Skip breakouts with relative volume below 1.5. Target 100 points.").parameters())
                .containsEntry("minRvol", "1.5").doesNotContainKey("rvolDays");
        var noMinutes = parse("Nifty opening range breakout, CE only. Skip breakouts after a swing of 150 points against them.");
        assertThat(noMinutes.parameters()).containsEntry("maxSwingPoints", "150").doesNotContainKey("swingMinutes");
        // The gap-fill strategy itself is still read as before.
        assertThat(parse("Nifty gap fill, CE only, gap-down days above 0.3%. Target the full gap fill.").parameters())
                .containsEntry("referenceMode", "GAP_FILL").doesNotContainKey("skipIfGapFilled");
    }

    @Test
    void threeMinuteEntriesFromEverydayWording() {
        for (String d : List.of(
                "Nifty opening range breakout, CE only. Entries on 3-minute closes. Target 60 points.",
                "Nifty opening range breakout, CE only, enter on a 3-min candle close. Target 60 points.",
                "Nifty previous-day breakout, CE only, on a 3-minute close above yesterday's high. Target 60 points.")) {
            assertThat(parse(d).parameters()).as(d).containsEntry("entryCandleMinutes", "3").containsEntry("targetPoints", "60")
                    .doesNotContainKey("referenceMinutes");
        }
        // A 15-minute range is still the reference range, and a 5-minute close sets nothing.
        var range = parse("Nifty 15-minute opening range breakout, PE only, on a 5-minute close below the range. Target 60 points.");
        assertThat(range.parameters()).containsEntry("referenceMinutes", "15").doesNotContainKey("entryCandleMinutes");
    }

    @Test
    void everydayRangeAndStopWording() {
        // "First 15 minute high" is the reference range, not a 15-minute trail.
        var r = parse("Buy CE when price breaks the first 15 minute high. Stop loss at the low. Target 2x risk. 1 lot.");
        assertThat(r.parameters()).containsEntry("referenceMinutes", "15").containsEntry("initialStop", "OPPOSITE")
                .containsEntry("targetR", "2").doesNotContainKey("trailMinutes");
        assertThat(r.notUnderstood()).isEmpty();
        // The stop and the range named in one phrase.
        assertThat(parse("Nifty opening range breakout, CE only. Stop loss at the low of the first 15-minute candle. Target 60 points.").parameters())
                .containsEntry("referenceMinutes", "15").containsEntry("initialStop", "OPPOSITE");
        assertThat(parse("Nifty opening range breakout, PE only. SL at the first 15-min high. Target 60 points.").parameters())
                .containsEntry("referenceMinutes", "15").containsEntry("initialStop", "OPPOSITE");
        // A close above the 15-min high sets the range when nothing else did.
        assertThat(parse("Nifty breakout, CE on a 5-min close above the 15-min high. Target 60 points.").parameters())
                .containsEntry("referenceMinutes", "15").doesNotContainKey("trailMinutes");
        // A trail on candle lows is still a trail, and its stop isn't taken as the range's other side.
        assertThat(parse("Opening range breakout, CE only. Trail on 5-min lows. Target 60 points.").parameters())
                .containsEntry("trailMinutes", "5").doesNotContainKey("initialStop");
    }

    @Test
    void theReferenceCloseTriggerRoundTripsThroughTheDescriber() {
        String text = StrategyDescriber.describe("NIFTY_OPENING_BREAKOUT",
                Map.of("referenceMode", "PREVIOUS_DAY", "directions", "PE", "triggerOnReferenceClose", "true", "entryUntil", "14:00"));
        assertThat(text).contains("If the 09:15 candle closes past yesterday's high (CE) or low (PE), buys at 09:20 at market. Ignores Entry from.");
        assertThat(parse(text).parameters()).containsEntry("triggerOnReferenceClose", "true");
    }

    @Test
    void readsTheBounceFilterAsOn() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Bounce filter. 2 lots.").parameters())
                .containsEntry("bounceHourly", "true");
    }

    @Test
    void aNegatedBounceFilterIsNotSwitchedOn() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. No bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void turnOffBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Turn off bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void skipBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Skip the bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void bounceFilterOffStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Bounce filter off. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void withoutBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Without the bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void disableBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Disable bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void bounceFilterDisabledStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Bounce filter disabled. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void bounceFilterNoStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Bounce filter: no. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void bounceFilterRemovedStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Bounce filter removed. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void dontUseBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Don't use the bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void doNotUseBounceFilterStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. Do not use bounce filter. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

    @Test
    void noHigherLowOnTheHourStaysOff() {
        assertThat(parse("Bank Nifty opening range breakout. Reference candle at 12:45. No higher low on the hour. 2 lots.").parameters())
                .doesNotContainKey("bounceHourly");
    }

}

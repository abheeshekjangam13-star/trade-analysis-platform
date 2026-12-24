package com.tradeanalysis.strategy.describe;

import java.util.*;

/**
 * Writes a strategy's parameters as a plain-English description that {@link StrategyDescriptionParser} reads back to
 * exactly the same parameters: copy a description into "create from description" and you get the same strategy.
 * Only the settings the strategy has are written (an unset setting stays unset, so the engine default applies).
 * StrategyDescriberTest checks the round trip.
 */
public final class StrategyDescriber {

    private StrategyDescriber() {}

    private static final Map<String, String> DAYS = Map.of("MON", "Monday", "TUE", "Tuesday", "WED", "Wednesday", "THU", "Thursday", "FRI", "Friday");

    public static String describe(String type, Map<String, String> params) {
        Map<String, String> p = new HashMap<>();
        if (params != null) params.forEach((k, v) -> { if (v != null && !v.isBlank()) p.put(k, v.trim()); });
        return switch (type == null ? "" : type) {
            case "SMA_CROSSOVER" -> "SMA " + p.getOrDefault("fast", "10") + "/" + p.getOrDefault("slow", "30") + " crossover.";
            case "RSI_THRESHOLD" -> "RSI " + p.getOrDefault("period", "14") + ", oversold " + p.getOrDefault("oversold", "30")
                    + ", overbought " + p.getOrDefault("overbought", "70") + ".";
            case "MACD_SIGNAL" -> "MACD " + p.getOrDefault("fast", "12") + "/" + p.getOrDefault("slow", "26") + "/" + p.getOrDefault("signal", "9") + " signal crossover.";
            default -> breakout(p);
        };
    }

    private static String breakout(Map<String, String> p) {
        List<String> out = new ArrayList<>();
        String mode = p.getOrDefault("referenceMode", "").toUpperCase(Locale.ROOT);
        String idx = "BANKNIFTY".equalsIgnoreCase(p.get("underlying")) ? "Bank Nifty" : p.containsKey("underlying") ? "Nifty 50" : "Nifty";
        String dirs = p.getOrDefault("directions", "").toUpperCase(Locale.ROOT);

        switch (mode) {
            case "CPR" -> {
                out.add(idx + " CPR breakout: pivot, R1 and S1 from yesterday's high, low and close; the day must open between S1 and R1.");
                out.add(switch (dirs) {
                    case "CE" -> "CE only, on a 5-minute close above R1, once a day.";
                    case "PE" -> "PE only, on a 5-minute close below S1, once a day.";
                    case "BOTH" -> "Both sides: CE on a 5-minute close above R1, PE below S1, once a day.";
                    default -> "CE on a 5-minute close above R1, PE below S1, once a day.";
                });
                if ("true".equalsIgnoreCase(p.get("triggerOnReferenceClose")))
                    out.add("If the 09:15 candle closes past R1 (CE) or S1 (PE), buys at 09:20 at market. Ignores Entry from. Stop unchanged. Otherwise the usual rule applies.");
                String min = p.get("minCprWidthPct"), max = p.get("maxCprWidthPct");
                if (min != null && max != null) out.add("CPR width between " + min + "% and " + max + "%.");
                else if (min != null) out.add("CPR wider than " + min + "%.");
                else if (max != null) out.add("CPR width at most " + max + "%.");
                out.add("Stop at the pivot.");
            }
            case "PREVIOUS_DAY" -> {
                out.add(idx + " previous-day range breakout: the day must open inside yesterday's range.");
                out.add(switch (dirs) {
                    case "CE" -> "CE only, on a 5-minute close above yesterday's high. Stop at yesterday's low.";
                    case "PE" -> "PE only, on a 5-minute close below yesterday's low. Stop at yesterday's high.";
                    case "BOTH" -> "Both sides: CE on a close above yesterday's high, PE on a close below yesterday's low. Stop at yesterday's low (CE) / high (PE).";
                    default -> "Trades the engine's default side. Stop at yesterday's high or low.";
                });
                boolean ce = dirs.equals("CE"), both = dirs.equals("BOTH");
                if ("true".equalsIgnoreCase(p.get("prevCandleConfirms")))
                    out.add(both ? "Yesterday's candle must match the side: red for PE, green for CE." : ce ? "Yesterday's candle must be green." : "Yesterday's candle must be red.");
                if ("true".equalsIgnoreCase(p.get("triggerOnReferenceClose")))
                    out.add("If the 09:15 candle closes past yesterday's high (CE) or low (PE), buys at 09:20 at market. Ignores Entry from. Stop unchanged. Otherwise the usual rule applies.");
                if (p.containsKey("prevBodyMinFraction")) out.add("Yesterday's body at least " + pct(p.get("prevBodyMinFraction")) + "% of its range.");
                if (p.containsKey("prevCloseFraction")) {
                    String f = pct(p.get("prevCloseFraction"));
                    out.add(both ? "Yesterday must close in the bottom " + f + "% of its range for PE, top " + f + "% for CE."
                            : "Yesterday must close in the " + (ce ? "top " : "bottom ") + f + "% of its range.");
                }
                if (p.containsKey("trendSma")) out.add(p.get("trendSma") + "-session trend.");
                if (p.containsKey("breakBufferPoints")) out.add("The close must be at least " + p.get("breakBufferPoints") + " points beyond the level.");
                if (p.containsKey("liquidityLookback") || p.containsKey("liquidityBodyPct"))
                    out.add("Skip if a daily candle in the last " + p.getOrDefault("liquidityLookback", "0") + " sessions had a body of "
                            + p.getOrDefault("liquidityBodyPct", "0") + "% or more between entry and target.");
            }
            case "GAP_FILL" -> {
                out.add(idx + " gap fill: after an opening gap, trades back towards yesterday's close.");
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                String gap = p.get("gapPct");
                if (gap != null) out.add(dirs.equals("CE") ? "Gap-down days above " + gap + "%." : dirs.equals("PE") ? "Gap-up days above " + gap + "%."
                        : "Gap-up or gap-down days above " + gap + "%.");
                if (p.containsKey("maxGapPct")) out.add("Skip gaps above " + p.get("maxGapPct") + "%.");
                String t = p.get("gapFillTarget");
                if (t != null) out.add("1".equals(t) || "1.0".equals(t) ? "Target the full gap fill." : "0.5".equals(t) ? "Target half the gap."
                        : "Target " + num(Double.parseDouble(t) * 100) + "% of the gap.");
            }
            case "EMA_CROSS" -> {
                out.add(idx + (p.containsKey("fastEma") || p.containsKey("slowEma")
                        ? " " + p.getOrDefault("fastEma", "9") + "/" + p.getOrDefault("slowEma", "21") + " EMA crossover on 5-minute closes."
                        : " EMA crossover on 5-minute closes."));
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                if (p.containsKey("swingBars")) out.add("Stop at the lowest low of the last " + p.get("swingBars") + " candles.");
                if ("RETEST_BREAKOUT".equals(p.get("entryMode"))) {
                    out.add("Enter on a retest of the fast EMA, then a breakout above the retest candle's high.");
                    if (p.containsKey("retestWindow")) out.add("Retest within " + p.get("retestWindow") + " candles of the cross.");
                }
                if ("SLOW_EMA".equals(p.get("stopMode"))) out.add("Stop at the slow EMA.");
                gap(p, out);
            }
            case "SMA_CROSS" -> {
                out.add(idx + (p.containsKey("fastSma") || p.containsKey("slowSma")
                        ? " " + p.getOrDefault("fastSma", "9") + "/" + p.getOrDefault("slowSma", "21") + " SMA crossover on 5-minute closes."
                        : " SMA crossover on 5-minute closes."));
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                if (p.containsKey("swingBars")) out.add("Stop at the lowest low of the last " + p.get("swingBars") + " candles.");
            }
            case "SMC_CRT" -> {
                out.add(idx + " SMC + CRT: sweep of the 09:15\u201310:15 range, then displacement and a fair value gap retest.");
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                out.add("Stop beyond the sweep.");
                out.add("Target the far side of the range.");
                if (p.containsKey("entryUntil")) out.add("Entries until " + p.get("entryUntil") + ".");
                if (p.containsKey("minGapPoints")) out.add("Gap at least " + p.get("minGapPoints") + " points.");
                if (p.containsKey("displacementBody")) out.add("Displacement body at least " + p.get("displacementBody") + " of its range.");
                if (p.containsKey("displacementRange")) out.add("Displacement range at least " + p.get("displacementRange") + " times the average.");
                if (p.containsKey("stopBufferPoints")) out.add("Stop buffer " + p.get("stopBufferPoints") + " points beyond the sweep.");
                if (p.containsKey("maxRiskPoints")) out.add("Max risk " + p.get("maxRiskPoints") + " points.");
                if (p.containsKey("minRewardRisk")) out.add("Reward at least " + p.get("minRewardRisk") + " times the risk.");
                if ("CLOSE_BEYOND".equalsIgnoreCase(p.get("farSideRule"))) out.add("Far side counts only on a close beyond it.");
                if ("SWEEP".equalsIgnoreCase(p.get("displacementSizeRef"))) out.add("Displacement size measured against the sweep candle.");
            }
            case "CUP_HANDLE" -> {
                out.add(idx + " cup and handle: breakout from the morning rim after a cup and a shallow handle.");
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                if (p.containsKey("rimEnd")) out.add("Rim set before " + p.get("rimEnd") + ".");
                if (p.containsKey("cupMinPoints")) out.add("Cup at least " + p.get("cupMinPoints") + " points deep.");
                if (p.containsKey("cupMaxPoints")) out.add("0".equals(p.get("cupMaxPoints")) ? "No maximum cup depth." : "Cup at most " + p.get("cupMaxPoints") + " points deep.");
                if (p.containsKey("rimTolerance")) out.add("Back within " + pct(p.get("rimTolerance")) + "% of the cup's depth from the rim.");
                if (p.containsKey("handleMax")) out.add("Handle at most " + pct(p.get("handleMax")) + "% of the cup's depth.");
                if ("true".equalsIgnoreCase(p.get("handleEma"))) out.add("Handle must hold the 20 EMA.");
                if (p.containsKey("stopBufferPoints")) out.add("Stop " + p.get("stopBufferPoints") + " points beyond the handle.");
                if (p.containsKey("cupTarget")) out.add("0".equals(p.get("cupTarget")) ? "No cup target." : "Target " + p.get("cupTarget") + "x the cup's depth.");
                String wide = p.get("maxPrevRangeRatio"), wideDays = p.get("prevRangeDays");
                if (wide != null && !"0".equals(wide))
                    out.add("Skip the day after a wide day: yesterday's range over " + wide + "x its " + (wideDays != null ? wideDays + "-day " : "") + "average.");
                else {
                    if (wide != null) out.add("No wide-day skip.");
                    if (wideDays != null) out.add("Wide-day average over " + wideDays + " days.");
                }
            }
            case "PULLBACK" -> {
                out.add(idx + " pullback continuation: after the first leg out of the opening range, enters when a measured pullback rolls over.");
                if (dirs.equals("CE")) out.add("CE only.");
                else if (dirs.equals("PE")) out.add("PE only.");
                else if (dirs.equals("BOTH")) out.add("Both sides.");
                if (p.containsKey("referenceMinutes")) out.add("Reference range " + p.get("referenceMinutes") + " minutes.");
                if (p.containsKey("legMinPoints")) out.add("Leg at least " + p.get("legMinPoints") + " points.");
                String min = p.get("pullbackMin"), max = p.get("pullbackMax");
                if (min != null && max != null) out.add("Pullback between " + pct(min) + "% and " + pct(max) + "% of the leg.");
                else if (min != null) out.add("Pullback at least " + pct(min) + "% of the leg.");
                else if (max != null) out.add("Pullback at most " + pct(max) + "% of the leg.");
                if (p.containsKey("pullbackCancel")) out.add("Cancel past " + pct(p.get("pullbackCancel")) + "% of the leg.");
                if (p.containsKey("stopBufferPoints")) out.add("Stop " + p.get("stopBufferPoints") + " points beyond the pullback.");
                switch (p.getOrDefault("pullbackTarget", "").toUpperCase(Locale.ROOT)) {
                    case "EXTENSION" -> out.add("Target a 1:1 extension of the leg.");
                    case "LEG_LOW" -> out.add("Target the end of the leg.");
                    default -> { }
                }
            }
            default -> {
                out.add(idx + " opening range breakout.");
                if (p.containsKey("referenceTime")) out.add("Reference candle at " + p.get("referenceTime") + ".");
                if (p.containsKey("referenceMinutes")) out.add("Reference range " + p.get("referenceMinutes") + " minutes.");
                switch (dirs) {
                    case "CE" -> out.add("CE only.");
                    case "PE" -> out.add("PE only.");
                    case "BOTH" -> out.add("Both sides.");
                    case "WITH_GAP" -> out.add("Trade in the direction of the gap.");
                    default -> { }
                }
                switch (p.getOrDefault("initialStop", "").toUpperCase(Locale.ROOT)) {
                    case "OPPOSITE" -> out.add("Stop at the opposite side of the range.");
                    case "MIDPOINT" -> out.add("Stop at the midpoint of the range.");
                    case "BREAKOUT_CANDLE" -> out.add("Stop at the breakout candle's low.");
                    default -> { }
                }
                gap(p, out);
                switch (p.getOrDefault("openVsPrevRange", "").toUpperCase(Locale.ROOT)) {
                    case "BELOW" -> out.add("Only when the day opens below the previous session's low.");
                    case "ABOVE" -> out.add("Only when the day opens above the previous session's high.");
                    case "INSIDE" -> out.add("Only when the day opens inside the previous session's range.");
                    case "OUTSIDE" -> out.add("Only when the day opens outside the previous session's range.");
                    default -> { }
                }
                if ("true".equalsIgnoreCase(p.get("prevCandleConfirms")))
                    out.add(dirs.equals("PE") ? "Only after a red session." : dirs.equals("CE") ? "Only after a green session."
                            : "Only after a session in the trade's direction: red for PE, green for CE.");
                if ("true".equalsIgnoreCase(p.get("prevRangeSweep")))
                    out.add(dirs.equals("PE") ? "Only when the opening range trades above the previous session's high."
                            : dirs.equals("CE") ? "Only when the opening range trades below the previous session's low."
                            : "Only when the opening range sweeps the previous session's range: above its high for PE, below its low for CE.");
                if (p.containsKey("trendSma")) out.add(p.get("trendSma") + "-session trend.");
                if (p.containsKey("breakoutStrength")) out.add("Breakout strength " + p.get("breakoutStrength") + ".");
                if (p.containsKey("maxRangePoints")) out.add("Skip ranges over " + p.get("maxRangePoints") + " points.");
                if (positive(p.get("minRangePoints"))) out.add("Skip ranges under " + p.get("minRangePoints") + " points.");
                if (positive(p.get("prevRangeMaxPoints"))) out.add("Skip the day after a session wider than " + p.get("prevRangeMaxPoints") + " points.");
                if (p.containsKey("failedBreakoutPoints")) out.add("Failed breakout exit " + p.get("failedBreakoutPoints") + " points.");
                if (p.containsKey("onlyOn")) out.add("Only on " + p.get("onlyOn") + ".");
            }
        }
        if (!mode.equals("GAP_FILL") && !mode.equals("EMA_CROSS") && !mode.equals("SMA_CROSS") && !mode.equals("PULLBACK")
                && !mode.equals("CUP_HANDLE") && p.containsKey("narrowRangeDays"))
            out.add("After an NR" + p.get("narrowRangeDays") + " day" + (p.containsKey("excludeNarrowRangeDays") ? ", but not also an NR" + p.get("excludeNarrowRangeDays") + " day." : "."));
        if ("true".equalsIgnoreCase(p.get("skipIfGapFilled"))) out.add("Skip the breakout once the gap has filled.");
        if (p.containsKey("maxSwingPoints"))
            out.add("Skip breakouts after a swing of " + p.get("maxSwingPoints") + " points against them"
                    + (p.containsKey("swingMinutes") ? " within " + p.get("swingMinutes") + " minutes." : "."));
        if (p.containsKey("minRvol"))   // EntryGuard: futures volume of the entry's 5-min slot over its rvolDays-session average
            out.add("Skip breakouts with relative volume below " + p.get("minRvol")
                    + (p.containsKey("rvolDays") ? " (" + p.get("rvolDays") + "-session average)." : "."));
        if ("3".equals(p.getOrDefault("entryCandleMinutes", "").trim())) {   // entryCandleMinutes: "5-minute close" becomes "3-minute close"
            boolean named = false;
            for (int k = 0; k < out.size(); k++) {
                String t = out.get(k).replace("5-minute close", "3-minute close");
                named |= !t.equals(out.get(k));
                out.set(k, t);
            }
            if (!named) out.add("Entries on 3-minute closes.");
        }
        if (p.containsKey("maxTradesPerDay")) out.add(p.get("maxTradesPerDay") + " trade" + ("1".equals(p.get("maxTradesPerDay")) ? "" : "s") + " per day.");

        if ("ATM".equalsIgnoreCase(String.valueOf(p.get("strike")).trim())) out.add("Buy the ATM strike.");
        if (p.containsKey("entryFrom")) out.add("No entries before " + p.get("entryFrom") + ".");
        if (p.containsKey("entryUntil")) out.add("No new entries after " + p.get("entryUntil") + ".");
        if (p.containsKey("skipDays")) {
            List<String> d = new ArrayList<>();
            for (String s : p.get("skipDays").split(",")) { String n = DAYS.get(s.trim().toUpperCase(Locale.ROOT)); if (n != null) d.add(n); }
            if (!d.isEmpty()) out.add("Skip " + String.join(" and ", d) + ".");
        }
        if ("true".equalsIgnoreCase(p.get("skipMonthEndExpiry"))) out.add("Skip the month-end expiry day.");
        if ("true".equalsIgnoreCase(p.get("onlyMonthEndExpiry"))) out.add("Only on the month-end expiry day.");
        String vixMin = vixLimit(p.get("vixMin")), vixMax = vixLimit(p.get("vixMax"));
        if (vixMin != null && vixMax != null) out.add("Only when India VIX is between " + vixMin + " and " + vixMax + ".");
        else if (vixMin != null) out.add("Only when India VIX is at least " + vixMin + ".");
        else if (vixMax != null) out.add("Only when India VIX is at most " + vixMax + ".");

        if (p.containsKey("maxStopPoints")) out.add("Stop never more than " + p.get("maxStopPoints") + " points from entry.");
        if (p.containsKey("minStopPoints") && aboveZero(p.get("minStopPoints"))) out.add("Stop at least " + p.get("minStopPoints") + " points from entry.");
        if (p.containsKey("earlyExitPoints")) out.add("Early exit when a candle closes " + p.get("earlyExitPoints") + " points against entry within " + p.getOrDefault("earlyExitCandles", "3") + " candles.");
        if (p.containsKey("trailAfterPoints")) out.add("Trail after " + p.get("trailAfterPoints") + " points.");
        if (p.containsKey("trailAfterR")) out.add("Trail after " + p.get("trailAfterR") + "R.");
        if ("true".equalsIgnoreCase(p.get("breakevenOnTrail"))) out.add("Breakeven on trail.");
        if ("true".equalsIgnoreCase(p.get("bounceHourly"))) out.add("Bounce filter: trade only when the last completed hour's low is above the hour before it.");
        if (p.containsKey("breakevenLockPoints")) out.add("Locking " + p.get("breakevenLockPoints") + " points.");
        if (p.containsKey("trailMinutes"))
            out.add("0".equals(p.get("trailMinutes")) ? "No candle trail." : "Trail on " + p.get("trailMinutes") + "-minute lows and highs.");

        if (p.containsKey("targetR")) out.add("Target " + p.get("targetR") + "R.");
        if (p.containsKey("targetPoints")) out.add("0".equals(p.get("targetPoints")) ? "No target." : "Target " + p.get("targetPoints") + " points.");
        if (p.containsKey("followThroughPoints") && p.containsKey("followThroughMinutes"))
            out.add("Exit if not " + p.get("followThroughPoints") + " points in favour within " + p.get("followThroughMinutes") + " minutes.");
        out.add("Square-off at 15:20.");

        if (p.containsKey("lots")) out.add(StrategyDescriptionParser.lots(p.get("lots")) + ".");
        if (p.containsKey("costPerTrade")) out.add("Charges ₹" + p.get("costPerTrade") + " per trade.");
        if (p.containsKey("slippagePoints")) out.add("Slippage " + p.get("slippagePoints") + " points.");
        return String.join(" ", out);
    }

    /** The opening-range gap filter, in the words the parser reads (% or points, with the optional maximum). */
    private static void gap(Map<String, String> p, List<String> out) {
        String f = p.getOrDefault("gapFilter", "").toUpperCase(Locale.ROOT);
        boolean ema = "EMA_CROSS".equals(p.get("referenceMode"));
        // The EMA crossover measures in % only: its points and maximum-gap settings are refused by the engine, so none is described.
        boolean pts = p.containsKey("gapPoints") && !ema;
        String given = p.get("gapPct") == null ? "" : p.get("gapPct").trim();
        // A gap filter with no size reads as 0.2%, the default both the opening-range and the EMA engines use.
        boolean filtered = !f.isEmpty() && !f.equals("NONE");   // a size with no filter does nothing, so it is not described
        String size = !filtered ? null : pts ? p.get("gapPoints") + " points" : !given.isEmpty() ? given + "%" : "0.2%";
        switch (f) {
            // "of X or more" for every kind: the engine trades a gap of exactly the size (>=), so the words must include it.
            // Note: opening-range descriptions that said "above X" now say "of X or more" (a wording change, not a rule change).
            case "GAP_UP" -> out.add(size == null ? "Only on gap-up days." : "Only on gap-up days of " + size + " or more.");
            case "GAP_DOWN" -> out.add(size == null ? "Only on gap-down days." : "Only on gap-down days of " + size + " or more.");
            case "FLAT" -> out.add(size == null ? "Only on flat opens." : "Only on flat opens within " + size + " of the previous close.");
            case "NOT_GAP_DOWN" -> out.add(size == null ? "Except on gap-down days." : "Except on gap-down days of " + size + " or more.");
            case "ANY_GAP" -> out.add(size == null ? "Only on gap days." : "Opens at least " + size + " away from the previous close" + (ema ? ", either way." : "."));
            default -> { if (size != null) out.add("Gap size " + size + "."); }
        }
        if (ema) return;
        if (p.containsKey("maxGapPoints")) out.add("Skip gaps above " + p.get("maxGapPoints") + " points.");
        else if (p.containsKey("maxGapPct")) out.add("Skip gaps above " + p.get("maxGapPct") + "%.");
    }

    /** A vixMin / vixMax value to write, or null when it is off (unset or 0, as VixFilter reads it). */
    private static String vixLimit(String v) {
        if (v == null) return null;
        try { return Double.parseDouble(v) == 0 ? null : v; } catch (NumberFormatException e) { return v; }
    }

    /** A 0-1 share as a percentage: "0.33" → "33", "0.5" → "50". */
    private static String pct(String fraction) {
        return new java.math.BigDecimal(fraction).movePointRight(2).stripTrailingZeros().toPlainString();
    }

    private static String num(double v) {
        String s = String.valueOf(Math.round(v * 100) / 100.0);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** A number above 0 ("0" or blank switch a filter off). */
    private static boolean positive(String v) {
        try { return v != null && Double.parseDouble(v.trim()) > 0; } catch (NumberFormatException e) { return false; }
    }

    /** True for a setting above zero (0 is "off" and is not described). */
    private static boolean aboveZero(String raw) {
        try { return Double.parseDouble(raw.trim()) > 0; } catch (NumberFormatException e) { return false; }
    }
}

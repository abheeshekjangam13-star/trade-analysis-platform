package com.tradeanalysis.strategy.describe;

import com.tradeanalysis.common.indicator.Params;
import com.tradeanalysis.strategy.engine.NiftyOpeningBreakoutEngine;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads strategy parameters from a plain-English description, e.g.
 * "CE only on gap-up days above 0.2%, 3 lots, 1 trade per day, trail on 5-min lows, target 80 points, no entry after 14:00".
 *
 * Deterministic rules (no AI): every rule records the words it matched, so the user can see why each parameter was
 * set, and sentences no rule understood are returned for the user to check before confirming. Values outside a sane
 * range are not set and come back as warnings. The result is only a proposal; nothing is saved here.
 */
@Component
public class StrategyDescriptionParser {

    public record Finding(String key, String value, String text, String note) {}

    public record Result(String type, boolean typeDetected, Map<String, String> parameters, List<Finding> findings,
                         List<String> warnings, List<String> notUnderstood, String suggestedName) {}

    private static final int F = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final java.util.regex.Pattern NEGATED_BOUNCE = java.util.regex.Pattern.compile(
            "(?i)\\b(no|without|skip|disable|turn\\s+off|switch\\s+off|not|off|don'?t\\s+use|do\\s+not\\s+use|remove)\\s+(the\\s+)?(bounce\\s+filter|hourly\\s+bounce)\\b"
            + "|\\bbounce\\s+filter\\s*:?\\s*(off|no|none|disabled|removed)\\b"
            + "|\\b(no|without|not)\\s+(a\\s+|the\\s+)?higher\\s+(hourly\\s+)?low\\s+(on\\s+the\\s+hour|each\\s+hour)\\b");
    private static final String NUM = "(\\d+(?:\\.\\d+)?)";
    private static final String TIME = "(\\d{1,2}(?:[:.]\\d{2})?\\s*(?:am|pm)?)";
    /** "9/21 SMA crossover", "SMA crossover", "SMA 9/21 cross". */
    private static final String SMA_CROSS = "\\b\\d{1,3}\\s*/\\s*\\d{1,3}\\s*sma\\b|\\bsma\\s*\\(?\\s*\\d{1,3}\\s*/\\s*\\d{1,3}|\\bsma\\s+cross(over|es|ing)?\\b";
    private static final String CUP_HANDLE = "\\bcup\\s*(and|&|-|n)\\s*handle\\b";
    /** SMC + CRT: liquidity sweep of the 1-hour range, displacement, fair value gap retest (SmcCrtEngine). */
    private static final String SMC_CRT = "\\bsmc\\s*(\\+|and|&)?\\s*crt\\b";
    /** 2026-11-08, 08-11-2026, 8 Nov 2026 or 8 November 2026. */
    private static final String DATE = "(\\d{4}-\\d{2}-\\d{2}|\\d{1,2}[-/]\\d{1,2}[-/]\\d{4}|\\d{1,2}\\s+[a-z]{3,9}\\s+\\d{4})";
    private static final Map<String, Integer> WORDS = Map.of("one", 1, "two", 2, "three", 3, "four", 4, "five", 5,
            "single", 1, "a", 1, "once", 1, "twice", 2);
    private static final String COUNT = "(\\d+|one|two|three|four|five|single|a)";

    /** Words that are always fine to leave out of the "not understood" list. */
    private static final Pattern FILLER = Pattern.compile("^[\\s\\p{Punct}–—₹]*(and|with|then|also|only|the|a|an|on|for|of|in|at|to|use|strategy|nifty(\\s*50)?)?[\\s\\p{Punct}–—]*$", F);

    public Result parse(String description) {
        String text = normalize(description == null ? "" : description);
        Scan scan = new Scan(text);

        String type = detectType(scan);
        boolean detected = type != null;
        if (type == null) type = "NIFTY_OPENING_BREAKOUT";

        // The index: "Bank Nifty" trades BANKNIFTY (monthly expiry, 100-point strikes, lot 30); NIFTY is the default.
        if (scan.find("\\b(bank\\s*nifty|banknifty|nifty\\s*bank)\\b")) {
            scan.params.put("underlying", "BANKNIFTY");
            scan.builtin("\\b(bank\\s*nifty|banknifty|nifty\\s*bank)\\b",
                    "Index: Bank Nifty (monthly expiry, 100-point strikes, lot 30)");
        } else if (scan.find("\\bnifty\\s*50\\b")) {
            // Written out as "Nifty 50" (as StrategyDescriber does when the strategy names its index): keep it explicit.
            scan.params.put("underlying", "NIFTY");
            scan.builtin("\\bnifty\\s*50\\b", "Index: NIFTY 50 (weekly expiry, 50-point strikes, lot 65)");
        }

        switch (type) {
            case "SMA_CROSSOVER" -> sma(scan);
            case "RSI_THRESHOLD" -> rsi(scan);
            case "MACD_SIGNAL" -> macd(scan);
            default -> breakout(scan);
        }

        if (type.equals("NIFTY_OPENING_BREAKOUT")) {
            try {
                Params p = new Params(new HashMap<>(scan.params));
                NiftyOpeningBreakoutEngine.validateParams(p);
            } catch (IllegalArgumentException e) {
                scan.warnings.add("These parameters would be rejected: " + e.getMessage());
            }
        }
        if (text.isBlank()) scan.warnings.add("Describe the strategy first");
        else if (scan.params.isEmpty()) scan.warnings.add("No parameters found; fill them in by hand or describe the rules in more detail");

        return new Result(type, detected, scan.params, scan.findings, scan.warnings, scan.leftovers(), suggestName(type, scan.params));
    }

    /**
     * Text copied from web pages often loses the space between a heading and the next sentence ("Trail the SLAfter
     * every", "gapAt 9:20"): put it back before a capitalised word glued to the previous one. Arrows become spaces.
     */
    static String normalize(String text) {
        return text.replaceAll("(?<=[\\p{L}?)%])(?=\\p{Lu}\\p{Ll}{2,})", " ")
                .replaceAll("\\s*(→|->|=>|⇒)\\s*", " → ");
    }

    // ── Type ─────────────────────────────────────────────────────────────────

    private String detectType(Scan s) {
        // An EMA crossover that buys CE/PE is the intraday option engine (EMA_CROSS), not the equity SMA strategy.
        if (s.find("\\bema\\b") && s.find("\\b(ce|pe|calls?|puts?)\\b")) return "NIFTY_OPENING_BREAKOUT";
        // Likewise an SMA crossover on CE/PE is the intraday SMA_CROSS engine; a cup and handle is always an option engine.
        if (s.find(SMA_CROSS) && s.find("\\b(ce|pe|calls?|puts?|both\\s+sides)\\b")) return "NIFTY_OPENING_BREAKOUT";
        if (s.find(CUP_HANDLE)) return "NIFTY_OPENING_BREAKOUT";
        if (s.find(SMC_CRT)) return "NIFTY_OPENING_BREAKOUT";
        if (s.find("\\b(sma|simple moving average|moving[- ]average)\\b.*\\bcross") || s.find("\\b\\d+\\s*/\\s*\\d+\\s*(sma|ma)\\b"))
            return "SMA_CROSSOVER";
        if (s.find("\\brsi\\b")) return "RSI_THRESHOLD";
        if (s.find("\\bmacd\\b")) return "MACD_SIGNAL";
        if (s.find("\\b(ce|pe|calls?|puts?|breakout|breakdown|orb|opening range|gap[- ]?(up|down)|nifty)\\b")) return "NIFTY_OPENING_BREAKOUT";
        return null;
    }

    // ── NIFTY opening breakout ───────────────────────────────────────────────

    private void breakout(Scan s) {
        // Step-by-step write-ups: headings and flow words carry no rule of their own.
        s.ignore("\\b(here'?s|here\\s+is|this\\s+is)\\b[^.\\n]{0,60}?\\b(strategy|setup|rules?|plan)\\b([^.\\n]{0,30}?\\bstep[- ]by[- ]step\\b)?\\s*:?");
        s.ignore("\\bstep\\s*\\d{1,2}\\s*[—–:.)-]?");
        s.ignore("\\b(all\\s+(\\d+|three|two|four)\\s+)?conditions?\\s+(are\\s+)?(met|passed|satisfied)\\b");
        s.ignore("\\bif\\s+no\\s*→?\\s*$|\\bif\\s+(yes|no)\\s*(→|:|,)");
        s.ignore("\\b(market\\s+opens?|at\\s+market\\s+open)\\s*(\\(?\\s*(at\\s+)?9[:.]15\\s*(am|ist)?\\s*\\)?)?");
        s.ignore("\\benter\\s+the\\s+trade\\b");

        // India VIX range (vixMin / vixMax, every reference mode): read first, so no other rule takes its numbers.
        String vix = "\\b(only\\s+)?(when|if|on\\s+days?\\s+(when|where))?\\s*(india\\s+)?vix\\s+(is\\s+)?";
        s.match(vix + "between\\s+" + NUM + "\\s*(and|-|–|to)\\s*" + NUM,
                m -> { s.setNum("vixMin", m.group(6), 1, 100, m); s.setNum("vixMax", m.group(8), 1, 100, m); });
        s.match(vix + "(at\\s+least|above|over|>=?|≥)\\s*" + NUM, m -> s.setNum("vixMin", m.group(7), 1, 100, m));
        s.match(vix + "(at\\s+most|below|under|<=?|≤)\\s*" + NUM, m -> s.setNum("vixMax", m.group(7), 1, 100, m));

        // Follow-through exit (followThroughPoints / followThroughMinutes): "Exit if not 15 points in favour within 30
        // minutes". Read early, so the points and minutes aren't taken as a target, trail or reference range.
        s.match("\\b(exit|close)\\s+(the\\s+trade\\s+)?if\\s+(it\\s+)?(is\\s+)?(not|hasn'?t\\s+(moved|gone)|has\\s+not\\s+(moved|gone)|doesn'?t\\s+(move|go)|does\\s+not\\s+(move|go))\\s+\\+?"
                        + NUM + "\\s*(points?|pts?)\\s+(in\\s+(its\\s+)?favou?r\\s+)?(within|in)\\s+" + NUM + "\\s*(minutes?|mins?)\\b",
                m -> { s.setNum("followThroughPoints", m.group(10), 1, 1000, m); s.setNum("followThroughMinutes", m.group(15), 5, 360, m); });

        // Opening-range filters on the previous session (openVsPrevRange / prevCandleConfirms), read before the
        // previous-day and gap rules, which would take "opens below ... low" as a reference mode or a gap.
        String PREV_SESSION = "(the\\s+)?(previous|prior|last)\\s+session'?s?";
        s.match("\\bonly\\s+when\\s+the\\s+day\\s+opens\\s+(below|above|inside|outside)\\s+" + PREV_SESSION + "\\s+(low|high|range)\\b",
                m -> s.set("openVsPrevRange", m.group(1).toUpperCase(Locale.ROOT), m, "Opens " + m.group(1).toLowerCase(Locale.ROOT) + " the previous session's " + m.group(4).toLowerCase(Locale.ROOT)));
        s.match("\\bonly\\s+after\\s+a\\s+(red|green)\\s+session\\b|\\bonly\\s+after\\s+a\\s+session\\s+in\\s+the\\s+trade'?s\\s+direction\\s*:\\s*red\\s+for\\s+pe\\s*,\\s*green\\s+for\\s+ce\\b",
                m -> s.set("prevCandleConfirms", "true", m, "The previous session must point the trade's way: red for PE, green for CE"));
        // Opt-in: the 09:15 candle's close is the signal when it closes past the level (triggerOnReferenceClose).
        s.match("\\bif\\s+the\\s+09:15\\s+candle\\s+closes\\s+past\\b[^.]*?,?\\s*buys\\s+at\\s+09:20\\b|\\bbuys?\\s+at\\s+the\\s+09:15\\s+candle'?s?\\s+close\\b|\\btrigger\\s+on\\s+the\\s+09:15\\s+candle'?s?\\s+close\\b",
                m -> s.set("triggerOnReferenceClose", "true", m, "Buys at the 09:15 candle's close when it closes past the level"));
        // Failed sweep of the previous session's extreme (prevRangeSweep): read before the previous-day rules take "high"/"low".
        s.match("\\bonly\\s+when\\s+the\\s+opening\\s+range\\s+(trades|goes)\\s+(above|below)\\s+" + PREV_SESSION + "\\s+(high|low)\\b"
                        + "|\\bonly\\s+when\\s+the\\s+opening\\s+range\\s+sweeps\\s+" + PREV_SESSION + "\\s+range(\\s*:\\s*above\\s+its\\s+high\\s+for\\s+pe\\s*,\\s*below\\s+its\\s+low\\s+for\\s+ce)?",
                m -> s.set("prevRangeSweep", "true", m, "The opening range must take out the previous session's high (PE) / low (CE)"));
        // Widest opening range to trade on (maxRangePoints): "Skip ranges over 120 points", "skip days when the opening
        // range is wider than 120 points", "opening range at most 120 points". Read early, so the points aren't a target.
        s.match("\\b(?:skip|avoid|no\\s+trades?\\s+(?:on|when))\\s+(?:the\\s+)?(?:days?\\s+(?:when|with)\\s+(?:the\\s+|an?\\s+)?)?(?:opening\\s+)?ranges?\\s+(?:is\\s+)?"
                        + "(?:over|above|wider\\s+than|more\\s+than|bigger\\s+than|>=?|≥)\\s*" + NUM + "\\s*(?:points?|pts?)\\b",
                m -> s.setNum("maxRangePoints", m.group(1), 1, 2000, m));
        s.match("\\b(?:opening\\s+)?range\\s+(?:of\\s+)?(?:at\\s+most|up\\s+to|no\\s+more\\s+than|<=|≤)\\s*" + NUM + "\\s*(?:points?|pts?)\\b",
                m -> s.setNum("maxRangePoints", m.group(1), 1, 2000, m));
        // Narrowest range to trade on (minRangePoints): "Skip ranges under 60 points", "opening range at least 60 points".
        s.match("\\b(?:skip|avoid)\\s+(?:the\\s+)?(?:days?\\s+(?:when|with)\\s+(?:the\\s+|an?\\s+)?)?(?:opening\\s+|reference\\s+)?ranges?\\s+(?:is\\s+)?"
                        + "(?:under|below|narrower\\s+than|less\\s+than|smaller\\s+than|<)\\s*" + NUM + "\\s*(?:points?|pts?)\\b"
                        + "|\\b(?:opening\\s+|reference\\s+)?range\\s+(?:of\\s+)?at\\s+least\\s*" + NUM + "\\s*(?:points?|pts?)\\b",
                m -> s.setNum("minRangePoints", m.group(1) != null ? m.group(1) : m.group(2), 1, 2000, m));
        // Widest previous session to trade after (prevRangeMaxPoints): "Skip the day after a session wider than 350 points",
        // "skip if yesterday's range is over 350 points".
        s.match("\\bskip\\s+the\\s+day\\s+after\\s+an?\\s+(?:session|day)\\s+(?:wider|bigger|larger)\\s+than\\s*" + NUM + "\\s*(?:points?|pts?)\\b"
                        + "|\\bskip\\s+(?:the\\s+day\\s+)?(?:if|when)\\s+yesterday['’]?s\\s+range\\s+(?:is\\s+|was\\s+)?(?:over|above|wider\\s+than|more\\s+than)\\s*" + NUM + "\\s*(?:points?|pts?)\\b",
                m -> s.setNum("prevRangeMaxPoints", m.group(1) != null ? m.group(1) : m.group(2), 1, 3000, m));

        // Entry guards (skipIfGapFilled, maxSwingPoints / swingMinutes; see EntryGuard), read before the reference modes:
        // "the gap has filled" is not the gap-fill strategy, and the swing's points and minutes aren't a target or trail.
        s.match("\\b(?:skip|no|don'?t\\s+take)\\s+(?:the\\s+)?(?:breakouts?|entr(?:y|ies)|trades?)\\s+(?:once|after|if|when)\\s+(?:the\\s+)?(?:opening\\s+)?gap\\s+"
                        + "(?:has\\s+(?:been\\s+)?|is\\s+|was\\s+|gets\\s+)?(?:filled|fills|closed|closes)\\b"
                        + "|\\bskip\\s+(?:the\\s+)?(?:days?|breakouts?)\\s+(?:once|after|when|where)\\s+(?:the\\s+)?gap\\s+(?:has\\s+)?(?:filled|fills)\\b",
                m -> s.set("skipIfGapFilled", "true", m, "No CE once a gap-up has filled (PE: once a gap-down has filled)"));
        s.match("\\b(?:skip|no|avoid)\\s+(?:the\\s+)?(?:breakouts?|entr(?:y|ies)|trades?)\\s+(?:right\\s+|straight\\s+)?(?:after|following|out\\s+of)\\s+(?:a\\s+)?"
                        + "(?:swing|move|v[- ]?reversal|whipsaw)\\s+of\\s+" + NUM + "\\s*(?:points?|pts?)(?:\\s+against\\s+(?:them|it|the\\s+trade))?"
                        + "(?:\\s+(?:within|in)\\s+(?:the\\s+(?:last\\s+)?)?" + NUM + "\\s*(?:minutes?|mins?))?",
                m -> { s.setNum("maxSwingPoints", m.group(1), 1, 2000, m);
                       if (m.group(2) != null) s.setInt("swingMinutes", m.group(2), 5, 120, m); });
        // minRvol / rvolDays (EntryGuard): "Skip breakouts with relative volume below 1.2 (20-session average)", or
        // "only enter when RVOL is at least 1.5 over 20 sessions".
        String rvolDays = "(?:\\s*\\(\\s*" + NUM + "[- ]?(?:sessions?|days?)\\s+(?:average|avg)\\s*\\)|\\s+(?:over|across|vs\\.?|against)\\s+(?:the\\s+)?(?:last\\s+)?"
                + NUM + "\\s*(?:sessions?|days?)(?:\\s+(?:average|avg))?)?";
        s.match("\\b(?:skip|no|avoid)\\s+(?:the\\s+)?(?:breakouts?|entr(?:y|ies)|trades?)\\s+(?:with|on|when|if|where)\\s+(?:the\\s+)?(?:a\\s+)?"
                        + "(?:relative\\s+volume|rvol)\\s+(?:is\\s+)?(?:below|under|less\\s+than|<)\\s*" + NUM + "(?:\\s*x\\b)?" + rvolDays
                + "|\\bonly\\s+(?:enter|trade|take\\s+(?:the\\s+)?(?:breakouts?|entr(?:y|ies)|trades?))\\s+(?:when|if|with)\\s+(?:the\\s+)?"
                        + "(?:relative\\s+volume|rvol)\\s+(?:is\\s+)?(?:at\\s+least|above|over|>=?|≥)\\s*" + NUM + "(?:\\s*x\\b)?" + rvolDays,
                m -> { String v = m.group(1) != null ? m.group(1) : m.group(4);
                       String d = m.group(1) != null ? (m.group(2) != null ? m.group(2) : m.group(3)) : (m.group(5) != null ? m.group(5) : m.group(6));
                       s.setNum("minRvol", v, 0.1, 10, m);
                       if (d != null) s.setInt("rvolDays", d, 5, 60, m); });

        // entryCandleMinutes=3: "Entries on 3-minute closes", or "on a 3-minute close above R1" (only the "3-minute" is
        // used, so the close's own wording still reads as the entry rule). Read before the reference range length.
        s.match("\\b(?:entr(?:y|ies)|trades?|enter)\\s+on\\s+(?:a\\s+)?3[- ]?min(?:ute)?\\s+(?:candle\\s+)?closes?\\b",
                m -> s.set("entryCandleMinutes", "3", m, "Entries on 3-minute candle closes (backtests only for now)"));
        s.match("\\b3[- ]?min(?:ute)?(?=\\s+(?:candle\\s+)?close[sd]?\\b)",
                m -> s.set("entryCandleMinutes", "3", m, "Entries on 3-minute candle closes (backtests only for now)"));

        // ── Pivot (CPR) breakout: R1 / S1 from yesterday, stop at the pivot (CprEngine) ──
        boolean cpr = s.peek("\\bcpr\\b|\\bcentral\\s+pivot\\b|\\bpivot\\s+(point\\s+)?(breakout|levels?)\\b|\\b(above|below)\\s+(the\\s+)?(r1|s1)\\b");
        if (cpr) {
            s.params.put("referenceMode", "CPR");
            s.findings.add(new Finding("referenceMode", "CPR", "CPR / pivot", "Pivot (CPR) breakout: CE above yesterday's R1, PE below S1"));
            // A width band ("CPR width between 0.15% and 0.3%") and a minimum ("CPR wider than 0.15%") come before the maximum.
            s.match("\\b(cpr|cpr\\s+band|cpr\\s+width)\\s+(is\\s+)?between\\s+" + NUM + "\\s*%?\\s*(and|-|–|to)\\s*" + NUM + "\\s*%",
                    m -> { s.setNum("minCprWidthPct", m.group(3), 0.01, 5, m); s.setNum("maxCprWidthPct", m.group(5), 0.01, 5, m); });
            s.match("\\b(cpr|cpr\\s+band|cpr\\s+width)\\s+(is\\s+)?(wider\\s+than|above|over|more\\s+than|>|greater\\s+than)\\s*" + NUM + "\\s*%",
                    m -> s.setNum("minCprWidthPct", m.group(4), 0.01, 5, m));
            s.match("\\b(cpr|cpr\\s+band|cpr\\s+width)\\s+(is\\s+)?(narrower\\s+than|below|under|less\\s+than|at\\s+most|up\\s+to|<=?|≤)\\s*" + NUM + "\\s*%"
                    + "|\\bnarrow[- ]cpr\\s*(days?)?\\s*\\(?\\s*(width\\s+)?(below|under|at\\s+most|up\\s+to|<=?|≤)\\s*" + NUM + "\\s*%\\s*\\)?",
                    m -> s.setNum("maxCprWidthPct", m.group(4) != null ? m.group(4) : m.group(8), 0.01, 5, m));
            s.match("\\bnarrow[- ]cpr\\b", m -> { if (!s.params.containsKey("maxCprWidthPct")) s.note(m, "Narrow CPR: give the width, e.g. \"CPR narrower than 0.15%\""); });
            s.builtin("\\b(pivot|cpr)\\s+levels?\\s+(from|of)\\s+(the\\s+)?(previous|prior|yesterday'?s?)\\s+(session|day)\\b", "Pivot levels from yesterday's high, low and close");
            s.builtin("\\bopens?\\s+between\\s+(the\\s+)?s1\\s+and\\s+(the\\s+)?r1\\b", "The day must open between S1 and R1");
            s.builtin("\\b(a\\s+)?5[- ]?min(ute)?\\s+candle\\s+closes\\s+(above|below)\\s+(the\\s+)?(r1|s1)\\b|\\bcloses?\\s+(above|below)\\s+(the\\s+)?(r1|s1)\\b",
                    "Entry on a 5-min close above R1 (CE) / below S1 (PE)");
            s.builtin("\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|=)\\s+(the\\s+)?pivot\\b", "Stop at the pivot");
        }

        // ── Cup and handle: break of the morning rim after a cup and a shallow handle (CupHandleEngine) ──
        boolean cupHandle = s.peek(CUP_HANDLE);
        if (cupHandle) {
            s.params.put("referenceMode", "CUP_HANDLE");
            s.findings.add(new Finding("referenceMode", "CUP_HANDLE", "cup and handle",
                    "Cup and handle: CE on a close above the morning high after a cup and a shallow handle, PE below the morning low"));
            // Read first, so the general rules don't take the time as the entry window, the % as a gap or the points as a target.
            s.match("\\brim\\s+(set\\s+|is\\s+the\\s+(morning\\s+)?(high|low|extreme)\\s+)?(before|by|until)\\s+" + TIME, m -> s.setTime("rimEnd", m.group(5), m));
            s.match("\\bcup\\s+(at\\s+least|of\\s+at\\s+least|>=|≥|min(imum)?)\\s*" + NUM + "\\s*(points?|pts?)(\\s+deep)?\\b",
                    m -> s.setNum("cupMinPoints", m.group(3), 1, 5000, m));
            s.match("\\bcup\\s+(at\\s+most|up\\s+to|<=|≤|max(imum)?)\\s*" + NUM + "\\s*(points?|pts?)(\\s+deep)?\\b",
                    m -> s.setNum("cupMaxPoints", m.group(3), 1, 10000, m));
            s.match("\\bno\\s+max(imum)?\\s+cup\\s+depth\\b", m -> s.set("cupMaxPoints", "0", m, "No maximum cup depth"));
            s.match("\\b(back\\s+)?within\\s+" + NUM + "\\s*%\\s+of\\s+the\\s+cup'?s?\\s+depth\\s+(from|of|under|below)\\s+the\\s+rim\\b",
                    m -> s.setNum("rimTolerance", share(m.group(2)), 0, 0.5, m));
            s.match("\\bhandle\\s+(at\\s+most|up\\s+to|<=|≤|max(imum)?)\\s*" + NUM + "\\s*%(\\s+of\\s+the\\s+cup('?s\\s+depth)?)?",
                    m -> s.setNum("handleMax", share(m.group(3)), 0.05, 0.5, m));
            s.match("\\bhandle\\s+(must\\s+)?(hold|stay\\s+(above|beyond)|respect)s?\\s+the\\s+20\\s*(-?\\s*period\\s+)?ema\\b",
                    m -> s.set("handleEma", "true", m, "Each handle candle must close beyond the 20 EMA"));
            s.match("\\b(sl|stop(?:[- ]loss)?)\\s+" + NUM + "\\s*(points?|pts?)\\s+(beyond|below|above|under|past)\\s+the\\s+handle(\\s+(low|high|extreme))?\\b",
                    m -> s.setNum("stopBufferPoints", m.group(2), 0, 500, m));
            s.match("\\btarget\\s+" + NUM + "\\s*(x|×|times)\\s+the\\s+cup'?s?\\s+depth\\b", m -> s.setNum("cupTarget", m.group(1), 0, 5, m));
            s.match("\\btarget\\s+the\\s+(full\\s+)?cup'?s?\\s+depth\\b|\\bmeasured[- ]move\\s+target\\b", m -> s.set("cupTarget", "1", m, "Target: the cup's depth"));
            s.match("\\bno\\s+cup\\s+target\\b", m -> s.set("cupTarget", "0", m, "No cup target"));
            s.match("\\bskip\\s+(the\\s+day\\s+)?after\\s+(a\\s+)?wide\\s+days?\\s*:?\\s*yesterday'?s\\s+range\\s+(over|above|more\\s+than)\\s+" + NUM
                    + "\\s*(x|×|times)\\s+(its|the)\\s+(" + NUM + "[- ](day|session)\\s+)?average(\\s+range)?\\b", m -> {
                s.setNum("maxPrevRangeRatio", m.group(4), 1, 5, m);
                if (m.group(8) != null) s.setNum("prevRangeDays", m.group(8), 3, 60, m);
            });
            s.match("\\bno\\s+wide[- ]day\\s+skip\\b", m -> s.set("maxPrevRangeRatio", "0", m, "No wide-day skip"));
            s.match("\\bwide[- ]day\\s+average\\s+over\\s+" + NUM + "\\s+(days|sessions)\\b", m -> s.setNum("prevRangeDays", m.group(1), 3, 60, m));
            s.builtin(CUP_HANDLE + "(\\s*:\\s*breakout\\s+from\\s+the\\s+morning\\s+rim\\s+after\\s+a\\s+cup\\s+and\\s+a\\s+shallow\\s+handle)?", "Cup and handle");
        }

        // ── SMC + CRT: sweep of the 1-hour range, displacement, fair value gap retest (SmcCrtEngine) ──
        if (s.peek(SMC_CRT)) {
            s.params.put("referenceMode", "SMC_CRT");
            s.findings.add(new Finding("referenceMode", "SMC_CRT", "SMC + CRT",
                    "SMC + CRT: a sweep of the 09:15–10:15 range, a displacement and a fair value gap retest"));
            s.builtin(SMC_CRT + "\\s*:?\\s*sweep\\s+of\\s+the\\s+09:15[\\u2013-]10:15\\s+range,?\\s+then\\s+displacement\\s+and\\s+a\\s+fair\\s+value\\s+gap\\s+retest\\.?", "SMC + CRT");
            s.builtin("\\bstop\\s+beyond\\s+the\\s+sweep\\.?", "Stop beyond the sweep");
            s.builtin("\\btarget\\s+the\\s+far\\s+side\\s+of\\s+the\\s+range\\.?", "Target the far side of the range");
            s.match("\\bentries\\s+until\\s+" + TIME + "\\.?", m -> s.setTime("entryUntil", m.group(1), m));
            s.match("\\bgap\\s+at\\s+least\\s*" + NUM + "\\s*points?\\b", m -> s.setNum("minGapPoints", m.group(1), 0, 500, m));
            s.match("\\bdisplacement\\s+body\\s+at\\s+least\\s*" + NUM + "\\s+of\\s+its\\s+range\\b", m -> s.setNum("displacementBody", m.group(1), 0.3, 0.95, m));
            s.match("\\bdisplacement\\s+range\\s+at\\s+least\\s*" + NUM + "\\s+times\\s+the\\s+average\\b", m -> s.setNum("displacementRange", m.group(1), 0, 5, m));
            s.match("\\bstop\\s+buffer\\s*" + NUM + "\\s*points?\\s+beyond\\s+the\\s+sweep\\b", m -> s.setNum("stopBufferPoints", m.group(1), 0, 100, m));
            s.match("\\bmax\\s+risk\\s*" + NUM + "\\s*points?\\b", m -> s.setNum("maxRiskPoints", m.group(1), 5, 500, m));
            s.match("\\breward\\s+at\\s+least\\s*" + NUM + "\\s+times\\s+the\\s+risk\\b", m -> s.setNum("minRewardRisk", m.group(1), 1, 5, m));
            s.match("\\bfar\\s+side\\s+counts\\s+only\\s+on\\s+a\\s+close\\s+beyond\\s+it\\.?", m -> s.set("farSideRule", "CLOSE_BEYOND", m, null));
            s.match("\\bdisplacement\\s+size\\s+measured\\s+against\\s+the\\s+sweep\\s+candle\\.?", m -> s.set("displacementSizeRef", "SWEEP", m, null));
        }

        // ── SMA crossover on 5-min candles (EmaCrossEngine, simple averages) ──
        boolean smaCross = !cupHandle && s.peek(SMA_CROSS);
        if (smaCross) {
            s.params.put("referenceMode", "SMA_CROSS");
            s.findings.add(new Finding("referenceMode", "SMA_CROSS", "SMA crossover", "5-min SMA crossover: CE when the fast SMA crosses above the slow one, PE below"));
            s.match("\\b(\\d{1,3})\\s*sma\\s+cross(es|ing)?\\s+(above|over|below|under)\\s+(the\\s+)?(\\d{1,3})\\s*sma\\b",
                    m -> { s.setInt("fastSma", m.group(1), 2, 200, m); s.setInt("slowSma", m.group(5), 2, 400, m); });
            s.match("\\bsma\\s*\\(?\\s*(\\d{1,3})\\s*/\\s*(\\d{1,3})\\s*\\)?(\\s+cross(over|es)?)?\\b|\\b(\\d{1,3})\\s*/\\s*(\\d{1,3})\\s*sma(\\s+cross(over|es)?)?\\b",
                    m -> { s.setInt("fastSma", first(m, 1, 5), 2, 200, m); s.setInt("slowSma", first(m, 2, 6), 2, 400, m); });
            s.match("\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|below|above)\\s+(the\\s+)?(low|high|lowest\\s+low|highest\\s+high)"
                    + "(\\s*\\(?\\s*(ce|pe)\\s*\\)?\\s*(/|or|and)\\s*(the\\s+)?(low|high|lowest\\s+low|highest\\s+high)\\s*\\(?\\s*(ce|pe)\\s*\\)?)?"
                    + "\\s+of\\s+the\\s+last\\s+(?<n>\\d{1,2})\\s+(5[- ]?min(ute)?\\s+)?candles\\b",
                    m -> s.setInt("swingBars", m.group("n"), 1, 20, m));
            s.builtin("\\b(ce|pe)\\s+when\\s+it\\s+crosses\\s+(above|below)\\b", "The other side on the opposite cross");
            s.builtin("\\bsma\\s+cross(over|es)?(\\s+on\\s+5[- ]minute\\s+closes)?\\b|\\bcross(es)?\\s+(above|below)\\s+the\\s+slow\\s+sma\\b", "SMA crossover");
        }

        // ── EMA crossover on 5-min candles (EmaCrossEngine) ──
        boolean emaCross = !cupHandle && !smaCross && s.peek("\\bema\\b");
        if (emaCross) {
            s.params.put("referenceMode", "EMA_CROSS");
            s.findings.add(new Finding("referenceMode", "EMA_CROSS", "EMA crossover", "5-min EMA crossover: CE when the fast EMA crosses above the slow one, PE below"));
            s.match("\\b(\\d{1,3})\\s*ema\\s+cross(es|ing)?\\s+(above|over|below|under)\\s+(the\\s+)?(\\d{1,3})\\s*ema\\b",
                    m -> { s.setInt("fastEma", m.group(1), 2, 200, m); s.setInt("slowEma", m.group(5), 2, 400, m); });
            s.match("\\bema\\s*\\(?\\s*(\\d{1,3})\\s*/\\s*(\\d{1,3})\\s*\\)?(\\s+cross(over|es)?)?\\b|\\b(\\d{1,3})\\s*/\\s*(\\d{1,3})\\s*ema(\\s+cross(over|es)?)?\\b",
                    m -> { s.setInt("fastEma", first(m, 1, 5), 2, 200, m); s.setInt("slowEma", first(m, 2, 6), 2, 400, m); });
            s.match("\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|below|above)\\s+(the\\s+)?(low|high|lowest\\s+low|highest\\s+high)"
                    + "(\\s*\\(?\\s*(ce|pe)\\s*\\)?\\s*(/|or|and)\\s*(the\\s+)?(low|high|lowest\\s+low|highest\\s+high)\\s*\\(?\\s*(ce|pe)\\s*\\)?)?"
                    + "\\s+of\\s+the\\s+last\\s+(?<n>\\d{1,2})\\s+(5[- ]?min(ute)?\\s+)?candles\\b",
                    m -> s.setInt("swingBars", m.group("n"), 1, 20, m));
            s.match("\\bretest\\b[^.]*?\\bbreakout\\b", m -> s.set("entryMode", "RETEST_BREAKOUT", m, "Retest of the fast EMA, then a breakout above the retest candle's high"));
            s.match("\\bretest\\s+within\\s+(?<n>\\d{1,2})\\s+candles\\b", m -> s.setInt("retestWindow", m.group("n"), 1, 60, m));
            s.match("\\bstop\\s+(at|on)\\s+(the\\s+)?(slow\\s+ema|21\\s*ema)\\b", m -> s.set("stopMode", "SLOW_EMA", m, "Stop at the slow EMA"));
            s.match("\\btarget\\s+" + NUM + "\\s*R\\b", m -> s.setNum("targetR", m.group(1), 0.01, 10, m));
            s.builtin("\\b(ce|pe)\\s+when\\s+it\\s+crosses\\s+(above|below)\\b", "The other side on the opposite cross");
            s.builtin("\\bema\\s+cross(over|es)?\\b|\\bcross(es)?\\s+(above|below)\\s+the\\s+slow\\s+ema\\b", "EMA crossover");
        }

        // ── Pullback continuation: leg 1 out of the opening range, a measured pullback, entry on its roll-over (PullbackEngine) ──
        boolean pullback = !cpr && !emaCross && !smaCross && !cupHandle && s.peek("\\bpullback\\s+continuation\\b|\\b(lower[- ]high|higher[- ]low)\\s+(continuation|setup|entry|short|long)\\b");
        if (pullback) {
            s.params.put("referenceMode", "PULLBACK");
            s.findings.add(new Finding("referenceMode", "PULLBACK", "pullback continuation",
                    "Pullback continuation: after leg 1 breaks the opening range, enter when a 38.2–61.8% pullback rolls over"));
            // Read first, so the general rules don't take the % as a gap or the points as a target or stop cap.
            s.match("\\bpullback\\s+between\\s+" + NUM + "\\s*%\\s*(and|-|–|to)\\s*" + NUM + "\\s*%(\\s+of\\s+the\\s+leg)?",
                    m -> { s.setNum("pullbackMin", share(m.group(1)), 0.01, 0.99, m); s.setNum("pullbackMax", share(m.group(3)), 0.01, 0.99, m); });
            s.match("\\bpullback\\s+(at\\s+least|of\\s+at\\s+least|>=|≥)\\s*" + NUM + "\\s*%(\\s+of\\s+the\\s+leg)?",
                    m -> s.setNum("pullbackMin", share(m.group(2)), 0.01, 0.99, m));
            s.match("\\bpullback\\s+(at\\s+most|up\\s+to|<=|≤)\\s*" + NUM + "\\s*%(\\s+of\\s+the\\s+leg)?",
                    m -> s.setNum("pullbackMax", share(m.group(2)), 0.01, 0.99, m));
            s.match("\\b(cancel|skip|no\\s+trade)\\s+(the\\s+setup\\s+)?(if\\s+it\\s+goes\\s+)?(past|beyond|above|over)\\s+" + NUM + "\\s*%(\\s+of\\s+the\\s+leg)?",
                    m -> s.setNum("pullbackCancel", share(m.group(5)), 0.01, 1, m));
            s.match("\\b(first\\s+)?leg\\s+(of\\s+)?(at\\s+least|>=|≥|min(imum)?)\\s*" + NUM + "\\s*(points?|pts?)\\b",
                    m -> s.setNum("legMinPoints", m.group(5), 1, 3000, m));
            s.match("\\b(sl|stop(?:[- ]loss)?)\\s+" + NUM + "\\s*(points?|pts?)\\s+(beyond|above|below|past)\\s+the\\s+pullback(\\s+(high|low|extreme))?\\b",
                    m -> s.setNum("stopBufferPoints", m.group(2), 0, 500, m));
            s.match("\\btarget\\s+(a\\s+)?1\\s*:\\s*1\\s+extension(\\s+of\\s+the\\s+(first\\s+)?leg)?\\b|\\btarget\\s+(a\\s+)?(measured\\s+move|leg\\s+extension)\\b",
                    m -> s.set("pullbackTarget", "EXTENSION", m, "Target: a 1:1 repeat of leg 1 from the pullback"));
            s.match("\\btarget\\s+the\\s+(end\\s+of\\s+the\\s+leg|leg'?s?\\s+(low|high|end)|day'?s?\\s+(low|high))\\b",
                    m -> s.set("pullbackTarget", "LEG_LOW", m, "Target: the end of leg 1"));
            s.builtin("\\bpullback\\s+continuation\\b(\\s*:\\s*after\\s+the\\s+first\\s+leg\\s+out\\s+of\\s+the\\s+opening\\s+range,\\s*enters\\s+when\\s+a\\s+measured\\s+pullback\\s+rolls\\s+over)?"
                    + "|\\b(lower[- ]high|higher[- ]low)\\s+(continuation|setup|entry|short|long)\\b", "Pullback continuation");
        }

        // ── Reference: yesterday's high-low range instead of today's opening candle (PreviousRangeEngine) ──
        String YDAY = "(yesterday'?s?|previous[- ]day'?s?|prev(ious)?\\s+day'?s?|prior[- ]day'?s?|pdh|pdl)";
        boolean prevDay = !cpr && !emaCross && !smaCross && !cupHandle && !pullback && s.peek("\\b" + YDAY + "\\s+(high\\s*[-/–]?\\s*low\\s+)?(range|high|low)\\b|\\bpd[hl]\\b");
        if (prevDay) {
            s.params.put("referenceMode", "PREVIOUS_DAY");
            s.findings.add(new Finding("referenceMode", "PREVIOUS_DAY", "yesterday's high and low",
                    "Reference: yesterday's high and low (not today's 09:15 candle)"));
            s.builtin("\\b(on\\s+)?(days?\\s+(that|which)\\s+)?opens?\\s+(inside|within|in)\\s+(the\\s+)?" + YDAY + "\\s+(high\\s*[-/–]?\\s*low\\s+)?range\\b",
                    "The day must open inside yesterday's range");
            s.builtin("\\b(a\\s+)?5[- ]?min(ute)?\\s+candle\\s+closes\\s+(below|above)\\s+" + YDAY + "\\s+(low|high)\\b|\\bclose[sd]?\\s+(below|above)\\s+" + YDAY + "\\s+(low|high)\\b",
                    "Entry on a 5-min close beyond yesterday's low (PE) / high (CE)");
            s.builtin("\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|=)\\s+" + YDAY + "\\s+(high|low)\\b",
                    "Stop at yesterday's high (PE) / low (CE)");
            narrowRangeDays(s, YDAY);
            previousDayFilters(s);
            s.builtin("\\b" + YDAY + "\\s+(high\\s*[-/–]?\\s*low\\s+)?range\\b", "Yesterday's high-low range");
        }
        // ── Gap fill: after an opening gap, trade back towards yesterday's close once price re-enters the gap (GapFillEngine) ──
        boolean gapFill = !pullback && !cupHandle && !smaCross && s.peek("\\bgap[- ]?fill(ing|s)?\\b|\\bfill(s|ing)?\\s+(the|its)\\s+gap\\b|\\b(back\\s+)?(in|into|inside)\\s+the\\s+gap\\b|\\bre-?enters?\\s+the\\s+gap\\b");
        if (gapFill) {
            s.params.put("referenceMode", "GAP_FILL");
            s.findings.add(new Finding("referenceMode", "GAP_FILL", "gap fill", "Gap fill: trade back towards yesterday's close once price re-enters the gap"));
            // The target as a share of the gap, read before the point targets ("target 50% of the gap" is not 50 points).
            s.match("\\btarget\\s+(the\\s+)?(full\\s+)?(gap\\s+fill|fill\\s+of\\s+the\\s+gap|yesterday'?s\\s+close|previous\\s+close|prev(ious)?\\s+day'?s?\\s+close)\\b",
                    m -> s.set("gapFillTarget", "1", m, "Target: the full gap fill (yesterday's close)"));
            s.match("\\btarget\\s+(a\\s+)?half(\\s+of)?\\s+(the\\s+)?gap(\\s+fill(ed)?)?\\b|\\bhalf[- ]gap\\s+(fill|target)\\b|\\btarget\\s+(the\\s+)?(middle|midpoint)\\s+of\\s+the\\s+gap\\b",
                    m -> s.set("gapFillTarget", "0.5", m, "Target: half the gap filled"));
            s.match("\\btarget\\s+" + NUM + "\\s*%\\s+(of\\s+)?(the\\s+)?gap(\\s+fill(ed)?)?\\b",
                    m -> s.setNum("gapFillTarget", trim(String.valueOf(Double.parseDouble(m.group(1)) / 100)), 0.01, 1, m));
            s.builtin("\\b(once|when|after)\\s+(the\\s+)?(price|market|index|it|nifty|bank\\s*nifty)\\s+(falls|drops|comes|rises|climbs|goes|moves|trades)?\\s*(back\\s+)?(below|above|under|over|into|in|inside)\\s+(today'?s\\s+open|the\\s+open(ing)?(\\s+price)?|the\\s+gap)\\b",
                    "Entry on a 5-min close back past today's open, into the gap");
            s.builtin("\\b(a\\s+)?5[- ]?min(ute)?\\s+candle\\s+closes\\s+(back\\s+)?(below|above|past)\\s+(today'?s\\s+)?open\\b",
                    "Entry on a 5-min close back past today's open, into the gap");
            s.builtin("\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|=)\\s+(the\\s+)?(09[:.]15|first|reference|opening)\\s+candle'?s?\\s+(high|low)\\b(\\s*\\(?\\s*(pe|ce)\\s*\\)?\\s*(/|or)\\s*(high|low)\\s*\\(?\\s*(pe|ce)\\s*\\)?)?",
                    "Stop at the 09:15 candle's high (PE) / low (CE)");
            s.builtin("\\bgap[- ]?fill(ing|s)?\\b|\\b(back\\s+)?(in|into|inside)\\s+the\\s+gap\\b|\\bre-?enters?\\s+the\\s+gap\\b", "Gap fill");
        }
        // The CPR and opening-range modes take the same narrow-range day filter as the previous-day mode.
        if (!prevDay && !emaCross && !smaCross && !cupHandle && !gapFill && !pullback) narrowRangeDays(s, YDAY);
        s.builtin("\\bfresh\\s+cross(es|ing)?\\b", "Fresh crosses only");
        s.builtin("\\bfrom\\s+the\\s+09?[:.]20\\s+candle\\b", "Entries checked from the 09:20 candle");

        // ── Reference range length: "first 15-min candle", "09:15-09:30", "15-minute opening range" ──
        // "Reference range 5 minutes" names the length outright, the default 5 included (StrategyDescriber writes it).
        s.match("\\breference\\s+range\\s+(of\\s+)?(\\d{1,2})\\s+min(ute)?s?\\b", m -> {
            int v = Integer.parseInt(m.group(2));
            if (v < 5 || v > 60 || v % 5 != 0) s.warnings.add("Reference range " + v + " minutes must be a multiple of 5 from 5 to 60; not set");
            else s.set("referenceMinutes", String.valueOf(v), m, "Reference range " + v + " minutes from the reference time");
        });
        // "Stop loss at the low of the first 15-minute candle" / "SL at the first 15-min low": the stop is the reference
        // range's other side AND the range is 15 minutes. Read before the range rule below blanks "first 15-min candle".
        s.match("\\b(initial\\s+)?(sl|stop(?:[- ]loss)?)\\s+(is\\s+)?(at|on|below|above)\\s+(the\\s+)?(low|high)\\s+of\\s+(the\\s+)?(first|opening|reference)\\s+(\\d{1,2})[- ]?min(ute)?s?(\\s+(candle|range|bar))?"
                + "|\\b(initial\\s+)?(sl|stop(?:[- ]loss)?)\\s+(is\\s+)?(at|on|below|above)\\s+(the\\s+)?(first|opening|reference)\\s+(\\d{1,2})[- ]?min(ute)?s?\\s+(candle'?s?\\s+|range\\s+)?(low|high)\\b",
                m -> {
                    s.set("initialStop", "OPPOSITE", m, "Initial SL at the reference range's low (CE) / high (PE)");
                    s.setReferenceMinutes(m.group(9) != null ? m.group(9) : m.group(19), m);
                });
        s.match("\\b(first|opening|reference|ref)\\s+(\\d{1,2})[- ]?min(ute)?s?\\s+(candle|range|bar|high|low)(\\s*\\(?\\s*09[:.]15\\s*[-–]\\s*\\d{1,2}[:.]\\d{2}(\\s*ist)?\\s*\\)?)?"
                + "|\\b(\\d{1,2})[- ]?min(ute)?s?\\s+(opening\\s+range|reference(\\s+(candle|range))?|orb)\\b",
                m -> s.setReferenceMinutes(m.group(2) != null ? m.group(2) : m.group(7), m));
        s.match("\\b(reference|ref|opening\\s+range|range)(\\s+(candle|range))?\\s*(=|:|is|from)?\\s*09[:.]15\\s*[-–]\\s*(09|10)[:.](\\d{2})(\\s*ist)?",
                m -> s.setReferenceMinutes(String.valueOf((Integer.parseInt(m.group(5)) - 9) * 60 + Integer.parseInt(m.group(6)) - 15), m));

        // The breakout itself: "a close beyond the 15-min high/low" is the reference range, not a trail block.
        s.match("\\b(beyond|above|below|outside)\\s+the\\s+(\\d{1,2})[- ]?min(ute)?s?\\s+(range\\s+)?(high|low)(\\s*/\\s*(high|low))?\\b",
                m -> {
                    if (!s.params.containsKey("referenceMinutes") && !"5".equals(m.group(2))) s.setReferenceMinutes(m.group(2), m);
                    else s.note(m, "Entry on a 5-min close beyond the reference range (built in)");
                });

        // ── Trade in the direction of the gap: CE on gap-up days, PE on gap-down days ──
        s.match("\\b(in\\s+the\\s+direction\\s+of\\s+the\\s+gap|with\\s+the\\s+gap|gap\\s+direction(\\s+only)?|trade\\s+the\\s+gap(\\s+direction)?)\\b"
                + "|\\bgap[- ]?up\\s*(→|->|:|=)?\\s*ce\\b[^.\\n]{0,120}?\\bgap[- ]?down\\s*(→|->|:|=)?\\s*pe\\b",
                m -> s.set("directions", "WITH_GAP", m, "CE only on gap-up days, PE only on gap-down days"));

        // ── Initial stop at the 5-min breakout candle's own low (CE) / high (PE) ──
        s.match("\\b(initial\\s+)?(sl|stop(?:[- ]loss)?)\\s*(=|:|at|on|below|above)?\\s*(the\\s+)?break(out|down)\\s+candle'?s?\\s+(low|high)(\\s*\\(?\\s*(ce|pe)\\s*\\)?\\s*(/|or|and)\\s*(low|high)\\s*\\(?\\s*(ce|pe)\\s*\\)?)?"
                + "|\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|below|above)\\s+(the\\s+)?(low|high)\\s+of\\s+(the\\s+)?break(out|down)\\s+candle\\b",
                m -> s.set("initialStop", "BREAKOUT_CANDLE", m, "Initial SL at the breakout candle's low (CE) / high (PE)"));

        // ── Target and trail as multiples of the initial risk (R) ──
        s.match("\\btarget(\\s+(of|at|=|is))?\\s*\\+?" + NUM + "\\s*r\\b(?!s)|\\b" + NUM + "\\s*r\\s+target\\b"
                + "|\\b(risk[- :]?reward|rr|r:r)\\s*(of|=|:)?\\s*1\\s*:\\s*(\\d(?:\\.\\d)?)(?!\\d)|\\b1\\s*[:-]\\s*(\\d(?:\\.\\d)?)(?!\\d)\\s*(target|rr|r:r|risk[- :]?reward)\\b"
                + "|\\btarget\\s+(at\\s+)?" + NUM + "\\s*(x|times)\\s+(the\\s+)?(initial\\s+)?risk\\b",
                m -> s.setNum("targetR", first(m, 3, 4, 7, 8, 11), 0.1, 20, m));
        s.match("\\b(trail(ing)?|move\\s+(the\\s+)?(sl|stop)(\\s+to\\s+(entry|break[- ]?even|cost))?)\\s+(only\\s+)?(after|once|at)\\s+\\+?" + NUM + "\\s*r\\b(\\s+in\\s+(profit|favou?r))?"
                + "|\\b(at|after|once)\\s+\\+?" + NUM + "\\s*r\\b(\\s+in\\s+(profit|favou?r))?\\s*,?\\s*(move\\s+)?(the\\s+)?(sl|stop)\\s+(moves\\s+)?to\\s+(entry|break[- ]?even|cost)",
                m -> {
                    s.setNum("trailAfterR", first(m, 9, 13), 0.1, 20, m);
                    String t = s.text(m).toLowerCase(Locale.ROOT);
                    if (t.matches(".*\\b(entry|break[- ]?even|cost)\\b.*")) s.params.put("breakevenOnTrail", "true");
                });

        // ── Breakout strength: the breakout candle must close near its high (CE) / low (PE) ──
        s.match("\\bclos(es|ing|e)\\s+in\\s+(its|the)\\s+(strong|upper|top)\\s+half\\b|\\bstrong[- ]half\\s+close\\b",
                m -> s.setNum("breakoutStrength", "0.5", 0, 1, m));
        s.match("\\bclos(es|ing|e)\\s+in\\s+(the\\s+)?(top|upper|strongest)\\s+" + NUM + "\\s*%\\s+of\\s+(its|the)\\s+(range|candle)\\b",
                m -> s.setNum("breakoutStrength", trim(String.valueOf(Math.round((100 - Double.parseDouble(m.group(4))) / 100.0 * 100) / 100.0)), 0, 1, m));
        s.match("\\bclos(es|ing|e)\\s+in\\s+(the\\s+)?(top|upper)\\s+third\\b", m -> s.setNum("breakoutStrength", "0.67", 0, 1, m));
        s.match("\\bbreakout\\s+strength\\s*(of|=|:)?\\s*" + NUM, m -> s.setNum("breakoutStrength", m.group(2), 0, 1, m));

        // ── Trend filter: CE only above the N-session average of closes, PE only below ──
        s.match("\\b(in\\s+the\\s+direction\\s+of\\s+the\\s+)?(\\d{1,3})[- ]?(day|session|period|bar)s?\\s+(trend|average|avg|sma|moving\\s+average|ma)\\b"
                + "|\\btrend\\s+(filter|sma|average)\\s*(of|=|:)?\\s*(\\d{1,3})\\b",
                m -> s.setInt("trendSma", m.group(2) != null ? m.group(2) : m.group(7), 2, 200, m));
        s.builtin("\\b(only\\s+if\\s+)?(the\\s+)?previous\\s+close\\s+(is\\s+)?(above|below)\\s+(its|the)\\s+(average|sma|mean)\\b", "Trend check on the previous session's close");

        // Initial stop at the reference candle's own low (CE) / high (PE) = the OPPOSITE side.
        s.match("\\b(note|mark)\\s+its\\s+(low|high)\\b[^.;\\n]{0,40}\\binitial\\s+(sl|stop(?:[- ]loss)?)\\b"
                + "|\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|below|above)\\s+(the\\s+)?(low|high)\\s+of\\s+(the\\s+)?(first|reference|opening|9[:.]15)\\b[^.;\\n]{0,40}?candle(\\s*\\(?\\s*9[:.]15\\s+candle\\s+(low|high)\\s*\\)?)?"
                + "|\\b(sl|stop(?:[- ]loss)?)\\s+(at|on|below|above)\\s+(the\\s+)?(9[:.]15|first|reference)\\s+candle'?s?\\s+(low|high)\\b",
                m -> s.set("initialStop", "OPPOSITE", m, "Initial SL at the reference candle's low (CE) / high (PE)"));

        // Reference candle at another time (special sessions such as Muhurat trading), and a single trading date.
        s.match("\\b(reference|ref|first|opening)\\s*(5[- ]?min(ute)?\\s*)?candle\\s*(at|from|starts?\\s+at|=|:)\\s*" + TIME
                + "|\\breference\\s+time\\s*(=|:|at|of)?\\s*" + TIME,
                m -> s.setTime("referenceTime", m.group(5) != null ? m.group(5) : m.group(7), m));
        s.match("\\b(trade\\s+)?only\\s+on\\s+" + DATE + "|\\bon\\s+" + DATE + "\\s+only\\b",
                m -> s.setDate("onlyOn", m.group(2) != null ? m.group(2) : m.group(3), m));

        // The entry is the engine's breakout: a 5-min candle crossing the reference candle.
        s.builtin("\\b(watch|observe|check|see)?\\s*(if\\s+)?(the\\s+)?(9[:.]2[05]|next|second)\\s+candle\\s+(closes\\s+|breaks\\s+|crosses\\s+|barely\\s+crosses\\s+)(above|below|over)\\s+(the\\s+)?(9[:.]1?[05]|first|reference)\\s+candle('?s\\s+(high|low))?",
                "Entry when a 5-min candle breaks the reference candle");
        s.builtin("\\bif\\s+it\\s+(doesn'?t|does\\s+not)\\s+(cross|break)[^.;\\n]{0,20}?(→\\s*)?no\\s+trade\\b", "No breakout, no trade");
        s.builtin("\\brepeat\\b[^.;\\n]{0,15}\\buntil\\b[^.;\\n]{0,40}\\b(target|stopped\\s+out|sl)\\b[^.;\\n]*", "Exit at the target, the stop or the 15:20 square-off");

        // Rules this strategy type cannot apply: say so plainly instead of "not understood".
        s.match("\\b(barely|marginal(ly)?|just|slightly)\\s+cross(es|ing)?\\b|\\bmarginal\\s+(cross|break(out)?)\\b|\\bstrong\\s+breakouts?\\s+(doesn'?t|does\\s+not|don'?t)\\s+qualify\\b|\\bit\\s+should\\s+be\\s+a\\s+marginal\\s+cross\\b",
                m -> s.unsupported(m, "Breakout size is not checked: the engine enters on any breakout of the reference candle, strong or small"));
        s.match("\\b(near|at|close\\s+to)\\s+(a\\s+)?(key\\s+)?(resistance|support)(\\s*(/|or|and)\\s*(resistance|support))?(\\s+level)?\\b|\\b(check\\s+)?(resistance|support)\\s*(/|or|and)\\s*(resistance|support)\\b|\\bavoid\\s+the\\s+trade\\b",
                m -> s.unsupported(m, "Support/resistance is not part of this strategy type; check it yourself before trading"));

        // Rules the engine always applies: recognise them so they don't show up as "not understood".
        s.builtin("(first|opening|reference|ref)\\s*(5[- ]?min(ute)?)?\\s*candle(\\s*\\(?\\s*09[:.]15\\s*[-–]\\s*09[:.]20\\s*(ist)?\\s*\\)?)?", "Reference candle 09:15–09:20 IST");
        s.builtin("\\batm\\s*[-−]\\s*50\\b|\\batm\\s*\\+\\s*50\\b|\\bnearest\\s+50\\b", "Strikes: CE at ATM−50, PE at ATM+50");
        s.builtin("(eod|end[- ]of[- ]day)\\s*(square[- ]?off|exit)?(\\s*(at|by)?\\s*15[:.]20(\\s*ist)?)?|square[- ]?off\\s*(at|by)?\\s*15[:.]20", "Square-off at 15:20 IST");
        s.builtin("\\bfresh\\s+break(out|down)s?(\\s+only)?\\b", "Fresh breakouts only");
        s.builtin("\\bmax(imum)?\\s+(1|one)\\s+open\\s+position\\b", "One open position at a time");

        // Stop-loss style
        if (s.match("\\b(sl|stop(?:[- ]loss)?)\\b[^.;\\n]{0,30}\\b(opposite|other)\\s+(side|end)\\b", m -> s.set("initialStop", "OPPOSITE", m, "Initial SL on the opposite side of the reference candle")) == 0)
            s.match("\\b(sl|stop(?:[- ]loss)?)\\b[^.;\\n]{0,30}\\b(mid[- ]?point|middle|mid)\\b|\\bmid[- ]?point\\s+(sl|stop)", m -> s.set("initialStop", "MIDPOINT", m, "Initial SL at the reference-candle midpoint"));

        // Directions
        if (!s.peek("\\b(pe|puts?|bearish|short)\\b"))
            s.match("\\b(enter|go|take\\s+a|buy)\\s+long\\b|\\benter\\s+long\\b|\\b(go|going)\\s+long\\b|\\(\\s*buy\\s*\\)",
                    m -> s.set("directions", "CE", m, "Long (buy) = CE (calls)"));
        boolean ceOnly = s.params.containsKey("directions") || s.match("\\b(ce|calls?|bullish|long)\\s+(only|side only|trades only)\\b|\\bonly\\s+(ce|calls?|bullish|long)\\b|\\b(no|skip|without)\\s+(pe|puts?|bearish)\\b", m -> s.set("directions", "CE", m, null)) > 0;
        boolean peOnly = !ceOnly && s.match("\\b(pe|puts?|bearish|short)\\s+(only|side only|trades only)\\b|\\bonly\\s+(pe|puts?|bearish|short)\\b|\\b(no|skip|without)\\s+(ce|calls?|bullish)\\b", m -> s.set("directions", "PE", m, null)) > 0;
        if (!ceOnly && !peOnly) {
            boolean ce = s.peek("\\b(ce|calls?|bullish)\\b"), pe = s.peek("\\b(pe|puts?|bearish)\\b");
            if (s.match("\\b(both\\s+(directions|sides|ce\\s+and\\s+pe)|ce\\s*(/|and|&)\\s*pe|pe\\s*(/|and|&)\\s*ce)\\b", m -> s.set("directions", "BOTH", m, null)) == 0) {
                if (ce && !pe) s.match("\\b(buy|long)?\\s*(ce|calls?)\\b", m -> s.set("directions", "CE", m, "Only CE (calls) mentioned"));
                else if (pe && !ce) s.match("\\b(buy|long)?\\s*(pe|puts?)\\b", m -> s.set("directions", "PE", m, "Only PE (puts) mentioned"));
            }
            // The previous-day engine defaults to PE (older PE-only strategies): name both sides and it trades both.
            if (ce && pe && prevDay && !s.params.containsKey("directions")) {
                s.params.put("directions", "BOTH");
                s.findings.add(new Finding("directions", "BOTH", "CE and PE", "Both sides: CE above yesterday's high, PE below yesterday's low"));
            }
        }

        // Quantity
        // "lot size 65" is read and ignored: the index sets the lot size, not the strategy.
        s.match("\\blot\\s*size\\s*(of|=|:)?\\s*(\\d+)\\b", m -> {
            boolean bank = "BANKNIFTY".equals(s.params.get("underlying"));
            int size = bank ? 30 : 65;
            if (!m.group(2).equals(String.valueOf(size)))
                s.unsupported(m, "Lot size comes from the index: " + (bank ? "Bank Nifty" : "NIFTY 50") + " uses " + size + ", so " + m.group(2) + " is not used");
            else s.note(m, "Lot size " + size + " (set by the index)");
        });
        s.match("\\b(\\d+|one|two|three|four|five)\\s*lots?\\b(?!\\s*size)", m -> s.setInt("lots", count(m.group(1)), 1, 50, m));
        s.match("\\blots?\\s*(=|:)\\s*(\\d+)\\b", m -> s.setInt("lots", m.group(2), 1, 50, m));

        // Trades per day
        s.match("\\b(max(imum)?|up\\s+to|at\\s+most)?\\s*" + COUNT + "\\s+(trades?|entries|entry)\\s*(per|a|/|each)\\s*day\\b", m -> s.setInt("maxTradesPerDay", count(m.group(3)), 1, 10, m));
        s.match("\\b(trade|enter)\\s+(once|twice)\\s+(a|per)\\s+day\\b", m -> s.setInt("maxTradesPerDay", count(m.group(2)), 1, 10, m));

        // Trailing stop
        s.match("\\btrail(ing)?(\\s+(sl|stop(-loss)?))?[^.;\\n]{0,25}?\\b(\\d{1,2})\\s*[- ]?(min(ute)?s?|m)\\b", m -> s.setInt("trailMinutes", m.group(5), 1, 60, m));
        s.match("\\b(\\d{1,2})\\s*[- ]?(min(ute)?s?|m)\\s+(candle\\s+|block\\s+)?(lows|highs|lows?\\s*(/|and)\\s*highs?|trail(ing)?)\\b", m -> s.setInt("trailMinutes", m.group(1), 1, 60, m));
        s.match("\\btrail(ing)?\\s+(only\\s+)?(after|once)\\s+(\\+?" + NUM + ")\\s*(points?|pts?)(\\s+in\\s+(profit|favou?r))?", m -> s.setNum("trailAfterPoints", m.group(5), 0, 3000, m));
        s.match("\\b(after\\s+every\\s+(new\\s+)?(\\d{1,2})[- ]?min(ute)?\\s+candle\\s+closes,?\\s*)?move\\s+(your\\s+|the\\s+)?(sl|stop)\\s+(up\\s+|down\\s+)?to\\s+the\\s+(low|high)\\s+of\\s+(that|the|each)\\s+(just[- ]closed|completed|last|previous)\\s+candle\\b",
                m -> {
                    if (m.group(3) != null && !s.params.containsKey("trailMinutes")) s.setInt("trailMinutes", m.group(3), 1, 60, m);
                    else s.note(m, "Trailing stop on each completed block's low (CE) / high (PE) (built in)");
                });
        // "Stop loss at the low" (CE) / "at the high" (PE) with nothing after it: the reference range's other side. Read after
        // the breakout-candle, trailing and midpoint rules, so "trail stop at the low of each 5-min candle" stays a trail.
        if (!s.params.containsKey("initialStop"))
            s.match("\\b(initial\\s+)?(sl|stop(?:[- ]loss)?)\\s+(is\\s+)?(at|on|below|above)\\s+(the\\s+)?(day'?s\\s+|range'?s?\\s+|candle'?s?\\s+)?(low|high)\\b(\\s+of\\s+(the\\s+)?(range|reference(\\s+(range|candle))?|opening\\s+range|first\\s+candle))?(\\s*\\(\\s*(ce|pe)\\s*\\))?(\\s*(/|or|and)\\s*(low|high)(\\s*\\(\\s*(ce|pe)\\s*\\))?)?",
                    m -> s.set("initialStop", "OPPOSITE", m, "Initial SL at the reference range's low (CE) / high (PE)"));
        s.match("\\bdelayed\\s+trail\\b", m -> s.note(m, "Delayed trail: give the points with \"trail after N points\""));

        // Target
        s.match("\\btarget(\\s+of)?\\s*(\\+|-)?\\s*" + NUM + "\\s*(points?|pts?)?\\b", m -> s.setNum("targetPoints", m.group(3), 1, 3000, m));
        s.match("\\b" + NUM + "\\s*(points?|pts?)?\\s+target\\b", m -> s.setNum("targetPoints", m.group(1), 1, 3000, m));
        s.match("\\bno\\s+target\\b", m -> s.set("targetPoints", "0", m, "No target"));

        // "never more than 150 points above entry" (PE) / "below entry" (CE): a cap on the initial stop distance.
        // Read before the gap rules, which would otherwise take "60 points below" as a gap size.
        s.match("\\b(but\\s+)?(never|not|no)\\s+more\\s+than\\s+" + NUM + "\\s*(points?|pts?)\\s+(above|below|from|away\\s+from)\\s+(the\\s+)?entry\\b",
                m -> s.setNum("maxStopPoints", m.group(3), 5, 3000, m));
        s.match("\\bstop\\s+at\\s+least\\s+" + NUM + "\\s*(points?|pts?)\\s+from\\s+entry\\b",
                m -> s.setNum("minStopPoints", m.group(1), 0.01, 3000, m));
        // Common wordings of the same rule (PO-9).
        s.match("\\bminimum\\s+stop\\s+(?:of\\s+)?" + NUM + "\\s*(points?|pts?)\\b",
                m -> s.setNum("minStopPoints", m.group(1), 0.01, 3000, m));
        s.match("\\bstop\\s+at\\s+least\\s+" + NUM + "\\s*(points?|pts?)\\s+away\\b",
                m -> s.setNum("minStopPoints", m.group(1), 0.01, 3000, m));

        // "Except on gap-down days of 0.1% or more": every day but a gap-down (NOT_GAP_DOWN), read before the gap-down rules.
        s.match("\\b(except|not)\\s+on\\s+gap[- ]?down\\s+days(\\s+of\\s+" + NUM + "\\s*(%|points?|pts?)\\s+or\\s+more)?",
                m -> {
                    s.set("gapFilter", "NOT_GAP_DOWN", m, "Every day except a gap-down");
                    if (m.group(3) != null) {
                        if (m.group(4).startsWith("%")) s.setNum("gapPct", m.group(3), 0.01, 5, m);
                        else s.setNum("gapPoints", m.group(3), 1, 1000, m);
                    }
                });
        // "Flat opens within 0.1% of the previous close": the flat-open filter with its size.
        s.match("\\bflat\\s+opens?\\s+within\\s+" + NUM + "\\s*(%|points?|pts?)(\\s+of\\s+(the\\s+)?(previous|prev|yesterday'?s?)\\s+close)?",
                m -> {
                    s.set("gapFilter", "FLAT", m, "Flat opens only");
                    if (m.group(2).startsWith("%")) s.setNum("gapPct", m.group(1), 0.01, 5, m);
                    else s.setNum("gapPoints", m.group(1), 1, 1000, m);
                });

        // "opens >= 0.2% and < 1% away from the previous close": a gap either way, with a minimum and a maximum
        String AWAY = "\\s*(away\\s+)?from\\s+(the\\s+)?(previous|prev|yesterday'?s?)('?s)?\\s+close";
        String MIN = "(>=|≥|>|at\\s+least|more\\s+than|above|over)?\\s*";
        String MAX = "(<=|≤|<|below|under|less\\s+than|up\\s+to)\\s*";
        s.match("\\bopens?\\s+" + MIN + NUM + "\\s*%\\s*(and|but|,)\\s*" + MAX + NUM + "\\s*%" + AWAY,
                m -> { s.set("gapFilter", "ANY_GAP", m, "A gap either way"); s.setNum("gapPct", m.group(2), 0.01, 5, m); s.setNum("maxGapPct", m.group(5), 0.05, 10, m); });
        s.match("\\bopens?\\s+" + MIN + NUM + "\\s*(points?|pts?)\\s*(and|but|,)\\s*" + MAX + NUM + "\\s*(points?|pts?)" + AWAY,
                m -> { s.set("gapFilter", "ANY_GAP", m, "A gap either way"); s.setNum("gapPoints", m.group(2), 1, 2000, m); s.setNum("maxGapPoints", m.group(6), 1, 3000, m); });
        s.match("\\bopens?\\s+" + MIN + NUM + "\\s*%" + AWAY,
                m -> { s.set("gapFilter", "ANY_GAP", m, "A gap either way"); s.setNum("gapPct", m.group(2), 0.01, 5, m); });

        // Gap filter
        boolean up = s.peek("\\bgap(?:s|ped)?[- ]?ups?\\b|\\bopens?\\s+(higher|above)\\b|(%|\\bpoints?|\\bpts?)\\s*(higher|above)\\s+(the\\s+)?(previous|prev|yesterday)"),
                down = s.peek("\\bgap(?:s|ped)?[- ]?downs?\\b|\\bopens?\\s+(lower|below)\\b|(%|\\bpoints?|\\bpts?)\\s*(lower|below)\\s+(the\\s+)?(previous|prev|yesterday)");
        String gapMax = "(gap\\s*)?(below|under|less\\s+than|<|up\\s+to)\\s*" + NUM + "\\s*%";
        // Gap sizes in points (NIFTY points) come first: matches consume text, and "%" patterns don't take points.
        String PTS = "\\s*(points?|pts?)\\b";
        s.match("\\b(skip|avoid|no\\s+trades?\\s+(on|when))[^.;\\n]{0,20}\\bgaps?\\s*(above|over|more\\s+than|>|≥|>=|of)?\\s*" + NUM + PTS, m -> s.setNum("maxGapPoints", m.group(4), 1, 2000, m));
        s.match("\\bgap\\s*(<|below|under|less\\s+than)\\s*" + NUM + PTS, m -> s.setNum("maxGapPoints", m.group(2), 1, 2000, m));
        s.match("\\b(skip|avoid|no\\s+trades?\\s+(on|when))[^.;\\n]{0,20}\\bgaps?\\s*(above|over|more\\s+than|>|≥|>=|of)?\\s*" + NUM + "\\s*%", m -> s.setNum("maxGapPct", m.group(4), 0.05, 10, m));
        s.match("\\bgap\\s*(<|below|under|less\\s+than)\\s*" + NUM + "\\s*%", m -> s.setNum("maxGapPct", m.group(2), 0.05, 10, m));
        if (s.match("\\b(flat|no[- ]gap)\\s+(open(s|ing)?|days?)\\b", m -> s.set("gapFilter", "FLAT", m, null)) == 0) {
            String filter = up && down ? "ANY_GAP" : up ? "GAP_UP" : down ? "GAP_DOWN" : null;
            if (filter != null) {
                s.match("\\b(gap(?:s|ped)?[- ]?(ups?|downs?)|opens?\\s+(higher|lower|above|below))(\\s+days?)?\\s+(of|by|above|over|more\\s+than|at\\s+least|≥|>=|>)?\\s*" + NUM + PTS + "(\\s+(above|below)\\s+(the\\s+)?(previous|prev|yesterday'?s?)\\s+close)?",
                        m -> { s.set("gapFilter", filter, m, null); s.setNum("gapPoints", m.group(6), 1, 1000, m); });
                s.match("\\b(opens?\\s+)?(at\\s+least\\s+|≥\\s*|>=\\s*)?" + NUM + PTS + "\\s*(higher|above|lower|below)(\\s+(the\\s+)?(previous|prev|yesterday'?s?)('?s)?\\s+close)?",
                        m -> { s.params.putIfAbsent("gapFilter", filter); s.setNum("gapPoints", m.group(3), 1, 1000, m); });
                s.match("\\b(gap(?:s|ped)?[- ]?(ups?|downs?)|opens?\\s+(higher|lower|above|below))(\\s+days?)?(\\s+(of|by|above|over|more\\s+than|at\\s+least|≥|>=|>)?\\s*" + NUM + "\\s*%)?(\\s+(above|below)\\s+(the\\s+)?(previous|prev|yesterday'?s?)\\s+close)?",
                        m -> {
                            s.set("gapFilter", filter, m, null);
                            if (m.group(7) != null) s.setNum("gapPct", m.group(7), 0.01, 5, m);
                        });
                s.match("\\b(opens?\\s+)?(at\\s+least\\s+|≥\\s*|>=\\s*)?" + NUM + "\\s*%\\s*(higher|above|lower|below)(\\s+(the\\s+)?(previous|prev|yesterday'?s?)('?s)?\\s+close)?",
                        m -> { s.params.putIfAbsent("gapFilter", filter); s.setNum("gapPct", m.group(3), 0.01, 5, m); });
                s.match("\\b(at\\s+least|above|over|more\\s+than|≥|>=)\\s*" + NUM + "\\s*%\\s*(gap|above|below)", m -> s.setNum("gapPct", m.group(2), 0.01, 5, m));
                s.match("\\b" + NUM + "\\s*%\\s*(\\+\\s*)?(gap|above\\s+(the\\s+)?(previous|prev)|below\\s+(the\\s+)?(previous|prev))", m -> s.setNum("gapPct", m.group(1), 0.01, 5, m));
            }
        }

        if (cpr || emaCross || smaCross || cupHandle) {
            // These engines take their stop from the pivot / the last candles / the handle and trade any opening: drop what they ignore.
            // The EMA crossover keeps its percentage gap filter (gapFilter, gapPct); the rest it does not read.
            // A points gap cannot be read as a percentage, so the whole filter goes rather than run at 0%.
            if (emaCross && s.params.containsKey("gapPoints")) {
                // Warn only when a filter was actually there to drop; the points setting itself goes either way.
                if (s.params.remove("gapFilter") != null) {
                    s.params.remove("gapPct");
                    s.warnings.add("The EMA crossover gap is a percentage of yesterday's close: the points gap was dropped with its filter");
                }
                s.params.remove("gapPoints");
            }
            // Only the EMA crossover reads gapFilter and gapPct; the others drop them, with the usual warning.
            List<String> unused = cpr ? List.of("gapFilter", "gapPct", "gapPoints", "maxGapPct", "maxGapPoints", "initialStop", "referenceMinutes")
                    : emaCross ? List.of("gapPoints", "maxGapPct", "maxGapPoints", "initialStop", "referenceMinutes")
                    : List.of("gapFilter", "gapPct", "gapPoints", "maxGapPct", "maxGapPoints", "initialStop", "referenceMinutes");
            for (String k : unused)
                if (s.params.remove(k) != null)
                    s.warnings.add("\"" + k + "\" is not used by the " + (cpr ? "CPR" : emaCross ? "EMA crossover" : smaCross ? "SMA crossover" : "cup and handle")
                            + " strategy and was dropped");
        }
        if (pullback) {
            // The pullback engine trades any opening and stops beyond the pullback: drop what it ignores.
            for (String k : List.of("gapFilter", "gapPct", "gapPoints", "maxGapPct", "maxGapPoints", "initialStop", "maxTradesPerDay"))
                if (s.params.remove(k) != null)
                    s.warnings.add("\"" + k + "\" is not used by the pullback strategy and was dropped");
        }

        if ("GAP_FILL".equals(s.params.get("referenceMode"))) {
            // The gap-fill engine trades both gap directions by itself and stops at the 09:15 candle: drop what it ignores.
            String gf = s.params.remove("gapFilter");
            s.params.remove("initialStop");
            // No side named: gap-up days trade PE back down, gap-down days CE back up.
            if (!s.params.containsKey("directions") && "GAP_UP".equals(gf)) s.params.put("directions", "PE");
            if (!s.params.containsKey("directions") && "GAP_DOWN".equals(gf)) s.params.put("directions", "CE");
            if (s.params.containsKey("gapPoints") || s.params.containsKey("maxGapPoints"))
                s.warnings.add("The gap-fill strategy measures the gap in % of yesterday's close: write e.g. \"gap-up above 0.2%\" instead of points");
        }

        // Gap sizes in words only: explain which number is used / needed.
        s.match("\\b(there\\s+must\\s+be\\s+)?(a\\s+)?(minimum|min|small|modest|minimum\\s*/\\s*modest)\\s+gap([- ]up|[- ]down)?(\\s+to\\s+proceed)?\\b|\\bonly\\s+proceed\\s+if\\s+it'?s\\s+a\\s+(minimum|small|modest)(\\s*/\\s*(minimum|small|modest))?\\s+gap\\b",
                m -> { if (!s.params.containsKey("gapPct")) s.note(m, "Minimum gap with no number: Gap % keeps its default 0.2% (write e.g. \"gap up above 0.3%\" to change it)"); else s.note(m, "Minimum gap"); });
        s.match("\\b(is\\s+the\\s+gap\\s+too\\s+big|if\\s+the\\s+gap\\s+is\\s+(very\\s+|too\\s+)?(large|big|huge))\\b[^.;\\n]*?(skip\\s+the\\s+trade(\\s+entirely)?(\\s*\\([^)]*\\))?)?|\\bgap\\s+(is\\s+)?too\\s+big\\b",
                m -> { if (!s.params.containsKey("maxGapPct")) s.unsupported(m, "Large-gap skip needs a number: write e.g. \"skip gaps above 1%\" to set Max gap % (not set)"); });

        // Entry window
        s.match("\\b(entr(y|ies)|enter|trades?)\\s+(only\\s+)?(from|between)\\s+" + TIME + "\\s*(until|till|to|and|-|–)\\s*" + TIME,
                m -> { s.setTime("entryFrom", m.group(5), m); s.setTime("entryUntil", m.group(7), m); });
        s.match("\\b(no\\s+(new\\s+)?(entr(y|ies)|trades?)|don'?t\\s+enter|do\\s+not\\s+enter|stop\\s+(taking\\s+)?entries)\\s+(after|from|beyond)\\s+" + TIME, m -> s.setTime("entryUntil", m.group(7), m));
        // "No entries before 09:45" is a start time; read it before "entries before 14:00" takes it as a cut-off.
        s.match("\\b(no\\s+(entr(y|ies)|trades?)|don'?t\\s+enter)\\s+before\\s+" + TIME, m -> s.setTime("entryFrom", m.group(4), m));
        s.match("\\b(entr(y|ies)|enter|trades?)\\s+(only\\s+)?(until|till|before|by)\\s+" + TIME, m -> s.setTime("entryUntil", m.group(5), m));
        s.match("\\b(on\\s+)?(5[- ]?min(ute)?\\s+)?(candles?|bars?)\\s+(starting|that\\s+start|which\\s+start)\\s+(before|by)\\s+" + TIME, m -> s.setTime("entryUntil", m.group(7), m));
        s.match("\\b(on\\s+)?(5[- ]?min(ute)?\\s+)?(candles?|bars?)\\s+(starting|that\\s+start|which\\s+start)\\s+(at\\s+or\\s+after|from|after)\\s+" + TIME, m -> s.setTime("entryFrom", m.group(7), m));
        s.match("\\b(entr(y|ies)|enter|trades?)\\s+(only\\s+)?(from|after|not\\s+before)\\s+" + TIME, m -> s.setTime("entryFrom", m.group(5), m));
        s.match("\\b(wait|start)\\s+(until|till|from)\\s+" + TIME, m -> s.setTime("entryFrom", m.group(3), m));

        // Breakeven, failed breakout, stop cap
        s.match("\\b(move\\s+(the\\s+)?(sl|stop)\\s+to\\s+)?break[- ]?even(\\s+on\\s+trail)?\\b", m -> s.set("breakevenOnTrail", "true", m, null));
        s.match("\\block(ing)?\\s+(in\\s+)?\\+?" + NUM + "\\s*(points?|pts?)", m -> s.setNum("breakevenLockPoints", m.group(3), 0, 1000, m));
        s.match("\\b(bounce\\s+filter|hourly\\s+bounce|higher\\s+(hourly\\s+)?low\\s+(on\\s+the\\s+hour|each\\s+hour))\\b", m -> { if (!s.negatedBounce()) s.set("bounceHourly", "true", m, null); });
        s.match("\\bfailed[- ]break(out|down)(\\s+exit)?(\\s+(of|at|after))?\\s*" + NUM + "\\s*(points?|pts?)?", m -> s.setNum("failedBreakoutPoints", m.group(5), 1, 1000, m));
        s.match("\\bfailed[- ]break(out|down)(\\s+exit)?\\b", m -> s.note(m, "Failed-breakout exit: give the points, e.g. \"failed breakout exit 10 points\""));
        // "early exit 20 points against entry" / "early exit window 3 candles": the early exit on adverse candles.
        s.match("\\bearly\\s+exit\\s+(of\\s+)?" + NUM + "\\s*(points?|pts?)(\\s+(against|adverse))?", m -> s.setNum("earlyExitPoints", m.group(2), 1, 1000, m));
        s.match("\\bearly\\s+exit\\s+window\\s+(of\\s+)?" + NUM + "\\s*(candles?|bars?)?", m -> s.setNum("earlyExitCandles", m.group(2), 1, 12, m));
        s.match("\\b" + NUM + "\\s*(points?|pts?)\\s+(sl|stop)\\s+cap\\b|\\b(max(imum)?\\s+(sl|stop)(\\s+distance)?|(sl|stop)\\s+cap)\\s*(of)?\\s*" + NUM + "\\s*(points?|pts?)?", m -> s.setNum("maxStopPoints", m.group(1) != null ? m.group(1) : m.group(10), 5, 3000, m));

        // No trailing on candles (trailMinutes 0): the stop only moves by the breakeven step.
        s.match("\\bno\\s+candle\\s+trail(ing)?\\b", m -> s.set("trailMinutes", "0", m, "No candle trail"));
        // strike: the ATM strike instead of one step in the money (ATM−50 / ATM+50 stays the built-in default).
        s.match("\\b(buy|buys|buying|trade|trades|use|pick)\\s+(the\\s+)?(atm|at[- ]the[- ]money)\\s+(strikes?|options?)(\\s+itself)?\\b|\\bstrike\\s*(=|:)\\s*atm\\b",
                m -> s.set("strike", "ATM", m, "Strike: ATM (CE and PE at the money)"));
        s.match("\\b(buy|buys|buying|trade|trades|use|pick)\\s+(the\\s+)?(one\\s+step\\s+)?(itm|in[- ]the[- ]money)\\s+(strikes?|options?)\\b|\\bstrike\\s*(=|:)\\s*itm\\b",
                m -> s.set("strike", "ITM", m, "Strike: one step in the money (CE at ATM−50, PE at ATM+50)"));
        // The month-end (monthly) expiry day.
        s.match("\\b(skip|avoid|no\\s+trades?\\s+on)\\s+(the\\s+)?month[- ]end\\s+expir(y|ies)(\\s+days?)?\\b",
                m -> s.set("skipMonthEndExpiry", "true", m, "No trades on the month-end expiry day"));
        // Trading on the month-end expiry day only.
        s.match("\\b(trades?\\s+)?only\\s+on\\s+(the\\s+)?month[- ]end\\s+expir(y|ies)(\\s+days?)?\\b",
                m -> s.set("onlyMonthEndExpiry", "true", m, "Trades on the month-end expiry day only"));
        // Slippage allowance in index points (backtests).
        s.match("\\bslippage\\s*(of|=|:)?\\s*" + NUM + "\\s*(points?|pts?)?", m -> s.setNum("slippagePoints", m.group(2), 0, 1000, m));

        // Weekdays to skip
        s.match("\\b(skip|avoid|no\\s+trades?\\s+on|don'?t\\s+trade\\s+on)\\s+((mon|tue|wed|thu|fri)[a-z]*(\\s*(,|and|&|/)\\s*(mon|tue|wed|thu|fri)[a-z]*)*)", m -> {
            List<String> days = new ArrayList<>();
            Matcher d = Pattern.compile("(mon|tue|wed|thu|fri)", F).matcher(m.group(2));
            while (d.find()) days.add(d.group(1).toUpperCase(Locale.ROOT));
            s.set("skipDays", String.join(",", new LinkedHashSet<>(days)), m, null);
        });

        // Charges
        s.match("\\b(charges|costs?|brokerage|fees?)\\s*(of|=|:)?\\s*(rs\\.?|inr|₹)?\\s*" + NUM + "\\s*(per\\s+(trade|round[- ]?trip))?", m -> s.setNum("costPerTrade", m.group(4), 0, 5000, m));
        s.match("(rs\\.?\\s*|inr\\s*|₹\\s*)" + NUM + "\\s*(charges|costs?|brokerage|fees?)(\\s+per\\s+(trade|round[- ]?trip))?", m -> s.setNum("costPerTrade", m.group(2), 0, 5000, m));
    }

    // ── Indicator strategies ─────────────────────────────────────────────────

    private void sma(Scan s) {
        s.match("\\b(\\d+)\\s*/\\s*(\\d+)\\s*(sma|ma|moving\\s+average)?", m -> { s.setInt("fast", m.group(1), 2, 400, m); s.setInt("slow", m.group(2), 2, 400, m); });
        s.match("\\bfast\\s*(sma|ma)?\\s*(of|=|:)?\\s*(\\d+)", m -> s.setInt("fast", m.group(3), 2, 400, m));
        s.match("\\bslow\\s*(sma|ma)?\\s*(of|=|:)?\\s*(\\d+)", m -> s.setInt("slow", m.group(3), 2, 400, m));
        s.builtin("\\b(sma|simple moving average|moving[- ]average)\\s*cross(over)?\\b", "SMA crossover");
        if (s.params.containsKey("fast") && s.params.containsKey("slow")
                && Integer.parseInt(s.params.get("fast")) >= Integer.parseInt(s.params.get("slow")))
            s.warnings.add("The fast SMA should be shorter than the slow SMA");
    }

    private void rsi(Scan s) {
        s.match("\\brsi\\s*(\\(|period)?\\s*(\\d+)\\)?", m -> s.setInt("period", m.group(2), 2, 100, m));
        s.match("\\boversold\\s*(at|=|:|below|<)?\\s*(\\d+)|\\b(\\d+)\\s*oversold", m -> s.setInt("oversold", m.group(2) != null ? m.group(2) : m.group(3), 1, 50, m));
        s.match("\\boverbought\\s*(at|=|:|above|>)?\\s*(\\d+)|\\b(\\d+)\\s*overbought", m -> s.setInt("overbought", m.group(2) != null ? m.group(2) : m.group(3), 50, 99, m));
    }

    private void macd(Scan s) {
        s.match("\\bmacd\\s*\\(?\\s*(\\d+)\\s*[,/ ]\\s*(\\d+)\\s*[,/ ]\\s*(\\d+)\\s*\\)?", m -> {
            s.setInt("fast", m.group(1), 2, 100, m); s.setInt("slow", m.group(2), 2, 200, m); s.setInt("signal", m.group(3), 2, 100, m);
        });
        s.builtin("\\bmacd\\b(\\s+signal)?(\\s+cross(over)?)?", "MACD signal crossover");
    }

    // ── Name ─────────────────────────────────────────────────────────────────

    /** "1 lot", "3 lots". */
    static String lots(String n) { return n + ("1".equals(n.trim()) ? " lot" : " lots"); }

    private static String suggestName(String type, Map<String, String> p) {
        if (!type.equals("NIFTY_OPENING_BREAKOUT")) return switch (type) {
            case "SMA_CROSSOVER" -> "SMA " + p.getOrDefault("fast", "10") + "/" + p.getOrDefault("slow", "30") + " crossover";
            case "RSI_THRESHOLD" -> "RSI " + p.getOrDefault("period", "14") + " " + p.getOrDefault("oversold", "30") + "/" + p.getOrDefault("overbought", "70");
            default -> "MACD signal";
        };
        StringBuilder n = new StringBuilder("BANKNIFTY".equals(p.get("underlying")) ? "Bank Nifty " : "Nifty ");
        String dir = p.getOrDefault("directions", "BOTH");
        n.append(dir.equals("BOTH") || dir.equals("WITH_GAP") ? "CE/PE" : dir);
        switch (p.getOrDefault("gapFilter", "NONE")) {
            case "GAP_UP" -> n.append(" Gap-Up");
            case "GAP_DOWN" -> n.append(" Gap-Down");
            case "ANY_GAP" -> n.append(" Gap-Day");
            case "FLAT" -> n.append(" Flat-Open");
            case "NOT_GAP_DOWN" -> n.append(" No-Gap-Down");
            default -> { }
        }
        if ("PREVIOUS_DAY".equals(p.get("referenceMode"))) {
            n.append(" Prev-Day");
            if (p.containsKey("narrowRangeDays")) n.append(" NR").append(p.get("narrowRangeDays"));
            if (p.containsKey("excludeNarrowRangeDays")) n.append(" not NR").append(p.get("excludeNarrowRangeDays"));
        }
        else if ("CPR".equals(p.get("referenceMode")) || "EMA_CROSS".equals(p.get("referenceMode"))) {
            if ("CPR".equals(p.get("referenceMode"))) {
                n.append(p.containsKey("minCprWidthPct") && p.containsKey("maxCprWidthPct") ? " CPR-Band"
                        : p.containsKey("minCprWidthPct") ? " Wide-CPR" : p.containsKey("maxCprWidthPct") ? " Narrow-CPR" : " CPR").append(" Breakout");
                appendNarrowRange(n, p);
            }
            else n.append(" EMA ").append(p.getOrDefault("fastEma", "9")).append("/").append(p.getOrDefault("slowEma", "21")).append(" Cross");
            if (p.containsKey("targetPoints") && !p.get("targetPoints").equals("0")) n.append(" ").append(trim(p.get("targetPoints"))).append(" Target");
            if (p.containsKey("maxStopPoints")) n.append(" - stop cap ").append(trim(p.get("maxStopPoints")));
            if (p.containsKey("lots")) n.append(" - ").append(lots(p.get("lots")));
            return n.toString();
        }
        else if ("SMA_CROSS".equals(p.get("referenceMode")) || "CUP_HANDLE".equals(p.get("referenceMode"))) {
            if ("SMA_CROSS".equals(p.get("referenceMode")))
                n.append(" SMA ").append(p.getOrDefault("fastSma", "9")).append("/").append(p.getOrDefault("slowSma", "21")).append(" Cross");
            else n.append(dir.equals("PE") ? " Inverted Cup and Handle" : " Cup and Handle");
            if (p.containsKey("targetPoints") && !p.get("targetPoints").equals("0")) n.append(" ").append(trim(p.get("targetPoints"))).append(" Target");
            else if (p.containsKey("cupTarget") && !p.get("cupTarget").equals("0")) n.append(" ").append(trim(p.get("cupTarget"))).append("x Depth Target");
            if (p.containsKey("maxStopPoints")) n.append(" - stop cap ").append(trim(p.get("maxStopPoints")));
            if (p.containsKey("lots")) n.append(" - ").append(lots(p.get("lots")));
            return n.toString();
        }
        else if ("PULLBACK".equals(p.get("referenceMode"))) {
            n.append(dir.equals("PE") ? " Lower-High" : dir.equals("CE") ? " Higher-Low" : " Pullback").append(" Continuation");
            if (p.containsKey("targetPoints") && !p.get("targetPoints").equals("0")) n.append(" ").append(trim(p.get("targetPoints"))).append(" Target");
            else if (p.containsKey("targetR")) n.append(" ").append(trim(p.get("targetR"))).append("R Target");
            else if ("EXTENSION".equalsIgnoreCase(p.get("pullbackTarget"))) n.append(" Extension Target");
            if (p.containsKey("maxStopPoints")) n.append(" - stop cap ").append(trim(p.get("maxStopPoints")));
            if (p.containsKey("lots")) n.append(" - ").append(lots(p.get("lots")));
            return n.toString();
        }
        else if ("GAP_FILL".equals(p.get("referenceMode"))) {
            n.append(dir.equals("PE") ? " Gap-Up Fill" : dir.equals("CE") ? " Gap-Down Fill" : " Gap Fill");
            String f = p.getOrDefault("gapFillTarget", "0.5");
            n.append(f.equals("1") ? " Full" : " " + Math.round(Double.parseDouble(f) * 100) + "%");
            if (p.containsKey("maxStopPoints")) n.append(" - stop cap ").append(trim(p.get("maxStopPoints")));
            if (p.containsKey("lots")) n.append(" - ").append(lots(p.get("lots")));
            return n.toString();
        }
        else if (p.containsKey("referenceMinutes") && !p.get("referenceMinutes").equals("5")) n.append(" ").append(p.get("referenceMinutes")).append("-min");
        n.append(dir.equals("PE") ? " Breakdown" : " Breakout");
        if (!p.containsKey("referenceMode")) appendNarrowRange(n, p);
        if (p.containsKey("targetPoints") && !p.get("targetPoints").equals("0")) n.append(" ").append(trim(p.get("targetPoints"))).append(" Target");
        else if (p.containsKey("targetR")) n.append(" ").append(trim(p.get("targetR"))).append("R Target");
        if (p.containsKey("maxStopPoints")) n.append(" - stop cap ").append(trim(p.get("maxStopPoints")));
        if (p.containsKey("lots")) n.append(" - ").append(lots(p.get("lots")));
        return n.toString();
    }

    private static void appendNarrowRange(StringBuilder n, Map<String, String> p) {
        if (p.containsKey("narrowRangeDays")) n.append(" NR").append(p.get("narrowRangeDays"));
        if (p.containsKey("excludeNarrowRangeDays")) n.append(" not NR").append(p.get("excludeNarrowRangeDays"));
    }

    /** Narrow-range days: NR7 = yesterday's range the smallest of the last 7 sessions. The exclusion comes first. */
    private static void narrowRangeDays(Scan s, String yday) {
        s.match("\\b(but\\s+)?not\\s+(also\\s+)?(an?\\s+)?nr\\s*-?(\\d{1,2})(\\s+days?)?\\b",
                m -> s.setInt("excludeNarrowRangeDays", m.group(4), 3, 20, m));
        s.match("\\b(after\\s+)?(an?\\s+)?nr\\s*-?(\\d{1,2})(\\s+days?)?\\b",
                m -> s.setInt("narrowRangeDays", m.group(3), 2, 20, m));
        s.match("\\b(when\\s+)?" + yday + "\\s+(high\\s*[-/–]?\\s*low\\s+)?range\\s+(was|is)\\s+the\\s+(smallest|narrowest|lowest)\\s+(of|in)\\s+the\\s+last\\s+(?<n>\\d{1,2})\\s+(sessions|days|trading\\s+days)\\b",
                m -> s.setInt("narrowRangeDays", m.group("n"), 2, 20, m));
    }

    /**
     * The previous-day engine's filters on yesterday's candle, the clean break and the liquidity check, in the words
     * StrategyDescriber writes (and close variants). Read before the general rules, which would take their numbers.
     */
    private static void previousDayFilters(Scan s) {
        s.match("\\b(yesterday'?s?|the\\s+previous(\\s+day'?s?)?)\\s+(daily\\s+)?candle\\s+(must|should)\\s+(be\\s+)?(red|green|match\\s+the\\s+side)\\b(\\s*:\\s*red\\s+for\\s+pe\\s*,\\s*green\\s+for\\s+ce)?",
                m -> s.set("prevCandleConfirms", "true", m, "Yesterday's candle must point the trade's way: red for PE, green for CE"));
        s.match("\\byesterday'?s?\\s+(candle\\s+)?body\\s+(is\\s+|must\\s+be\\s+)?at\\s+least\\s+" + NUM + "\\s*%\\s+of\\s+its\\s+range\\b",
                m -> s.setNum("prevBodyMinFraction", share(m.group(3)), 0.01, 1, m));
        s.match("\\byesterday\\s+(must\\s+)?close[sd]?\\s+in\\s+the\\s+(bottom|top)\\s+" + NUM + "\\s*%\\s+of\\s+its\\s+range\\b(\\s+for\\s+(pe|ce)\\s*,\\s*(top|bottom)\\s+" + NUM + "\\s*%\\s+for\\s+(ce|pe))?",
                m -> s.setNum("prevCloseFraction", share(m.group(3)), 0.01, 1, m));
        s.match("\\b(the\\s+)?(entry\\s+)?close\\s+must\\s+be\\s+at\\s+least\\s+" + NUM + "\\s*(points?|pts?)\\s+(beyond|past|below|above)\\s+(the\\s+level|yesterday'?s?\\s+(low|high))\\b",
                m -> s.setNum("breakBufferPoints", m.group(3), 0, 1000, m));
        s.match("\\bskip\\s+if\\s+a\\s+daily\\s+candle\\s+in\\s+the\\s+last\\s+(\\d{1,3})\\s+sessions\\s+had\\s+a\\s+body\\s+of\\s+" + NUM
                        + "\\s*%\\s+or\\s+more\\s+between\\s+(the\\s+)?entry\\s+and\\s+(the\\s+)?target\\b",
                m -> { s.setInt("liquidityLookback", m.group(1), 1, 250, m); s.setNum("liquidityBodyPct", m.group(2), 0.1, 10, m); });
    }

    /** "33" (%) → "0.33", "50" → "0.5". */
    private static String share(String percent) {
        return new java.math.BigDecimal(percent).movePointLeft(2).stripTrailingZeros().toPlainString();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** The first group among these that matched. */
    private static String first(Matcher m, int... groups) {
        for (int g : groups) if (m.group(g) != null) return m.group(g);
        return "";
    }

    private static String count(String word) {
        Integer w = WORDS.get(word.toLowerCase(Locale.ROOT));
        return w == null ? word : String.valueOf(w);
    }

    private static String trim(String num) {
        return num.endsWith(".0") ? num.substring(0, num.length() - 2) : num;
    }

    /** Text being parsed, with the parts already used blanked out so each phrase feeds one rule. */
    private static final class Scan {
        final String original;
        final StringBuilder work;
        final boolean[] used;
        final Map<String, String> params = new LinkedHashMap<>();
        final List<Finding> findings = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        Scan(String text) {
            original = text;
            work = new StringBuilder(text);
            used = new boolean[text.length()];
        }

        boolean find(String regex)  { return Pattern.compile(regex, F).matcher(original).find(); }
        boolean peek(String regex)  { return Pattern.compile(regex, F).matcher(work).find(); }

        /** Runs the handler for each match in the not-yet-used text; returns how many matched. */
        int match(String regex, java.util.function.Consumer<Matcher> handler) {
            Matcher m = Pattern.compile(regex, F).matcher(work.toString());
            int n = 0;
            List<int[]> spans = new ArrayList<>();
            while (m.find()) {
                if (m.end() == m.start()) continue;
                handler.accept(m);
                spans.add(new int[]{m.start(), m.end()});
                n++;
            }
            for (int[] sp : spans) consume(sp[0], sp[1]);
            return n;
        }

        void builtin(String regex, String note) {
            match(regex, m -> {
                String n = note + " (built in)";
                if (findings.stream().noneMatch(f -> f.key() == null && n.equals(f.note()))) findings.add(new Finding(null, null, text(m), n));
            });
        }

        /** Words that only structure the text (headings, "Step 3 —", "if yes →"): used, but no finding. */
        void ignore(String regex) { match(regex, m -> { }); }

        /** A rule the strategy type cannot apply: shown as a warning so nobody assumes it will be followed. */
        void unsupported(Matcher m, String why) {
            if (warnings.stream().noneMatch(w -> w.startsWith(why))) warnings.add(why + " (\"" + text(m) + "\")");
        }

        void note(Matcher m, String note) { findings.add(new Finding(null, null, text(m), note)); }

        void set(String key, String value, Matcher m, String note) {
            String prev = params.put(key, value);
            if (prev != null && !prev.equals(value))
                warnings.add(key + " was described twice (" + prev + " and " + value + "); using " + value);
            findings.add(new Finding(key, value, text(m), note));
        }

        void setInt(String key, String raw, int min, int max, Matcher m) {
            int v;
            try { v = Integer.parseInt(raw); } catch (NumberFormatException e) { warnings.add(key + ": not a whole number: " + raw); return; }
            if (v < min || v > max) { warnings.add(key + " " + v + " is outside " + min + "–" + max + " (\"" + text(m) + "\"); not set"); return; }
            set(key, String.valueOf(v), m, null);
        }

        void setNum(String key, String raw, double min, double max, Matcher m) {
            double v;
            try { v = Double.parseDouble(raw); } catch (NumberFormatException e) { warnings.add(key + ": not a number: " + raw); return; }
            if (v < min || v > max) { warnings.add(key + " " + trim(raw) + " is outside " + trim(String.valueOf(min)) + "–" + trim(String.valueOf(max)) + " (\"" + text(m) + "\"); not set"); return; }
            set(key, trim(raw), m, null);
        }

        void setTime(String key, String raw, Matcher m) {
            LocalTime t = time(raw);
            if (t == null) { warnings.add(key + ": couldn't read the time \"" + raw.trim() + "\""); return; }
            if (t.isBefore(LocalTime.of(9, 15)) || t.isAfter(LocalTime.of(15, 30))) {
                warnings.add(key + " " + t + " is outside market hours 09:15–15:30; not set"); return;
            }
            set(key, t.toString(), m, null);
        }

        /** The reference range length in minutes: a multiple of 5 from 5 to 60 (the engine's limits). */
        void setReferenceMinutes(String raw, Matcher m) {
            int v;
            try { v = Integer.parseInt(raw.trim()); } catch (NumberFormatException e) { warnings.add("referenceMinutes: not a whole number: " + raw); return; }
            if (v < 5 || v > 60 || v % 5 != 0) { warnings.add("Reference range " + v + " minutes must be a multiple of 5 from 5 to 60 (\"" + text(m) + "\"); not set"); return; }
            if (v == 5) { findings.add(new Finding(null, null, text(m), "Reference candle 09:15–09:20 IST (built in)")); return; }
            set("referenceMinutes", String.valueOf(v), m, "Reference range " + v + " minutes from 09:15");
        }

        void setDate(String key, String raw, Matcher m) {
            LocalDate d = date(raw);
            if (d == null) { warnings.add(key + ": couldn't read the date \"" + raw.trim() + "\""); return; }
            set(key, d.toString(), m, "Trades on " + d + " only");
        }

        private static LocalDate date(String raw) {
            String r = raw.trim();
            for (String f : new String[]{"yyyy-MM-dd", "d-M-yyyy", "d/M/yyyy", "d MMM yyyy", "d MMMM yyyy"}) {
                try {
                    return LocalDate.parse(r, new java.time.format.DateTimeFormatterBuilder().parseCaseInsensitive()
                            .appendPattern(f).toFormatter(Locale.ENGLISH));
                } catch (java.time.format.DateTimeParseException ignored) { }
            }
            return null;
        }

        private static LocalTime time(String raw) {
            Matcher m = Pattern.compile("(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm)?", F).matcher(raw.trim());
            if (!m.matches()) return null;
            int h = Integer.parseInt(m.group(1)), min = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
            String ap = m.group(3) == null ? null : m.group(3).toLowerCase(Locale.ROOT);
            if (ap != null) { if (h < 1 || h > 12) return null; h = h % 12 + (ap.equals("pm") ? 12 : 0); }
            else if (h >= 1 && h <= 3) h += 12;   // "until 2" on a trading day means 14:00
            if (h > 23 || min > 59) return null;
            return LocalTime.of(h, min);
        }

        String text(Matcher m) { return original.substring(m.start(), m.end()).trim(); }

        /** "no / without / skip / disable / turn off … bounce filter", or "bounce filter off": the filter stays off. */
        boolean negatedBounce() {
            return NEGATED_BOUNCE.matcher(original).find();
        }

        private void consume(int from, int to) {
            for (int i = from; i < to; i++) { used[i] = true; work.setCharAt(i, ' '); }
        }

        /** Sentences and clauses where no rule matched anything. */
        List<String> leftovers() {
            List<String> out = new ArrayList<>();
            Matcher clause = Pattern.compile("(?:[^.;\\n,]|[.,](?=\\d))+").matcher(original);   // keep "0.2%" and "1,000" whole
            while (clause.find()) {
                String c = clause.group().trim();
                if (c.isEmpty() || FILLER.matcher(c).matches()) continue;
                boolean any = false;
                for (int i = clause.start(); i < clause.end() && !any; i++) any = used[i];
                if (!any) out.add(c);
            }
            return out;
        }
    }
}

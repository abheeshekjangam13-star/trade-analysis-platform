package com.tradeanalysis.strategy.engine;

import java.util.HashMap;
import java.util.Map;

/**
 * Charges per round trip when a strategy doesn't set its own: brokerage (₹20 a side), STT on the sell, exchange and
 * SEBI fees, stamp duty and GST come to about ₹70–90 for an index option trade, so backtests and paper P&L never
 * assume trading is free. A strategy's own costPerTrade (0 included) always wins.
 */
public final class Charges {
    public static final String PARAM = "costPerTrade";
    public static final double DEFAULT_PER_TRADE = 80;

    private Charges() {}

    /** A copy of these parameters with costPerTrade filled in when it is missing or blank. */
    public static Map<String, String> withDefault(Map<String, String> params) {
        Map<String, String> out = new HashMap<>(params == null ? Map.of() : params);
        String v = out.get(PARAM);
        if (v == null || v.isBlank()) out.put(PARAM, String.valueOf((int) DEFAULT_PER_TRADE));
        return out;
    }
}

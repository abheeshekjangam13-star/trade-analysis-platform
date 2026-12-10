package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.indicator.Params;

import java.util.Locale;

/**
 * Parameter strike: which option strike a strategy buys. ITM (the default, and how every strategy traded before this
 * setting) buys one strike step in the money, CE at ATM−50 and PE at ATM+50 on NIFTY; ATM buys the at-the-money strike
 * (the spot rounded to the step). Every engine and live trading follow it, as the strike travels on the trade.
 */
public final class StrikeChoice {

    public static final String PARAM = "strike";

    private StrikeChoice() {}

    /** Strike steps in the money: 1 for ITM (blank too), 0 for ATM; anything else is refused. */
    public static int steps(Params p) {
        String v = p.stringOr(PARAM, "").trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "", "ITM" -> 1;
            case "ATM" -> 0;
            default -> throw new IllegalArgumentException("strike must be ITM (one step in the money) or ATM: " + v);
        };
    }

    /** True when the strategy buys the ATM strike. */
    public static boolean atm(Params p) { return steps(p) == 0; }
}

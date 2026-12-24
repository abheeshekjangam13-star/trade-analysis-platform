package com.tradeanalysis.strategy.engine;

/**
 * The minimum stop distance (minStopPoints). A stop closer to entry than the minimum is pushed out to the minimum, on
 * the losing side (below a CE entry, above a PE entry). A stop already on the winning side is left alone, as is every
 * stop when the minimum is 0 (off).
 */
public final class MinStop {

    private MinStop() {}

    public static double apply(double entry, double stop, boolean call, double minPoints) {
        if (minPoints <= 0) return stop;
        if (call) return stop >= entry ? stop : Math.min(stop, entry - minPoints);
        return stop <= entry ? stop : Math.max(stop, entry + minPoints);
    }
}

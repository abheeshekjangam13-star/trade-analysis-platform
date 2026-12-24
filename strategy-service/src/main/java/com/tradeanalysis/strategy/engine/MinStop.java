package com.tradeanalysis.strategy.engine;

/**
 * The minimum stop distance (minStopPoints). A stop closer to entry than the minimum is pushed out to the minimum, on
 * the losing side (below a CE entry, above a PE entry). A stop already on the winning side is left alone, as is every
 * stop when the minimum is 0 (off).
 */
public final class MinStop {

    private MinStop() {}

    /** Refuses a negative minimum, or one above the stop cap (maxStopPoints), which would override the cap. */
    public static void validate(com.tradeanalysis.common.indicator.Params p) {
        double min = p.doubleOr("minStopPoints", 0), cap = p.doubleOr("maxStopPoints", 0);
        if (Double.isNaN(min) || min < 0) throw new IllegalArgumentException("minStopPoints can't be negative or not a number: " + min);
        if (min > 0 && !(min >= 0.01 && min <= 3000))
            throw new IllegalArgumentException("minStopPoints must be 0 (off) or between 0.01 and 3000: " + min);
        if (cap > 0 && min > cap) throw new IllegalArgumentException("minStopPoints (" + min + ") can't be more than maxStopPoints (" + cap + ")");
    }

    /** A stop distance floored at the minimum (the preview's Max SL): a distance below the minimum becomes the minimum. */
    public static double floorDistance(double distance, double minPoints) {
        return minPoints > 0 && distance > 0 && distance < minPoints ? minPoints : distance;
    }

    public static double apply(double entry, double stop, boolean call, double minPoints) {
        if (minPoints <= 0) return stop;
        if (call) return stop > entry ? stop : Math.min(stop, entry - minPoints);
        return stop < entry ? stop : Math.max(stop, entry + minPoints);
    }
}

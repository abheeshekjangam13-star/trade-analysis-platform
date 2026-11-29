package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.indicator.Params;

import java.time.Duration;
import java.time.Instant;

/**
 * Follow-through exit (opening-range breakout only): a trade whose index price has not moved {@code followThroughPoints}
 * in its favour within {@code followThroughMinutes} of the entry is closed at the close of that minute
 * (exit reason NO_FOLLOW_THROUGH). Both set or neither; off when unset.
 *
 * <p>The clock starts when the 5-min breakout candle closes (the order goes in then). The minutes are a multiple of 5,
 * so the deadline falls on a 5-min close and the live runner exits on time. A minute's own high (CE) or low (PE) counts
 * before the deadline is checked, so a trade that gets there in its last minute is kept. Once it has followed through
 * the rule is done for that trade.
 */
public final class FollowThrough {

    public static final String EXIT_REASON = "NO_FOLLOW_THROUGH";
    static final String POINTS = "followThroughPoints", MINUTES = "followThroughMinutes";

    private final double target;      // index price the trade must reach
    private final boolean call;
    private final Instant deadline;   // end of the last minute it has
    private boolean reached;

    private FollowThrough(double target, boolean call, Instant deadline) {
        this.target = target; this.call = call; this.deadline = deadline;
    }

    /** Throws IllegalArgumentException when the two settings are not valid together. */
    public static void validate(Params p) {
        boolean hasPts = !p.stringOr(POINTS, "").isBlank(), hasMin = !p.stringOr(MINUTES, "").isBlank();
        if (!hasPts && !hasMin) return;
        if (hasPts != hasMin) throw new IllegalArgumentException("Set both " + POINTS + " and " + MINUTES + ", or neither");
        double pts = p.doubleOr(POINTS, 0);
        int min = p.intOr(MINUTES, 0);
        if (pts <= 0 || pts > 1000) throw new IllegalArgumentException(POINTS + " must be from 1 to 1000: " + pts);
        if (min < 5 || min > 360 || min % 5 != 0)
            throw new IllegalArgumentException(MINUTES + " must be a multiple of 5 from 5 to 360: " + min);
    }

    public static boolean enabled(Params p) {
        return !p.stringOr(POINTS, "").isBlank() && !p.stringOr(MINUTES, "").isBlank();
    }

    /** The rule for a trade just opened on the 5-min candle starting at {@code entryCandle}, or null when it is off. */
    static FollowThrough open(Params p, boolean call, double entrySpot, Instant entryCandle) {
        if (!enabled(p)) return null;
        double pts = p.doubleOr(POINTS, 0);
        Instant start = entryCandle.plus(TrailingStopLoss.ENTRY_CANDLE);
        return new FollowThrough(call ? entrySpot + pts : entrySpot - pts, call,
                start.plus(Duration.ofMinutes(p.intOr(MINUTES, 0))));
    }

    /**
     * Feeds the next candle after the entry (a 1-min bar, or a 5-min candle when the minute data is missing).
     * True when the trade should now close at this candle's close: its time is up and it never got there.
     */
    boolean exitOn(Candle bar, Duration length) {
        if (reached) return false;
        if (call ? bar.high().doubleValue() >= target : bar.low().doubleValue() <= target) {
            reached = true;
            return false;
        }
        return !bar.timestamp().plus(length).isBefore(deadline);
    }
}

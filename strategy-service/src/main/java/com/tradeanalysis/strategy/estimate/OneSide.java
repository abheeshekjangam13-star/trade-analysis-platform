package com.tradeanalysis.strategy.estimate;

import com.tradeanalysis.strategy.model.NiftyTradeLog;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/**
 * One side at a time in a backtest, applied the way live trading applies it (LiveStrategyRunner#oppositeSideRefusal):
 * while a trade holds a CE on an index, no PE on that index is entered, and the reverse. A trade that would open
 * against a held one is left out (skip reason {@link #REASON}); once the held side has exited, the other side may enter
 * again. An exit at the same instant as an entry frees it. Entries in the same minute go in strategy order (the lower
 * id first), as the live runner walks the strategies. Trades on the same side never block each other.
 * Give it the trades before the capital fit: an entry refused live never uses capital.
 */
public final class OneSide {

    public static final String REASON = "OPPOSITE_SIDE_OPEN";
    /** Skip reason of an entry one position per side left out: the same side was already held (see {@link #apply(List, Function, boolean, boolean)}). */
    public static final String SAME_SIDE_REASON = "SAME_SIDE_OPEN";

    private OneSide() {}

    /**
     * The trades that may be taken and the trades left out, each in entry order: {@code blocked} for the opposite side
     * (OPPOSITE_SIDE_OPEN), {@code sameSide} for one position per side (SAME_SIDE_OPEN).
     */
    public record Result(List<NiftyTradeLog> kept, List<NiftyTradeLog> blocked, List<NiftyTradeLog> sameSide) {
        public Result(List<NiftyTradeLog> kept, List<NiftyTradeLog> blocked) { this(kept, blocked, List.of()); }
    }

    /**
     * @param strategyOf the strategy a trade belongs to, for entries in the same minute (null = no order among them)
     */
    public static Result apply(List<NiftyTradeLog> trades, Function<NiftyTradeLog, Long> strategyOf) {
        return apply(trades, strategyOf, true, false);
    }

    /**
     * One side at a time ({@code opposite}) and/or one position per side ({@code sameSide}): with the second, while a
     * trade holds a CE on an index no other CE on it is entered (PE the same), as live trading applies it
     * (LiveStrategyRunner#oppositeSideRefusal). Both together allow one position per index at a time. The opposite side is
     * checked first, so an entry both would refuse counts as OPPOSITE_SIDE_OPEN.
     */
    public static Result apply(List<NiftyTradeLog> trades, Function<NiftyTradeLog, Long> strategyOf, boolean opposite, boolean sameSide) {
        if (!opposite && !sameSide) return new Result(new ArrayList<>(trades), List.of(), List.of());
        List<NiftyTradeLog> sorted = new ArrayList<>(trades);
        Comparator<NiftyTradeLog> order = Comparator.comparing(NiftyTradeLog::getEntryTimestamp,
                Comparator.nullsLast(Comparator.naturalOrder()));
        if (strategyOf != null)
            order = order.thenComparing(t -> strategyOf.apply(t), Comparator.nullsLast(Comparator.naturalOrder()));
        sorted.sort(order);
        List<NiftyTradeLog> kept = new ArrayList<>(), blocked = new ArrayList<>(), same = new ArrayList<>();
        Map<String, List<NiftyTradeLog>> heldByIndex = new HashMap<>();
        for (NiftyTradeLog t : sorted) {
            Instant at = t.getEntryTimestamp();
            String side = t.getOptionType();
            if (at == null || side == null || t.getSkipReason() != null) { kept.add(t); continue; }   // not traded: holds no side
            List<NiftyTradeLog> held = heldByIndex.computeIfAbsent(t.getSymbol(), k -> new ArrayList<>());
            held.removeIf(h -> h.getExitTimestamp() != null && !h.getExitTimestamp().isAfter(at));
            if (opposite && held.stream().anyMatch(h -> !side.equals(h.getOptionType()))) { blocked.add(t); continue; }
            if (sameSide && held.stream().anyMatch(h -> side.equals(h.getOptionType()))) { same.add(t); continue; }
            kept.add(t);
            held.add(t);
        }
        return new Result(kept, blocked, same);
    }
}

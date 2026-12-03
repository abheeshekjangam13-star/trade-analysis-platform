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

    private OneSide() {}

    /** The trades that may be taken and the trades left out, each in entry order. */
    public record Result(List<NiftyTradeLog> kept, List<NiftyTradeLog> blocked) {}

    /**
     * @param strategyOf the strategy a trade belongs to, for entries in the same minute (null = no order among them)
     */
    public static Result apply(List<NiftyTradeLog> trades, Function<NiftyTradeLog, Long> strategyOf) {
        List<NiftyTradeLog> sorted = new ArrayList<>(trades);
        Comparator<NiftyTradeLog> order = Comparator.comparing(NiftyTradeLog::getEntryTimestamp,
                Comparator.nullsLast(Comparator.naturalOrder()));
        if (strategyOf != null)
            order = order.thenComparing(t -> strategyOf.apply(t), Comparator.nullsLast(Comparator.naturalOrder()));
        sorted.sort(order);
        List<NiftyTradeLog> kept = new ArrayList<>(), blocked = new ArrayList<>();
        Map<String, List<NiftyTradeLog>> heldByIndex = new HashMap<>();
        for (NiftyTradeLog t : sorted) {
            Instant at = t.getEntryTimestamp();
            String side = t.getOptionType();
            if (at == null || side == null || t.getSkipReason() != null) { kept.add(t); continue; }   // not traded: holds no side
            List<NiftyTradeLog> held = heldByIndex.computeIfAbsent(t.getSymbol(), k -> new ArrayList<>());
            held.removeIf(h -> h.getExitTimestamp() != null && !h.getExitTimestamp().isAfter(at));
            if (held.stream().anyMatch(h -> !side.equals(h.getOptionType()))) { blocked.add(t); continue; }
            kept.add(t);
            held.add(t);
        }
        return new Result(kept, blocked);
    }
}

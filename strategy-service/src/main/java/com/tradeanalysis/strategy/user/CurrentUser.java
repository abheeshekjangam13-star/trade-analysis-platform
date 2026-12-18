package com.tradeanalysis.strategy.user;

import java.util.Optional;

/** The logged-in user making the current request, if any. Set by {@link CurrentUserFilter}. */
public final class CurrentUser {

    private record Caller(Long id, boolean admin, Plan plan, Integer strategyLimitOverride) {}
    private static final ThreadLocal<Caller> CALLER = new ThreadLocal<>();

    private CurrentUser() {}

    public static Optional<Long> id() { return Optional.ofNullable(CALLER.get()).map(Caller::id); }

    /** Admins see every user's data. */
    public static boolean admin() { Caller c = CALLER.get(); return c != null && c.admin(); }

    /**
     * The caller's plan right now (expired paid plans count as FREE), or empty when there is no user or it is an
     * admin (no plan limits).
     */
    public static Optional<Plan> limitedPlan() {
        Caller c = CALLER.get();
        return c == null || c.admin() ? Optional.empty() : Optional.ofNullable(c.plan());
    }

    /**
     * True when the caller may see everyone's data: an admin, or no user at all (scheduled jobs such as the live
     * runner, and startup). Every /api request has a user, because the filter refuses requests without a login.
     */
    public static boolean unrestricted() { Caller c = CALLER.get(); return c == null || c.admin(); }

    /** Whether the caller may see a row owned by this user id (rows without an owner are admin-only). */
    public static boolean owns(Long ownerId) {
        Caller c = CALLER.get();
        return c == null || c.admin() || (ownerId != null && ownerId.equals(c.id()));
    }

    /**
     * The task, run as the current caller on whichever thread runs it. A worker thread starts with no caller, which
     * would count as {@link #unrestricted()}: anything run on a pool for a request must go through this.
     */
    public static <T> java.util.concurrent.Callable<T> carry(java.util.function.Supplier<T> task) {
        Caller caller = CALLER.get();
        return () -> {
            Caller before = CALLER.get();
            if (caller == null) CALLER.remove(); else CALLER.set(caller);
            try { return task.get(); }
            finally { if (before == null) CALLER.remove(); else CALLER.set(before); }
        };
    }

    /**
     * The caller's strategy limit: the admin's override when one is set, else their plan's. Empty when there is no
     * limit to apply (no user, or an admin).
     */
    public static Optional<Integer> strategyLimit() {
        Caller c = CALLER.get();
        if (c == null || c.admin() || c.plan() == null) return Optional.empty();
        return Optional.of(Plan.strategyLimit(c.plan(), c.strategyLimitOverride()));
    }

    static void set(Long userId, boolean admin, Plan plan, Integer strategyLimitOverride) {
        CALLER.set(new Caller(userId, admin, plan, strategyLimitOverride));
    }
    static void set(Long userId, boolean admin, Plan plan) { set(userId, admin, plan, null); }
    static void set(Long userId, boolean admin)            { set(userId, admin, null); }
    static void set(Long userId)                           { set(userId, false); }
    static void clear()                         { CALLER.remove(); }
}

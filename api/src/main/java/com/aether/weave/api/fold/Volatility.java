package com.aether.weave.api.fold;

/**
 * Change-frequency tier governing which compilation pass evaluates and folds a predicate or value.
 */
public enum Volatility {
    /** Server-config constants, static literals, max-level bounds — folded at load time. */
    T0_COMPILE(0),
    /** Player profile state: learned level, discipline/master level, loom wiring, permissions — folded per brain rebuild. */
    T1_PROFILE(1),
    /** Bitmask-tracked player state: held item/#group, worn armor, world, sneak/water/ground/weather — 2-insn bit check. */
    T2_BITMASK(2),
    /** Live combat/world state: HP, entity tags, distance, RNG chance, PAPI — evaluated at event dispatch (with VRP/CSE). */
    T3_DYNAMIC(3);

    private final int rank;

    Volatility(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public static Volatility max(Volatility a, Volatility b) {
        return a.rank >= b.rank ? a : b;
    }
}

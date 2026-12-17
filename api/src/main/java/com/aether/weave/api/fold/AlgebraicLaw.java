package com.aether.weave.api.fold;

/**
 * Algebraic composition law describing how multiple mutations in the same scope can be legally folded or fused.
 */
public enum AlgebraicLaw {
    /** Later priority cleanly overwrites earlier value (name, icon, glow). */
    PURE_OVERRIDE,
    /** Associative & commutative additive accumulation (var.add, stat.add, lore append order-preserving). */
    COMMUTATIVE_ADD,
    /** Associative & commutative multiplicative accumulation (var.mul, rune multipliers). */
    COMMUTATIVE_MUL,
    /** Same (targetBuf, element) damage can fuse statically in-block or dynamically via frame accumulator. */
    FUSABLE_DAMAGE,
    /** Same (targetBuf, potionType) collapses to max(amplifier) and max(duration). */
    FUSABLE_POTION,
    /** Co-located cues/particles/sounds batch into a single packet flush. */
    FUSABLE_VFX,
    /** Idempotent flag/tag assertion (duplicate sets collapse). */
    IDEMPOTENT_SET,
    /** Non-reorderable side effect (teleport, dash, block edit, state mutation, signal emit, atomic module). */
    ORDERED_BARRIER;

    public boolean isBarrier() {
        return this == ORDERED_BARRIER;
    }
}

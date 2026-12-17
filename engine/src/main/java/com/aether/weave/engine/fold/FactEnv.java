package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Immutable path-sensitive VRP &amp; predicate fact environment propagated down Decision DAG TRUE/FALSE branches.
 *
 * <p>Tracks:
 * <ul>
 *   <li>Numeric intervals {@link ValueRange} for metrics and state slots (including natural bounds such as {@code hp_pct in [0, 1]});</li>
 *   <li>Known-1 and known-0 T2 bitmask bits (with mutex-group exclusion inference via {@link BitmaskRegistry});</li>
 *   <li>Known boolean outcomes for deterministic predicates (anchors, entity checks, custom conditions).</li>
 * </ul>
 */
public final class FactEnv {

    private final BitmaskRegistry bitmasks;
    private final long[] knownTrueBits;
    private final long[] knownFalseBits;
    private final Map<String, ValueRange> ranges;
    private final Map<String, Boolean> knownBooleans;

    private FactEnv(
            BitmaskRegistry bitmasks,
            long[] knownTrueBits,
            long[] knownFalseBits,
            Map<String, ValueRange> ranges,
            Map<String, Boolean> knownBooleans
    ) {
        this.bitmasks = bitmasks;
        this.knownTrueBits = knownTrueBits;
        this.knownFalseBits = knownFalseBits;
        this.ranges = ranges;
        this.knownBooleans = knownBooleans;
    }

    public static FactEnv root(BitmaskRegistry bitmasks) {
        return root(bitmasks, BuiltinFoldRegistry.sharedDefaults());
    }

    public static FactEnv root(BitmaskRegistry bitmasks, FoldRegistry registry) {
        int words = Math.max(1, bitmasks.wordCount());
        Map<String, ValueRange> baseRanges = new HashMap<>();
        // Natural domain bounds derived directly from open FoldMetric registrations
        for (FoldMetric def : registry.metrics().values()) {
            if (def.hasNaturalRange()) {
                baseRanges.put(
                        metricRangeKey(def.id()),
                        new ValueRange(def.naturalMin(), true, def.naturalMax(), Double.isFinite(def.naturalMax()), null)
                );
            }
        }
        return new FactEnv(bitmasks, new long[words], new long[words], baseRanges, Map.of());
    }

    public static String metricRangeKey(String metricId) {
        return "m#" + metricId;
    }

    public static String stateRangeKey(int scopeOrd, int stateSlot) {
        return "s#" + scopeOrd + ":" + stateSlot;
    }

    /**
     * Attempts to statically fold {@code pred} under all facts proven along the current DAG path.
     *
     * @return {@code Boolean.TRUE}, {@code Boolean.FALSE}, or {@code null} if still runtime-dependent
     */
    public @Nullable Boolean tryFold(FoldIr.CompiledPred pred) {
        Boolean direct = knownBooleans.get(pred.key());
        if (direct != null) return direct;

        return switch (pred) {
            case FoldIr.CompiledPred.BitmaskCheck bm -> foldBitmask(bm);
            case FoldIr.CompiledPred.MetricCmp mc -> {
                if (mc.rhs() instanceof MathNode.LiteralNode(double rhs)) {
                    ValueRange r = ranges.getOrDefault(metricRangeKey(mc.metric().id()), ValueRange.UNCONSTRAINED);
                    yield r.tryFold(mc.op(), rhs);
                }
                yield null;
            }
            case FoldIr.CompiledPred.StateCmp sc -> {
                if (sc.rhs() instanceof MathNode.LiteralNode(double rhs)) {
                    ValueRange r = ranges.getOrDefault(stateRangeKey(sc.scope().ordinal(), sc.stateSlot()), ValueRange.UNCONSTRAINED);
                    yield r.tryFold(sc.op(), rhs);
                }
                yield null;
            }
            default -> null;
        };
    }

    /** Returns a refined {@link FactEnv} after learning {@code pred == branchOutcome}. */
    public FactEnv refine(FoldIr.CompiledPred pred, boolean branchOutcome) {
        Map<String, Boolean> nextBools = new HashMap<>(knownBooleans);
        // Never memoize probabilistic Chance predicates across separate checks
        if (!(pred instanceof FoldIr.CompiledPred.ChancePred)) {
            nextBools.put(pred.key(), branchOutcome);
        }
        long[] nextTrue = knownTrueBits;
        long[] nextFalse = knownFalseBits;
        Map<String, ValueRange> nextRanges = ranges;

        switch (pred) {
            case FoldIr.CompiledPred.BitmaskCheck bm -> {
                int w = bm.wordIndex();
                if (w < knownTrueBits.length) {
                    if (branchOutcome) {
                        // All req bits are 1, all forb bits are 0
                        nextTrue = Arrays.copyOf(knownTrueBits, knownTrueBits.length);
                        nextFalse = Arrays.copyOf(knownFalseBits, knownFalseBits.length);
                        nextTrue[w] |= bm.reqMask();
                        nextFalse[w] |= bm.forbMask();
                        // Propagate mutex-group exclusions for every bit newly proven TRUE
                        long req = bm.reqMask();
                        while (req != 0L) {
                            int bitInWord = Long.numberOfTrailingZeros(req);
                            int globalBit = (w << 6) + bitInWord;
                            for (int sibling : bitmasks.mutuallyExclusiveWith(globalBit)) {
                                int sw = BitmaskRegistry.wordOf(sibling);
                                if (sw < nextFalse.length) {
                                    nextFalse[sw] |= BitmaskRegistry.maskOf(sibling);
                                }
                            }
                            req &= (req - 1L);
                        }
                    } else if (Long.bitCount(bm.reqMask()) == 1 && bm.forbMask() == 0L) {
                        // Single positive bit test failed -> that bit is known FALSE
                        nextFalse = Arrays.copyOf(knownFalseBits, knownFalseBits.length);
                        nextFalse[w] |= bm.reqMask();
                    } else if (bm.reqMask() == 0L && Long.bitCount(bm.forbMask()) == 1) {
                        // Single negative bit test failed -> that bit is known TRUE
                        nextTrue = Arrays.copyOf(knownTrueBits, knownTrueBits.length);
                        nextTrue[w] |= bm.forbMask();
                    }
                }
            }
            case FoldIr.CompiledPred.MetricCmp mc -> {
                if (mc.rhs() instanceof MathNode.LiteralNode(double rhs)) {
                    String k = metricRangeKey(mc.metric().id());
                    ValueRange cur = ranges.getOrDefault(k, ValueRange.UNCONSTRAINED);
                    ValueRange next = branchOutcome ? cur.refineTrue(mc.op(), rhs) : cur.refineFalse(mc.op(), rhs);
                    nextRanges = new HashMap<>(ranges);
                    nextRanges.put(k, next);
                }
            }
            case FoldIr.CompiledPred.StateCmp sc -> {
                if (sc.rhs() instanceof MathNode.LiteralNode(double rhs)) {
                    String k = stateRangeKey(sc.scope().ordinal(), sc.stateSlot());
                    ValueRange cur = ranges.getOrDefault(k, ValueRange.UNCONSTRAINED);
                    ValueRange next = branchOutcome ? cur.refineTrue(sc.op(), rhs) : cur.refineFalse(sc.op(), rhs);
                    nextRanges = new HashMap<>(ranges);
                    nextRanges.put(k, next);
                }
            }
            default -> {}
        }
        return new FactEnv(bitmasks, nextTrue, nextFalse, nextRanges, nextBools);
    }

    /** Simplifies a bitmask check by stripping bits already guaranteed TRUE/FALSE along the current path. */
    public FoldIr.CompiledPred.BitmaskCheck simplifyBitmask(FoldIr.CompiledPred.BitmaskCheck bm) {
        int w = bm.wordIndex();
        if (w >= knownTrueBits.length) return bm;
        long remainingReq = bm.reqMask() & ~knownTrueBits[w];
        long remainingForb = bm.forbMask() & ~knownFalseBits[w];
        if (remainingReq == bm.reqMask() && remainingForb == bm.forbMask()) return bm;
        return new FoldIr.CompiledPred.BitmaskCheck(w, remainingReq, remainingForb);
    }

    private @Nullable Boolean foldBitmask(FoldIr.CompiledPred.BitmaskCheck bm) {
        int w = bm.wordIndex();
        if (w >= knownTrueBits.length) return null;
        // Contradiction: a required bit is known 0, OR a forbidden bit is known 1
        if ((bm.reqMask() & knownFalseBits[w]) != 0L) return Boolean.FALSE;
        if ((bm.forbMask() & knownTrueBits[w]) != 0L) return Boolean.FALSE;
        // Tautology: all required bits are known 1 AND all forbidden bits are known 0
        boolean reqSatisfied = (bm.reqMask() & ~knownTrueBits[w]) == 0L;
        boolean forbSatisfied = (bm.forbMask() & ~knownFalseBits[w]) == 0L;
        if (reqSatisfied && forbSatisfied) return Boolean.TRUE;
        return null;
    }
}

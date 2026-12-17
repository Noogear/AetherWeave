package com.aether.weave.engine.fold;

import com.aether.weave.api.fold.PredicateNode.CompareOp;
import org.jetbrains.annotations.Nullable;

/**
 * Interval + exact-value domain for Path-Sensitive Value Range Propagation (VRP).
 *
 * <p>Handles open vs closed bounds accurately ({@code <} vs {@code <=}, {@code >} vs {@code >=}),
 * exact values, and empty-interval contradiction detection across Decision DAG branches.
 */
public record ValueRange(
        double min,
        boolean minInclusive,
        double max,
        boolean maxInclusive,
        @Nullable Double exact
) {
    public static final ValueRange UNCONSTRAINED = new ValueRange(
            Double.NEGATIVE_INFINITY, false, Double.POSITIVE_INFINITY, false, null);

    public static final ValueRange EMPTY = new ValueRange(1.0, true, 0.0, true, null);

    public static ValueRange exactValue(double v) {
        return new ValueRange(v, true, v, true, v);
    }

    public boolean isEmpty() {
        if (min > max) return true;
        return Double.compare(min, max) == 0 && !(minInclusive && maxInclusive);
    }

    /**
     * Evaluates whether {@code x <op> rhs} is provably always TRUE or always FALSE under this range.
     *
     * @return {@code Boolean.TRUE} (tautology), {@code Boolean.FALSE} (contradiction), or {@code null} (unknown)
     */
    public @Nullable Boolean tryFold(CompareOp op, double rhs) {
        if (isEmpty() || Double.isNaN(rhs)) return null;
        if (exact != null) {
            return op.evaluate(exact, rhs);
        }
        return switch (op) {
            case GT -> {
                if (min > rhs || (Double.compare(min, rhs) == 0 && !minInclusive)) yield Boolean.TRUE;
                if (max < rhs || Double.compare(max, rhs) == 0) yield Boolean.FALSE;
                yield null;
            }
            case GTE -> {
                if (min >= rhs) yield Boolean.TRUE;
                if (max < rhs || (Double.compare(max, rhs) == 0 && !maxInclusive)) yield Boolean.FALSE;
                yield null;
            }
            case LT -> {
                if (max < rhs || (Double.compare(max, rhs) == 0 && !maxInclusive)) yield Boolean.TRUE;
                if (min > rhs || Double.compare(min, rhs) == 0) yield Boolean.FALSE;
                yield null;
            }
            case LTE -> {
                if (max <= rhs) yield Boolean.TRUE;
                if (min > rhs || (Double.compare(min, rhs) == 0 && !minInclusive)) yield Boolean.FALSE;
                yield null;
            }
            case EQ -> {
                if (rhs < min || (Double.compare(rhs, min) == 0 && !minInclusive)) yield Boolean.FALSE;
                if (rhs > max || (Double.compare(rhs, max) == 0 && !maxInclusive)) yield Boolean.FALSE;
                if (Double.compare(min, max) == 0 && minInclusive && maxInclusive && Double.compare(min, rhs) == 0) {
                    yield Boolean.TRUE;
                }
                yield null;
            }
            case NEQ -> {
                Boolean eq = tryFold(CompareOp.EQ, rhs);
                yield eq == null ? null : !eq;
            }
        };
    }

    /** Tightens this range assuming {@code x <op> rhs} evaluated to {@code true}. */
    public ValueRange refineTrue(CompareOp op, double rhs) {
        if (isEmpty() || Double.isNaN(rhs)) return this;
        return switch (op) {
            case GT -> tightenMin(rhs, false);
            case GTE -> tightenMin(rhs, true);
            case LT -> tightenMax(rhs, false);
            case LTE -> tightenMax(rhs, true);
            case EQ -> {
                Boolean canBeEq = tryFold(CompareOp.EQ, rhs);
                if (Boolean.FALSE.equals(canBeEq)) yield EMPTY;
                yield exactValue(rhs);
            }
            case NEQ -> {
                if (exact != null && Double.compare(exact, rhs) == 0) yield EMPTY;
                if (Double.compare(min, rhs) == 0 && minInclusive) yield tightenMin(rhs, false);
                if (Double.compare(max, rhs) == 0 && maxInclusive) yield tightenMax(rhs, false);
                yield this;
            }
        };
    }

    /** Tightens this range assuming {@code x <op> rhs} evaluated to {@code false}. */
    public ValueRange refineFalse(CompareOp op, double rhs) {
        return refineTrue(op.negate(), rhs);
    }

    private ValueRange tightenMin(double bound, boolean inc) {
        double nMin;
        boolean nInc;
        if (bound > min) {
            nMin = bound;
            nInc = inc;
        } else if (Double.compare(bound, min) == 0) {
            nMin = min;
            nInc = minInclusive && inc;
        } else {
            return this;
        }
        Double nExact = (Double.compare(nMin, max) == 0 && nInc && maxInclusive) ? Double.valueOf(nMin) : exact;
        return new ValueRange(nMin, nInc, max, maxInclusive, nExact);
    }

    private ValueRange tightenMax(double bound, boolean inc) {
        double nMax;
        boolean nInc;
        if (bound < max) {
            nMax = bound;
            nInc = inc;
        } else if (Double.compare(bound, max) == 0) {
            nMax = max;
            nInc = maxInclusive && inc;
        } else {
            return this;
        }
        Double nExact = (Double.compare(min, nMax) == 0 && minInclusive && nInc) ? Double.valueOf(min) : exact;
        return new ValueRange(min, minInclusive, nMax, nInc, nExact);
    }
}

package com.aether.weave.api.spi;

import com.aether.math.MathEngine.CompiledMathExpression;
import com.aether.math.MathEngine.Expr0;
import com.aether.math.MathEngine.Expr1;
import com.aether.math.MathEngine.Expr2;
import com.aether.math.MathEngine.Expr3;
import com.aether.math.MathEngine.Expr4;
import com.aether.math.MathEngine.Expr5;
import com.aether.math.MathEngine.Expr6;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.DoubleUnaryOperator;

/**
 * Sealed, algebraically specialized, AOT-bound numeric expression.
 *
 * <p>Adapts automatically to the minimal runtime representation matching its canonicalized AST:
 * pure constants fold to {@link Const}, single-variable references use {@link DirectVar},
 * affine formulas use fused multiply-add ({@link Affine1}, {@link ClampAffine1}, {@link Affine2})
 * with zero bytecode hidden classes, and genuinely nonlinear expressions execute via hoisted-constant
 * {@link Expr0}..{@link Expr6} bytecode handles ({@link CompiledN}).
 */
public sealed interface BoundNumber permits
        BoundNumber.Const,
        BoundNumber.DirectVar,
        BoundNumber.Affine1,
        BoundNumber.ClampAffine1,
        BoundNumber.Affine2,
        BoundNumber.Mapped1,
        BoundNumber.CompiledN {

    /** Direct pre-bound primitive scalar input avoiding runtime kind/slot dispatch switches. */
    @FunctionalInterface
    interface DoubleInput {
        double read(StrandRuntime.VarScope scope);
    }

    int VAR_HP = 0;
    int VAR_MAX_HP = 1;
    int VAR_HP_PCT = 2;
    int VAR_FOOD = 3;
    int VAR_Y = 4;
    int VAR_EVENT_DAMAGE = 5;
    int VAR_FALL_DISTANCE = 6;
    int VAR_PLAYER_SPEED = 7;
    int VAR_EXP_AMOUNT = 8;
    int VAR_CHARGE_PCT = 9;
    int VAR_COUNT_AMOUNT = 10;
    int VAR_TARGET_HP = 11;
    int VAR_TARGET_MAX_HP = 12;
    int VAR_TARGET_HP_PCT = 13;
    int VAR_DISTANCE = 14;
    int VAR_TARGET_COUNT = 15;
    int VAR_BOUNCE_INDEX = 16;
    int VAR_STACKS = 17;
    int VAR_STATE_CURRENT = 18;
    int VAR_STATE_TRIGGER_COUNT = 19;
    int VAR_STATE_REMAINDER = 20;
    int VAR_LEVEL = 21;
    int VAR_MASTER_LEVEL = 22;
    int VAR_HELD_ENCHANT_COUNT = 23;
    int VAR_ACTIVE_EFFECT_COUNT = 24;

    Const ZERO = new Const(0.0);
    Const ONE = new Const(1.0);

    double eval(StrandRuntime.VarScope scope);

    default boolean isConstant() {
        return false;
    }

    default double constantValue() {
        return 0.0;
    }

    default double evalClamped(StrandRuntime.VarScope scope, double min, double max) {
        double v = eval(scope);
        if (!Double.isFinite(v)) return min;
        return Math.max(min, Math.min(max, v));
    }

    default int evalInt(StrandRuntime.VarScope scope, int min, int max) {
        double v = eval(scope);
        if (!Double.isFinite(v)) return min;
        return Math.max(min, Math.min(max, (int) Math.round(v)));
    }

    default long evalTicks(StrandRuntime.VarScope scope, long minTicks) {
        double v = eval(scope);
        if (!Double.isFinite(v)) return minTicks;
        return Math.max(minTicks, Math.round(v));
    }

    default long evalMillis(StrandRuntime.VarScope scope, long minMillis) {
        double v = eval(scope);
        if (!Double.isFinite(v)) return minMillis;
        return Math.max(minMillis, Math.round(v));
    }

    /** Returns an algebraically folded expression representing {@code this * factor}. */
    default BoundNumber scaledBy(double factor) {
        if (factor == 1.0) return this;
        if (factor == 0.0) return ZERO;
        return switch (this) {
            case Const(double v) -> constant(v * factor);
            case DirectVar(DoubleInput in) -> affine(in, factor, 0.0);
            case Affine1(DoubleInput in, double s, double o) -> affine(in, s * factor, o * factor);
            case ClampAffine1(DoubleInput in, double s, double o, double lo, double hi) ->
                    factor > 0.0
                            ? clampAffine(in, s * factor, o * factor, lo * factor, hi * factor)
                            : clampAffine(in, s * factor, o * factor, hi * factor, lo * factor);
            case Affine2(DoubleInput x, double sx, DoubleInput y, double sy, double o) ->
                    affine2(x, sx * factor, y, sy * factor, o * factor);
            case Mapped1(BoundNumber inner, DoubleUnaryOperator op) -> new Mapped1(inner, v -> op.applyAsDouble(v) * factor);
            case CompiledN cn -> new Mapped1(cn, v -> v * factor);
        };
    }

    /** Returns an algebraically folded expression representing {@code this * other}. */
    default BoundNumber multiply(BoundNumber other) {
        if (other instanceof Const(double c)) return this.scaledBy(c);
        if (this instanceof Const(double c)) return other.scaledBy(c);
        DoubleInput a = this::eval;
        DoubleInput b = other::eval;
        return new CompiledN((Expr2) (x, y) -> x * y, new DoubleInput[]{a, b});
    }

    /** Returns an algebraically folded expression clamped strictly to {@code [min, max]}. */
    default BoundNumber clamped(double min, double max) {
        double lo = Math.min(min, max);
        double hi = Math.max(min, max);
        return switch (this) {
            case Const(double v) -> constant(Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo);
            case DirectVar(DoubleInput in) -> clampAffine(in, 1.0, 0.0, lo, hi);
            case Affine1(DoubleInput in, double s, double o) -> clampAffine(in, s, o, lo, hi);
            case ClampAffine1(DoubleInput in, double s, double o, double oldLo, double oldHi) -> {
                double nLo = Math.max(lo, oldLo);
                double nHi = Math.min(hi, oldHi);
                yield nLo >= nHi ? constant(nLo) : clampAffine(in, s, o, nLo, nHi);
            }
            default -> new Mapped1(this, v -> Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo);
        };
    }

    /** Applies a pure unary transform eagerly at compile time for constants, or wraps once dynamically. */
    default BoundNumber map(DoubleUnaryOperator op) {
        if (this instanceof Const(double v)) return constant(op.applyAsDouble(v));
        return new Mapped1(this, op);
    }

    static Const constant(double value) {
        if (!Double.isFinite(value) || value == 0.0) return ZERO;
        if (value == 1.0) return ONE;
        return new Const(value);
    }

    static DirectVar variable(DoubleInput input) {
        return new DirectVar(Objects.requireNonNull(input, "input"));
    }

    static BoundNumber affine(DoubleInput input, double scale, double offset) {
        if (scale == 0.0) return constant(offset);
        if (scale == 1.0 && offset == 0.0) return variable(input);
        return new Affine1(Objects.requireNonNull(input, "input"), scale, offset);
    }

    static BoundNumber clampAffine(DoubleInput input, double scale, double offset, double min, double max) {
        if (min >= max) return constant(min);
        if (scale == 0.0) return constant(Math.max(min, Math.min(max, offset)));
        return new ClampAffine1(Objects.requireNonNull(input, "input"), scale, offset, min, max);
    }

    static BoundNumber affine2(DoubleInput x, double scaleX, DoubleInput y, double scaleY, double offset) {
        if (scaleX == 0.0) return affine(y, scaleY, offset);
        if (scaleY == 0.0) return affine(x, scaleX, offset);
        return new Affine2(Objects.requireNonNull(x, "x"), scaleX, Objects.requireNonNull(y, "y"), scaleY, offset);
    }

    static CompiledN compiled(CompiledMathExpression expr, DoubleInput[] inputs) {
        return new CompiledN(Objects.requireNonNull(expr, "expr"), inputs != null ? inputs.clone() : new DoubleInput[0]);
    }

    record Const(double value) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) { return value; }
        @Override public boolean isConstant() { return true; }
        @Override public double constantValue() { return value; }
    }

    record DirectVar(DoubleInput input) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) { return input.read(scope); }
    }

    record Affine1(DoubleInput input, double scale, double offset) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) {
            return Math.fma(scale, input.read(scope), offset);
        }
    }

    record ClampAffine1(DoubleInput input, double scale, double offset, double min, double max) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) {
            double v = Math.fma(scale, input.read(scope), offset);
            return v < min ? min : (v > max ? max : v);
        }
    }

    record Affine2(DoubleInput x, double scaleX, DoubleInput y, double scaleY, double offset) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) {
            return Math.fma(scaleX, x.read(scope), Math.fma(scaleY, y.read(scope), offset));
        }
    }

    record Mapped1(BoundNumber inner, DoubleUnaryOperator op) implements BoundNumber {
        @Override public double eval(StrandRuntime.VarScope scope) {
            return op.applyAsDouble(inner.eval(scope));
        }
    }

    final class CompiledN implements BoundNumber {
        private final CompiledMathExpression expr;
        private final DoubleInput[] inputs;

        public CompiledN(CompiledMathExpression expr, DoubleInput[] inputs) {
            this.expr = expr;
            this.inputs = inputs;
        }

        public int arity() { return inputs.length; }

        @Override
        public double eval(StrandRuntime.VarScope scope) {
            CompiledMathExpression fn = this.expr;
            DoubleInput[] in = this.inputs;
            return switch (in.length) {
                case 0 -> (fn instanceof Expr0 e0) ? e0.eval() : fn.evaluate();
                case 1 -> (fn instanceof Expr1 e1) ? e1.eval(in[0].read(scope)) : fn.evaluate(in[0].read(scope));
                case 2 -> (fn instanceof Expr2 e2) ? e2.eval(in[0].read(scope), in[1].read(scope))
                        : fn.evaluate(in[0].read(scope), in[1].read(scope));
                case 3 -> (fn instanceof Expr3 e3) ? e3.eval(in[0].read(scope), in[1].read(scope), in[2].read(scope))
                        : fn.evaluate(in[0].read(scope), in[1].read(scope), in[2].read(scope));
                case 4 -> (fn instanceof Expr4 e4) ? e4.eval(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope))
                        : evalArray(fn, scope, in);
                case 5 -> (fn instanceof Expr5 e5) ? e5.eval(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope), in[4].read(scope))
                        : evalArray(fn, scope, in);
                case 6 -> (fn instanceof Expr6 e6) ? e6.eval(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope), in[4].read(scope), in[5].read(scope))
                        : evalArray(fn, scope, in);
                default -> evalArray(fn, scope, in);
            };
        }

        private static double evalArray(CompiledMathExpression fn, StrandRuntime.VarScope scope, DoubleInput[] in) {
            double[] buf = new double[in.length];
            for (int i = 0; i < in.length; i++) buf[i] = in[i].read(scope);
            return fn.evaluate(buf);
        }
    }

    /** Allocation-free, exception-free numeric parser for dynamic placeholder output (tolerates commas and trailing '%'). */
    static double fastParseDouble(@Nullable String raw, double fallback) {
        if (raw == null) return fallback;
        int len = raw.length();
        int i = 0;
        while (i < len && raw.charAt(i) <= ' ') i++;
        while (len > i && raw.charAt(len - 1) <= ' ') len--;
        if (len > i && raw.charAt(len - 1) == '%') len--;
        if (i >= len) return fallback;

        boolean neg = false;
        char first = raw.charAt(i);
        if (first == '-') { neg = true; i++; }
        else if (first == '+') { i++; }

        double mantissa = 0.0;
        int digits = 0;
        boolean seenDot = false;
        int fracDigits = 0;
        while (i < len) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                if (digits < 16) {
                    mantissa = mantissa * 10.0 + (c - '0');
                    if (seenDot) fracDigits++;
                } else if (!seenDot) {
                    fracDigits--;
                }
                digits++;
                i++;
            } else if (c == ',' && !seenDot) {
                i++;
            } else if (c == '.' && !seenDot) {
                seenDot = true;
                i++;
            } else if ((c == 'e' || c == 'E') && digits > 0) {
                i++;
                boolean expNeg = false;
                if (i < len && (raw.charAt(i) == '-' || raw.charAt(i) == '+')) {
                    expNeg = raw.charAt(i) == '-';
                    i++;
                }
                int exp = 0;
                int expDigits = 0;
                while (i < len && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') {
                    if (exp < 1000) exp = exp * 10 + (raw.charAt(i) - '0');
                    expDigits++;
                    i++;
                }
                if (expDigits == 0) return fallback;
                fracDigits += expNeg ? exp : -exp;
                break;
            } else {
                return fallback;
            }
        }
        if (digits == 0 || i != len) return fallback;
        double value = fracDigits == 0 ? mantissa : mantissa * Math.pow(10.0, -fracDigits);
        if (!Double.isFinite(value)) return fallback;
        return neg ? -value : value;
    }

    static int builtinSlot(String name) {
        return switch (name) {
            case "hp" -> VAR_HP;
            case "max_hp" -> VAR_MAX_HP;
            case "hp_pct" -> VAR_HP_PCT;
            case "food" -> VAR_FOOD;
            case "y" -> VAR_Y;
            case "event_damage" -> VAR_EVENT_DAMAGE;
            case "fall_distance" -> VAR_FALL_DISTANCE;
            case "player_speed", "vel_speed" -> VAR_PLAYER_SPEED;
            case "exp_amount" -> VAR_EXP_AMOUNT;
            case "charge_pct", "bow_force" -> VAR_CHARGE_PCT;
            case "count_amount" -> VAR_COUNT_AMOUNT;
            case "target_hp" -> VAR_TARGET_HP;
            case "target_max_hp" -> VAR_TARGET_MAX_HP;
            case "target_hp_pct" -> VAR_TARGET_HP_PCT;
            case "distance" -> VAR_DISTANCE;
            case "target_count" -> VAR_TARGET_COUNT;
            case "bounce_index" -> VAR_BOUNCE_INDEX;
            case "stacks" -> VAR_STACKS;
            case "state_current" -> VAR_STATE_CURRENT;
            case "state_trigger_count" -> VAR_STATE_TRIGGER_COUNT;
            case "state_remainder" -> VAR_STATE_REMAINDER;
            case "level" -> VAR_LEVEL;
            case "master_level" -> VAR_MASTER_LEVEL;
            case "held_enchant_count" -> VAR_HELD_ENCHANT_COUNT;
            case "active_effect_count" -> VAR_ACTIVE_EFFECT_COUNT;
            default -> -1;
        };
    }
}

package com.aether.weave.engine.compile;

import com.aether.math.MathEngine;
import com.aether.math.MathFunction;
import com.aether.math.MathNode;
import com.aether.math.MathNode.*;
import com.aether.math.MathParser;
import com.aether.math.Operator;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundNumber.DoubleInput;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-pass AOT expression normalizer, PlaceholderAPI extractor, and adaptive {@link BoundNumber}
 * specializer powered by {@code AetherLib:aether-math}'s {@link MathEngine#parseCanonical}.
 *
 * <p>Pure constants collapse to {@link BoundNumber.Const}; preferences fold directly into constants;
 * 1- and 2-variable affine / clamped-affine forms bypass hidden-class generation completely via FMA;
 * genuinely nonlinear forms compile their already-folded canonical AST with hoisted constant slots.
 */
public final class FormulaBinder {

    private static final Pattern IDENT = Pattern.compile("\\b([a-zA-Z_][a-zA-Z0-9_]*)\\b");

    private FormulaBinder() {}

    public static BoundNumber bindObject(
            @Nullable Object raw,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiBinding.SlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallback);
        if (raw instanceof Number n) return BoundNumber.constant(n.doubleValue());
        if (raw instanceof Boolean b) return b ? BoundNumber.ONE : BoundNumber.ZERO;
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallback);
        return bind(text, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
    }

    public static BoundNumber bindObject(
            @Nullable Object raw,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots
    ) {
        return bindObject(raw, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber bindDurationTicks(
            @Nullable Object raw,
            long fallbackTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiBinding.SlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallbackTicks);
        if (raw instanceof Number n) return BoundNumber.constant(Math.max(0.0, n.doubleValue()));
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallbackTicks);
        if (text.indexOf('%') < 0) {
            try {
                return BoundNumber.constant(UnitParser.parseTicks(text, fallbackTicks, false));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return bind(text, fallbackTicks, true, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
    }

    public static BoundNumber bindDurationTicks(
            @Nullable Object raw,
            long fallbackTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots
    ) {
        return bindDurationTicks(raw, fallbackTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber bindDurationMillis(
            @Nullable Object raw,
            long fallbackMillis,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiBinding.SlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallbackMillis);
        if (raw instanceof Number n) return BoundNumber.constant(Math.max(0.0, n.doubleValue()));
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallbackMillis);
        if (text.indexOf('%') < 0) {
            try {
                return BoundNumber.constant(UnitParser.parseMillis(text, fallbackMillis));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return bind(text, fallbackMillis / 50.0, true, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector)
                .scaledBy(50.0);
    }

    public static BoundNumber bindDurationMillis(
            @Nullable Object raw,
            long fallbackMillis,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots
    ) {
        return bindDurationMillis(raw, fallbackMillis, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots
    ) {
        return bind(rawExpr, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            SlotTables.IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiBinding.SlotCollector papiCollector
    ) {
        if (rawExpr == null || rawExpr.isBlank()) {
            return BoundNumber.constant(fallback);
        }
        try {
            // Extract %papi% placeholders BEFORE UnitParser so '%' is never treated as percentage scaling
            String withPapi = PapiBinding.extractFormulaTokens(rawExpr, papiCollector);
            String normalized = UnitParser.normalizeFormula(withPapi, convertTimeToTicks);
            if (!dynamicVarExprs.isEmpty()) {
                normalized = inlineDynamicVars(normalized, dynamicVarExprs, new HashSet<>(), 0);
                normalized = PapiBinding.extractFormulaTokens(normalized, papiCollector);
            }
            Map<String, Double> effectiveConsts = foldPreferences(normalized, constantVars, prefSlots, preferenceBits);
            MathNode canonical = MathEngine.parseCanonical(normalized, effectiveConsts, true);
            return specialize(canonical, effectiveConsts, slots, statePrefix);
        } catch (RuntimeException ex) {
            return BoundNumber.constant(fallback);
        }
    }

    private static Map<String, Double> foldPreferences(
            String normalized,
            Map<String, Double> baseConsts,
            SlotTables.IndexTable prefSlots,
            long preferenceBits
    ) {
        if (!normalized.contains("__pref_")) return baseConsts;
        Map<String, Double> merged = new HashMap<>(baseConsts);
        for (int i = 0; i < prefSlots.size(); i++) {
            boolean enabled = i < 64 && (preferenceBits & (1L << i)) != 0L;
            merged.putIfAbsent("__pref_" + prefSlots.keyAt(i), enabled ? 1.0 : 0.0);
        }
        return merged;
    }

    private record Linear1(String varName, double scale, double offset) {}
    private record Linear2(String varX, double scaleX, String varY, double scaleY, double offset) {}

    private static BoundNumber specialize(
            MathNode canonical,
            Map<String, Double> constantVars,
            SlotTables slots,
            @Nullable String statePrefix
    ) {
        if (canonical instanceof LiteralNode(double v)) {
            return BoundNumber.constant(v);
        }
        Linear1 l1 = matchLinear1(canonical);
        if (l1 != null) {
            return BoundNumber.affine(resolveInput(l1.varName(), slots, constantVars, statePrefix), l1.scale(), l1.offset());
        }
        if (canonical instanceof FunctionNode(MathFunction fn, List<MathNode> args)) {
            if (fn == MathFunction.CLAMP && args.size() == 3
                    && args.get(1) instanceof LiteralNode(double lo)
                    && args.get(2) instanceof LiteralNode(double hi)) {
                Linear1 inner = matchLinear1(args.get(0));
                if (inner != null) {
                    return BoundNumber.clampAffine(resolveInput(inner.varName(), slots, constantVars, statePrefix),
                            inner.scale(), inner.offset(), lo, hi);
                }
            } else if (fn == MathFunction.MAX && args.size() == 2 && args.get(1) instanceof LiteralNode(double lo)) {
                Linear1 inner = matchLinear1(args.get(0));
                if (inner != null) {
                    return BoundNumber.clampAffine(resolveInput(inner.varName(), slots, constantVars, statePrefix),
                            inner.scale(), inner.offset(), lo, Double.POSITIVE_INFINITY);
                }
            } else if (fn == MathFunction.MIN && args.size() == 2 && args.get(1) instanceof LiteralNode(double hi)) {
                Linear1 inner = matchLinear1(args.get(0));
                if (inner != null) {
                    return BoundNumber.clampAffine(resolveInput(inner.varName(), slots, constantVars, statePrefix),
                            inner.scale(), inner.offset(), Double.NEGATIVE_INFINITY, hi);
                }
            }
        }
        Linear2 l2 = matchLinear2(canonical);
        if (l2 != null) {
            return BoundNumber.affine2(
                    resolveInput(l2.varX(), slots, constantVars, statePrefix), l2.scaleX(),
                    resolveInput(l2.varY(), slots, constantVars, statePrefix), l2.scaleY(),
                    l2.offset()
            );
        }
        LinkedHashSet<String> dynSet = new LinkedHashSet<>(MathNode.collectVarNames(canonical));
        String[] dynNames = dynSet.toArray(String[]::new);
        DoubleInput[] inputs = new DoubleInput[dynNames.length];
        for (int i = 0; i < dynNames.length; i++) {
            inputs[i] = resolveInput(dynNames[i], slots, constantVars, statePrefix);
        }
        MathEngine.CompiledMathExpression compiled = MathEngine.compileCanonical(canonical, true, dynNames);
        return BoundNumber.compiled(compiled, inputs);
    }

    private static @Nullable Linear1 matchScaledVar(MathNode node) {
        if (node instanceof VariableNode v && !v.hasDefault()) {
            return new Linear1(v.name(), 1.0, 0.0);
        }
        if (node instanceof UnaryNode(VariableNode v, boolean neg) && neg && !v.hasDefault()) {
            return new Linear1(v.name(), -1.0, 0.0);
        }
        if (node instanceof BinaryNode(LiteralNode(double c), VariableNode v, Operator op)
                && op == Operator.MULTIPLY && !v.hasDefault()) {
            return new Linear1(v.name(), c, 0.0);
        }
        if (node instanceof BinaryNode(VariableNode v, LiteralNode(double c), Operator op)
                && op == Operator.MULTIPLY && !v.hasDefault()) {
            return new Linear1(v.name(), c, 0.0);
        }
        return null;
    }

    private static @Nullable Linear1 matchLinear1(MathNode node) {
        Linear1 direct = matchScaledVar(node);
        if (direct != null) return direct;
        if (node instanceof BinaryNode(MathNode l, LiteralNode(double b), Operator op) && op == Operator.ADD) {
            Linear1 left = matchScaledVar(l);
            if (left != null) return new Linear1(left.varName(), left.scale(), b);
        }
        return null;
    }

    private static @Nullable Linear2 matchLinear2(MathNode node) {
        double offset = 0.0;
        MathNode sumPart = node;
        if (node instanceof BinaryNode(MathNode l, LiteralNode(double b), Operator op) && op == Operator.ADD) {
            offset = b;
            sumPart = l;
        }
        if (sumPart instanceof BinaryNode(MathNode l, MathNode r, Operator op) && op == Operator.ADD) {
            Linear1 lx = matchScaledVar(l);
            Linear1 ly = matchScaledVar(r);
            if (lx != null && ly != null && !lx.varName().equals(ly.varName())) {
                return new Linear2(lx.varName(), lx.scale(), ly.varName(), ly.scale(), offset);
            }
        }
        return null;
    }

    public static DoubleInput resolveInput(
            String name,
            SlotTables slots,
            Map<String, Double> constantVars,
            @Nullable String statePrefix
    ) {
        if (name.startsWith("__papi_")) {
            int slot = Integer.parseInt(name.substring(7));
            return scope -> scope.papiDouble(slot);
        }
        if (name.startsWith("__stat_")) {
            int slot = slots.stats().slotOf(name.substring(7));
            return slot >= 0 ? scope -> scope.statAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__tstat_")) {
            int slot = slots.stats().slotOf(name.substring(8));
            return slot >= 0 ? scope -> scope.targetStatAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__res_")) {
            int slot = slots.resources().slotOf(name.substring(6));
            return slot >= 0 ? scope -> scope.resourceAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__maxres_")) {
            int slot = slots.resources().slotOf(name.substring(9));
            return slot >= 0 ? scope -> scope.maxResourceAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__state_")) {
            String local = name.substring(8);
            String fullKey = statePrefix != null ? statePrefix + local : local;
            return scope -> scope.stateValue(fullKey);
        }
        int builtin = BoundNumber.builtinSlot(name);
        if (builtin >= 0) {
            return scope -> scope.builtin(builtin);
        }
        double fallback = constantVars.getOrDefault(name, 0.0);
        return _ -> fallback;
    }

    private static String inlineDynamicVars(String expr, Map<String, String> dynamicVars, Set<String> active, int depth) {
        if (depth >= 8) return expr;
        Matcher m = IDENT.matcher(expr);
        if (!m.find()) return expr;
        StringBuilder sb = null;
        do {
            String ident = m.group(1);
            String target = dynamicVars.get(ident);
            if (target != null && active.add(ident)) {
                if (sb == null) sb = new StringBuilder(expr.length() + 32);
                String expanded = inlineDynamicVars(target, dynamicVars, active, depth + 1);
                active.remove(ident);
                m.appendReplacement(sb, Matcher.quoteReplacement("(" + expanded + ")"));
            } else if (sb != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        } while (m.find());
        if (sb == null) return expr;
        m.appendTail(sb);
        return sb.toString();
    }

    public static List<String> unresolvedVarNames(String rawOrNormalizedExpr, Map<String, Double> constants) {
        try {
            PapiBinding.SlotCollector tmp = new PapiBinding.SlotCollector();
            String safe = PapiBinding.extractFormulaTokens(rawOrNormalizedExpr, tmp);
            MathNode parsed = MathParser.parseAndFold(safe, true);
            List<String> out = new ArrayList<>();
            for (String v : MathNode.collectVarNames(parsed)) {
                if (!constants.containsKey(v) && !out.contains(v)) out.add(v);
            }
            return out;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }
}

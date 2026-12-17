package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.math.MathParser;
import com.aether.math.MathSimplifier;
import com.aether.math.Operator;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Parses duration/percent/formula expressions, substitutes T0/T1 constants and coalesced variables,
 * binds dynamic variables to typed synthetic {@link MathNode.VariableNode} slots, and runs
 * {@link MathSimplifier#canonicalize} to an algebraic fixed point.
 */
public final class FoldFormulaBinder {

    public static final String VAR_DCONST = "__dc";
    public static final String VAR_ICONST = "__ic";
    public static final String VAR_HOIST = "__hr";
    public static final String VAR_METRIC = "__m";
    public static final String VAR_METRIC_CONDY = "__mc";
    public static final String VAR_STAT = "__st";
    public static final String VAR_TARGET_STAT = "__tst";
    public static final String VAR_RESOURCE = "__rs";
    public static final String VAR_MAX_RESOURCE = "__mrs";
    public static final String VAR_PLAYER_DOUBLE = "__ps";
    public static final String VAR_PLAYER_INT = "__psi";
    public static final String VAR_ENTITY_DOUBLE = "__es";
    public static final String VAR_ENTITY_INT = "__esi";
    public static final String VAR_FRAME = "__fs";
    public static final String VAR_PAPI = "__papi";

    private FoldFormulaBinder() {}

    /**
     * Parses a formula (optionally normalizing time units to ticks/millis and percentages),
     * substitutes {@code t1Constants} and coalesced {@code varExprs}, binds dynamic symbols,
     * and algebraically simplifies via {@link MathSimplifier#canonicalize}.
     */
    public static MathNode bind(
            @Nullable String rawExpr,
            double fallback,
            boolean durationToTicks,
            boolean durationToMillis,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            FoldCompileSupport support
    ) {
        if (rawExpr == null || rawExpr.isBlank()) {
            return new MathNode.LiteralNode(fallback);
        }
        String trimmed = rawExpr.trim();
        List<String> papiTokens = new ArrayList<>(2);
        String normalized = preprocessFormula(trimmed, durationToTicks, durationToMillis, papiTokens);
        MathNode parsed;
        try {
            parsed = MathParser.parseAndFold(normalized, true);
        } catch (RuntimeException ex) {
            return new MathNode.LiteralNode(fallback);
        }
        MathNode substituted = substituteAndBind(parsed, t1Constants, varExprs, papiTokens, support, 0);
        return MathSimplifier.canonicalize(substituted, true);
    }

    public static MathNode bindNumber(
            @Nullable String rawExpr,
            double fallback,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            FoldCompileSupport support
    ) {
        return bind(rawExpr, fallback, false, false, t1Constants, varExprs, support);
    }

    public static MathNode bindDurationTicks(
            @Nullable String rawExpr,
            double fallbackTicks,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            FoldCompileSupport support
    ) {
        return bind(rawExpr, fallbackTicks, true, false, t1Constants, varExprs, support);
    }

    public static MathNode bindDurationMillis(
            @Nullable String rawExpr,
            double fallbackMillis,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            FoldCompileSupport support
    ) {
        return bind(rawExpr, fallbackMillis, false, true, t1Constants, varExprs, support);
    }

    /** Returns {@code true} if {@code node} depends on no per-target variable (safe to hoist via LICM!). */
    public static boolean isTargetInvariant(MathNode node) {
        return isTargetInvariant(node, BuiltinFoldRegistry.sharedDefaults());
    }

    public static boolean isTargetInvariant(MathNode node, FoldRegistry registry) {
        return switch (node) {
            case MathNode.LiteralNode _ -> true;
            case MathNode.VariableNode v -> !isTargetDependentVar(v, registry);
            case MathNode.UnaryNode u -> isTargetInvariant(u.operand(), registry);
            case MathNode.BinaryNode b -> isTargetInvariant(b.left(), registry) && isTargetInvariant(b.right(), registry);
            case MathNode.FunctionNode f -> {
                if (!f.function().isFoldable()) yield false; // Do not hoist rand() across targets!
                for (MathNode a : f.arguments()) {
                    if (!isTargetInvariant(a, registry)) yield false;
                }
                yield true;
            }
            case MathNode.TernaryNode t -> isTargetInvariant(t.condition(), registry)
                    && isTargetInvariant(t.trueExpr(), registry)
                    && isTargetInvariant(t.falseExpr(), registry);
        };
    }

    private static boolean isTargetDependentVar(MathNode.VariableNode v, FoldRegistry registry) {
        String n = v.name();
        if (VAR_TARGET_STAT.equals(n) || VAR_ENTITY_DOUBLE.equals(n) || VAR_ENTITY_INT.equals(n)) {
            return true;
        }
        if (VAR_METRIC.equals(n)) {
            FoldMetric def = registry.metricAtSlot(v.index());
            return def != null && def.targetDependent();
        }
        return false;
    }

    /** Returns {@code true} if {@code node} is non-trivial enough to benefit from LICM hoisting. */
    public static boolean isWorthHoisting(MathNode node) {
        return switch (node) {
            case MathNode.LiteralNode _ -> false;
            case MathNode.VariableNode v -> !VAR_DCONST.equals(v.name()) && !VAR_ICONST.equals(v.name()) && !VAR_HOIST.equals(v.name());
            default -> true;
        };
    }

    public static MathNode combineAdd(MathNode a, MathNode b) {
        return MathSimplifier.canonicalize(new MathNode.BinaryNode(a, b, Operator.ADD), true);
    }

    public static MathNode combineMul(MathNode a, MathNode b) {
        return MathSimplifier.canonicalize(new MathNode.BinaryNode(a, b, Operator.MULTIPLY), true);
    }

    private static MathNode substituteAndBind(
            MathNode node,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            List<String> papiTokens,
            FoldCompileSupport support,
            int depth
    ) {
        if (depth > 16) return node;
        return switch (node) {
            case MathNode.LiteralNode lit -> lit;
            case MathNode.VariableNode v -> resolveVariable(v, t1Constants, varExprs, papiTokens, support, depth);
            case MathNode.UnaryNode u -> new MathNode.UnaryNode(
                    substituteAndBind(u.operand(), t1Constants, varExprs, papiTokens, support, depth), u.isNegation());
            case MathNode.BinaryNode b -> new MathNode.BinaryNode(
                    substituteAndBind(b.left(), t1Constants, varExprs, papiTokens, support, depth),
                    substituteAndBind(b.right(), t1Constants, varExprs, papiTokens, support, depth),
                    b.op());
            case MathNode.FunctionNode f -> {
                List<MathNode> next = new ArrayList<>(f.arguments().size());
                for (MathNode a : f.arguments()) {
                    next.add(substituteAndBind(a, t1Constants, varExprs, papiTokens, support, depth));
                }
                yield new MathNode.FunctionNode(f.function(), next);
            }
            case MathNode.TernaryNode t -> new MathNode.TernaryNode(
                    substituteAndBind(t.condition(), t1Constants, varExprs, papiTokens, support, depth),
                    substituteAndBind(t.trueExpr(), t1Constants, varExprs, papiTokens, support, depth),
                    substituteAndBind(t.falseExpr(), t1Constants, varExprs, papiTokens, support, depth));
        };
    }

    private static MathNode resolveVariable(
            MathNode.VariableNode v,
            Map<String, Double> t1Constants,
            Map<String, MathNode> varExprs,
            List<String> papiTokens,
            FoldCompileSupport support,
            int depth
    ) {
        String raw = v.name();
        if (raw.startsWith("__pp_")) {
            int idx = Integer.parseInt(raw.substring(5));
            String papiRaw = idx >= 0 && idx < papiTokens.size() ? papiTokens.get(idx) : "";
            int pSlot = support.papiSlot(papiRaw);
            return pSlot >= 0 ? new MathNode.VariableNode(VAR_PAPI, pSlot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        // Already bound synthetic slot
        if (raw.startsWith("__")) return v;

        String norm = raw.replace("__dot__", ".").trim().toLowerCase(Locale.ROOT).replace('-', '_');

        // 1. Coalesced local rule variable (Pass 4)
        MathNode varExpr = varExprs.get(norm);
        if (varExpr != null) {
            return substituteAndBind(varExpr, t1Constants, varExprs, papiTokens, support, depth + 1);
        }
        // 2. T0 / T1 profile constant (level, max_level, master_level, discipline_level, prestige, etc.)
        Double c = t1Constants.get(norm);
        if (c != null) {
            return new MathNode.LiteralNode(c);
        }
        // 3. Open registered numeric metric
        int metricId = support.foldRegistry().metricSlot(norm);
        if (metricId >= 0) {
            return new MathNode.VariableNode(VAR_METRIC, metricId, v.defaultVal());
        }
        // 4. Prefixed dynamic lookups: stat.*, target_stat.*, resource.*, max_resource.*, state.*, entity_state.*, frame.*, %papi%
        if (norm.startsWith("stat.")) {
            int slot = support.statSlot(norm.substring(5));
            return slot >= 0 ? new MathNode.VariableNode(VAR_STAT, slot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        if (norm.startsWith("target_stat.") || norm.startsWith("target.stat.")) {
            String key = norm.startsWith("target_stat.") ? norm.substring(12) : norm.substring(12);
            int slot = support.statSlot(key);
            return slot >= 0 ? new MathNode.VariableNode(VAR_TARGET_STAT, slot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        if (norm.startsWith("resource.")) {
            int slot = support.resourceSlot(norm.substring(9));
            return slot >= 0 ? new MathNode.VariableNode(VAR_RESOURCE, slot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        if (norm.startsWith("max_resource.")) {
            int slot = support.resourceSlot(norm.substring(13));
            return slot >= 0 ? new MathNode.VariableNode(VAR_MAX_RESOURCE, slot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        if (norm.startsWith("state.")) {
            String key = norm.substring(6);
            int slot = support.stateSlot(StateDecl.Scope.PLAYER, key);
            if (slot >= 0) {
                boolean isDbl = support.isStateDouble(StateDecl.Scope.PLAYER, key);
                return new MathNode.VariableNode(isDbl ? VAR_PLAYER_DOUBLE : VAR_PLAYER_INT, slot, v.defaultVal());
            }
            int fSlot = support.stateSlot(StateDecl.Scope.FRAME, key);
            if (fSlot >= 0) {
                return new MathNode.VariableNode(VAR_FRAME, fSlot, v.defaultVal());
            }
            return new MathNode.LiteralNode(0.0);
        }
        if (norm.startsWith("target.state.") || norm.startsWith("entity_state.")) {
            String key = norm.startsWith("target.state.") ? norm.substring(13) : norm.substring(13);
            int slot = support.stateSlot(StateDecl.Scope.ENTITY, key);
            if (slot >= 0) {
                boolean isDbl = support.isStateDouble(StateDecl.Scope.ENTITY, key);
                return new MathNode.VariableNode(isDbl ? VAR_ENTITY_DOUBLE : VAR_ENTITY_INT, slot, v.defaultVal());
            }
            return new MathNode.LiteralNode(0.0);
        }
        if (raw.startsWith("%") && raw.endsWith("%") && raw.length() > 2) {
            int pSlot = support.papiSlot(raw);
            return pSlot >= 0 ? new MathNode.VariableNode(VAR_PAPI, pSlot, v.defaultVal()) : new MathNode.LiteralNode(0.0);
        }
        // Fallback: check stat / resource direct names
        int directStat = support.statSlot(norm);
        if (directStat >= 0) return new MathNode.VariableNode(VAR_STAT, directStat, v.defaultVal());
        int directRes = support.resourceSlot(norm);
        if (directRes >= 0) return new MathNode.VariableNode(VAR_RESOURCE, directRes, v.defaultVal());

        return new MathNode.LiteralNode(v.hasDefault() ? v.defaultVal() : 0.0);
    }

    /**
     * Normalizes call sugar (`stat(foo)`), `%placeholder%` tokens, dotted identifiers
     * (`signal.arg0`, `target.count`, `target.state.marks`, `stat.attack`), inline percentages
     * (`25%` -> `(25*0.01)`), and time suffixes (`3s` -> `(3*20)` / `(3*1000)`).
     */
    static String preprocessFormula(String raw, boolean durationToTicks, boolean durationToMillis, List<String> papiTokens) {
        StringBuilder out = new StringBuilder(raw.length() + 24);
        int i = 0;
        int len = raw.length();
        while (i < len) {
            char c = raw.charAt(i);
            // 1. %papi_placeholder% (not numeric percent — starts with % followed by identifier char)
            if (c == '%' && i + 1 < len && (Character.isLetterOrDigit(raw.charAt(i + 1)) || raw.charAt(i + 1) == '_')) {
                int end = raw.indexOf('%', i + 1);
                if (end > i + 1) {
                    int idx = papiTokens.size();
                    papiTokens.add(raw.substring(i, end + 1));
                    out.append("__pp_").append(idx);
                    i = end + 1;
                    continue;
                }
            }
            // 2. Identifiers (including dotted identifiers like signal.arg0, target.state.marks, and call sugar stat(x))
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < len && (Character.isLetterOrDigit(raw.charAt(i)) || raw.charAt(i) == '_')) i++;
                String head = raw.substring(start, i);
                // Check call sugar: stat(foo), target_stat(foo), resource(foo), max_resource(foo), state(foo)
                if (i < len && raw.charAt(i) == '(' && isCallSugarPrefix(head)) {
                    int close = raw.indexOf(')', i + 1);
                    if (close > i + 1) {
                        String arg = raw.substring(i + 1, close).trim().replace('-', '_').replace(".", "__dot__");
                        String prefix = canonicalSugarPrefix(head);
                        out.append(prefix).append("__dot__").append(arg);
                        i = close + 1;
                        continue;
                    }
                }
                out.append(head);
                while (i + 1 < len && raw.charAt(i) == '.' && (Character.isLetter(raw.charAt(i + 1)) || raw.charAt(i + 1) == '_')) {
                    i++; // skip '.'
                    int segStart = i;
                    while (i < len && (Character.isLetterOrDigit(raw.charAt(i)) || raw.charAt(i) == '_')) i++;
                    out.append("__dot__").append(raw, segStart, i);
                }
                continue;
            }
            // 3. Numbers + % / time suffixes
            if ((c >= '0' && c <= '9') || (c == '.' && i + 1 < len && raw.charAt(i + 1) >= '0' && raw.charAt(i + 1) <= '9')) {
                int start = i;
                while (i < len && ((raw.charAt(i) >= '0' && raw.charAt(i) <= '9') || raw.charAt(i) == '.')) i++;
                String num = raw.substring(start, i);
                if (i < len && raw.charAt(i) == '%') {
                    out.append('(').append(num).append("*0.01)");
                    i++;
                } else if ((durationToTicks || durationToMillis) && i < len && Character.isLetter(raw.charAt(i))) {
                    int uStart = i;
                    while (i < len && Character.isLetter(raw.charAt(i))) i++;
                    String unit = raw.substring(uStart, i).toLowerCase(Locale.ROOT);
                    Double multObj = durationToMillis ? UNIT_TO_MILLIS.get(unit) : UNIT_TO_TICKS.get(unit);
                    if (multObj != null) {
                        out.append('(').append(num).append('*').append(multObj).append(')');
                    } else {
                        out.append(num).append(unit);
                    }
                } else {
                    out.append(num);
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static final Map<String, Double> UNIT_TO_TICKS = Map.of(
            "ms", 0.02, "t", 1.0, "tick", 1.0, "ticks", 1.0,
            "s", 20.0, "sec", 20.0, "secs", 20.0, "m", 1200.0, "min", 1200.0, "mins", 1200.0
    );

    private static final Map<String, Double> UNIT_TO_MILLIS = Map.of(
            "ms", 1.0, "t", 50.0, "tick", 50.0, "ticks", 50.0,
            "s", 1000.0, "sec", 1000.0, "secs", 1000.0, "m", 60_000.0, "min", 60_000.0, "mins", 60_000.0
    );

    private static final java.util.Set<String> CALL_SUGAR_PREFIXES = java.util.Set.of(
            "stat", "target_stat", "resource", "max_resource", "state", "entity_state"
    );

    private static boolean isCallSugarPrefix(String ident) {
        return CALL_SUGAR_PREFIXES.contains(ident.toLowerCase(Locale.ROOT));
    }

    private static String canonicalSugarPrefix(String ident) {
        return ident.toLowerCase(Locale.ROOT);
    }
}

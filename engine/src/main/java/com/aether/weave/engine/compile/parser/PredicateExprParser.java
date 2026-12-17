package com.aether.weave.engine.compile.parser;

import com.aether.config.node.ConfigNode;
import com.aether.weave.api.fold.PredicateNode;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldProfilePred;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Parses rule {@code when} expressions into strongly-typed {@link PredicateNode}s via open {@link FoldRegistry}. */
public final class PredicateExprParser {

    private record CompareSplit(String lhs, CompareOp op, String rhs) {}

    private PredicateExprParser() {}

    public static List<PredicateNode> parseAll(@Nullable ConfigNode node) {
        return parseAll(node, BuiltinFoldRegistry.sharedDefaults());
    }

    public static List<PredicateNode> parseAll(@Nullable ConfigNode node, FoldRegistry registry) {
        if (node == null) return List.of();
        List<String> rawList = ConfigNodeReaders.parseWhenStrings(node);
        List<PredicateNode> out = new ArrayList<>(rawList.size());
        for (String raw : rawList) {
            PredicateNode parsed = parseExpr(raw, registry);
            if (parsed != null) out.add(parsed);
        }
        return out;
    }

    public static @Nullable PredicateNode parseExpr(@Nullable String raw) {
        return parseExpr(raw, BuiltinFoldRegistry.sharedDefaults());
    }

    public static @Nullable PredicateNode parseExpr(@Nullable String raw, FoldRegistry registry) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;

        if (s.equalsIgnoreCase("true")) return PredicateNode.ConstBool.TRUE;
        if (s.equalsIgnoreCase("false")) return PredicateNode.ConstBool.FALSE;

        if (s.startsWith("!") && !s.startsWith("!=")) {
            PredicateNode inner = parseExpr(s.substring(1), registry);
            return inner != null ? new PredicateNode.Not(inner) : null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("or(") && s.endsWith(")")) {
            List<PredicateNode> arms = splitTopLevelArgs(s.substring(3, s.length() - 1)).stream()
                    .map(arg -> parseExpr(arg, registry)).filter(Objects::nonNull).toList();
            return arms.isEmpty() ? null : new PredicateNode.Or(arms);
        }
        if (lower.startsWith("and(") && s.endsWith(")")) {
            List<PredicateNode> arms = splitTopLevelArgs(s.substring(4, s.length() - 1)).stream()
                    .map(arg -> parseExpr(arg, registry)).filter(Objects::nonNull).toList();
            return arms.isEmpty() ? null : new PredicateNode.And(arms);
        }
        if (lower.startsWith("chance(") && s.endsWith(")")) {
            return new PredicateNode.Chance(s.substring(7, s.length() - 1).trim());
        }
        if ((lower.startsWith("anchor.exists(") || lower.startsWith("anchor_exists(")) && s.endsWith(")")) {
            int lp = s.indexOf('(');
            return new PredicateNode.AnchorExists(s.substring(lp + 1, s.length() - 1).trim());
        }

        int colonEarly = s.indexOf(':');
        if (colonEarly > 0 && !s.startsWith("%")) {
            String kindEarly = s.substring(0, colonEarly).trim().toLowerCase(Locale.ROOT).replace('-', '_');
            String argEarly = s.substring(colonEarly + 1).trim();
            FoldBitmaskFact bmDef = registry.bitmaskFact(kindEarly);
            if (bmDef != null && bmDef.requiresArg()) {
                return new PredicateNode.BitmaskFact(bmDef.id(), argEarly);
            }
            FoldProfilePred pfDef = registry.profileFlag(kindEarly);
            if (pfDef != null) {
                return new PredicateNode.ProfileFlag(pfDef.id(), argEarly);
            }
        }

        CompareSplit cmp = splitComparison(s);
        if (cmp != null) {
            String lhs = cmp.lhs().trim();
            String rhs = cmp.rhs().trim();
            if (lhs.startsWith("%") && lhs.endsWith("%")) {
                return new PredicateNode.PapiCheck(lhs, cmp.op(), rhs);
            }
            String lhsNorm = lhs.toLowerCase(Locale.ROOT).replace('-', '_');
            FoldProfilePred t1Metric = registry.profileMetric(lhsNorm);
            if (t1Metric != null) {
                Double val = ConfigNodeReaders.tryParseDouble(rhs);
                if (val != null) return new PredicateNode.ProfileCompare(t1Metric.id(), cmp.op(), val);
            }
            if (lhsNorm.startsWith("state.")) {
                return new PredicateNode.StateCompare(StateDecl.Scope.PLAYER, lhsNorm.substring(6), cmp.op(), rhs);
            }
            if (lhsNorm.startsWith("entity_state.") || lhsNorm.startsWith("target.state.")) {
                return new PredicateNode.StateCompare(StateDecl.Scope.ENTITY, lhsNorm.substring(13), cmp.op(), rhs);
            }
            if (lhsNorm.startsWith("frame.")) {
                return new PredicateNode.StateCompare(StateDecl.Scope.FRAME, lhsNorm.substring(6), cmp.op(), rhs);
            }
            return new PredicateNode.MetricCompare(lhsNorm, cmp.op(), rhs);
        }

        int colon = s.indexOf(':');
        if (colon > 0) {
            String kind = s.substring(0, colon).trim().toLowerCase(Locale.ROOT).replace('-', '_');
            String arg = s.substring(colon + 1).trim();
            FoldBitmaskFact bmDef = registry.bitmaskFact(kind);
            if (bmDef != null && bmDef.requiresArg()) return new PredicateNode.BitmaskFact(bmDef.id(), arg);
            FoldProfilePred pfDef = registry.profileFlag(kind);
            if (pfDef != null) return new PredicateNode.ProfileFlag(pfDef.id(), arg);
            FoldEntityCheck ecDef = registry.entityCheck(kind);
            if (ecDef != null) return new PredicateNode.EntityCheck(ecDef.id(), arg);
            return new PredicateNode.CustomCond(kind, arg);
        }

        String norm = lower.replace('-', '_');
        FoldBitmaskFact bmFlag = registry.bitmaskFact(norm);
        if (bmFlag != null && !bmFlag.requiresArg()) return new PredicateNode.BitmaskFact(bmFlag.id(), "");
        FoldEntityCheck ecFlag = registry.entityCheck(norm);
        if (ecFlag != null) return new PredicateNode.EntityCheck(ecFlag.id(), "");
        return new PredicateNode.CustomCond(norm, "");
    }

    private static @Nullable CompareSplit splitComparison(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            if (depth != 0) continue;

            if (c == '=' || c == '!' || c == '>' || c == '<') {
                if (i + 1 < s.length()) {
                    char c2 = s.charAt(i + 1);
                    if (c2 == '=' || c2 == '>') {
                        CompareOp op2 = CompareOp.tryParse(s.substring(i, i + 2));
                        if (op2 != null) return new CompareSplit(s.substring(0, i), op2, s.substring(i + 2));
                    }
                }
                if (c != '!') {
                    CompareOp op1 = CompareOp.tryParse(String.valueOf(c));
                    if (op1 != null) return new CompareSplit(s.substring(0, i), op1, s.substring(i + 1));
                }
            }
        }
        return null;
    }

    private static List<String> splitTopLevelArgs(String inner) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) {
                out.add(inner.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (start < inner.length()) out.add(inner.substring(start).trim());
        return out;
    }
}

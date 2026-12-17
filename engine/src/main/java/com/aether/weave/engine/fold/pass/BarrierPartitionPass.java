package com.aether.weave.engine.fold.pass;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.FoldAction;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.FoldIr.CompiledPred;
import com.aether.weave.engine.fold.FoldOptimizer.PreparedRule;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pass 6a: Barrier-safe segment partitioning and predicate/var/query connected-component clustering
 * using open {@link FoldActionType#collectClusterFeatures} so orthogonal rules emit linearly without
 * exponential DAG blowup while mutually-exclusive PLAYER int-state branches stay grouped for {@code tableswitch}.
 */
public final class BarrierPartitionPass {

    private BarrierPartitionPass() {}

    public static List<List<PreparedRule>> partition(List<PreparedRule> rules) {
        return partition(rules, BuiltinFoldRegistry.sharedDefaults());
    }

    public static List<List<PreparedRule>> partition(List<PreparedRule> rules, FoldRegistry registry) {
        List<List<PreparedRule>> result = new ArrayList<>();
        List<PreparedRule> pureWindow = new ArrayList<>();

        int i = 0;
        while (i < rules.size()) {
            PreparedRule r = rules.get(i);
            if (!r.hasBarrier()) {
                pureWindow.add(r);
                i++;
                continue;
            }
            if (!pureWindow.isEmpty()) {
                splitIntoConnectedClusters(pureWindow, registry, result);
                pureWindow.clear();
            }
            Integer swSlot = singlePlayerIntEqSlot(r);
            if (swSlot != null) {
                List<PreparedRule> swGroup = new ArrayList<>();
                Set<Integer> seenVals = new HashSet<>();
                swGroup.add(r);
                seenVals.add(singlePlayerIntEqValue(r, swSlot));
                int j = i + 1;
                while (j < rules.size()) {
                    PreparedRule next = rules.get(j);
                    Integer nextSlot = singlePlayerIntEqSlot(next);
                    if (nextSlot == null || !nextSlot.equals(swSlot)) break;
                    if (!seenVals.add(singlePlayerIntEqValue(next, swSlot))) break;
                    swGroup.add(next);
                    j++;
                }
                result.add(swGroup);
                i = j;
            } else {
                result.add(List.of(r));
                i++;
            }
        }
        if (!pureWindow.isEmpty()) {
            splitIntoConnectedClusters(pureWindow, registry, result);
        }
        return result;
    }

    private static @Nullable Integer singlePlayerIntEqSlot(PreparedRule r) {
        for (CompiledPred p : r.predicates()) {
            if (p instanceof CompiledPred.StateCmp sc
                    && sc.scope() == StateDecl.Scope.PLAYER
                    && !sc.isDouble()
                    && sc.op() == CompareOp.EQ
                    && sc.rhs() instanceof MathNode.LiteralNode(double v)
                    && Double.isFinite(v) && v == Math.rint(v)) {
                return sc.stateSlot();
            }
        }
        return null;
    }

    private static int singlePlayerIntEqValue(PreparedRule r, int slot) {
        for (CompiledPred p : r.predicates()) {
            if (p instanceof CompiledPred.StateCmp sc
                    && sc.scope() == StateDecl.Scope.PLAYER
                    && !sc.isDouble()
                    && sc.stateSlot() == slot
                    && sc.op() == CompareOp.EQ
                    && sc.rhs() instanceof MathNode.LiteralNode(double v)) {
                return (int) v;
            }
        }
        return 0;
    }

    private static void splitIntoConnectedClusters(
            List<PreparedRule> pureRules, FoldRegistry registry, List<List<PreparedRule>> out
    ) {
        int n = pureRules.size();
        if (n <= 1) {
            out.add(List.copyOf(pureRules));
            return;
        }
        List<Set<String>> features = new ArrayList<>(n);
        for (PreparedRule r : pureRules) {
            Set<String> f = new HashSet<>();
            for (CompiledPred p : r.predicates()) {
                f.add("P:" + predicateFamilyKey(p));
            }
            FoldActionType.ClusterFeatureSink sink = new FoldActionType.ClusterFeatureSink() {
                @Override public void addQuery(String queryKey) { f.add("Q:" + queryKey); }
                @Override public void addFeature(String rawFeature) { f.add(rawFeature); }
                @Override public void addVarHints(@Nullable String expr) { collectVarHints(expr, f); }
            };
            for (MutationNode m : r.mutations()) {
                if (m instanceof MutationNode.VarMutation vm) {
                    f.add("V:" + vm.varName());
                } else if (m instanceof FoldAction fa) {
                    FoldActionType<FoldAction> type = registry.action(fa.actionTypeId());
                    if (type != null) type.collectClusterFeatures(fa, sink);
                }
            }
            if (r.predicates().isEmpty()) {
                f.add("UNCOND");
            }
            features.add(f);
        }

        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        Map<String, Integer> owner = new HashMap<>();
        for (int i = 0; i < n; i++) {
            for (String feat : features.get(i)) {
                Integer prev = owner.putIfAbsent(feat, i);
                if (prev != null) union(parent, prev, i);
            }
        }
        Map<Integer, List<PreparedRule>> grouped = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            grouped.computeIfAbsent(find(parent, i), _ -> new ArrayList<>()).add(pureRules.get(i));
        }
        out.addAll(grouped.values());
    }

    private static String predicateFamilyKey(CompiledPred p) {
        return switch (p) {
            case CompiledPred.BitmaskCheck bm -> "bm#" + bm.wordIndex();
            case CompiledPred.MetricCmp mc -> "m#" + mc.metric().id();
            case CompiledPred.StateCmp sc -> "st#" + sc.scope().ordinal() + ":" + sc.stateSlot();
            case CompiledPred.AnchorCheck ac -> "anc#" + ac.anchorSlot();
            default -> p.key();
        };
    }

    private static void collectVarHints(@Nullable String expr, Set<String> out) {
        if (expr == null) return;
        StringBuilder tok = new StringBuilder();
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_') {
                tok.append(Character.toLowerCase(c));
            } else if (!tok.isEmpty()) {
                out.add("V:" + tok);
                tok.setLength(0);
            }
        }
        if (!tok.isEmpty()) out.add("V:" + tok);
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra != rb) p[rb] = ra;
    }
}

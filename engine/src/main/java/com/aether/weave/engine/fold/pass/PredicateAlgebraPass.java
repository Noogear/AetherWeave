package com.aether.weave.engine.fold.pass;

import com.aether.weave.api.fold.PredicateNode;

import java.util.*;

/**
 * Pass 1: Boolean algebra canonicalization, De Morgan negation push-inward,
 * contradiction pruning, deduplication, and mutually-disjoint OR expansion.
 */
public final class PredicateAlgebraPass {

    private PredicateAlgebraPass() {}

    /**
     * Normalizes a rule's AND-list of predicates into mutually-disjoint conjunction branches so OR rules
     * execute at most ONCE even when multiple OR arms are simultaneously true.
     */
    public static List<List<PredicateNode>> normalizeToDisjointConjunctions(List<PredicateNode> preds) {
        if (preds.isEmpty()) return List.of(List.of());
        List<PredicateNode> flat = new ArrayList<>(preds.size());
        for (PredicateNode p : preds) {
            flattenAnd(pushNotInward(p), flat);
        }
        List<List<PredicateNode>> branches = new ArrayList<>();
        branches.add(new ArrayList<>());

        for (PredicateNode atom : flat) {
            if (atom instanceof PredicateNode.ConstBool(boolean v)) {
                if (!v) return List.of();
                continue;
            }
            if (atom instanceof PredicateNode.Or(List<PredicateNode> arms)) {
                if (arms.isEmpty()) return List.of();
                List<List<PredicateNode>> nextBranches = new ArrayList<>();
                for (List<PredicateNode> base : branches) {
                    List<PredicateNode> prevNegated = new ArrayList<>();
                    for (PredicateNode arm : arms) {
                        List<PredicateNode> expanded = new ArrayList<>(base.size() + prevNegated.size() + 2);
                        expanded.addAll(base);
                        expanded.addAll(prevNegated);
                        flattenAnd(arm, expanded);
                        if (!hasDirectContradiction(expanded)) {
                            nextBranches.add(dedupPreds(expanded));
                        }
                        prevNegated.add(pushNotInward(new PredicateNode.Not(arm)));
                    }
                }
                branches = nextBranches;
                if (branches.isEmpty()) return List.of();
            } else {
                List<List<PredicateNode>> nextBranches = new ArrayList<>(branches.size());
                for (List<PredicateNode> b : branches) {
                    b.add(atom);
                    if (!hasDirectContradiction(b)) {
                        nextBranches.add(dedupPreds(b));
                    }
                }
                branches = nextBranches;
                if (branches.isEmpty()) return List.of();
            }
        }
        return branches;
    }

    public static PredicateNode pushNotInward(PredicateNode node) {
        return switch (node) {
            case PredicateNode.Not(PredicateNode inner) -> negate(inner);
            case PredicateNode.And(List<PredicateNode> ch) -> new PredicateNode.And(ch.stream().map(PredicateAlgebraPass::pushNotInward).toList());
            case PredicateNode.Or(List<PredicateNode> ch) -> new PredicateNode.Or(ch.stream().map(PredicateAlgebraPass::pushNotInward).toList());
            default -> node;
        };
    }

    private static PredicateNode negate(PredicateNode inner) {
        return switch (inner) {
            case PredicateNode.ConstBool(boolean v) -> new PredicateNode.ConstBool(!v);
            case PredicateNode.Not(PredicateNode x) -> pushNotInward(x);
            case PredicateNode.ProfileCompare pc -> new PredicateNode.ProfileCompare(pc.metric(), pc.op().negate(), pc.value());
            case PredicateNode.StateCompare sc -> new PredicateNode.StateCompare(sc.scope(), sc.stateKey(), sc.op().negate(), sc.rhsExpr());
            case PredicateNode.MetricCompare mc -> new PredicateNode.MetricCompare(mc.metricKey(), mc.op().negate(), mc.rhsExpr());
            case PredicateNode.PapiCheck p -> new PredicateNode.PapiCheck(p.placeholder(), p.op().negate(), p.expected());
            case PredicateNode.And(List<PredicateNode> ch) -> new PredicateNode.Or(ch.stream().map(PredicateAlgebraPass::negate).toList());
            case PredicateNode.Or(List<PredicateNode> ch) -> new PredicateNode.And(ch.stream().map(PredicateAlgebraPass::negate).toList());
            default -> new PredicateNode.Not(inner);
        };
    }

    private static void flattenAnd(PredicateNode node, List<PredicateNode> out) {
        if (node instanceof PredicateNode.And(List<PredicateNode> ch)) {
            for (PredicateNode c : ch) flattenAnd(c, out);
        } else {
            out.add(node);
        }
    }

    private static boolean hasDirectContradiction(List<PredicateNode> list) {
        Set<String> pos = new HashSet<>();
        Set<String> neg = new HashSet<>();
        for (PredicateNode p : list) {
            if (p instanceof PredicateNode.ConstBool(boolean v) && !v) return true;
            if (p instanceof PredicateNode.Not(PredicateNode inner)) {
                String k = inner.canonicalKey();
                if (pos.contains(k)) return true;
                neg.add(k);
            } else {
                String k = p.canonicalKey();
                if (neg.contains(k)) return true;
                pos.add(k);
            }
        }
        return false;
    }

    private static List<PredicateNode> dedupPreds(List<PredicateNode> list) {
        Map<String, PredicateNode> uniq = new LinkedHashMap<>(list.size());
        for (PredicateNode p : list) {
            if (p instanceof PredicateNode.Chance) {
                uniq.put(p.canonicalKey() + "#" + uniq.size(), p);
            } else {
                uniq.putIfAbsent(p.canonicalKey(), p);
            }
        }
        return new ArrayList<>(uniq.values());
    }
}

package com.aether.weave.engine.fold.pass;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.engine.fold.FactEnv;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldIr.CompiledPred;
import com.aether.weave.engine.fold.FoldIr.DagNode;
import com.aether.weave.engine.fold.FoldOptimizer.PreparedRule;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pass 6b: Cost-ordered Decision DAG construction with path-sensitive VRP, bitmask refinement,
 * O(1) {@code tableswitch} lowering for PLAYER int states, hash-cons branch collapse, and budget guard.
 */
public final class DecisionDagPass {

    private DecisionDagPass() {}

    public static DagNode build(
            List<PreparedRule> rules,
            FactEnv env,
            FoldCompileSupport support,
            int[] gateSeq,
            int[] budget,
            Telemetry stats
    ) {
        List<PreparedRule> alive = new ArrayList<>(rules.size());
        for (PreparedRule r : rules) {
            List<CompiledPred> rem = new ArrayList<>(r.predicates().size());
            boolean dead = false;
            for (CompiledPred p : r.predicates()) {
                if (p instanceof CompiledPred.BitmaskCheck bm) {
                    if (bm.isTrivialTrue()) continue;
                    Boolean folded = env.tryFold(bm);
                    if (folded != null) {
                        stats.vrpPredicatesEliminated++;
                        if (!folded) { dead = true; break; }
                        continue;
                    }
                    CompiledPred.BitmaskCheck simplified = env.simplifyBitmask(bm);
                    if (simplified.isTrivialTrue()) {
                        stats.vrpPredicatesEliminated++;
                        continue;
                    }
                    rem.add(simplified);
                } else {
                    Boolean folded = env.tryFold(p);
                    if (folded != null) {
                        stats.vrpPredicatesEliminated++;
                        if (!folded) { dead = true; break; }
                        continue;
                    }
                    rem.add(p);
                }
            }
            if (!dead) {
                alive.add(new PreparedRule(r.source(), rem, r.gate(), r.mutations()));
            }
        }

        if (alive.isEmpty()) return DagNode.Noop.INSTANCE;

        boolean anyPred = false;
        for (PreparedRule r : alive) {
            if (!r.predicates().isEmpty()) { anyPred = true; break; }
        }
        if (!anyPred) {
            return MutationLoweringPass.emitLeafBasicBlock(alive, support, gateSeq, stats);
        }

        if (budget[0] <= 0) {
            List<DagNode> seq = new ArrayList<>(alive.size());
            for (PreparedRule r : alive) {
                DagNode wrapped = MutationLoweringPass.emitLeafBasicBlock(List.of(r), support, gateSeq, stats);
                List<CompiledPred> ps = new ArrayList<>(r.predicates());
                ps.sort(Comparator.comparingInt(CompiledPred::cost));
                for (int i = ps.size() - 1; i >= 0; i--) {
                    wrapped = new DagNode.Branch(ps.get(i), wrapped, DagNode.Noop.INSTANCE);
                }
                seq.add(wrapped);
            }
            return seq.size() == 1 ? seq.getFirst() : new DagNode.Seq(seq);
        }

        DagNode maybeSwitch = tryBuildStateIntSwitch(alive, env, support, gateSeq, budget, stats);
        if (maybeSwitch != null) {
            stats.switchesLowered++;
            return maybeSwitch;
        }

        CompiledPred split = chooseBestSplitPredicate(alive);
        if (split == null) {
            return MutationLoweringPass.emitLeafBasicBlock(alive, support, gateSeq, stats);
        }
        budget[0]--;

        if (!split.isDeterministic()) {
            List<PreparedRule> withChance = new ArrayList<>();
            List<PreparedRule> withoutChance = new ArrayList<>();
            for (PreparedRule r : alive) {
                if (r.predicates().contains(split)) {
                    List<CompiledPred> rem = new ArrayList<>(r.predicates());
                    rem.remove(split);
                    withChance.add(new PreparedRule(r.source(), rem, r.gate(), r.mutations()));
                } else {
                    withoutChance.add(r);
                }
            }
            DagNode chanceBranch = new DagNode.Branch(
                    split,
                    build(withChance, env, support, gateSeq, budget, stats),
                    DagNode.Noop.INSTANCE
            );
            if (withoutChance.isEmpty()) return chanceBranch;
            DagNode rest = build(withoutChance, env, support, gateSeq, budget, stats);
            return new DagNode.Seq(List.of(rest, chanceBranch));
        }

        DagNode onTrue = build(alive, env.refine(split, true), support, gateSeq, budget, stats);
        DagNode onFalse = build(alive, env.refine(split, false), support, gateSeq, budget, stats);

        if (onTrue.equals(onFalse)) {
            stats.vrpPredicatesEliminated++;
            return onTrue;
        }
        return new DagNode.Branch(split, onTrue, onFalse);
    }

    private static @Nullable DagNode tryBuildStateIntSwitch(
            List<PreparedRule> alive,
            FactEnv env,
            FoldCompileSupport support,
            int[] gateSeq,
            int[] budget,
            Telemetry stats
    ) {
        Map<Integer, Set<Integer>> slotToValues = new LinkedHashMap<>();
        for (PreparedRule r : alive) {
            for (CompiledPred p : r.predicates()) {
                if (p instanceof CompiledPred.StateCmp sc
                        && sc.scope() == StateDecl.Scope.PLAYER
                        && !sc.isDouble()
                        && sc.op() == CompareOp.EQ
                        && sc.rhs() instanceof MathNode.LiteralNode(double v)
                        && Double.isFinite(v) && v == Math.rint(v)) {
                    slotToValues.computeIfAbsent(sc.stateSlot(), _ -> new LinkedHashSet<>()).add((int) v);
                }
            }
        }
        int bestSlot = -1;
        Set<Integer> bestVals = null;
        for (var e : slotToValues.entrySet()) {
            if (e.getValue().size() >= 2 && (bestVals == null || e.getValue().size() > bestVals.size())) {
                bestSlot = e.getKey();
                bestVals = e.getValue();
            }
        }
        if (bestSlot < 0 || bestVals == null) return null;

        int[] keys = bestVals.stream().mapToInt(Integer::intValue).sorted().toArray();
        budget[0] -= keys.length;
        List<DagNode> branches = new ArrayList<>(keys.length);
        FactEnv defaultEnv = env;
        for (int k : keys) {
            CompiledPred eqPred = new CompiledPred.StateCmp(
                    StateDecl.Scope.PLAYER, bestSlot, false, CompareOp.EQ, new MathNode.LiteralNode(k));
            branches.add(build(alive, env.refine(eqPred, true), support, gateSeq, budget, stats));
            defaultEnv = defaultEnv.refine(eqPred, false);
        }
        DagNode defBranch = build(alive, defaultEnv, support, gateSeq, budget, stats);
        return new DagNode.SwitchInt(StateDecl.Scope.PLAYER, bestSlot, keys, branches, defBranch);
    }

    private static @Nullable CompiledPred chooseBestSplitPredicate(List<PreparedRule> alive) {
        Map<String, CompiledPred> candidates = new LinkedHashMap<>();
        Map<String, Integer> coverage = new HashMap<>();
        for (PreparedRule r : alive) {
            for (CompiledPred p : r.predicates()) {
                candidates.putIfAbsent(p.key(), p);
                coverage.merge(p.key(), 1, Integer::sum);
            }
        }
        CompiledPred best = null;
        int bestCost = Integer.MAX_VALUE;
        int bestCov = -1;
        for (var e : candidates.entrySet()) {
            CompiledPred p = e.getValue();
            int cost = p.cost();
            int cov = coverage.getOrDefault(e.getKey(), 0);
            if (cost < bestCost || (cost == bestCost && cov > bestCov)) {
                best = p;
                bestCost = cost;
                bestCov = cov;
            }
        }
        return best;
    }
}

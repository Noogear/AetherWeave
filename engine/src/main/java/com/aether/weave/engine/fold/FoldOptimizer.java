package com.aether.weave.engine.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.engine.fold.FoldIr.*;
import com.aether.weave.engine.fold.pass.*;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Thin pipeline orchestrator coordinating AetherFold optimization Passes 1–8 via focused pass classes
 * under {@code com.aether.weave.engine.fold.pass}.
 */
public final class FoldOptimizer {

    private static final int MAX_CLUSTER_DAG_NODES = 64;

    private FoldOptimizer() {}

    /** Player T1 profile facts evaluated once during cold compilation (0 hot-path cost). */
    public record ProfileFacts(
            int masterLevel,
            int prestige,
            Map<WeaveKey, Integer> skillLevels,
            Map<WeaveKey, Integer> disciplineLevels,
            Set<String> permissions,
            Set<String> activeTags,
            Set<WeaveKey> unlockedRunes,
            Map<String, Boolean> prefFlags,
            @Nullable String worldName
    ) {
        public ProfileFacts(
                int masterLevel,
                int prestige,
                Map<WeaveKey, Integer> skillLevels,
                Map<WeaveKey, Integer> disciplineLevels,
                Set<String> permissions,
                Set<String> activeTags,
                Set<WeaveKey> unlockedRunes,
                Map<String, Boolean> prefFlags
        ) {
            this(masterLevel, prestige, skillLevels, disciplineLevels, permissions, activeTags, unlockedRunes, prefFlags, null);
        }

        public static final ProfileFacts EMPTY = new ProfileFacts(
                1, 0, Map.of(), Map.of(), Set.of(), Set.of(), Set.of(), Map.of(), null);
    }

    public record StaticPredCheck(boolean alive) {}

    public static final class Telemetry {
        public int deadRulesPruned;
        public int staticPredicatesFolded;
        public int vrpPredicatesEliminated;
        public int bitmaskPredicatesCompressed;
        public int switchesLowered;
        public int spatialQueriesDeduplicated;
        public int staticDamagesFused;
        public boolean dynamicDamageCoalescingEnabled;
        public int deadStoresEliminated;
        public int dagNodeCount;
        public final List<String> diagnostics = new ArrayList<>();
    }

    /** Internal prepared rule surviving Passes 1, 3, and 5. */
    public record PreparedRule(
            RuleInstance source,
            List<CompiledPred> predicates,
            GateSpec gate,
            List<MutationNode> mutations
    ) {
        public boolean hasBarrier() {
            if (gate.hasResourceOrCooldownGate()) return true;
            if (gate.delivery() != null && !"instant".equalsIgnoreCase(gate.delivery().type())) return true;
            for (MutationNode m : mutations) {
                if (m.algebraicLaw().isBarrier()) return true;
            }
            return false;
        }
    }

    /** Compiles all surviving rules on a single trigger slot into an optimized {@link DagNode}. */
    public static DagNode optimizeTrigger(
            List<RuleInstance> rawRules,
            ProfileFacts profile,
            BitmaskRegistry bitmasks,
            FoldCompileSupport support,
            List<String> lockedLoreOut,
            Telemetry stats
    ) {
        if (rawRules.isEmpty()) return DagNode.Noop.INSTANCE;

        List<RuleInstance> ordered = new ArrayList<>(rawRules);
        ordered.sort(Comparator.comparingInt(r -> r.rule().priority()));

        List<PreparedRule> prepared = new ArrayList<>(ordered.size());
        int[] chanceSeq = {0};

        for (RuleInstance ri : ordered) {
            List<List<PredicateNode>> disjointBranches = PredicateAlgebraPass.normalizeToDisjointConjunctions(ri.rule().predicates());
            boolean anyBranchAlive = false;

            for (List<PredicateNode> conj : disjointBranches) {
                List<PredicateNode> dynamicPreds = new ArrayList<>(conj.size());
                boolean dead = false;
                for (PredicateNode p : conj) {
                    Boolean staticVal = PredicateLoweringPass.evalStaticPredicate(p, ri, profile, support.foldRegistry());
                    if (staticVal != null) {
                        stats.staticPredicatesFolded++;
                        if (!staticVal) {
                            dead = true;
                            break;
                        }
                    } else {
                        dynamicPreds.add(p);
                    }
                }
                if (dead) continue;

                List<CompiledPred> compiled = PredicateLoweringPass.lowerPredicates(dynamicPreds, ri, bitmasks, support, chanceSeq, stats);
                if (compiled == null) continue;
                anyBranchAlive = true;
                prepared.add(new PreparedRule(ri, compiled, ri.rule().gate(), ri.rule().mutations()));
            }

            if (!anyBranchAlive) {
                stats.deadRulesPruned++;
                if (ri.rule().lockedPreviewLore() != null) {
                    lockedLoreOut.add(ri.rule().lockedPreviewLore());
                }
            }
        }

        if (prepared.isEmpty()) return DagNode.Noop.INSTANCE;

        List<List<PreparedRule>> segments = BarrierPartitionPass.partition(prepared, support.foldRegistry());
        List<DagNode> seqChildren = new ArrayList<>(segments.size());
        int[] gateSeq = {0};

        for (List<PreparedRule> segment : segments) {
            int[] dagBudget = {MAX_CLUSTER_DAG_NODES};
            DagNode segDag = DecisionDagPass.build(segment, FactEnv.root(bitmasks, support.foldRegistry()), support, gateSeq, dagBudget, stats);
            if (!(segDag instanceof DagNode.Noop)) {
                seqChildren.add(segDag);
            }
        }

        DagNode combined = switch (seqChildren.size()) {
            case 0 -> DagNode.Noop.INSTANCE;
            case 1 -> seqChildren.getFirst();
            default -> new DagNode.Seq(seqChildren);
        };

        if (BlockFusionAndLicmPass.countDamageSites(combined) > 1) {
            combined = BlockFusionAndLicmPass.enableStagedDamageAndFlushes(combined);
            stats.dynamicDamageCoalescingEnabled = true;
        }

        stats.dagNodeCount += countDagNodes(combined);
        return combined;
    }

    static @Nullable Boolean evalStaticPredicate(PredicateNode pred, RuleInstance ri, ProfileFacts profile, com.aether.weave.api.fold.registry.FoldRegistry registry) {
        return PredicateLoweringPass.evalStaticPredicate(pred, ri, profile, registry);
    }

    static int originKind(TargetExpr.Origin origin) {
        return MutationLoweringPass.originKind(origin);
    }

    static int originAnchorSlot(TargetExpr.Origin origin, FoldCompileSupport support) {
        return MutationLoweringPass.originAnchorSlot(origin, support);
    }

    private static int countDagNodes(DagNode node) {
        return switch (node) {
            case DagNode.Noop _ -> 0;
            case DagNode.Block _ -> 1;
            case DagNode.Seq s -> 1 + s.children().stream().mapToInt(FoldOptimizer::countDagNodes).sum();
            case DagNode.Branch br -> 1 + countDagNodes(br.onTrue()) + countDagNodes(br.onFalse());
            case DagNode.SwitchInt sw -> 1 + sw.branches().stream().mapToInt(FoldOptimizer::countDagNodes).sum()
                    + countDagNodes(sw.defaultBranch());
        };
    }
}

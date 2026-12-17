package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldDeliveryType;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldMetric;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Internal lowered IR for AetherFold Passes 1–10:
 * {@link RuleInstance} -> {@link CompiledPred} + {@link LoweredOp} -> Hash-Consed {@link DagNode} -> {@link LiftedProgram}.
 *
 * <p>All action execution is unified through {@link LoweredOp.LoweredAction} + {@link FoldActionType.LoweredActionSpec}
 * rather than closed per-action IR records.
 */
public final class FoldIr {

    public static final int[] EMPTY_INT_INDICES = new int[0];

    private FoldIr() {}

    /** A rule bound to its originating module and player-specific T1 constants. */
    public record RuleInstance(
            WeaveKey moduleId,
            int moduleSlot,
            int activeLevel,
            int maxLevel,
            int disciplineLevel,
            int masterLevel,
            int prestige,
            double overloadMultiplier,
            FoldRule rule,
            Map<String, Double> t1Constants
    ) {}

    /** Lowered runtime predicate ready for Pass 6 Decision DAG construction &amp; Pass 10 bytecode emission. */
    public sealed interface CompiledPred permits
            CompiledPred.BitmaskCheck,
            CompiledPred.StateCmp,
            CompiledPred.AnchorCheck,
            CompiledPred.MetricCmp,
            CompiledPred.DistCmp,
            CompiledPred.EntityPred,
            CompiledPred.ChancePred,
            CompiledPred.PapiCmp,
            CompiledPred.CustomPred {

        int cost();
        String key();
        default boolean isDeterministic() { return true; }

        record BitmaskCheck(int wordIndex, long reqMask, long forbMask) implements CompiledPred {
            @Override public int cost() { return 1; }
            @Override public String key() { return "bm:" + wordIndex + ":" + Long.toHexString(reqMask) + ":" + Long.toHexString(forbMask); }
            public boolean isTrivialTrue() { return reqMask == 0L && forbMask == 0L; }
            public boolean isContradiction() { return (reqMask & forbMask) != 0L; }
        }

        record StateCmp(StateDecl.Scope scope, int stateSlot, boolean isDouble, PredicateNode.CompareOp op, MathNode rhs) implements CompiledPred {
            @Override public int cost() { return scope == StateDecl.Scope.ENTITY ? 8 : 2; }
            @Override public String key() { return "sc:" + scope.ordinal() + ":" + stateSlot + ":" + isDouble + ":" + op + ":" + rhs; }
        }

        record AnchorCheck(int anchorSlot) implements CompiledPred {
            @Override public int cost() { return 2; }
            @Override public String key() { return "anc:" + anchorSlot; }
        }

        record MetricCmp(FoldMetric metric, PredicateNode.CompareOp op, MathNode rhs, int condyReaderIdx) implements CompiledPred {
            public MetricCmp(FoldMetric metric, PredicateNode.CompareOp op, MathNode rhs) {
                this(metric, op, rhs, -1);
            }
            @Override public int cost() { return metric.staticCost(); }
            @Override public String key() { return "mc:" + metric.id() + ":" + op + ":" + rhs; }
        }

        record DistCmp(int originAKind, int originASlot, int originBKind, int originBSlot, PredicateNode.CompareOp op, MathNode rhs) implements CompiledPred {
            @Override public int cost() { return 6; }
            @Override public String key() { return "dc:" + originAKind + ":" + originASlot + ":" + originBKind + ":" + originBSlot + ":" + op + ":" + rhs; }
        }

        record EntityPred(
                FoldEntityCheck check,
                @Nullable Object compiledArg,
                String argKey,
                int condyCheckerIdx,
                int condyArgIdx
        ) implements CompiledPred {
            public EntityPred(FoldEntityCheck check, @Nullable Object compiledArg, String argKey) {
                this(check, compiledArg, argKey, -1, -1);
            }
            @Override public int cost() { return check.staticCost(); }
            @Override public String key() { return "ep:" + check.id() + ":" + argKey; }
        }

        record ChancePred(MathNode prob, int uniqueId) implements CompiledPred {
            @Override public int cost() { return 15; }
            @Override public String key() { return "ch:" + uniqueId + ":" + prob; }
            @Override public boolean isDeterministic() { return false; }
        }

        record PapiCmp(int papiSlot, PredicateNode.CompareOp op, String expected, @Nullable Double numericExpected) implements CompiledPred {
            @Override public int cost() { return 100; }
            @Override public String key() { return "papi:" + papiSlot + ":" + op + ":" + expected; }
        }

        record CustomPred(String condKey, Object compiledCondition) implements CompiledPred {
            @Override public int cost() { return 25; }
            @Override public String key() { return "spi:" + condKey; }
        }
    }

    /** Unified executable operations inside a Decision DAG Basic Block (structural ops + generic {@link LoweredAction}). */
    public sealed interface LoweredOp permits
            LoweredOp.QueryOp,
            LoweredOp.GuardGate,
            LoweredOp.DeliverOp,
            LoweredOp.ForEachTarget,
            LoweredOp.FlushStagedDamageOp,
            LoweredOp.LoweredAction {

        default boolean isBarrier() { return false; }
        default boolean movesPosition() { return false; }

        record QueryOp(
                int bufSlot,
                QueryKind kind,
                String canonicalQueryKey,
                int originAKind,
                int originASlot,
                int originBKind,
                int originBSlot,
                @Nullable MathNode paramA,
                @Nullable MathNode paramB,
                int teamOrdinal,
                boolean excludePassive,
                @Nullable MathNode maxOrBounces,
                int sortOrdinal,
                @Nullable Object customTargeter,
                @Nullable Object selectorPopulator,
                int condyPopulatorIdx
        ) implements LoweredOp {
            public enum QueryKind { SELF, VICTIM, EVENT_BLOCK, ANCHOR_POINT, SPHERE, LINE, CONE, CHAIN, RAYCAST, SELECTOR, CUSTOM }

            public QueryOp(
                    int bufSlot, QueryKind kind, String canonicalQueryKey,
                    int originAKind, int originASlot, int originBKind, int originBSlot,
                    @Nullable MathNode paramA, @Nullable MathNode paramB,
                    int teamOrdinal, boolean excludePassive, @Nullable MathNode maxOrBounces,
                    int sortOrdinal, @Nullable Object customTargeter
            ) {
                this(bufSlot, kind, canonicalQueryKey, originAKind, originASlot, originBKind, originBSlot,
                        paramA, paramB, teamOrdinal, excludePassive, maxOrBounces, sortOrdinal, customTargeter, null, -1);
            }
        }

        record GuardGate(
                int gateId,
                MathNode cooldownMs,
                MathNode maxCharges,
                @Nullable Object gateHandle,
                List<LoweredOp> body
        ) implements LoweredOp {
            @Override public boolean isBarrier() { return true; }
        }

        /** First-class delivery wrapper ({@code projectile} / {@code zone} / {@code beam} / custom) invoking a shared Hidden Class body. */
        record DeliverOp(
                FoldDeliveryType deliveryType,
                @Nullable Object compiledDelivery,
                boolean hasAnchorSpawn,
                List<LoweredOp> body,
                int condyExecutorIdx,
                int condySpecIdx,
                int condyBodyHandlerIdx
        ) implements LoweredOp {
            public DeliverOp(FoldDeliveryType deliveryType, @Nullable Object compiledDelivery, boolean hasAnchorSpawn, List<LoweredOp> body) {
                this(deliveryType, compiledDelivery, hasAnchorSpawn, List.copyOf(body), -1, -1, -1);
            }
            @Override public boolean isBarrier() { return true; }
        }

        /** Target loop with LICM hoisted invariant locals. */
        record ForEachTarget(
                int bufSlot,
                List<HoistedExpr> hoisted,
                List<LoweredOp> body
        ) implements LoweredOp {
            public record HoistedExpr(int localRegIndex, MathNode expr) {}
        }

        record FlushStagedDamageOp() implements LoweredOp {
            public static final FlushStagedDamageOp INSTANCE = new FlushStagedDamageOp();
            @Override public boolean isBarrier() { return true; }
        }

        /** Open, zero-allocation lowered action backed by a registered {@link FoldActionType} and condy SAM handle. */
        record LoweredAction(
                FoldActionType.LoweredActionSpec spec,
                int[] condyHandleIndices,
                int condyExecIdx
        ) implements LoweredOp {
            public LoweredAction(FoldActionType.LoweredActionSpec spec) {
                this(spec, EMPTY_INT_INDICES, -1);
            }

            public FoldActionType<?> type() { return spec.type(); }
            public int bufSlot() { return spec.bufSlot(); }
            public boolean inTargetLoop() { return spec.inTargetLoop(); }
            @Override public boolean isBarrier() { return spec.barrier(); }
            @Override public boolean movesPosition() { return spec.movesPosition(); }
            public MathNode[] dArgs() { return spec.dArgs(); }
            public MathNode[] iArgs() { return spec.iArgs(); }
            public @Nullable String fusionKey() { return spec.fusionKey(); }
            public @Nullable Object metadata() { return spec.metadata(); }
        }
    }

    /** Hash-consed Decision DAG / Cluster control-flow IR emitted to Java 25 Hidden Class bytecode. */
    public sealed interface DagNode permits
            DagNode.Noop,
            DagNode.Seq,
            DagNode.Branch,
            DagNode.SwitchInt,
            DagNode.Block {

        record Noop() implements DagNode {
            public static final Noop INSTANCE = new Noop();
        }

        record Seq(List<DagNode> children) implements DagNode {
            public Seq { children = List.copyOf(children); }
        }

        record Branch(CompiledPred test, DagNode onTrue, DagNode onFalse) implements DagNode {}

        record SwitchInt(
                StateDecl.Scope scope,
                int stateSlot,
                int[] keys,
                List<DagNode> branches,
                DagNode defaultBranch
        ) implements DagNode {
            public SwitchInt {
                keys = keys.clone();
                branches = List.copyOf(branches);
            }
        }

        record Block(List<LoweredOp> ops) implements DagNode {
            public Block { ops = List.copyOf(ops); }
        }
    }

    /** Post-Pass-9 lifted program ready for structural Hidden Class caching &amp; Java 25 bytecode emission. */
    public record LiftedProgram(
            DagNode root,
            String shapeKey,
            double[] dConsts,
            int[] iConsts,
            List<Object> classData,
            int maxTargetBufSlots,
            int maxHoistedRegs
    ) {}
}

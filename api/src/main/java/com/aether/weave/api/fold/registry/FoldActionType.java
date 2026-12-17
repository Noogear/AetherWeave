package com.aether.weave.api.fold.registry;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathNode;
import com.aether.registry.SchemaDescriptor;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldAction;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.TargetExpr;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Open-closed Fold action plugin contract: one self-contained class owns YAML parsing,
 * Studio {@link SchemaDescriptor} / {@link FoldStepSchema.StepSpec}, slot collection,
 * Loom rune patching, cluster feature hints, algebraic fusion, and lowering to a generic
 * {@link LoweredActionSpec} backed by zero-allocation {@link FoldExec.ExecBinding}.
 */
public interface FoldActionType<A extends FoldAction> extends SchemaDescriptor.Described {

    MathNode[] EMPTY_MATH = new MathNode[0];
    Object[] EMPTY_OBJECTS = new Object[0];
    String[] EMPTY_STRINGS = new String[0];

    String id();

    default List<String> aliases() {
        return List.of();
    }

    /** Whether Loom rune extra actions/cues attach to rules containing this action. */
    default boolean isCombatAction() {
        return false;
    }

    /** Optional Studio {@code nativeMutations} schema specification for UI form generation. */
    default @Nullable FoldStepSchema.StepSpec stepSchema() {
        return null;
    }

    @Override
    default SchemaDescriptor schema() {
        FoldStepSchema.StepSpec spec = stepSchema();
        if (spec != null) return spec.schema();
        return SchemaDescriptor.builder(id())
                .aliases(aliases())
                .category("weave_action")
                .owner("aetherweave")
                .build();
    }

    /** Parses a YAML step entry into a typed {@link FoldAction} AST node. */
    @Nullable A parse(
            String invokedKey,
            ConfigNode rawValue,
            @Nullable ConfigNode.MapNode mapNode,
            @Nullable String scalarValue,
            Function<@Nullable ConfigNode, TargetExpr> targetParser
    );

    /** Contributes referenced states, anchors, signals, or hierarchical tags during {@code SlotTables} build. */
    default void collectSlots(A action, SlotCollector collector) {}

    /** Applies Pass 0 Loom rune scalar/element/target patches onto this action. */
    default A patch(A action, LoomPatchContext patch) {
        return action;
    }

    /** Contributes query/variable/fusion cluster edges for Pass 6a connected-component partitioning. */
    default void collectClusterFeatures(A action, ClusterFeatureSink sink) {
        TargetExpr t = action.target();
        if (t != null) sink.addQuery(t.queryKey());
    }

    /**
     * Lowers this action to a generic {@link LoweredActionSpec} (or returns {@code null} if dead-store eliminated).
     */
    @Nullable LoweredActionSpec lower(A action, ActionLowerContext ctx);

    /**
     * Optional Pass 8 algebraic fusion rule called when two consecutive actions in the same non-barrier
     * basic block share an identical non-null {@link LoweredActionSpec#fusionKey()}.
     *
     * @return merged {@link LoweredActionSpec}, or {@code null} if not fusable
     */
    default @Nullable LoweredActionSpec tryFuse(LoweredActionSpec previous, LoweredActionSpec current) {
        return null;
    }

    /** Generic lowered action specification consumed by optimization passes, ConstantLifter, bytecode emitter &amp; interpreter. */
    record LoweredActionSpec(
            FoldActionType<?> type,
            int bufSlot,
            boolean inTargetLoop,
            boolean barrier,
            boolean movesPosition,
            MathNode[] dArgs,
            MathNode[] iArgs,
            Object[] condyHandles,
            String[] condyTags,
            FoldExec.ExecBinding binding,
            @Nullable String fusionKey,
            @Nullable Object metadata
    ) {
        public LoweredActionSpec {
            Objects.requireNonNull(type, "type");
            dArgs = dArgs != null ? dArgs : EMPTY_MATH;
            iArgs = iArgs != null ? iArgs : EMPTY_MATH;
            condyHandles = condyHandles != null ? condyHandles : EMPTY_OBJECTS;
            condyTags = condyTags != null ? condyTags : EMPTY_STRINGS;
            Objects.requireNonNull(binding, "binding");
        }

        public LoweredActionSpec withArgs(MathNode[] nextDArgs, MathNode[] nextIArgs) {
            return new LoweredActionSpec(type, bufSlot, inTargetLoop, barrier, movesPosition,
                    nextDArgs, nextIArgs, condyHandles, condyTags, binding, fusionKey, metadata);
        }

        public LoweredActionSpec withMetadata(@Nullable Object nextMeta) {
            return new LoweredActionSpec(type, bufSlot, inTargetLoop, barrier, movesPosition,
                    dArgs, iArgs, condyHandles, condyTags, binding, fusionKey, nextMeta);
        }
    }

    /** Slot collection sink exposed during {@code SlotTables.build}. */
    interface SlotCollector {
        void addState(StateDecl.Scope scope, String key);
        void addAnchor(String key);
        void addSignal(String key);
        void addTag(String rawTag);
    }

    /** Immutable Loom rune patch parameters exposed during Pass 0 {@code LoomPatchBinder}. */
    interface LoomPatchContext {
        double damageMult();
        double radiusMult();
        double durationMult();
        int chainBonus();
        boolean expandAoe();
        @Nullable String convertDamageType();
        double convertRatio();
        TargetExpr patchTarget(TargetExpr target);
        String scaleExpr(String expr, double mult);
    }

    /** Connected-component feature sink exposed during Pass 6a {@code BarrierPartitionPass}. */
    interface ClusterFeatureSink {
        void addQuery(String queryKey);
        void addFeature(String rawFeature);
        void addVarHints(@Nullable String formulaExpr);
    }

    /** Context exposed during Pass 7a {@code MutationLoweringPass} lowering. */
    interface ActionLowerContext {
        WeaveKey moduleId();
        int moduleSlot();
        Map<String, Double> t1Constants();
        FoldCompileContext compileContext();
        FoldRegistry registry();
        MathNode bindNumber(@Nullable String expr, double fallback);
        MathNode bindDurationTicks(@Nullable String expr, double fallbackTicks);
        MathNode bindDurationMillis(@Nullable String expr, double fallbackMillis);
        int resolveTargetBuf(TargetExpr target);
        void invalidateActiveQueries();
        void markDeadStoreEliminated();
        int originKind(TargetExpr.Origin origin);
        int originAnchorSlot(TargetExpr.Origin origin);
    }
}

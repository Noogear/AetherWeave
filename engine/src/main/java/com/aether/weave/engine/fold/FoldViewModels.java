package com.aether.weave.engine.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.ModifierOp;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Runtime-ready compiled player brain models:
 * <ul>
 *   <li>{@link BoundTrigger}: shared Java 25 Hidden Class + per-player lifted {@code double[]}/{@code int[]} constants;</li>
 *   <li>{@link CompiledModuleView}: statically baked T0/T1 view snapshot + tiny T2/T3 dynamic patches + locked preview hints;</li>
 *   <li>{@link ReactiveAuraEntry}: event-driven apply/revoke stat/attribute aura (0 tick cost);</li>
 *   <li>{@link GatedPulseEntry}: tick pulse automatically paused/unsubscribed when its guards are false.</li>
 * </ul>
 */
public final class FoldViewModels {
    private FoldViewModels() {}

    public record BoundTrigger(
            CompiledTriggerHandler handler,
            double[] dConsts,
            int[] iConsts,
            String shapeKey
    ) {
        public static final BoundTrigger NOOP = new BoundTrigger(
                CompiledTriggerHandler.NOOP,
                CompiledTriggerHandler.EMPTY_DOUBLES,
                CompiledTriggerHandler.EMPTY_INTS,
                "NOOP"
        );

        public void execute(com.aether.weave.api.fold.FoldRuntimeContext ctx) {
            handler.execute(ctx, dConsts, iConsts);
        }
    }

    /** Static T0/T1-baked display snapshot plus minimal T2/T3 dynamic overlay patches (evaluated lazily in UI). */
    public record CompiledModuleView(
            WeaveKey moduleId,
            String staticName,
            String staticIcon,
            boolean staticGlow,
            List<String> staticLore,
            List<String> lockedPreviewLore,
            List<String> staticTags,
            List<DynamicViewPatch> dynamicPatches
    ) {
        public CompiledModuleView {
            staticLore = List.copyOf(staticLore);
            lockedPreviewLore = List.copyOf(lockedPreviewLore);
            staticTags = List.copyOf(staticTags);
            dynamicPatches = List.copyOf(dynamicPatches);
        }

        public static CompiledModuleView fromBase(WeaveKey id, DisplayMeta base) {
            return new CompiledModuleView(
                    id, base.name(), base.icon(), base.glow(),
                    base.effectiveLore(true), List.of(), List.of(), List.of()
            );
        }
    }

    public record DynamicViewPatch(
            List<FoldIr.CompiledPred> guards,
            MutationNode.ViewMutation.Field field,
            String value
    ) {
        public DynamicViewPatch { guards = List.copyOf(guards); }
    }

    /** Static T0/T1-folded passive stat delta applied once at brain compile (0 runtime cost). */
    public record StaticStatDelta(int statSlot, ModifierOp op, double amount) {}

    /** Static T0/T1-folded vanilla attribute delta applied once at brain compile (0 runtime cost). */
    public record StaticAttributeDelta(String attributeKey, ModifierOp op, double amount) {}

    /** Reactive T2/trackable-T3 aura evaluated only on dirty channel flips (0 tick cost). */
    public record ReactiveAuraEntry(
            int auraBitIndex,
            int dirtyChannelMask,
            List<FoldIr.CompiledPred> guards,
            MutationNode.AuraMutation.Kind kind,
            int statSlot,
            String key,
            ModifierOp op,
            double foldedAmount
    ) {
        public static final int CHANNEL_BITMASK = 1;
        public static final int CHANNEL_HP = 1 << 1;
        public static final int CHANNEL_STATE = 1 << 2;
        public static final int CHANNEL_ANCHOR = 1 << 3;
        public static final int CHANNEL_RESOURCE = 1 << 4;

        public ReactiveAuraEntry { guards = List.copyOf(guards); }
    }

    /** Gate-driven periodic pulse: subscribed to {@code OwnerPulseCoordinator} only while activation guards hold. */
    public record GatedPulseEntry(
            int pulseBitIndex,
            long intervalTicks,
            int dirtyChannelMask,
            List<FoldIr.CompiledPred> activationGuards,
            BoundTrigger pulseTrigger
    ) {
        public GatedPulseEntry { activationGuards = List.copyOf(activationGuards); }
    }

    /** Direct per-skill active/toggle/charge binding for Casting Stance, /weave cast, and trigger_skill. */
    public record SkillCastBinding(
            WeaveKey skillId,
            String mode,
            String inputId,
            boolean twoStageReady,
            @Nullable String readyTargetEvent,
            int readyWindowTicks,
            long maxChargeTicks,
            long toggleIntervalTicks,
            String primaryGateKey,
            long primaryCooldownMs,
            int primaryMaxCharges,
            BoundTrigger trigger
    ) {}

    /** Immutable per-player compiled brain swapped atomically on login, upgrade, loom change, or reload. */
    public record CompiledPlayerBrain(
            long snapshotGeneration,
            long buildGeneration,
            @Nullable String worldName,
            int activeTriggerWordCount,
            long[] activeTriggerMask,
            BoundTrigger[] triggerTable,
            BoundTrigger[] signalTable,
            Map<WeaveKey, CompiledModuleView> moduleViews,
            List<StaticStatDelta> staticStats,
            List<StaticAttributeDelta> staticAttributes,
            List<ReactiveAuraEntry> reactiveAuras,
            List<GatedPulseEntry> gatedPulses,
            Map<WeaveKey, Integer> activeLevels,
            Map<WeaveKey, SkillCastBinding> directSkillCasts,
            @Nullable com.aether.weave.engine.loom.LoomGridCompiler.CompiledBoard compiledBoard,
            boolean needsHistoryRewind,
            com.aether.weave.api.fold.FoldCompilationReport report
    ) {
        public @Nullable BoundTrigger triggerAt(int triggerSlot) {
            if (triggerSlot < 0 || triggerSlot >= triggerTable.length) return null;
            return triggerTable[triggerSlot];
        }

        public @Nullable BoundTrigger signalAt(int signalSlot) {
            if (signalSlot < 0 || signalSlot >= signalTable.length) return null;
            return signalTable[signalSlot];
        }

        public boolean hasTriggerSlot(int triggerSlot) {
            return triggerAt(triggerSlot) != null;
        }

        public int activeLevel(WeaveKey skillId) {
            return activeLevels.getOrDefault(skillId, 0);
        }

        public @Nullable SkillCastBinding directSkillCast(WeaveKey skillId) {
            return directSkillCasts.get(skillId);
        }
    }
}

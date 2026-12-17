package com.aether.weave.plugin.player;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.runtime.scheduler.OwnerPulseCoordinator;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.stat.AttributeSyncService;
import com.aether.runtime.stat.StatAggregator;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.StaticAttributeDelta;
import com.aether.weave.engine.fold.FoldViewModels.StaticStatDelta;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Handles per-player pulse scheduling, resource regen, timed stat recomputation, and vanilla attribute sync. */
public final class PlayerStatsAndPulseService {

    @FunctionalInterface
    public interface RebuildCallback {
        void rebuild(Player player, PlayerSession session, WeaveRegistrySnapshot snapshot, boolean showToasts);
    }

    private final AttributeSyncService attributeSync = new AttributeSyncService("aetherweave");
    private final OwnerPulseCoordinator pulseCoordinator;
    private final PlayerLifecycleBus lifecycleBus;
    private final HudCompositor hud;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private volatile @Nullable RebuildCallback rebuildCallback;

    public PlayerStatsAndPulseService(
            AetherScheduler scheduler,
            PlayerLifecycleBus lifecycleBus,
            HudCompositor hud,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.lifecycleBus = lifecycleBus;
        this.hud = hud;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        WeaveRegistrySnapshot initial = snapshotSupplier != null ? snapshotSupplier.get() : null;
        long period = initial != null ? initial.runtimeRules().pulsePeriodTicks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.pulsePeriodTicks();
        this.pulseCoordinator = new OwnerPulseCoordinator(scheduler, period);
    }

    public void bindRebuildCallback(RebuildCallback callback) {
        this.rebuildCallback = callback;
    }

    public void setPeriodTicks(long ticks) { pulseCoordinator.setPeriodTicks(ticks); }
    public void stopPulse(UUID playerId) { pulseCoordinator.stop(playerId); }
    public void clearPlayerAttributes(Player player) { attributeSync.clearPlayer(player); }
    public void clearAttributeCache() { attributeSync.clearAttributeCache(); }

    public void recomputeStatsAndAttributes(Player player, PlayerSession session, WeaveRegistrySnapshot snapshot) {
        CompiledPlayerBrain brain = session.compiled();
        List<StatAggregator.StatModifier> mods = new ArrayList<>();
        if (brain != null) {
            int i = 0;
            for (StaticStatDelta d : brain.staticStats()) {
                if (d.statSlot() >= 0) {
                    mods.add(new StatAggregator.StatModifier(
                            "static:" + (i++), d.statSlot(), toStatOp(d.op()), d.amount(),
                            1, 1, StatAggregator.StackingPolicy.REFRESH, 0L
                    ));
                }
            }
            lifecycleBus.collectDynamicStats(session, brain, mods);
        }
        session.state().statAggregator().setPassiveModifiers(mods);
        double[] nextStats = computeStats(session, snapshot, session.currentTick());
        session.setStatValues(nextStats);
        session.refreshResourceMax(snapshot);
        syncAttributes(player, attributeSync.nextGeneration(player.getUniqueId()), snapshot, brain, session, nextStats);
    }

    public void refreshPulseDemand(Player player, PlayerSession session) {
        WeaveRegistrySnapshot snapshot = snapshotSupplier.get();
        if (snapshot == null) return;
        CompiledPlayerBrain brain = session.compiled();
        boolean needsPulse = (brain != null && brain.needsHistoryRewind())
                || session.activePulseBits() != 0L
                || lifecycleBus.anyExtraPulseDemand(player.getUniqueId())
                || session.tags().hasTimedTags()
                || session.state().statAggregator().hasTimedModifiers()
                || session.state().stateStore().hasTimedEntries()
                || session.advSyncPending()
                || !snapshot.resources().isEmpty()
                || hud.isIdleActionBarEnabled()
                || hud.hasActiveOverlays(player.getUniqueId());
        pulseCoordinator.updateDemand(player, needsPulse, p -> onPulseTick(p, session));
    }

    private void onPulseTick(Player player, PlayerSession session) {
        long tick = session.advanceTick(pulseCoordinator.periodTicks());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null) return;
        long startNs = System.nanoTime();
        long budgetNs = snap.settings().pulseTickBudgetMicros() * 1000L;

        if (session.state().purgeExpiredTempSkills(System.currentTimeMillis())) {
            RebuildCallback cb = this.rebuildCallback;
            if (cb != null) cb.rebuild(player, session, snap, false);
            return;
        }
        session.tags().purgeExpired(tick);
        session.state().stateStore().purgeExpired(tick);
        session.purgeExpiredEntityStates(tick);
        if (session.state().statAggregator().purgeExpired(tick)) {
            double[] nextStats = computeStats(session, snap, tick);
            session.setStatValues(nextStats);
            session.refreshResourceMax(snap);
            syncAttributes(player, attributeSync.nextGeneration(player.getUniqueId()), snap, session.compiled(), session, nextStats);
        }
        regenerateResources(session, snap, tick, System.currentTimeMillis(), startNs, budgetNs);
        if (System.nanoTime() - startNs <= budgetNs) {
            lifecycleBus.firePulse(player, session);
        }
        if (session.advSyncPending() && (tick - session.lastAdvSyncTick()) >= snap.runtimeRules().advSyncDebounceTicks()
                && System.nanoTime() - startNs <= budgetNs) {
            session.setAdvSyncPending(false);
            session.setLastAdvSyncTick(tick);
            advTracker.syncPlayer(player, false);
        }
        hud.tickPlayer(player, snap, session, messagesSupplier.get());
    }

    public static boolean regenerateResources(
            PlayerSession session,
            WeaveRegistrySnapshot snap,
            long tick, long nowMs, long startNs, long budgetNs
    ) {
        ResourceDefinition[] resArr = snap.resourcesBySlot();
        double[] resVals = session.resourceValues();
        if (resVals.length != resArr.length) {
            session.loadResourcesFromState(snap);
            resVals = session.resourceValues();
        }
        int masterLv = session.state().masterLevel();
        double[] stats = session.statValues();
        boolean resChanged = false;
        for (int i = 0; i < resArr.length; i++) {
            ResourceDefinition r = resArr[i];
            if (r == null || tick % r.regenIntervalTicks() != 0L) continue;
            if (session.isResourceRegenPaused(i, nowMs)) continue;
            double max = session.resourceMax(i, snap);
            double regen = snap.evalResourceRegen(i, masterLv, stats);
            double cur = resVals[i];
            if (cur < max) {
                resVals[i] = Math.min(max, cur + regen);
                resChanged = true;
            }
            if (budgetNs > 0L && System.nanoTime() - startNs > budgetNs) break;
        }
        if (resChanged) session.refreshResourceSnapshot();
        return resChanged;
    }

    public void applyTimedStat(Player player, PlayerSession session, String sourceId, int statSlot, StatOperation operation, double amount, long durationTicks) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || statSlot < 0 || durationTicks <= 0L) return;
        StatOperation op = operation != null ? operation : StatOperation.ADD_FLAT;
        long tick = session.currentTick();
        session.state().statAggregator().applyTimed(new StatAggregator.StatModifier(
                sourceId, statSlot, op, amount, 1, 1, StatAggregator.StackingPolicy.REFRESH, tick + durationTicks
        ), tick);
        double[] nextStats = computeStats(session, snap, tick);
        session.setStatValues(nextStats);
        session.refreshResourceMax(snap);
        if (player.isOnline()) {
            syncAttributes(player, attributeSync.nextGeneration(player.getUniqueId()), snap, session.compiled(), session, nextStats);
        }
    }

    private static double[] computeStats(PlayerSession session, WeaveRegistrySnapshot snap, long tick) {
        var slots = snap.slots();
        return session.state().statAggregator().compute(slots.statBaseValues(), slots.statMinValues(), slots.statMaxValues(), tick);
    }

    private void syncAttributes(
            Player player, long generation, WeaveRegistrySnapshot snapshot,
            @Nullable CompiledPlayerBrain brain, PlayerSession session, double[] statValues
    ) {
        attributeSync.sync(player, generation, out -> {
            if (brain != null) {
                int idx = 0;
                for (StaticAttributeDelta delta : brain.staticAttributes()) {
                    out.add("fold_attr_" + (idx++), delta.attributeKey(), toBukkitAttrOp(delta.op()), delta.amount());
                }
                List<StaticAttributeDelta> dynamicAttrs = new ArrayList<>();
                lifecycleBus.collectDynamicAttributes(session, brain, dynamicAttrs);
                for (StaticAttributeDelta delta : dynamicAttrs) {
                    out.add("fold_aura_" + (idx++), delta.attributeKey(), toBukkitAttrOp(delta.op()), delta.amount());
                }
            }
            IndexTable statTable = snapshot.slots().stats();
            for (int i = 0; i < statTable.size() && i < statValues.length; i++) {
                StatDefinition def = snapshot.stats().get(statTable.keyAt(i));
                if (def == null || def.vanillaAttribute() == null || def.vanillaAttribute().isBlank()) continue;
                out.add("stat_" + def.id(), def.vanillaAttribute(), def.attributeOperation(), statValues[i] - def.baseValue());
            }
        });
    }

    public static StatOperation toStatOp(ModifierOp op) {
        return op == ModifierOp.MUL ? StatOperation.MULTIPLY_FINAL : StatOperation.ADD_FLAT;
    }

    private static AttributeModifier.Operation toBukkitAttrOp(ModifierOp op) {
        return op == ModifierOp.MUL ? AttributeModifier.Operation.MULTIPLY_SCALAR_1 : AttributeModifier.Operation.ADD_NUMBER;
    }

    public void closePulse() { pulseCoordinator.close(); }
    public void closeAttributes() { attributeSync.close(); }
}

package com.aether.weave.plugin.player;

import com.aether.registry.RegistrationHandle;
import com.aether.runtime.stat.StatAggregator;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.StaticAttributeDelta;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Typed pub/sub lifecycle bus for player events, completely eliminating cyclic setter hooks
 * between {@code player}, {@code fold}, {@code trigger}, {@code sandbox}, and {@code ui} components.
 */
public final class PlayerLifecycleBus {

    @FunctionalInterface
    public interface BrainRevokeListener {
        void onRevoke(Player player, PlayerSession session, CompiledPlayerBrain prevBrain);
    }

    @FunctionalInterface
    public interface BrainMountedListener {
        void onMounted(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, CompiledPlayerBrain nextBrain);
    }

    @FunctionalInterface
    public interface ToggleCleanupListener {
        void onStopUnequipped(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, @Nullable CompiledPlayerBrain nextBrain);
    }

    @FunctionalInterface
    public interface DynamicStatContributor {
        void collectStats(PlayerSession session, CompiledPlayerBrain brain, List<StatAggregator.StatModifier> out);
    }

    @FunctionalInterface
    public interface DynamicAttributeContributor {
        void collectAttributes(PlayerSession session, CompiledPlayerBrain brain, List<StaticAttributeDelta> out);
    }

    private final List<BrainRevokeListener> brainRevokeListeners = new CopyOnWriteArrayList<>();
    private final List<BrainMountedListener> brainMountedListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<@Nullable CompiledPlayerBrain, @Nullable CompiledPlayerBrain>> demandListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<Player, PlayerSession>> pulseListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<Player, String>> lifecycleListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Player>> unloadListeners = new CopyOnWriteArrayList<>();
    private final List<ToggleCleanupListener> toggleCleanupListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<UUID>> uiRefreshListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<UUID>> uiForgetListeners = new CopyOnWriteArrayList<>();
    private final List<DynamicStatContributor> statContributors = new CopyOnWriteArrayList<>();
    private final List<DynamicAttributeContributor> attrContributors = new CopyOnWriteArrayList<>();
    private final List<Predicate<UUID>> pulseDemandProbes = new CopyOnWriteArrayList<>();
    private volatile @Nullable TriggerSink skillXpGainSink;

    public RegistrationHandle onBrainRevoke(BrainRevokeListener l) {
        brainRevokeListeners.add(l);
        return () -> brainRevokeListeners.remove(l);
    }

    public RegistrationHandle onBrainMounted(BrainMountedListener l) {
        brainMountedListeners.add(l);
        return () -> brainMountedListeners.remove(l);
    }

    public RegistrationHandle onBrainDemandChanged(BiConsumer<@Nullable CompiledPlayerBrain, @Nullable CompiledPlayerBrain> l) {
        demandListeners.add(l);
        return () -> demandListeners.remove(l);
    }

    public RegistrationHandle onPulse(BiConsumer<Player, PlayerSession> l) {
        pulseListeners.add(l);
        return () -> pulseListeners.remove(l);
    }

    public RegistrationHandle onLifecycle(BiConsumer<Player, String> l) {
        lifecycleListeners.add(l);
        return () -> lifecycleListeners.remove(l);
    }

    public RegistrationHandle onUnload(Consumer<Player> l) {
        unloadListeners.add(l);
        return () -> unloadListeners.remove(l);
    }

    public RegistrationHandle onToggleCleanup(ToggleCleanupListener l) {
        toggleCleanupListeners.add(l);
        return () -> toggleCleanupListeners.remove(l);
    }

    public RegistrationHandle onUiRefresh(Consumer<UUID> l) {
        uiRefreshListeners.add(l);
        return () -> uiRefreshListeners.remove(l);
    }

    public RegistrationHandle onUiForget(Consumer<UUID> l) {
        uiForgetListeners.add(l);
        return () -> uiForgetListeners.remove(l);
    }

    public RegistrationHandle registerDynamicStats(DynamicStatContributor c) {
        statContributors.add(c);
        return () -> statContributors.remove(c);
    }

    public RegistrationHandle registerDynamicAttributes(DynamicAttributeContributor c) {
        attrContributors.add(c);
        return () -> attrContributors.remove(c);
    }

    public RegistrationHandle registerPulseDemandProbe(Predicate<UUID> probe) {
        pulseDemandProbes.add(probe);
        return () -> pulseDemandProbes.remove(probe);
    }

    public RegistrationHandle bindSkillXpGainSink(TriggerSink sink) {
        this.skillXpGainSink = sink;
        return () -> { if (this.skillXpGainSink == sink) this.skillXpGainSink = null; };
    }

    public @Nullable TriggerSink skillXpGainSink() { return skillXpGainSink; }

    public void fireBrainRevoke(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain) {
        if (prevBrain == null) return;
        for (var l : brainRevokeListeners) l.onRevoke(player, session, prevBrain);
    }

    public void fireBrainMounted(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, CompiledPlayerBrain nextBrain) {
        for (var l : demandListeners) l.accept(prevBrain, nextBrain);
        for (var l : brainMountedListeners) l.onMounted(player, session, prevBrain, nextBrain);
    }

    public void fireBrainUnmounted(@Nullable CompiledPlayerBrain prevBrain) {
        if (prevBrain == null) return;
        for (var l : demandListeners) l.accept(prevBrain, null);
    }

    public void firePulse(Player player, PlayerSession session) {
        for (var l : pulseListeners) l.accept(player, session);
    }

    public void fireLifecycle(@Nullable Player player, String phase) {
        if (player == null || !player.isOnline()) return;
        for (var l : lifecycleListeners) l.accept(player, phase);
    }

    public void fireUnload(Player player) {
        for (var l : unloadListeners) {
            try { l.accept(player); } catch (Throwable ignored) {}
        }
    }

    public void fireToggleCleanup(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, @Nullable CompiledPlayerBrain nextBrain) {
        for (var l : toggleCleanupListeners) l.onStopUnequipped(player, session, prevBrain, nextBrain);
    }

    public void fireUiRefresh(UUID playerId) {
        for (var l : uiRefreshListeners) l.accept(playerId);
    }

    public void fireUiForget(UUID playerId) {
        for (var l : uiForgetListeners) l.accept(playerId);
    }

    public void collectDynamicStats(PlayerSession session, CompiledPlayerBrain brain, List<StatAggregator.StatModifier> out) {
        for (var c : statContributors) c.collectStats(session, brain, out);
    }

    public void collectDynamicAttributes(PlayerSession session, CompiledPlayerBrain brain, List<StaticAttributeDelta> out) {
        for (var c : attrContributors) c.collectAttributes(session, brain, out);
    }

    public boolean anyExtraPulseDemand(UUID playerId) {
        for (var p : pulseDemandProbes) {
            if (p.test(playerId)) return true;
        }
        return false;
    }
}

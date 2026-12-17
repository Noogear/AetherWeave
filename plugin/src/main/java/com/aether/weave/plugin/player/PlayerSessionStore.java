package com.aether.weave.plugin.player;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.PlayerSessionFence;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Owns online {@link PlayerSession} lifecycle, claim fencing, brain rebuild orchestration,
 * and dirty profile marking; collaborates cleanly through {@link PlayerLifecycleBus}.
 */
public final class PlayerSessionStore implements Listener, AutoCloseable {

    private final WeaveStorage storage;
    private final AetherScheduler scheduler;
    private final HudCompositor hud;
    private final WeaveProjectionProvider advTracker;
    private final PlayerLifecycleBus lifecycleBus;
    private final PlayerStatsAndPulseService pulseAndStats;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final Logger logger;

    private final PlayerSessionFence claimFence = new PlayerSessionFence();
    private final ConcurrentHashMap<UUID, PlayerSession> sessions = new ConcurrentHashMap<>();
    private final PlayerDirtyFlusher dirtyFlusher;
    private final AtomicLong buildGen = new AtomicLong(0L);
    private volatile @Nullable Supplier<FoldCompileSupport> compileSupportSupplier;
    private volatile @Nullable java.util.function.Consumer<Player> advScanConsumer;

    public PlayerSessionStore(
            WeaveStorage storage,
            AetherScheduler scheduler,
            HudCompositor hud,
            WeaveProjectionProvider advTracker,
            PlayerLifecycleBus lifecycleBus,
            PlayerStatsAndPulseService pulseAndStats,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier,
            Logger logger
    ) {
        this.storage = storage;
        this.scheduler = scheduler;
        this.hud = hud;
        this.advTracker = advTracker;
        this.lifecycleBus = lifecycleBus;
        this.pulseAndStats = pulseAndStats;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        this.logger = logger;
        this.dirtyFlusher = new PlayerDirtyFlusher(storage, scheduler, claimFence, sessions, snapshotSupplier, logger);
    }

    public void bindCompileSupport(Supplier<FoldCompileSupport> supplier) {
        this.compileSupportSupplier = supplier;
    }

    public void bindAdvancementScanner(java.util.function.Consumer<Player> scanner) {
        this.advScanConsumer = scanner;
    }

    public @Nullable PlayerSession session(UUID playerId) { return sessions.get(playerId); }

    public Optional<PlayerWeaveView> profileView(UUID playerId) {
        PlayerSession s = sessions.get(playerId);
        return s != null ? Optional.of(s.viewSnapshot()) : Optional.empty();
    }

    public void markDirty(UUID playerId, int dirtyMask) {
        if (dirtyMask != 0) storage.markDirty(playerId, dirtyMask);
    }

    public void markDirtyAndRefresh(UUID playerId, int dirtyMask) {
        if (dirtyMask != 0) storage.markDirty(playerId, dirtyMask);
        PlayerSession s = sessions.get(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s != null && snap != null) s.refreshViewSnapshot(snap);
        lifecycleBus.fireUiRefresh(playerId);
    }

    public void syncAdvancements(Player player, boolean showToasts) {
        if (sessions.get(player.getUniqueId()) != null && player.isOnline()) {
            advTracker.syncPlayer(player, showToasts);
        }
    }

    public CompletableFuture<Integer> flushDirtyBatchAsync(int maxBatch) {
        return dirtyFlusher.flushDirtyBatchAsync(maxBatch);
    }

    public void loadOnlinePlayer(Player player) {
        UUID pid = player.getUniqueId();
        PlayerSessionFence.Claim claim = claimFence.claim(pid);
        claim.waitBeforeLoad()
                .thenCompose(_ -> storage.loadAsync(pid, claim.epoch()))
                .whenComplete((state, err) -> {
                    if (err != null) {
                        claimFence.invalidate(pid, claim.epoch());
                        logger.error("Failed loading AetherWeave profile for {}", pid, err);
                        return;
                    }
                    if (!claimFence.isCurrent(pid, claim.epoch())) return;
                    scheduler.runForEntity(player, () -> {
                        if (!player.isOnline() || !claimFence.isCurrent(pid, claim.epoch())) {
                            claimFence.invalidate(pid, claim.epoch());
                            return;
                        }
                        WeaveRegistrySnapshot snap = snapshotSupplier.get();
                        boolean isNewPlayer = state.version() == 0L && state.disciplines().isEmpty() && state.skills().isEmpty();
                        if (isNewPlayer && state.globalPoints() == 0) {
                            state.setGlobalPoints(2);
                            storage.markDirty(pid, ProfileState.DIRTY_PLAYER);
                        }
                        var autoAugs = LearningTransactionEngine.syncAutoUnlockedRunes(snap, state);
                        var autoConduits = LearningTransactionEngine.syncAutoUnlockedConduits(snap, state);
                        if (!autoAugs.isEmpty() || !autoConduits.isEmpty()) storage.markDirty(pid, ProfileState.DIRTY_AUGMENTS);
                        PlayerSession session = new PlayerSession(state, new EntityTagContainer(snap.slots().tags()));
                        session.loadResourcesFromState(snap);
                        sessions.put(pid, session);
                        rebuildPlayer(player, session, snap, false);
                        var scan = this.advScanConsumer;
                        if (scan != null) scan.accept(player);
                        if (isNewPlayer) {
                            scheduler.runForEntityLater(player, () -> {
                                if (player.isOnline()) messagesSupplier.get().send(player, "cmd.welcome-hint");
                            }, null, 40L);
                        }
                    }, () -> claimFence.invalidate(pid, claim.epoch()));
                });
    }

    public void unloadPlayer(Player player) {
        UUID pid = player.getUniqueId();
        pulseAndStats.stopPulse(pid);
        lifecycleBus.fireUnload(player);
        hud.clearPlayer(player);
        pulseAndStats.clearPlayerAttributes(player);
        advTracker.forgetPlayer(pid);
        lifecycleBus.fireUiForget(pid);
        PlayerSession session = sessions.remove(pid);
        if (session == null) {
            claimFence.invalidate(pid);
            return;
        }
        CompiledPlayerBrain prevCompiled = session.swapCompiled(null);
        lifecycleBus.fireBrainRevoke(player, session, prevCompiled);
        lifecycleBus.fireBrainUnmounted(prevCompiled);
        session.syncResourcesToState(snapshotSupplier.get());
        session.state().purgeSessionTempSkills();
        int mask = storage.removeDirtyMask(pid) | ProfileState.DIRTY_PLAYER;
        WeaveStorage.FlushSnapshot snap = storage.captureSnapshot(session.state(), mask, session.currentTick());
        CompletableFuture<Void> save = storage.writeSnapshotsAsync(List.of(snap))
                .thenAccept(ok -> { if (Boolean.TRUE.equals(ok)) storage.acknowledgeCommitted(session.state(), snap); });
        claimFence.release(pid, session.state().sessionEpoch(), save);
    }

    public void rebuildAllOnline(WeaveRegistrySnapshot snapshot) {
        pulseAndStats.setPeriodTicks(snapshot.runtimeRules().pulsePeriodTicks());
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerSession session = sessions.get(player.getUniqueId());
            if (session == null) continue;
            scheduler.runForEntity(player, () -> {
                if (!player.isOnline()) return;
                session.syncResourcesToState(snapshotSupplier.get());
                session.tags().reindex(snapshot.slots().tags());
                session.loadResourcesFromState(snapshot);
                rebuildPlayer(player, session, snapshot, false);
                lifecycleBus.fireUiRefresh(player.getUniqueId());
            }, null);
        }
    }

    public void rebuildPlayer(Player player, PlayerSession session, WeaveRegistrySnapshot snapshot, boolean showAdvToasts) {
        PlayerWeaveView view = session.refreshViewSnapshot(snapshot);
        CompiledPlayerBrain prevCompiled = session.compiled();
        lifecycleBus.fireBrainRevoke(player, session, prevCompiled);
        Supplier<FoldCompileSupport> sup = this.compileSupportSupplier;
        FoldCompileSupport support = sup != null ? sup.get() : null;
        CompiledPlayerBrain compiled = AetherFoldCompiler.compilePlayer(
                snapshot, view, player.getWorld().getName(), buildGen.incrementAndGet(),
                support != null ? support : FoldCompileSupport.HEADLESS);
        session.setCompiled(compiled);
        lifecycleBus.fireBrainMounted(player, session, prevCompiled, compiled);
        pulseAndStats.recomputeStatsAndAttributes(player, session, snapshot);
        advTracker.syncPlayer(player, showAdvToasts);
        session.setAdvSyncPending(false);
        session.setLastAdvSyncTick(session.currentTick());
        pulseAndStats.refreshPulseDemand(player, session);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        loadOnlinePlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        unloadPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        PlayerSession session = sessions.get(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session != null && snap != null) {
            scheduler.runForEntityLater(player, () -> {
                if (player.isOnline()) {
                    rebuildPlayer(player, session, snap, false);
                    lifecycleBus.fireLifecycle(player, "respawn");
                }
            }, null, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        PlayerSession session = sessions.get(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session != null && snap != null) {
            rebuildPlayer(player, session, snap, false);
            lifecycleBus.fireLifecycle(player, "world_change");
        }
    }

    @Override
    public void close() {
        pulseAndStats.closePulse();
        dirtyFlusher.flushAllShutdown();
        sessions.clear();
        pulseAndStats.closeAttributes();
    }
}

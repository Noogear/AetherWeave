package com.aether.weave.plugin.player;

import com.aether.runtime.PlayerSessionFence;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.storage.WeaveStorage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Folia-safe batched auto-save and synchronous shutdown flusher for online player profiles. */
public final class PlayerDirtyFlusher {

    private final WeaveStorage storage;
    private final AetherScheduler scheduler;
    private final PlayerSessionFence claimFence;
    private final ConcurrentHashMap<UUID, PlayerSession> sessions;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Logger logger;

    public PlayerDirtyFlusher(
            WeaveStorage storage,
            AetherScheduler scheduler,
            PlayerSessionFence claimFence,
            ConcurrentHashMap<UUID, PlayerSession> sessions,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Logger logger
    ) {
        this.storage = storage;
        this.scheduler = scheduler;
        this.claimFence = claimFence;
        this.sessions = sessions;
        this.snapshotSupplier = snapshotSupplier;
        this.logger = logger;
    }

    public CompletableFuture<Integer> flushDirtyBatchAsync(int maxBatch) {
        Map<UUID, Integer> drained = storage.drainDirty(maxBatch);
        if (drained.isEmpty()) return CompletableFuture.completedFuture(0);
        List<CompletableFuture<WeaveStorage.FlushSnapshot>> captures = new ArrayList<>(drained.size());
        Map<UUID, Integer> requeue = new ConcurrentHashMap<>();
        for (var entry : drained.entrySet()) {
            UUID pid = entry.getKey();
            int mask = entry.getValue();
            PlayerSession session = sessions.get(pid);
            Player player = Bukkit.getPlayer(pid);
            if (session == null || player == null || !player.isOnline()) continue;
            CompletableFuture<WeaveStorage.FlushSnapshot> cf = new CompletableFuture<>();
            scheduler.runHereOrForEntity(player, () -> {
                PlayerSession live = sessions.get(pid);
                if (live != session) {
                    cf.complete(null);
                    return;
                }
                try {
                    live.syncResourcesToState(snapshotSupplier.get());
                    cf.complete(storage.captureSnapshot(live.state(), mask, live.currentTick()));
                } catch (Throwable ex) {
                    logger.error("Failed capturing profile snapshot for {}", pid, ex);
                    requeue.merge(pid, mask, (a, b) -> a | b);
                    cf.complete(null);
                }
            }, () -> cf.complete(null));
            captures.add(cf.orTimeout(5, TimeUnit.SECONDS).exceptionally(_ -> {
                requeue.merge(pid, mask, (a, b) -> a | b);
                return null;
            }));
        }
        if (captures.isEmpty()) {
            if (!requeue.isEmpty()) storage.requeueDirty(requeue);
            return CompletableFuture.completedFuture(0);
        }
        return CompletableFuture.allOf(captures.toArray(CompletableFuture[]::new))
                .thenCompose(_ -> {
                    if (!requeue.isEmpty()) storage.requeueDirty(requeue);
                    List<WeaveStorage.FlushSnapshot> snaps = new ArrayList<>(captures.size());
                    for (var cf : captures) {
                        WeaveStorage.FlushSnapshot snap = cf.join();
                        if (snap != null) snaps.add(snap);
                    }
                    if (snaps.isEmpty()) return CompletableFuture.completedFuture(0);
                    return storage.writeSnapshotsAsync(snaps).thenApply(ok -> {
                        if (!Boolean.TRUE.equals(ok)) return 0;
                        for (WeaveStorage.FlushSnapshot snap : snaps) {
                            if (snap.deletedSkillKeys().isEmpty() && snap.deletedLoadoutIds().isEmpty()) continue;
                            Player p = Bukkit.getPlayer(snap.playerId());
                            PlayerSession live = sessions.get(snap.playerId());
                            if (p != null && live != null) {
                                scheduler.runHereOrForEntity(p, () -> storage.acknowledgeCommitted(live.state(), snap), null);
                            }
                        }
                        return snaps.size();
                    });
                });
    }

    public void flushAllShutdown() {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        for (PlayerSession s : sessions.values()) {
            s.syncResourcesToState(snap);
            s.state().purgeSessionTempSkills();
            try {
                storage.flushPlayerSync(s.state(), ProfileState.DIRTY_ALL, s.currentTick());
            } catch (Exception ex) {
                logger.error("Shutdown save failed for {}", s.state().playerId(), ex);
            }
        }
        try {
            claimFence.awaitAllPendingSaves().join();
        } catch (Exception ignored) {
        }
    }
}

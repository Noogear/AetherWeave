package com.aether.weave.plugin.storage;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Monotonic session-epoch claim fence ensuring fast disconnect/reconnect never reads stale data
 * before a pending quit flush has completed, and stale async loads are discarded cleanly.
 */
public final class PlayerClaimFence {

    private final AtomicLong epochCounter = new AtomicLong(0L);
    private final ConcurrentHashMap<UUID, Long> activeEpochs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> pendingSaves = new ConcurrentHashMap<>();

    public record Claim(UUID playerId, long epoch, CompletableFuture<Void> waitBeforeLoad) {}

    /** Issues a fresh monotonic epoch for a connecting player and returns any in-flight save barrier. */
    public Claim claim(UUID playerId) {
        long epoch = epochCounter.incrementAndGet();
        activeEpochs.put(playerId, epoch);
        CompletableFuture<Void> raw = pendingSaves.get(playerId);
        CompletableFuture<Void> barrier = raw != null ? raw.exceptionally(_ -> null) : CompletableFuture.completedFuture(null);
        return new Claim(playerId, epoch, barrier);
    }

    /** Returns {@code true} if {@code epoch} is still the live session for {@code playerId}. */
    public boolean isCurrent(UUID playerId, long epoch) {
        Long live = activeEpochs.get(playerId);
        return live != null && live == epoch;
    }

    /** Clears an epoch without registering a save future (mid-load disconnect or load error). */
    public void invalidate(UUID playerId) {
        activeEpochs.remove(playerId);
    }

    public void invalidate(UUID playerId, long epoch) {
        activeEpochs.remove(playerId, epoch);
    }

    /** Invalidates the active session epoch and registers a quit-save future that gates re-login. */
    public void release(UUID playerId, long epoch, CompletableFuture<Void> saveFuture) {
        activeEpochs.remove(playerId, epoch);
        if (saveFuture != null && !saveFuture.isDone()) {
            pendingSaves.put(playerId, saveFuture);
            saveFuture.whenComplete((_, _) -> pendingSaves.remove(playerId, saveFuture));
        }
    }

    public CompletableFuture<Void> awaitAllPendingSaves() {
        return CompletableFuture.allOf(pendingSaves.values().toArray(CompletableFuture[]::new));
    }
}

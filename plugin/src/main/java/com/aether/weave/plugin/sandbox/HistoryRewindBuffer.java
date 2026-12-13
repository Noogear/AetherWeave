package com.aether.weave.plugin.sandbox;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight circular player snapshot ring supporting Tier 2 {@code history_rewind} skills
 * (e.g. {@code chronos:deja_vu}). Recorded on each player's owning Folia entity thread.
 */
public final class HistoryRewindBuffer {

    public record Snapshot(long timestampMs, Location location, double health, int foodLevel) {}

    private volatile int maxEntries;
    private volatile long minAgoMs;
    private final ConcurrentHashMap<UUID, Deque<Snapshot>> rings = new ConcurrentHashMap<>();

    public HistoryRewindBuffer() {
        this(16, 500L);
    }

    public HistoryRewindBuffer(int maxEntries, long minAgoMs) {
        this.maxEntries = Math.max(2, maxEntries);
        this.minAgoMs = Math.max(50L, minAgoMs);
    }

    public void configure(int maxEntries, long minAgoMs) {
        this.maxEntries = Math.max(2, maxEntries);
        this.minAgoMs = Math.max(50L, minAgoMs);
    }

    public void record(Player player) {
        Location loc = player.getLocation();
        double health = player.getHealth();
        int food = player.getFoodLevel();
        int cap = this.maxEntries;
        Deque<Snapshot> q = rings.computeIfAbsent(player.getUniqueId(), _ -> new ArrayDeque<>(cap));
        synchronized (q) {
            while (q.size() >= cap) q.pollFirst();
            q.addLast(new Snapshot(System.currentTimeMillis(), loc, health, food));
        }
    }

    public @Nullable Snapshot findAgo(UUID playerId, long millisAgo) {
        Deque<Snapshot> q = rings.get(playerId);
        if (q == null) return null;
        long target = System.currentTimeMillis() - Math.max(this.minAgoMs, millisAgo);
        synchronized (q) {
            if (q.isEmpty()) return null;
            Snapshot best = q.peekFirst();
            for (Snapshot s : q) {
                if (s.timestampMs() <= target) best = s;
                else break;
            }
            return best;
        }
    }

    public void clear(UUID playerId) {
        rings.remove(playerId);
    }

    public void clearAll() {
        rings.clear();
    }
}

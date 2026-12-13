package com.aether.weave.plugin.runtime;

import com.aether.runtime.scheduler.AetherScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Bounded per-player Folia {@code EntityScheduler} pulse coordinator.
 * Maintains <strong>at most one</strong> timer task per online player and stops it immediately
 * when the player has no active periodic/toggle/regen/HUD demands (zero idle polling).
 */
public final class OwnerPulseCoordinator implements AutoCloseable {

    private final AetherScheduler scheduler;
    private volatile long periodTicks;
    private final ConcurrentHashMap<UUID, ScheduledTask> tasks = new ConcurrentHashMap<>();

    public OwnerPulseCoordinator(AetherScheduler scheduler, long periodTicks) {
        this.scheduler = scheduler;
        this.periodTicks = Math.max(1L, periodTicks);
    }

    public long periodTicks() {
        return periodTicks;
    }

    public void setPeriodTicks(long nextPeriodTicks) {
        long clamped = Math.max(1L, nextPeriodTicks);
        if (this.periodTicks != clamped) {
            this.periodTicks = clamped;
            close();
        }
    }

    public void updateDemand(Player player, boolean needed, Consumer<Player> tickWork) {
        UUID pid = player.getUniqueId();
        if (!needed) {
            stop(pid);
            return;
        }
        tasks.computeIfAbsent(pid, _ -> {
            ScheduledTask[] holder = new ScheduledTask[1];
            ScheduledTask created = scheduler.runForEntityTimer(
                    player,
                    task -> {
                        if (!player.isOnline()) {
                            task.cancel();
                            tasks.remove(pid, task);
                            return;
                        }
                        tickWork.accept(player);
                    },
                    () -> {
                        ScheduledTask t = holder[0];
                        if (t != null) tasks.remove(pid, t);
                    },
                    periodTicks,
                    periodTicks
            );
            holder[0] = created;
            return created;
        });
    }

    public void stop(UUID playerId) {
        ScheduledTask existing = tasks.remove(playerId);
        if (existing != null) {
            existing.cancel();
        }
    }

    public int activeTaskCount() {
        return tasks.size();
    }

    @Override
    public void close() {
        for (ScheduledTask task : tasks.values()) {
            task.cancel();
        }
        tasks.clear();
    }
}

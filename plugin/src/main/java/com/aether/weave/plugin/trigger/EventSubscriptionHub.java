package com.aether.weave.plugin.trigger;

import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Snapshot-gated single-event-class subscription hub with online trigger-demand refcount fast-bail.
 *
 * <p>Each distinct {@code (eventClass, priority, ignoreCancelled)} tuple is registered with Bukkit's
 * {@link org.bukkit.plugin.PluginManager} <strong>strictly once per snapshot</strong> across built-in
 * trigger channels and {@code event-mapping.yml} entries — never dynamically churned on player join/quit.
 * Handlers exit in O(1) via {@link #hasDemand(int)} whenever zero online players (and zero XP sources)
 * reference the bound trigger slot(s).
 */
public final class EventSubscriptionHub implements AutoCloseable {

    public record ChannelKey(Class<? extends Event> eventClass, EventPriority priority, boolean ignoreCancelled) {}

    private static final class PayloadSlot {
        final TriggerPayload payload = new TriggerPayload(null, "", null);
        boolean inUse;
    }

    private static final ThreadLocal<PayloadSlot> PAYLOAD_POOL = ThreadLocal.withInitial(PayloadSlot::new);

    private final @Nullable Plugin plugin;
    private final Logger logger;
    private final Map<ChannelKey, List<Consumer<Event>>> staged = new LinkedHashMap<>();
    private final List<Listener> registeredListeners = new ArrayList<>();
    private final List<AutoCloseable> auxiliaryHandles = new ArrayList<>();
    private volatile long activeGeneration = -1L;
    private volatile AtomicInteger[] onlineTriggerDemand = new AtomicInteger[0];

    public EventSubscriptionHub(@Nullable Plugin plugin, Logger logger) {
        this.plugin = plugin;
        this.logger = logger;
    }

    /** Borrows a thread-local {@link TriggerPayload} (falling back to a fresh copy on nested re-entrancy). */
    public static TriggerPayload borrowPayload(Player actor, String triggerKey, @Nullable Location origin) {
        PayloadSlot slot = PAYLOAD_POOL.get();
        if (!slot.inUse) {
            slot.inUse = true;
            slot.payload.reset(actor, triggerKey, origin);
            return slot.payload;
        }
        return new TriggerPayload(actor, triggerKey, origin);
    }

    /** Returns a borrowed payload and nulls Bukkit references to prevent retention across ticks. */
    public static void releasePayload(TriggerPayload payload) {
        PayloadSlot slot = PAYLOAD_POOL.get();
        if (slot.payload == payload) {
            payload.releaseRefs();
            slot.inUse = false;
        }
    }

    /** Begins staging channels for {@code snapshot}, seeding XP-source trigger slots with base demand 1. */
    public synchronized void beginRebind(WeaveRegistrySnapshot snapshot) {
        clear();
        int count = snapshot.slots().triggers().size();
        AtomicInteger[] demand = new AtomicInteger[count];
        for (int i = 0; i < count; i++) {
            demand[i] = new AtomicInteger(snapshot.xpSourcesForTriggerSlot(i).length > 0 ? 1 : 0);
        }
        this.onlineTriggerDemand = demand;
        this.activeGeneration = snapshot.generation();
    }

    /** Registers a typed handler merged under {@code (eventClass, priority, ignoreCancelled)}. */
    @SuppressWarnings("unchecked")
    public synchronized <E extends Event> void subscribe(
            Class<E> eventClass,
            EventPriority priority,
            boolean ignoreCancelled,
            Consumer<E> handler
    ) {
        ChannelKey key = new ChannelKey(eventClass, priority, ignoreCancelled);
        staged.computeIfAbsent(key, _ -> new ArrayList<>(2)).add((Consumer<Event>) handler);
    }

    /** Tracks an auxiliary non-Bukkit handle (e.g. {@code AsyncSpatialEngine} subscription) owned by this snapshot. */
    public synchronized void trackAuxiliary(AutoCloseable handle) {
        if (handle != null) auxiliaryHandles.add(handle);
    }

    /** Commits all staged channels as strictly one Bukkit registration per {@link ChannelKey}. */
    public synchronized int commit() {
        int channels = staged.size();
        if (plugin != null && Bukkit.getServer() != null) {
            var pm = plugin.getServer().getPluginManager();
            for (var entry : staged.entrySet()) {
                ChannelKey key = entry.getKey();
                List<Consumer<Event>> list = entry.getValue();
                Class<? extends Event> eventClass = key.eventClass();
                Listener dummy = new Listener() {};
                if (list.size() == 1) {
                    Consumer<Event> single = list.getFirst();
                    pm.registerEvent(eventClass, dummy, key.priority(), (_, event) -> {
                        if (eventClass.isInstance(event)) single.accept(event);
                    }, plugin, key.ignoreCancelled());
                } else {
                    @SuppressWarnings("unchecked")
                    Consumer<Event>[] fanout = list.toArray(Consumer[]::new);
                    pm.registerEvent(eventClass, dummy, key.priority(), (_, event) -> {
                        if (!eventClass.isInstance(event)) return;
                        for (int i = 0; i < fanout.length; i++) {
                            try {
                                fanout[i].accept(event);
                            } catch (Throwable ex) {
                                logger.error("Error dispatching event channel {}", eventClass.getSimpleName(), ex);
                            }
                        }
                    }, plugin, key.ignoreCancelled());
                }
                registeredListeners.add(dummy);
            }
        }
        return channels;
    }

    /** Number of deduplicated Bukkit {@link ChannelKey}s currently bound/staged. */
    public synchronized int channelCount() {
        return staged.size();
    }

    /** Applies the trigger-slot bitset delta when an online player's compiled brain mounts, rebuilds, or unloads. */
    public void updatePlayerDemand(@Nullable CompiledPlayerBrain prev, @Nullable CompiledPlayerBrain next) {
        long gen = this.activeGeneration;
        AtomicInteger[] demand = this.onlineTriggerDemand;
        boolean usePrev = prev != null && prev.snapshotGeneration() == gen;
        boolean useNext = next != null && next.snapshotGeneration() == gen;
        if (!usePrev && !useNext) return;
        int len = demand.length;
        for (int slot = 0; slot < len; slot++) {
            boolean had = usePrev && prev.hasTriggerSlot(slot);
            boolean has = useNext && next.hasTriggerSlot(slot);
            if (had != has) {
                demand[slot].addAndGet(has ? 1 : -1);
            }
        }
    }

    /** O(1) single volatile read checking whether any online player or XP source uses {@code triggerSlot}. */
    public boolean hasDemand(int triggerSlot) {
        AtomicInteger[] demand = this.onlineTriggerDemand;
        return triggerSlot >= 0 && triggerSlot < demand.length && demand[triggerSlot].get() > 0;
    }

    public boolean hasAnyDemand(int s1, int s2) {
        return hasDemand(s1) || hasDemand(s2);
    }

    public boolean hasAnyDemand(int s1, int s2, int s3) {
        return hasDemand(s1) || hasDemand(s2) || hasDemand(s3);
    }

    public int demandOf(int triggerSlot) {
        AtomicInteger[] demand = this.onlineTriggerDemand;
        return (triggerSlot >= 0 && triggerSlot < demand.length) ? demand[triggerSlot].get() : 0;
    }

    public synchronized void clear() {
        for (Listener l : registeredListeners) {
            HandlerList.unregisterAll(l);
        }
        registeredListeners.clear();
        for (AutoCloseable h : auxiliaryHandles) {
            try {
                h.close();
            } catch (Exception ignored) {
            }
        }
        auxiliaryHandles.clear();
        staged.clear();
    }

    @Override
    public void close() {
        clear();
    }
}

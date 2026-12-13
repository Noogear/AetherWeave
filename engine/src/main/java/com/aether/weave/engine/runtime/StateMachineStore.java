package com.aether.weave.engine.runtime;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Unified {@code state:} counter store supporting both ephemeral ({@code persist=false}) and
 * cross-relog persistent ({@code persist=true}) entries, optional per-target scoping, TTL expiry,
 * upper clamping, and {@code trigger-at} burst firing.
 */
public final class StateMachineStore {

    public record StateKey(String key, @Nullable UUID targetId) {}

    public record Entry(double value, long expiresAtTick, boolean persistent) {
        public boolean isExpired(long currentTick) {
            return expiresAtTick > 0L && currentTick >= expiresAtTick;
        }
    }

    public record UpdateOutcome(double current, int triggerCount, double remainder) {
        public boolean triggered() { return triggerCount > 0; }
    }

    private final Map<StateKey, Entry> entries = new HashMap<>();
    private int timedCount;

    public boolean hasTimedEntries() {
        return timedCount > 0;
    }

    public void loadPersistent(Map<String, Double> saved) {
        if (saved == null) return;
        for (var e : saved.entrySet()) {
            Entry prev = entries.put(new StateKey(e.getKey(), null), new Entry(e.getValue(), 0L, true));
            if (prev != null && prev.expiresAtTick() > 0L) timedCount--;
        }
    }

    public Map<String, Double> exportPersistent(long currentTick) {
        Map<String, Double> out = new HashMap<>();
        for (var e : entries.entrySet()) {
            Entry val = e.getValue();
            if (val.persistent() && e.getKey().targetId() == null && !val.isExpired(currentTick)) {
                out.put(e.getKey().key(), val.value());
            }
        }
        return out;
    }

    public double get(String key, @Nullable UUID targetId, long currentTick) {
        return getByKey(new StateKey(key, targetId), currentTick);
    }

    private double getByKey(StateKey sk, long currentTick) {
        Entry entry = entries.get(sk);
        if (entry == null) return 0.0;
        if (entry.isExpired(currentTick)) {
            entries.remove(sk);
            if (entry.expiresAtTick() > 0L) timedCount--;
            return 0.0;
        }
        return entry.value();
    }

    public UpdateOutcome mutate(
            String key,
            @Nullable UUID targetId,
            boolean persistent,
            @Nullable Double setValue,
            double addDelta,
            double max,
            long durationTicks,
            double triggerAt,
            boolean clearOnTrigger,
            boolean consumeTriggerValue,
            long currentTick
    ) {
        StateKey sk = new StateKey(key, targetId);
        double cur = getByKey(sk, currentTick);
        double next = setValue != null ? setValue : cur + addDelta;
        if (Double.isFinite(max) && max > 0.0) {
            next = Math.min(max, next);
        }

        int triggers = 0;
        if (triggerAt > 0.0 && next >= triggerAt) {
            if (clearOnTrigger) {
                triggers = 1;
                next = 0.0;
            } else if (consumeTriggerValue) {
                triggers = (int) Math.floor(next / triggerAt);
                next = Math.max(0.0, next - triggers * triggerAt);
            } else {
                triggers = 1;
            }
        }

        if (next == 0.0 && (clearOnTrigger || (setValue != null && setValue == 0.0))) {
            Entry removed = entries.remove(sk);
            if (removed != null && removed.expiresAtTick() > 0L) timedCount--;
        } else {
            long expiry = durationTicks > 0L ? currentTick + durationTicks : 0L;
            Entry prev = entries.put(sk, new Entry(next, expiry, persistent));
            if (prev != null && prev.expiresAtTick() > 0L) timedCount--;
            if (expiry > 0L) timedCount++;
        }
        return new UpdateOutcome(next, triggers, next);
    }

    public void clear(String key, @Nullable UUID targetId) {
        Entry removed = entries.remove(new StateKey(key, targetId));
        if (removed != null && removed.expiresAtTick() > 0L) timedCount--;
    }

    public void purgeExpired(long currentTick) {
        if (timedCount <= 0) return;
        Iterator<Map.Entry<StateKey, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry val = it.next().getValue();
            if (val.isExpired(currentTick)) {
                it.remove();
                if (val.expiresAtTick() > 0L) timedCount--;
            }
        }
    }
}

package com.aether.weave.plugin.player;

import com.aether.runtime.tag.EntityTagContainer;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Per-player runtime session holding compiled brain, bitmasks, dense resources/stats, and fold states. */
public final class PlayerSession {

    private static final class EntityFoldState {
        int[] ints = new int[4];
        double[] doubles = new double[4];
        long[] intExpiresTick = new long[4];
        long[] doubleExpiresTick = new long[4];
    }

    private final ProfileState state;
    private final EntityTagContainer tags;
    private final AtomicReference<CompiledPlayerBrain> compiled = new AtomicReference<>();
    private final AtomicLong tickCounter = new AtomicLong(0L);
    private long[] equipWorldBits = new long[0];
    private int[] playerIntState = new int[8];
    private double[] playerDoubleState = new double[8];
    private final ConcurrentHashMap<UUID, EntityFoldState> entityStates = new ConcurrentHashMap<>();
    private volatile long activeAuraBits;
    private volatile long activePulseBits;
    private double[] resourceValues = new double[0];
    private long[] resourceRegenPausedUntilMs = new long[0];
    private volatile double[] statValues = new double[0];
    private volatile double[] resourceMaxValues = new double[0];
    private volatile double[] resourceSnapshot = new double[0];
    private volatile @Nullable PlayerWeaveView viewSnapshot;
    private volatile int cachedCapUsed;
    private volatile int cachedCapMax;
    private volatile boolean advSyncPending;
    private volatile long lastAdvSyncTick;

    public PlayerSession(ProfileState state, EntityTagContainer tags) {
        this.state = state;
        this.tags = tags;
    }

    public ProfileState state() { return state; }
    public EntityTagContainer tags() { return tags; }
    public @Nullable CompiledPlayerBrain compiled() { return compiled.get(); }
    public @Nullable CompiledPlayerBrain swapCompiled(@Nullable CompiledPlayerBrain next) { return compiled.getAndSet(next); }
    public void setCompiled(@Nullable CompiledPlayerBrain next) { compiled.set(next); }
    public double[] statValues() { return statValues; }
    public void setStatValues(double[] stats) { this.statValues = stats; }
    public long advanceTick(long delta) { return tickCounter.addAndGet(delta); }
    public boolean advSyncPending() { return advSyncPending; }
    public void setAdvSyncPending(boolean pending) { this.advSyncPending = pending; }
    public long lastAdvSyncTick() { return lastAdvSyncTick; }
    public void setLastAdvSyncTick(long tick) { this.lastAdvSyncTick = tick; }

    public long[] ensureBitmaskWords(int words) {
        if (words <= 0) return equipWorldBits;
        if (equipWorldBits.length < words) equipWorldBits = Arrays.copyOf(equipWorldBits, words);
        return equipWorldBits;
    }

    public long bitmaskWord(int wordIndex) {
        long[] w = this.equipWorldBits;
        return (wordIndex >= 0 && wordIndex < w.length) ? w[wordIndex] : 0L;
    }

    public int readPlayerInt(int slot) {
        return (slot >= 0 && slot < playerIntState.length) ? playerIntState[slot] : 0;
    }

    public void writePlayerInt(int slot, int value) {
        if (slot < 0) return;
        if (slot >= playerIntState.length) playerIntState = Arrays.copyOf(playerIntState, Math.max(slot + 1, playerIntState.length * 2));
        playerIntState[slot] = value;
    }

    public double readPlayerDouble(int slot) {
        return (slot >= 0 && slot < playerDoubleState.length) ? playerDoubleState[slot] : 0.0;
    }

    public void writePlayerDouble(int slot, double value) {
        if (slot < 0) return;
        if (slot >= playerDoubleState.length) playerDoubleState = Arrays.copyOf(playerDoubleState, Math.max(slot + 1, playerDoubleState.length * 2));
        playerDoubleState[slot] = value;
    }

    public int readEntityInt(UUID entityId, int slot) {
        EntityFoldState es = entityStates.get(entityId);
        if (es == null || slot < 0 || slot >= es.ints.length) return 0;
        long exp = es.intExpiresTick[slot];
        if (exp > 0L && currentTick() >= exp) { es.ints[slot] = 0; es.intExpiresTick[slot] = 0L; return 0; }
        return es.ints[slot];
    }

    public double readEntityDouble(UUID entityId, int slot) {
        EntityFoldState es = entityStates.get(entityId);
        if (es == null || slot < 0 || slot >= es.doubles.length) return 0.0;
        long exp = es.doubleExpiresTick[slot];
        if (exp > 0L && currentTick() >= exp) { es.doubles[slot] = 0.0; es.doubleExpiresTick[slot] = 0L; return 0.0; }
        return es.doubles[slot];
    }

    public void writeEntityInt(UUID entityId, int slot, int value, int durationTicks) {
        if (slot < 0) return;
        EntityFoldState es = entityStates.computeIfAbsent(entityId, _ -> new EntityFoldState());
        if (slot >= es.ints.length) {
            int next = Math.max(slot + 1, es.ints.length * 2);
            es.ints = Arrays.copyOf(es.ints, next);
            es.intExpiresTick = Arrays.copyOf(es.intExpiresTick, next);
        }
        es.ints[slot] = value;
        es.intExpiresTick[slot] = durationTicks > 0 ? currentTick() + durationTicks : 0L;
    }

    public void writeEntityDouble(UUID entityId, int slot, double value, int durationTicks) {
        if (slot < 0) return;
        EntityFoldState es = entityStates.computeIfAbsent(entityId, _ -> new EntityFoldState());
        if (slot >= es.doubles.length) {
            int next = Math.max(slot + 1, es.doubles.length * 2);
            es.doubles = Arrays.copyOf(es.doubles, next);
            es.doubleExpiresTick = Arrays.copyOf(es.doubleExpiresTick, next);
        }
        es.doubles[slot] = value;
        es.doubleExpiresTick[slot] = durationTicks > 0 ? currentTick() + durationTicks : 0L;
    }

    public void purgeExpiredEntityStates(long tick) {
        if (entityStates.isEmpty()) return;
        entityStates.entrySet().removeIf(e -> {
            EntityFoldState es = e.getValue();
            boolean any = false;
            for (int i = 0; i < es.ints.length; i++) {
                if (es.intExpiresTick[i] > 0L && tick >= es.intExpiresTick[i]) { es.ints[i] = 0; es.intExpiresTick[i] = 0L; }
                if (es.ints[i] != 0) any = true;
            }
            for (int i = 0; i < es.doubles.length; i++) {
                if (es.doubleExpiresTick[i] > 0L && tick >= es.doubleExpiresTick[i]) { es.doubles[i] = 0.0; es.doubleExpiresTick[i] = 0L; }
                if (es.doubles[i] != 0.0) any = true;
            }
            return !any;
        });
    }

    public long activeAuraBits() { return activeAuraBits; }
    public void setActiveAuraBits(long bits) { this.activeAuraBits = bits; }
    public long activePulseBits() { return activePulseBits; }
    public void setActivePulseBits(long bits) { this.activePulseBits = bits; }
    public double[] resourceValues() { return resourceValues; }
    public long[] resourceRegenPausedUntilMs() { return resourceRegenPausedUntilMs; }
    public double[] resourceMaxValues() { return resourceMaxValues; }

    public void pauseResourceRegen(int slot, long durationMs) {
        pauseResourceRegen(slot, durationMs, System.currentTimeMillis());
    }

    public void pauseResourceRegen(int slot, long durationMs, long nowMs) {
        if (slot < 0 || durationMs <= 0L) return;
        if (slot >= resourceRegenPausedUntilMs.length) {
            resourceRegenPausedUntilMs = Arrays.copyOf(resourceRegenPausedUntilMs, Math.max(slot + 1, resourceValues.length));
        }
        long until = nowMs + durationMs;
        if (until > resourceRegenPausedUntilMs[slot]) resourceRegenPausedUntilMs[slot] = until;
    }

    public boolean isResourceRegenPaused(int slot, long nowMs) {
        return slot >= 0 && slot < resourceRegenPausedUntilMs.length && nowMs < resourceRegenPausedUntilMs[slot];
    }

    public long currentTick() { return tickCounter.get(); }
    public int cachedCapUsed() { return cachedCapUsed; }
    public int cachedCapMax() { return cachedCapMax; }

    public PlayerWeaveView viewSnapshot() {
        PlayerWeaveView snap = this.viewSnapshot;
        return snap != null ? snap : state.toView();
    }

    public double resourceValueAt(int slot) {
        double[] snap = this.resourceSnapshot;
        return (slot >= 0 && slot < snap.length) ? snap[slot] : 0.0;
    }

    public double resourceMax(int slot, WeaveRegistrySnapshot snap) {
        double[] cache = this.resourceMaxValues;
        if (slot >= 0 && slot < cache.length) return cache[slot];
        return snap.evalResourceMax(slot, state.masterLevel(), statValues);
    }

    public void loadResourcesFromState(WeaveRegistrySnapshot snap) {
        ResourceDefinition[] defs = snap.resourcesBySlot();
        double[] next = new double[defs.length];
        int masterLv = state.masterLevel();
        double[] stats = this.statValues;
        for (int i = 0; i < defs.length; i++) {
            ResourceDefinition r = defs[i];
            if (r == null) continue;
            Double stored = state.resources().get(r.id());
            if (stored != null) {
                next[i] = stored;
            } else {
                double init = r.startFull() ? snap.evalResourceMax(i, masterLv, stats) : 0.0;
                state.resources().put(r.id(), init);
                next[i] = init;
            }
        }
        this.resourceValues = next;
        long[] prevPaused = this.resourceRegenPausedUntilMs;
        long[] nextPaused = new long[defs.length];
        System.arraycopy(prevPaused, 0, nextPaused, 0, Math.min(prevPaused.length, nextPaused.length));
        this.resourceRegenPausedUntilMs = nextPaused;
        this.resourceSnapshot = next.clone();
    }

    public void syncResourcesToState(@Nullable WeaveRegistrySnapshot snap) {
        if (snap == null) return;
        ResourceDefinition[] defs = snap.resourcesBySlot();
        double[] vals = this.resourceValues;
        int len = Math.min(defs.length, vals.length);
        for (int i = 0; i < len; i++) {
            ResourceDefinition r = defs[i];
            if (r != null) state.resources().put(r.id(), vals[i]);
        }
    }

    public PlayerWeaveView refreshViewSnapshot(WeaveRegistrySnapshot snap) {
        syncResourcesToState(snap);
        PlayerWeaveView view = state.toView();
        this.viewSnapshot = view;
        this.cachedCapUsed = LearningTransactionEngine.usedCapacity(snap, state, null);
        this.cachedCapMax = LearningTransactionEngine.maxCapacity(snap, state, null);
        this.resourceSnapshot = this.resourceValues.clone();
        return view;
    }

    public void refreshResourceSnapshot() {
        this.resourceSnapshot = this.resourceValues.clone();
    }

    public void refreshResourceMax(WeaveRegistrySnapshot snap) {
        int count = snap.resourcesBySlot().length;
        double[] next = new double[count];
        int masterLv = state.masterLevel();
        double[] stats = this.statValues;
        for (int i = 0; i < count; i++) next[i] = snap.evalResourceMax(i, masterLv, stats);
        this.resourceMaxValues = next;
    }
}

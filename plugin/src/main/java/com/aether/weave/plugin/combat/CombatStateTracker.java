package com.aether.weave.plugin.combat;

import com.aether.weave.engine.compile.WeaveRegistrySnapshot;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Tracks per-player combat timestamps and timed fall/knockback immunity windows. */
public final class CombatStateTracker {

    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final ConcurrentHashMap<UUID, Long> lastCombatMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> fallImmunityUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> knockbackImmunityUntilMs = new ConcurrentHashMap<>();

    public CombatStateTracker(Supplier<WeaveRegistrySnapshot> snapshotSupplier) {
        this.snapshotSupplier = snapshotSupplier;
    }

    public void markInCombat(UUID playerId) {
        lastCombatMs.put(playerId, System.currentTimeMillis());
    }

    public boolean isInCombat(UUID playerId) {
        Long last = lastCombatMs.get(playerId);
        if (last == null) return false;
        WeaveRegistrySnapshot snap = snapshotSupplier != null ? snapshotSupplier.get() : null;
        long timeout = snap != null
                ? snap.runtimeRules().combatTimeoutMs()
                : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.combatTimeoutMs();
        return (System.currentTimeMillis() - last) <= timeout;
    }

    public void grantFallImmunity(UUID playerId, long durationMs) {
        fallImmunityUntilMs.merge(playerId, System.currentTimeMillis() + Math.max(0L, durationMs), Math::max);
    }

    public void grantKnockbackImmunity(UUID playerId, long durationMs) {
        knockbackImmunityUntilMs.merge(playerId, System.currentTimeMillis() + Math.max(0L, durationMs), Math::max);
    }

    public boolean isFallImmune(UUID playerId) {
        return isTimedFlagActive(fallImmunityUntilMs, playerId);
    }

    public boolean isKnockbackImmune(UUID playerId) {
        return isTimedFlagActive(knockbackImmunityUntilMs, playerId);
    }

    public void forgetPlayer(UUID playerId) {
        lastCombatMs.remove(playerId);
        fallImmunityUntilMs.remove(playerId);
        knockbackImmunityUntilMs.remove(playerId);
    }

    private static boolean isTimedFlagActive(ConcurrentHashMap<UUID, Long> map, UUID playerId) {
        Long until = map.get(playerId);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            map.remove(playerId, until);
            return false;
        }
        return true;
    }
}

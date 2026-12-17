package com.aether.weave.plugin.combat;

import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.Bukkit;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Manages timed player-session and mob-scoreboard hierarchical entity tags. */
public final class EntityTagService {

    private final @Nullable AetherScheduler scheduler;
    private final Function<UUID, @Nullable PlayerSession> sessionLookup;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;

    public EntityTagService(
            @Nullable AetherScheduler scheduler,
            Function<UUID, @Nullable PlayerSession> sessionLookup,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier
    ) {
        this.scheduler = scheduler;
        this.sessionLookup = sessionLookup;
        this.snapshotSupplier = snapshotSupplier;
    }

    public void applyEntityTag(LivingEntity target, CompiledTag compiled, long durationTicks, String source) {
        if (target instanceof Player tp) {
            PlayerSession s = sessionLookup.apply(tp.getUniqueId());
            if (s != null) {
                WeaveRegistrySnapshot snap = snapshotSupplier != null ? snapshotSupplier.get() : null;
                int maxStacks = snap != null ? snap.runtimeRules().maxEntityTagStacks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.maxEntityTagStacks();
                long pulsePeriod = snap != null ? snap.runtimeRules().pulsePeriodTicks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.pulsePeriodTicks();
                boolean subPulse = scheduler != null && durationTicks > 0L && durationTicks < pulsePeriod;
                long storedDuration = subPulse ? durationTicks + pulsePeriod : Math.max(0L, durationTicks);
                var inst = s.tags().add(compiled.tag(), 1, maxStacks, storedDuration, s.currentTick(), source);
                if (subPulse) {
                    scheduler.runForEntityLater(tp, () -> s.tags().removeIfUnchanged(compiled.tag(), inst), null, durationTicks);
                }
            }
            return;
        }
        String key = compiled.scoreboardKey();
        if (scheduler != null) {
            scheduler.runHereOrForEntity(target, () -> {
                if (!target.isValid()) return;
                target.addScoreboardTag(key);
                if (durationTicks > 0L) {
                    scheduler.runForEntityLater(target, () -> {
                        if (target.isValid()) target.removeScoreboardTag(key);
                    }, null, durationTicks);
                }
            }, null);
        } else if (target.isValid()) {
            target.addScoreboardTag(key);
        }
    }

    public boolean removeEntityTag(LivingEntity target, CompiledTag compiled) {
        if (target instanceof Player tp) {
            PlayerSession s = sessionLookup.apply(tp.getUniqueId());
            return s != null && s.tags().remove(compiled.tag());
        }
        String key = compiled.scoreboardKey();
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
            return target.removeScoreboardTag(key);
        }
        if (scheduler != null) {
            scheduler.runForEntity(target, () -> {
                if (target.isValid()) target.removeScoreboardTag(key);
            }, null);
        }
        return true;
    }

    public boolean hasEntityTag(LivingEntity target, CompiledTag compiled) {
        if (target instanceof Player tp) {
            PlayerSession s = sessionLookup.apply(tp.getUniqueId());
            if (s == null) return false;
            return compiled.actorSlot() >= 0 ? s.tags().hasTagSlot(compiled.actorSlot()) : s.tags().hasTag(compiled.tag());
        }
        return matchesScoreboardTags(target.getScoreboardTags(), compiled.scoreboardKey());
    }

    public static boolean matchesScoreboardTags(Set<String> tags, String exactKey) {
        if (tags.isEmpty()) return false;
        if (tags.contains(exactKey)) return true;
        int exactLen = exactKey.length();
        for (String st : tags) {
            int stLen = st.length();
            if (stLen >= exactLen && (stLen == exactLen || st.charAt(exactLen) == '.')
                    && st.regionMatches(true, 0, exactKey, 0, exactLen)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasActorTag(UUID playerId, CompiledTag compiled) {
        PlayerSession s = sessionLookup.apply(playerId);
        if (s == null) return false;
        return compiled.actorSlot() >= 0 ? s.tags().hasTagSlot(compiled.actorSlot()) : s.tags().hasTag(compiled.tag());
    }
}

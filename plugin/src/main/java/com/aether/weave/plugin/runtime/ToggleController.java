package com.aether.weave.plugin.runtime;

import com.aether.protection.combat.DamagePipeline;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active 3-phase {@code on-toggle} auras per player with O(1) toggle lookup via
 * {@link CompiledPlayerWeave#toggleByKey(String)} and AOT-bound upkeep resource costs.
 */
public final class ToggleController {

    private static final long TOGGLE_CAST_XP_COOLDOWN_MS = 5_000L;

    private final WeavePlayerManager players;
    private final PipelineRunner runner;
    private final ConcurrentHashMap<UUID, Set<String>> activeToggles = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastCastXpMs = new ConcurrentHashMap<>();

    public ToggleController(WeavePlayerManager players, PipelineRunner runner) {
        this.players = players;
        this.runner = runner;
    }

    public boolean toggle(Player player, WeavePlayerManager.Session session, WeaveRegistrySnapshot snap, CompiledPlayerWeave.BoundBehavior bound, String behaviorKey, TriggerSink skillCastSink) {
        CompiledBehaviorPlan plan = bound.plan();
        if (plan == null) return false;
        Set<String> set = activeToggles.computeIfAbsent(player.getUniqueId(), _ -> ConcurrentHashMap.newKeySet());
        if (set.contains(behaviorKey)) {
            stop(player, session, bound, set, behaviorKey);
            return true;
        }
        TriggerPayload startPayload = EventSubscriptionHub.borrowPayload(player, "toggle_start", null);
        long now = System.currentTimeMillis();
        try {
            if (!runner.canStartActive(bound, session, startPayload, now, true)) {
                return false;
            }
            set.add(behaviorKey);
            runner.executePhase(bound, session, startPayload, plan.onStart());
        } finally {
            EventSubscriptionHub.releasePayload(startPayload);
        }
        int castSlot = snap.skillCastTriggerSlot();
        boolean localCast = castSlot >= 0;
        boolean advancementCast = runner.tracksCasts();
        if (localCast || advancementCast) {
            String throttleKey = player.getUniqueId() + ":" + behaviorKey;
            Long prev = lastCastXpMs.get(throttleKey);
            if (prev == null || (now - prev) >= TOGGLE_CAST_XP_COOLDOWN_MS) {
                lastCastXpMs.put(throttleKey, now);
                if (advancementCast) runner.publishCast(player, bound);
                if (localCast) {
                    TriggerPayload castPayload = EventSubscriptionHub.borrowPayload(player, "skill_cast", null);
                    try {
                        DamagePipeline.runWithOrigin(player.getUniqueId(), bound.skill().id().asString(), "skill.cast",
                                () -> skillCastSink.dispatchSlot(player, castSlot, castPayload));
                    } finally {
                        EventSubscriptionHub.releasePayload(castPayload);
                    }
                }
            }
        }
        return true;
    }

    public void tick(Player player, WeavePlayerManager.Session session, CompiledPlayerWeave weave, WeaveRegistrySnapshot snap, long tick) {
        Set<String> toggles = activeToggles.get(player.getUniqueId());
        if (toggles == null || toggles.isEmpty()) return;
        for (String key : toggles) {
            CompiledPlayerWeave.BoundBehavior bound = weave.toggleByKey(key);
            if (bound == null || bound.plan() == null || !(bound.spec().trigger() instanceof TriggerSpec.Toggle tog)) {
                toggles.remove(key);
                continue;
            }
            if (tick % tog.intervalTicks() != 0L) continue;
            if (!runner.executeToggleTick(player, bound, session, snap)) {
                stop(player, session, bound, toggles, key);
            }
        }
    }

    /** Stops active toggles that were removed from {@code nextWeave} (e.g. loadout switch / unequip), running their {@code on-stop}. */
    public void stopUnequipped(Player player, WeavePlayerManager.Session session, @Nullable CompiledPlayerWeave prevWeave, @Nullable CompiledPlayerWeave nextWeave) {
        Set<String> toggles = activeToggles.get(player.getUniqueId());
        if (toggles == null || toggles.isEmpty()) return;
        for (String key : List.copyOf(toggles)) {
            if (nextWeave != null && nextWeave.toggleByKey(key) != null) continue;
            var prevBound = prevWeave != null ? prevWeave.toggleByKey(key) : null;
            if (prevBound != null) {
                stop(player, session, prevBound, toggles, key);
            } else {
                toggles.remove(key);
            }
        }
    }

    public void forgetPlayer(Player player) {
        String prefix = player.getUniqueId() + ":";
        lastCastXpMs.keySet().removeIf(k -> k.startsWith(prefix));
        Set<String> toggles = activeToggles.remove(player.getUniqueId());
        if (toggles == null || toggles.isEmpty()) return;
        var session = players.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return;
        for (String key : toggles) {
            var bound = session.compiled().toggleByKey(key);
            if (bound != null && bound.plan() != null) {
                runner.executePhase(bound, session, new TriggerPayload(player, "toggle_stop"), bound.plan().onStop());
            }
        }
    }

    public void clearAll() {
        activeToggles.clear();
        lastCastXpMs.clear();
    }

    /** Stops active toggle behavior(s) belonging to {@code skillId}, invoking their {@code on-stop} phase. */
    public int stopTogglesForSkill(Player player, WeaveKey skillId, @Nullable String behaviorFilter) {
        Set<String> toggles = activeToggles.get(player.getUniqueId());
        if (toggles == null || toggles.isEmpty()) return 0;
        var session = players.session(player.getUniqueId());
        var weave = session != null ? session.compiled() : null;
        String prefix = skillId.asString() + "#";
        int stopped = 0;
        for (String key : List.copyOf(toggles)) {
            if (!key.startsWith(prefix)) continue;
            if (behaviorFilter != null && !behaviorFilter.isBlank()
                    && !key.endsWith("#" + behaviorFilter) && !key.equals(prefix + behaviorFilter)) {
                continue;
            }
            var bound = weave != null ? weave.toggleByKey(key) : null;
            if (bound != null && session != null) {
                stop(player, session, bound, toggles, key);
            } else {
                toggles.remove(key);
            }
            stopped++;
        }
        return stopped;
    }

    private void stop(Player player, WeavePlayerManager.Session session, CompiledPlayerWeave.BoundBehavior bound, Set<String> set, String key) {
        set.remove(key);
        if (bound.plan() != null) {
            TriggerPayload stopPayload = EventSubscriptionHub.borrowPayload(player, "toggle_stop", null);
            try {
                runner.executePhase(bound, session, stopPayload, bound.plan().onStop());
            } finally {
                EventSubscriptionHub.releasePayload(stopPayload);
            }
        }
    }
}

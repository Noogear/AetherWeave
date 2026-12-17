package com.aether.weave.plugin.trigger;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active toggleable skills per player atop {@link CompiledPlayerBrain} and {@link FoldRuntime}.
 */
public final class ToggleController {

    private final FoldRuntime foldRuntime;
    private final ConcurrentHashMap<UUID, Set<WeaveKey>> activeToggles = new ConcurrentHashMap<>();

    public ToggleController(FoldRuntime foldRuntime) {
        this.foldRuntime = foldRuntime;
    }

    public boolean toggle(Player player, PlayerSession session, WeaveRegistrySnapshot snap, SkillCastBinding cast) {
        Set<WeaveKey> set = activeToggles.computeIfAbsent(player.getUniqueId(), _ -> ConcurrentHashMap.newKeySet());
        WeaveKey sid = cast.skillId();
        if (set.remove(sid)) {
            return true;
        }
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "toggle_start", null);
        try {
            if (!foldRuntime.executeTrigger(player, session, snap, cast.trigger(), payload)) {
                return false;
            }
            set.add(sid);
            return true;
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
    }

    public void tick(Player player, PlayerSession session, CompiledPlayerBrain brain, WeaveRegistrySnapshot snap, long tick) {
        Set<WeaveKey> set = activeToggles.get(player.getUniqueId());
        if (set == null || set.isEmpty()) return;
        for (WeaveKey sid : List.copyOf(set)) {
            SkillCastBinding cast = brain.directSkillCast(sid);
            if (cast == null || !"toggle".equals(cast.mode())) {
                set.remove(sid);
                continue;
            }
            long iv = Math.max(1L, cast.toggleIntervalTicks());
            if (tick % iv != 0L) continue;
            TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "toggle_tick", null);
            try {
                if (!foldRuntime.executeTrigger(player, session, snap, cast.trigger(), payload)) {
                    set.remove(sid);
                }
            } finally {
                EventSubscriptionHub.releasePayload(payload);
            }
        }
    }

    public void stopUnequipped(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, @Nullable CompiledPlayerBrain nextBrain) {
        Set<WeaveKey> set = activeToggles.get(player.getUniqueId());
        if (set == null || set.isEmpty()) return;
        for (WeaveKey sid : List.copyOf(set)) {
            if (nextBrain == null || nextBrain.directSkillCast(sid) == null) {
                set.remove(sid);
            }
        }
    }

    public int stopTogglesForSkill(Player player, WeaveKey skillId, @Nullable String behaviorFilter) {
        Set<WeaveKey> set = activeToggles.get(player.getUniqueId());
        if (set == null || !set.remove(skillId)) return 0;
        return 1;
    }

    public void forgetPlayer(Player player) {
        activeToggles.remove(player.getUniqueId());
    }

    public void clearAll() {
        activeToggles.clear();
    }
}

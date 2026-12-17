package com.aether.weave.plugin.trigger;

import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.player.PlayerSessionStore;
import org.bukkit.GameMode;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Safely arms and disarms survival/adventure {@code allowFlight} strictly while a player
 * holds an equipped active {@code midair_jump} skill.
 */
public final class MidairJumpGuard {

    private final PlayerSessionStore sessions;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Set<UUID> armed = ConcurrentHashMap.newKeySet();

    public MidairJumpGuard(PlayerSessionStore sessions, Supplier<WeaveRegistrySnapshot> snapshotSupplier) {
        this.sessions = sessions;
        this.snapshotSupplier = snapshotSupplier;
    }

    /** Async-safe hint returning true if {@code playerId} is not yet marked armed for midair jump. */
    public boolean needsRearm(UUID playerId) {
        if (armed.contains(playerId)) return false;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var session = sessions.session(playerId);
        if (snap == null || session == null || session.compiled() == null) return false;
        int slot = snap.midairJumpTriggerSlot();
        return slot >= 0 && session.compiled().hasTriggerSlot(slot);
    }

    /** Ultra-fast grounded movement check avoiding slot/session lookups once already armed. */
    public void syncOnGround(Player player) {
        if (armed.contains(player.getUniqueId()) && player.getAllowFlight()) return;
        sync(player);
    }

    public void sync(Player player) {
        UUID pid = player.getUniqueId();
        GameMode gm = player.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) {
            armed.remove(pid);
            return;
        }
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var session = sessions.session(pid);
        boolean hasSkill = false;
        if (snap != null && session != null && session.compiled() != null) {
            int slot = snap.midairJumpTriggerSlot();
            hasSkill = slot >= 0 && session.compiled().hasTriggerSlot(slot);
        }
        if (!hasSkill) {
            if (armed.remove(pid) && player.getAllowFlight()) {
                player.setFlying(false);
                player.setAllowFlight(false);
            }
            return;
        }
        if (((Entity) player).isOnGround() && !player.getAllowFlight()) {
            player.setAllowFlight(true);
            armed.add(pid);
        }
    }

    public boolean consumeIfArmed(Player player) {
        return armed.remove(player.getUniqueId());
    }

    public void disarmFlagOnly(UUID playerId) {
        armed.remove(playerId);
    }

    public void forgetPlayer(Player player) {
        if (armed.remove(player.getUniqueId())
                && player.getGameMode() != GameMode.CREATIVE
                && player.getGameMode() != GameMode.SPECTATOR) {
            player.setFlying(false);
            player.setAllowFlight(false);
        }
    }

    public void clearAll() {
        armed.clear();
    }
}

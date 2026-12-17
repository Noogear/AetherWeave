package com.aether.weave.plugin.fold;

import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.entity.Player;

/**
 * Functional callback decoupling {@link AnchorRuntime}, {@link PlayerBitmaskUpdater}, and {@link FoldRuntime}
 * from {@link ReactiveAuraManager} to eliminate circular dependencies.
 */
@FunctionalInterface
public interface AuraDirtySink {
    void onChannelDirty(Player player, PlayerSession session, int dirtyChannelMask);
}

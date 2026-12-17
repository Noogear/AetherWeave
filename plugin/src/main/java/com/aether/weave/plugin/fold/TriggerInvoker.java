package com.aether.weave.plugin.fold;

import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.BoundTrigger;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.entity.Player;

/**
 * Functional callback decoupling {@link AnchorRuntime} and {@link ReactiveAuraManager}
 * from {@link FoldRuntime} to eliminate circular runtime dependencies.
 */
@FunctionalInterface
public interface TriggerInvoker {
    boolean execute(Player actor, PlayerSession session, WeaveRegistrySnapshot snap, BoundTrigger trigger, TriggerPayload payload);
}

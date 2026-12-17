package com.aether.weave.plugin.sandbox;

import com.aether.item.CustomBlockRegistry;
import com.aether.packet.SpatialViewerTracker;
import com.aether.packet.fx.FxBudget;
import com.aether.packet.visual.PrivateVisualService;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.protection.sandbox.ManagedBlockService.ManagedBlockPolicy;
import com.aether.protection.sandbox.TempBlockService;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cohesive holder for protection, block-sandbox, visual, and cue services owned by {@link WeaveSandboxComponent}. */
public final class SandboxServices {

    private final Plugin plugin;
    private final ProtectionService blockProtection;
    private final CombatProtectionProbe combatProtection;
    private final ManagedBlockService managedBlocks;
    private final PlacedBlockTracker placedBlocks;
    private final HistoryRewindBuffer rewindBuffer;
    private final VirtualDecoyService decoyService;
    private final TempBlockService tempBlocks;
    private final PrivateVisualService privateVisuals;
    private final WorldSandboxService worldSandbox;
    private final FxBudget fxBudget;
    private final CuePlayer cuePlayer;
    private final @Nullable SpatialViewerTracker viewerTracker;
    private final AtomicBoolean managedListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean tempListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean worldSandboxListenerBound = new AtomicBoolean(false);

    public SandboxServices(
            Plugin plugin,
            ProtectionService blockProtection,
            CombatProtectionProbe combatProtection,
            ManagedBlockService managedBlocks,
            PlacedBlockTracker placedBlocks,
            HistoryRewindBuffer rewindBuffer,
            VirtualDecoyService decoyService,
            TempBlockService tempBlocks,
            PrivateVisualService privateVisuals,
            WorldSandboxService worldSandbox,
            FxBudget fxBudget,
            CuePlayer cuePlayer,
            @Nullable SpatialViewerTracker viewerTracker
    ) {
        this.plugin = plugin;
        this.blockProtection = blockProtection;
        this.combatProtection = combatProtection;
        this.managedBlocks = managedBlocks;
        this.placedBlocks = placedBlocks;
        this.rewindBuffer = rewindBuffer;
        this.decoyService = decoyService;
        this.tempBlocks = tempBlocks;
        this.privateVisuals = privateVisuals;
        this.worldSandbox = worldSandbox;
        this.fxBudget = fxBudget;
        this.cuePlayer = cuePlayer;
        this.viewerTracker = viewerTracker;
    }

    public ProtectionService blockProtection() { return blockProtection; }
    public CombatProtectionProbe combatProtection() { return combatProtection; }
    public ManagedBlockService managedBlocks() { return managedBlocks; }
    public PlacedBlockTracker placedBlocks() { return placedBlocks; }
    public HistoryRewindBuffer rewindBuffer() { return rewindBuffer; }
    public VirtualDecoyService decoyService() { return decoyService; }
    public TempBlockService tempBlocks() { return tempBlocks; }
    public PrivateVisualService privateVisuals() { return privateVisuals; }
    public WorldSandboxService worldSandbox() { return worldSandbox; }
    public FxBudget fxBudget() { return fxBudget; }
    public CuePlayer cuePlayer() { return cuePlayer; }
    public @Nullable SpatialViewerTracker viewerTracker() { return viewerTracker; }

    public void activateTempListener() {
        toggleListener(tempBlocks, tempListenerBound, true);
    }

    public void activateWorldSandboxListener() {
        toggleListener(worldSandbox, worldSandboxListenerBound, true);
    }

    public void reloadManagedBlockPolicies(WeaveRegistrySnapshot snapshot) {
        List<ManagedBlockPolicy> policies = new ArrayList<>();
        for (FoldModule m : snapshot.modules().values()) {
            for (var sd : m.states()) {
                var bt = sd.blockTrack();
                if (bt != null) {
                    policies.add(new ManagedBlockPolicy(
                            sd.key(), bt.externalBlocks(), bt.vanillaBlocks(),
                            bt.protectPiston(), bt.protectExplosion(), true));
                }
            }
        }
        managedBlocks.reloadPolicies(policies);
    }

    public void syncListeners(WeaveRegistrySnapshot snap) {
        toggleListener(managedBlocks, managedListenerBound, snap.hasManagedBlocks());
        if (tempBlocks.activeCount() > 0 || tempBlocks.pendingRecoveryCount() > 0) {
            toggleListener(tempBlocks, tempListenerBound, true);
        }
    }

    public void reconfigureForSnapshot(WeaveRegistrySnapshot next) {
        var rules = next.runtimeRules();
        rewindBuffer.configure(rules.historyRewindMaxEntries(), rules.historyRewindMinAgoMs());
        privateVisuals.setMaxPerViewer(rules.maxPrivateHighlightsPerViewer());
        reloadManagedBlockPolicies(next);
        syncListeners(next);
    }

    public void forgetPlayer(UUID playerId) {
        rewindBuffer.clear(playerId);
        decoyService.remove(playerId);
        privateVisuals.forgetPlayer(playerId);
        if (viewerTracker != null) viewerTracker.untrackPlayer(playerId);
    }

    public void unregisterDynamicListeners() {
        toggleListener(managedBlocks, managedListenerBound, false);
        toggleListener(tempBlocks, tempListenerBound, false);
        toggleListener(worldSandbox, worldSandboxListenerBound, false);
    }

    private void toggleListener(Listener listener, AtomicBoolean flag, boolean shouldBind) {
        if (shouldBind) {
            if (flag.compareAndSet(false, true)) plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        } else if (flag.compareAndSet(true, false)) {
            HandlerList.unregisterAll(listener);
        }
    }

    public static ManagedBlockService createManagedBlocks(Plugin plugin) {
        return new ManagedBlockService(plugin, CustomBlockRegistry::matches);
    }
}

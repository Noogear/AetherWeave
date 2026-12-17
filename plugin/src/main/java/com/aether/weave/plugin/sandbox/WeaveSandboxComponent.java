package com.aether.weave.plugin.sandbox;

import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.packet.PacketDispatcher;
import com.aether.packet.SpatialViewerTracker;
import com.aether.packet.fx.FxBudget;
import com.aether.packet.visual.PrivateVisualService;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.protection.sandbox.TempBlockService;
import com.aether.runtime.spatial.AsyncSpatialEngine;
import com.aether.trigger.TriggerService;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.player.PlayerLifecycleBus;
import com.github.retrooper.packetevents.PacketEvents;
import org.bukkit.plugin.Plugin;

import java.nio.file.Path;

/** Autonomous component owning protection probes, block sandboxes, private visuals, decoys, and cues. */
public final class WeaveSandboxComponent
        implements ComponentLifecycle.Loadable, ComponentLifecycle.Enableable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService content;
    private SandboxServices sandbox;

    public WeaveSandboxComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void load(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        Path dataDir = plugin.getDataFolder().toPath();
        WeaveRegistrySnapshot snap = content.snapshot();
        var rules = snap.runtimeRules();

        ProtectionService blockProtection = ProtectionService.sharedOrLocal(
                plugin, plugin.getSLF4JLogger(), "aetherweave.bypass.protection");
        CombatProtectionProbe combatProtection = CombatProtectionProbe.sharedOrLocal(
                plugin, blockProtection, "aetherweave.bypass.protection");
        ManagedBlockService managedBlocks = SandboxServices.createManagedBlocks(plugin);
        PlacedBlockTracker placedBlocks = TriggerService.sharedOrLocal(plugin).placedBlocks();

        HistoryRewindBuffer rewindBuffer = new HistoryRewindBuffer(
                rules.historyRewindMaxEntries(), rules.historyRewindMinAgoMs());
        ctx.onClose(rewindBuffer::clearAll);
        VirtualDecoyService decoyService = ctx.track(new VirtualDecoyService(content.scheduler(), content::messages));
        TempBlockService tempBlocks = ctx.track(new TempBlockService(
                content.scheduler(), combatProtection, dataDir.resolve("data/temp-blocks-journal.json")));
        PrivateVisualService privateVisuals = ctx.track(new PrivateVisualService(
                plugin, content.scheduler(), rules.maxPrivateHighlightsPerViewer()));
        WorldSandboxService worldSandbox = ctx.track(new WorldSandboxService(
                plugin, content.scheduler(), combatProtection));

        FxBudget fxBudget = FxBudget.sharedOrLocal(plugin);
        PacketDispatcher cueDispatcher = null;
        SpatialViewerTracker viewerTracker = null;
        try {
            var peApi = PacketEvents.getAPI();
            if (peApi != null && peApi.isLoaded()) {
                cueDispatcher = PacketDispatcher.sharedOrLocal(plugin);
                var tracker = new SpatialViewerTracker();
                ctx.track(tracker.attach(plugin, AsyncSpatialEngine.sharedOrLocal(plugin), 1.0, 50L));
                ctx.onClose(tracker::clear);
                viewerTracker = tracker;
            }
        } catch (Throwable ignored) {
        }
        CuePlayer cuePlayer = new CuePlayer(fxBudget, content.hud(), cueDispatcher, viewerTracker);

        this.sandbox = new SandboxServices(
                plugin, blockProtection, combatProtection, managedBlocks, placedBlocks,
                rewindBuffer, decoyService, tempBlocks, privateVisuals, worldSandbox,
                fxBudget, cuePlayer, viewerTracker
        );
        tempBlocks.setOnActivate(sandbox::activateTempListener);
        int pendingTemp = tempBlocks.loadJournal();
        if (pendingTemp > 0) {
            plugin.getSLF4JLogger().info("Queued {} temporary block(s) from recovery journal for ChunkLoad restoration.", pendingTemp);
        }
        worldSandbox.setOnLinksUsed(sandbox::activateWorldSandboxListener);
        sandbox.reloadManagedBlockPolicies(snap);
        sandbox.syncListeners(snap);
        ctx.onClose(sandbox::unregisterDynamicListeners);

        ctx.register(SandboxServices.class, sandbox);
        ctx.register(CuePlayer.class, cuePlayer);
        ctx.register(FxBudget.class, fxBudget);
        ctx.register(WorldSandboxService.class, worldSandbox);
    }

    @Override
    public void enable(ComponentContext ctx) {
        PlayerLifecycleBus bus = ctx.get(PlayerLifecycleBus.class);
        ctx.track(bus.onPulse((player, session) -> {
            if (session.compiled() != null && session.compiled().needsHistoryRewind()) {
                sandbox.rewindBuffer().record(player);
            }
        }));
        ctx.track(bus.onUnload(player -> {
            sandbox.worldSandbox().returnAllEscrow(player);
            sandbox.forgetPlayer(player.getUniqueId());
        }));
    }

    @Override
    public ReloadPrepared prepareReload() {
        return () -> {
            var staged = content.stagedReload();
            if (staged != null) sandbox.reconfigureForSnapshot(staged.snapshot());
        };
    }
}

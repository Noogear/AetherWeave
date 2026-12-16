package com.aether.weave.plugin;

import com.aether.command.AetherCommands;
import com.aether.command.Reply;
import com.aether.command.argument.SuggestionSource;
import com.aether.command.bridge.AetherCommandBridge;
import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.diagnostic.DiagnosticEntry;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.item.CustomBlockRegistry;
import com.aether.item.CustomContentReloadBridge;
import com.aether.item.IconPrototypeCache;
import com.aether.item.VanillaSmeltResolver;
import com.aether.kernel.ModuleContext;
import com.aether.kernel.ReloadCoordinator;
import com.aether.kernel.ReloadPrepared;
import com.aether.packet.fx.FxBudget;
import com.aether.packet.hud.HudArbitrator;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.WeaveSpecs.ManagedBlockSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.trigger.bus.DynamicEventMapper;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.SchemaExporter;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.studio.WeaveStudioManifestContributor;
import com.aether.runtime.studio.StudioDevBridgeRegistry;
import com.aether.trigger.meta.StudioManifestExporter;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.command.WeaveCommand;
import com.aether.weave.plugin.hook.WeaveAddonLoader;
import com.aether.weave.plugin.hook.WeavePlaceholderHook;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.LoomBlockListener;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.ChargeStateMachine;
import com.aether.weave.plugin.runtime.EventSubscriptionHub;
import com.aether.weave.plugin.runtime.HostWeaveServices;
import com.aether.weave.plugin.runtime.MidairJumpGuard;
import com.aether.weave.plugin.runtime.PipelineRunner;
import com.aether.weave.plugin.runtime.PluginCompileSupport;
import com.aether.weave.plugin.runtime.ReadyWindowTracker;
import com.aether.weave.plugin.runtime.ToggleController;
import com.aether.weave.plugin.runtime.TriggerDispatcher;
import com.aether.weave.plugin.runtime.WeaveAdvancementSignals;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.runtime.XpSourceRouter;
import com.aether.weave.plugin.runtime.primitives.BuiltinPrimitives;
import com.aether.weave.plugin.runtime.primitives.CombatEffects;
import com.aether.weave.plugin.runtime.triggers.BuiltinTriggerChannels;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.sandbox.HistoryRewindBuffer;
import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.protection.sandbox.ManagedBlockService.ManagedBlockPolicy;
import com.aether.packet.visual.PrivateVisualService;
import com.aether.protection.sandbox.TempBlockService;
import com.aether.weave.plugin.sandbox.VirtualDecoyService;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Modular runtime bootstrap for {@link AetherWeavePlugin}, keeping the plugin entrypoint thin (&lt;=90 lines)
 * and decoupling {@link AetherWeaveApi} into {@link WeaveApiImpl}.
 */
final class WeaveRuntimeBootstrap {

    private record StagedReload(
            WeaveRegistrySnapshot snapshot,
            Map<WeaveKey, CompiledTree> trees,
            PluginCompileSupport compileSupport,
            WeaveConfigLoader.LoadedConfig config,
            int warnings,
            long startMs
    ) {}

    private static final class ReloadAbortException extends RuntimeException {
        final AetherWeavePlugin.ReloadReport report;

        ReloadAbortException(AetherWeavePlugin.ReloadReport report) {
            super(report.summary());
            this.report = report;
        }
    }

    private final AetherWeavePlugin plugin;
    final DefaultStrandRegistry strandRegistry = new DefaultStrandRegistry();
    private final BuiltinContentPack builtinPack = new BuiltinContentPack();
    private final WeaveCompiler compiler = new WeaveCompiler(strandRegistry);
    final AtomicReference<WeaveRegistrySnapshot> snapshotRef = new AtomicReference<>();
    final AtomicReference<Map<WeaveKey, CompiledTree>> treesRef = new AtomicReference<>(Map.of());
    private final AtomicReference<StagedReload> stagedReload = new AtomicReference<>();
    private final AtomicReference<AetherWeavePlugin.ReloadReport> lastReloadReport = new AtomicReference<>();
    private volatile ReloadCoordinator reloadCoordinator;
    private volatile WeaveConfigLoader.LoadedConfig bootConfig = WeaveConfigLoader.LoadedConfig.DEFAULTS;
    CombatEffects combatEffects;
    IconPrototypeCache iconCache;

    ConfigManager configManager;
    volatile MessageBundle messages;
    AetherScheduler scheduler;
    WeaveStorage storage;
    HudCompositor hud;
    WeaveProjectionProvider advTracker;
    WeaveAdvancementSignals advancementSignals;
    WeavePlayerManager playerManager;
    WeaveMenuAndDialogHost uiHost;
    DynamicEventMapper eventMapper;
    AetherCommands commands;

    ProtectionService blockProtection;
    CombatProtectionProbe combatProtection;
    ManagedBlockService managedBlocks;
    PlacedBlockTracker placedBlocks;
    HistoryRewindBuffer rewindBuffer;
    VirtualDecoyService decoyService;
    TempBlockService tempBlocks;
    PrivateVisualService privateVisuals;
    WorldSandboxService worldSandbox;
    FxBudget fxBudget;
    CuePlayer cuePlayer;
    PressureDecayTracker antiExploit;
    NoveltyXpTracker noveltyXp;
    ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer;
    private final AtomicReference<PluginCompileSupport> compileSupportRef =
            new AtomicReference<>(new PluginCompileSupport(WeaveRegistrySnapshot.RuntimeRules.DEFAULTS));
    private final VanillaSmeltResolver smeltResolver = new VanillaSmeltResolver();
    HostWeaveServices hostServices;
    PipelineRunner pipelineRunner;
    ChargeStateMachine chargeMachine;
    EventSubscriptionHub eventHub;
    BuiltinTriggerChannels builtinChannels;
    TriggerDispatcher triggerDispatcher;
    WeaveAddonLoader addonLoader;
    WeavePlaceholderHook placeholderHook;
    CastingStanceManager castingStance;
    RuneItemService runeItems;
    RuneForgeService runeForge;
    LoomBlockListener loomBlockListener;
    @Nullable CustomContentReloadBridge.Handle customReloadHandle;

    private final AtomicBoolean managedListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean tempListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean worldSandboxListenerBound = new AtomicBoolean(false);
    private int bootAddonPacks;
    private TriggerDispatcher.BindSummary bootBindSummary;

    WeaveRuntimeBootstrap(AetherWeavePlugin plugin) {
        this.plugin = plugin;
    }

    void startContent(ModuleContext ctx) {
        this.reloadCoordinator = ctx.reloader();
        Path dataDir = plugin.getDataFolder().toPath();
        builtinPack.registerPrimitives(strandRegistry);
        this.combatEffects = ctx.track(BuiltinPrimitives.registerManaged(strandRegistry));
        this.iconCache = ctx.track(new IconPrototypeCache());
        WeaveConfigLoader.extractMissingDefaults(
                dataDir, builtinPack.defaultYamlResources(), this::openDefaultResource, plugin.getSLF4JLogger());

        this.addonLoader = ctx.track(new WeaveAddonLoader(dataDir, plugin.getClass().getClassLoader(), strandRegistry, plugin.getSLF4JLogger()));
        this.bootAddonPacks = addonLoader.reloadAddons();

        this.configManager = ConfigManager.builder().format(YamlFormat.create()).build();
        ResourceProvider defaultsProvider = this::openDefaultResource;
        this.bootConfig = WeaveConfigLoader.load(dataDir.resolve("config.yml"));

        WeaveCompiler.CompileResult initial = compiler.compile(dataDir);
        if (!initial.isSuccess()) {
            throw new IllegalStateException("Failed to compile AetherWeave YAML definitions:\n" + initial.diagnostics().formatAll());
        }
        if (initial.diagnostics().hasWarnings()) {
            plugin.getSLF4JLogger().warn("AetherWeave config warnings:\n{}", initial.diagnostics().formatAll());
        }
        WeaveRegistrySnapshot snap = initial.snapshot();
        Map<WeaveKey, CompiledTree> trees = GraphCompiler.compileAll(snap);
        snapshotRef.set(snap);
        treesRef.set(trees);
        compileSupportRef.set(new PluginCompileSupport(snap.runtimeRules()));

        this.messages = MessageBundle.builder(configManager, dataDir.resolve("lang"))
                .defaultLocale(WeaveConfigLoader.parseLocale(snap.settings().locale()))
                .plugin(plugin)
                .defaults(defaultsProvider, "lang/zh_CN.yml", "lang/en_US.yml")
                .load();

        this.scheduler = ctx.track(new AetherScheduler(plugin));
        this.hud = ctx.track(new HudCompositor());
        this.hud.attachArbitrator(HudArbitrator.sharedOrLocal(plugin));
        ctx.onReload(this::prepareContentReload);
    }

    void startStorage(ModuleContext ctx) throws SQLException {
        Path dataDir = plugin.getDataFolder().toPath();
        this.storage = ctx.track(new WeaveStorage(dataDir, bootConfig.database(), plugin.getSLF4JLogger()));
        this.storage.initialize();
    }

    void startRuntime(ModuleContext ctx) {
        Path dataDir = plugin.getDataFolder().toPath();
        ResourceProvider defaultsProvider = this::openDefaultResource;
        WeaveRegistrySnapshot snap = snapshotRef.get();
        Map<WeaveKey, CompiledTree> trees = treesRef.get();

        this.advTracker = ctx.track(new WeaveProjectionProvider(
                plugin, scheduler, hud, snapshotRef::get, treesRef::get, () -> messages, iconCache));
        this.advTracker.rebuildRootIndex(trees);
        this.advTracker.attachTabListener();

        this.playerManager = ctx.track(new WeavePlayerManager(
                storage, scheduler, hud, advTracker,
                strandRegistry, compileSupportRef::get,
                snapshotRef::get, () -> messages,
                pid -> { if (uiHost != null) uiHost.notifyViewerChanged(pid); },
                pid -> { if (uiHost != null) uiHost.forgetViewer(pid); },
                plugin.getSLF4JLogger()
        ));
        ctx.registerListener(playerManager);
        com.aether.packet.advancement.LKeyProjectionHub.sharedOrLocal(plugin).register(plugin, advTracker);
        var advancements = com.aether.advancement.AdvancementService.find(plugin);
        advTracker.bindProfiles(id -> playerManager.profileView(id).orElse(null));
        advancementSignals = new WeaveAdvancementSignals(plugin, advancements, playerManager);
        playerManager.setAdvancementSignals(advancementSignals);
        advancementSignals.reload();

        this.uiHost = ctx.track(new WeaveMenuAndDialogHost(
                plugin, dataDir, configManager, defaultsProvider, messages,
                playerManager, advTracker, snapshotRef::get, treesRef::get, () -> messages,
                iconCache, plugin.getSLF4JLogger()
        ));
        this.eventMapper = new DynamicEventMapper(plugin, plugin.getSLF4JLogger());

        this.blockProtection = ProtectionService.sharedOrLocal(plugin, plugin.getSLF4JLogger(), "aetherweave.bypass.protection");
        this.combatProtection = CombatProtectionProbe.sharedOrLocal(plugin, blockProtection, "aetherweave.bypass.protection");
        this.managedBlocks = new ManagedBlockService(plugin, CustomBlockRegistry::matches);
        reloadManagedBlockPolicies(snap);
        this.placedBlocks = com.aether.trigger.TriggerService.sharedOrLocal(plugin).placedBlocks();

        var rules = snap.runtimeRules();
        this.rewindBuffer = new HistoryRewindBuffer(rules.historyRewindMaxEntries(), rules.historyRewindMinAgoMs());
        ctx.onClose(rewindBuffer::clearAll);
        this.decoyService = ctx.track(new VirtualDecoyService(scheduler, () -> messages));
        this.tempBlocks = ctx.track(new TempBlockService(scheduler, combatProtection, dataDir.resolve("data/temp-blocks-journal.json")));
        this.tempBlocks.setOnActivate(this::ensureTempBlockListener);
        int pendingTemp = this.tempBlocks.loadJournal();
        if (pendingTemp > 0) {
            plugin.getSLF4JLogger().info("Queued {} temporary block(s) from recovery journal for ChunkLoad restoration.", pendingTemp);
        }
        this.privateVisuals = ctx.track(new PrivateVisualService(plugin, scheduler, rules.maxPrivateHighlightsPerViewer()));
        this.worldSandbox = ctx.track(new WorldSandboxService(plugin, scheduler, combatProtection));
        this.worldSandbox.setOnLinksUsed(this::ensureWorldSandboxListener);
        syncSandboxListeners(snap);

        this.fxBudget = FxBudget.sharedOrLocal(plugin);
        com.aether.packet.PacketDispatcher cueDispatcher = null;
        com.aether.packet.SpatialViewerTracker viewerTracker = null;
        try {
            var peApi = com.github.retrooper.packetevents.PacketEvents.getAPI();
            if (peApi != null && peApi.isLoaded()) {
                cueDispatcher = com.aether.packet.PacketDispatcher.sharedOrLocal(plugin);
                var tracker = new com.aether.packet.SpatialViewerTracker();
                ctx.track(tracker.attach(plugin, com.aether.runtime.spatial.AsyncSpatialEngine.sharedOrLocal(plugin), 1.0, 50L));
                ctx.onClose(tracker::clear);
                viewerTracker = tracker;
            }
        } catch (Throwable ignored) {
        }
        this.cuePlayer = new CuePlayer(fxBudget, hud, cueDispatcher, viewerTracker);
        this.antiExploit = new PressureDecayTracker();
        this.noveltyXp = new NoveltyXpTracker();
        bootConfig.applyAntiExploit(antiExploit);
        this.tracer = WeaveTrace.newRecorder(256);
        ctx.onClose(tracer::clearAll);
        this.hostServices = new HostWeaveServices(
                plugin, scheduler, playerManager,
                blockProtection, combatProtection, managedBlocks, placedBlocks,
                rewindBuffer, decoyService, tempBlocks, privateVisuals, worldSandbox,
                cuePlayer, hud, snapshotRef::get, () -> messages
        );
        compileSupportRef.set(new PluginCompileSupport(rules, cuePlayer, hostServices, () -> messages));
        this.pipelineRunner = new PipelineRunner(
                strandRegistry, playerManager, hostServices, antiExploit, tracer,
                snapshotRef::get,
                pid -> {
                    rewindBuffer.clear(pid);
                    decoyService.remove(pid);
                    privateVisuals.forgetPlayer(pid);
                }
        );
        ReadyWindowTracker readyTracker = new ReadyWindowTracker(hud, () -> messages);
        pipelineRunner.setAdvancementSignals(advancementSignals);
        this.chargeMachine = new ChargeStateMachine(scheduler, playerManager, pipelineRunner, hud, () -> messages);
        ToggleController toggleController = new ToggleController(playerManager, pipelineRunner);
        hostServices.setToggleStopHandler(toggleController::stopTogglesForSkill);
        MidairJumpGuard midairGuard = new MidairJumpGuard(playerManager, snapshotRef::get);
        XpSourceRouter xpRouter = new XpSourceRouter(strandRegistry, playerManager, hostServices, antiExploit, noveltyXp);

        this.eventHub = new EventSubscriptionHub(plugin, plugin.getSLF4JLogger());
        this.builtinChannels = new BuiltinTriggerChannels(
                plugin, scheduler, hostServices, playerManager,
                placedBlocks, tempBlocks, worldSandbox, smeltResolver,
                chargeMachine, midairGuard, snapshotRef::get
        );
        this.triggerDispatcher = ctx.track(new TriggerDispatcher(
                plugin, strandRegistry, playerManager, pipelineRunner,
                readyTracker, chargeMachine, toggleController, midairGuard, xpRouter,
                worldSandbox, eventHub, builtinChannels, eventMapper, snapshotRef::get
        ));
        playerManager.setCompiledChangeHook(eventHub::updatePlayerDemand);
        playerManager.setSkillXpGainSink(triggerDispatcher);
        playerManager.setCombatCheckHook(hostServices::isInCombat);
        playerManager.setRewindClearHook(rewindBuffer::clear);
        playerManager.setToggleCleanupHook(triggerDispatcher::stopUnequippedToggles);
        this.bootBindSummary = triggerDispatcher.rebindAll(snap, compileSupportRef.get());

        playerManager.setPulseHook((p, session) -> {
            if (session.compiled() != null && session.compiled().needsHistoryRewind()) {
                rewindBuffer.record(p);
            }
            WeaveRegistrySnapshot cur = snapshotRef.get();
            if (cur != null) {
                triggerDispatcher.tickPeriodicAndToggles(p, session, cur);
                if (castingStance != null) {
                    castingStance.tickPlayer(p, session, cur);
                }
            }
        });
        playerManager.setLifecycleHook((p, phase) -> triggerDispatcher.dispatchLifecycle(p, phase));
        final com.aether.packet.SpatialViewerTracker cueViewerTracker = viewerTracker;
        playerManager.setUnloadHook(p -> {
            triggerDispatcher.forgetPlayer(p);
            pipelineRunner.forgetPlayer(p.getUniqueId());
            if (noveltyXp != null) noveltyXp.forgetPlayer(p.getUniqueId());
            if (cueViewerTracker != null) cueViewerTracker.untrackPlayer(p.getUniqueId());
        });
        uiHost.setPreviewCastHandler(this::handlePreviewCast);
        ctx.onReload(this::prepareRuntimeReload);
    }

    void startLoom(ModuleContext ctx) {
        WeaveRegistrySnapshot snap = snapshotRef.get();
        this.castingStance = ctx.track(new CastingStanceManager(playerManager, triggerDispatcher, hud, snapshotRef::get, () -> messages));
        this.runeItems = new RuneItemService(plugin, playerManager, hud, snapshotRef::get, () -> messages);
        this.runeForge = new RuneForgeService(playerManager, runeItems);
        this.runeForge.setAdvancementSignals(advancementSignals);
        this.loomBlockListener = new LoomBlockListener(p -> uiHost.openLoom(p));
        uiHost.attachLoomServices(runeItems, runeForge, castingStance);
        bootConfig.applyHudAndLoom(hud, castingStance, chargeMachine, loomBlockListener, runeItems, uiHost);
        ctx.registerListener(castingStance);
        ctx.registerListener(runeItems);
        ctx.registerListener(loomBlockListener);
        this.customReloadHandle = ctx.track(CustomContentReloadBridge.attach(plugin, _ -> {
            iconCache.clear();
            if (advTracker != null) advTracker.invalidateCaches();
        }));
        ctx.onReload(this::prepareLoomReload);

        this.placeholderHook = ctx.track(new WeavePlaceholderHook(plugin, playerManager, snapshotRef::get, castingStance, noveltyXp));
        registerCommands();
        ctx.track(StudioDevBridgeRegistry.sharedOrLocal(plugin).register(plugin,
                StudioDevBridgeRegistry.PluginEndpoint.builder(plugin.getName())
                        .reloadHandler(_ -> {
                            var report = reloadAll();
                            return report.success()
                                    ? StudioDevBridgeRegistry.ReloadOutcome.success("Reloaded " + report.skills() + " skills")
                                    : StudioDevBridgeRegistry.ReloadOutcome.failure(report.summary());
                        })
                        .dialogPreviewer(uiHost::previewDialogYaml)
                        .menuPreviewer(uiHost::previewMenuYaml)
                        .dialogIds(uiHost::dialogIds)
                        .menuIds(uiHost::menuIds)
                        .build()));
        ctx.registerListener(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void onServerLoad(org.bukkit.event.server.ServerLoadEvent event) {
                exportStudioManifest();
            }
        });

        try {
            exportSchemas();
        } catch (IOException ex) {
            plugin.getSLF4JLogger().warn("Could not auto-export .schema files: {}", ex.getMessage());
        }

        long saveSec = snap.settings().autoSaveSeconds();
        ctx.scheduler().runAsyncTimer(_ -> playerManager.flushDirtyBatchAsync(256), saveSec, saveSec, TimeUnit.SECONDS);

        for (Player p : Bukkit.getOnlinePlayers()) {
            playerManager.loadOnlinePlayer(p);
        }

        ctx.registerService(AetherWeaveApi.class, new WeaveApiImpl(this), ServicePriority.Normal);
        ctx.registerDiagnostics("engine", () -> {
            WeaveRegistrySnapshot cur = snapshotRef.get();
            return Map.of(
                    "disciplines", cur == null ? 0 : cur.disciplines().size(),
                    "skills", cur == null ? 0 : cur.skills().size(),
                    "augments", cur == null ? 0 : cur.augments().size(),
                    "addons", bootAddonPacks
            );
        });
        plugin.getSLF4JLogger().info("AetherWeave enabled: {} disciplines, {} skills, {} augments, {} event channel(s), {} addon pack(s) ({} trigger adapter(s)), {} mapped event(s).",
                snap.disciplines().size(), snap.skills().size(), snap.augments().size(),
                bootBindSummary.bukkitChannels(), bootAddonPacks, bootBindSummary.addonAdapters(), bootBindSummary.mappedEvents());
    }

    AetherWeavePlugin.ReloadReport reloadAll() {
        ReloadCoordinator coordinator = this.reloadCoordinator;
        if (coordinator == null) {
            return new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, 0L, "Reload coordinator unavailable");
        }
        lastReloadReport.set(null);
        try {
            com.aether.kernel.ReloadReport report = coordinator.reloadSync();
            return switch (report) {
                case com.aether.kernel.ReloadReport.AlreadyRunning _ ->
                        new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, 0L, "Reload already in progress");
                case com.aether.kernel.ReloadReport.Failure f -> {
                    if (f.cause() instanceof ReloadAbortException aborted) {
                        yield aborted.report;
                    }
                    yield new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, f.durationMillis(), f.message());
                }
                case com.aether.kernel.ReloadReport.Success s -> {
                    AetherWeavePlugin.ReloadReport detailed = lastReloadReport.get();
                    if (detailed != null) yield detailed;
                    WeaveRegistrySnapshot cur = snapshotRef.get();
                    yield new AetherWeavePlugin.ReloadReport(true,
                            cur != null ? cur.disciplines().size() : 0,
                            cur != null ? cur.skills().size() : 0,
                            cur != null ? cur.augments().size() : 0,
                            0, 0, s.durationMillis(), "");
                }
            };
        } finally {
            stagedReload.set(null);
        }
    }

    private ReloadPrepared prepareContentReload() {
        long start = System.currentTimeMillis();
        Path dataDir = plugin.getDataFolder().toPath();
        if (addonLoader != null) addonLoader.reloadAddons();
        WeaveCompiler.CompileResult res = compiler.compile(dataDir);
        if (!res.isSuccess()) {
            String formatted = res.diagnostics().formatAll();
            plugin.getSLF4JLogger().error("AetherWeave reload aborted (old snapshot preserved):\n{}", formatted);
            String firstLine = res.diagnostics().entries().stream()
                    .filter(e -> e.severity() == DiagnosticSeverity.ERROR)
                    .findFirst().map(DiagnosticEntry::format).orElse("see console");
            throw new ReloadAbortException(new AetherWeavePlugin.ReloadReport(
                    false, 0, 0, 0, (int) res.diagnostics().warningCount(),
                    (int) res.diagnostics().errorCount(), System.currentTimeMillis() - start, firstLine));
        }
        if (res.diagnostics().hasWarnings()) {
            plugin.getSLF4JLogger().warn("AetherWeave reload warnings:\n{}", res.diagnostics().formatAll());
        }
        WeaveRegistrySnapshot next = res.snapshot();
        Map<WeaveKey, CompiledTree> nextTrees = GraphCompiler.compileAll(next);
        WeaveConfigLoader.LoadedConfig nextConfig = WeaveConfigLoader.load(dataDir.resolve("config.yml"));
        PluginCompileSupport nextSupport = new PluginCompileSupport(next.runtimeRules(), cuePlayer, hostServices, () -> messages);
        StagedReload staged = new StagedReload(next, nextTrees, nextSupport, nextConfig, (int) res.diagnostics().warningCount(), start);
        stagedReload.set(staged);
        return () -> {
            compileSupportRef.set(staged.compileSupport());
            treesRef.set(staged.trees());
            snapshotRef.set(staged.snapshot());
            smeltResolver.invalidate();
            if (iconCache != null) iconCache.clear();
            if (combatEffects != null) combatEffects.clearActiveShields();
            messages.setDefaultLocale(WeaveConfigLoader.parseLocale(staged.snapshot().settings().locale()));
            messages.reload();
        };
    }

    private ReloadPrepared prepareRuntimeReload() {
        return () -> {
            StagedReload staged = stagedReload.get();
            if (staged == null) return;
            WeaveRegistrySnapshot next = staged.snapshot();
            var nextRules = next.runtimeRules();
            rewindBuffer.configure(nextRules.historyRewindMaxEntries(), nextRules.historyRewindMinAgoMs());
            privateVisuals.setMaxPerViewer(nextRules.maxPrivateHighlightsPerViewer());
            staged.config().applyAntiExploit(antiExploit);
            advTracker.rebuildRootIndex(staged.trees());
            if (advancementSignals != null) advancementSignals.reload();
            reloadManagedBlockPolicies(next);
            syncSandboxListeners(next);
            triggerDispatcher.rebindAll(next, staged.compileSupport());
            try {
                uiHost.reload();
            } catch (RuntimeException ex) {
                plugin.getSLF4JLogger().warn("UI reload reported errors (previous menus preserved): {}", ex.getMessage());
            }
            playerManager.clearAttributeCache();
            playerManager.rebuildAllOnline(next);
        };
    }

    private ReloadPrepared prepareLoomReload() {
        return new ReloadPrepared() {
            @Override
            public void commit() {
                StagedReload staged = stagedReload.get();
                if (staged == null) return;
                staged.config().applyHudAndLoom(
                        hud, castingStance, chargeMachine, loomBlockListener, runeItems, uiHost);
            }

            @Override
            public void afterCommit() {
                StagedReload staged = stagedReload.get();
                if (staged == null) return;
                try {
                    exportSchemas();
                } catch (IOException ex) {
                    plugin.getSLF4JLogger().warn("Failed refreshing JSON Schemas: {}", ex.getMessage());
                }
                exportStudioManifest();
                WeaveRegistrySnapshot next = staged.snapshot();
                Bukkit.getPluginManager().callEvent(new WeaveEvents.ReloadEvent(
                        next.disciplines().size(), next.skills().size(), next.augments().size()));
                lastReloadReport.set(new AetherWeavePlugin.ReloadReport(
                        true, next.disciplines().size(), next.skills().size(), next.augments().size(),
                        staged.warnings(), 0, System.currentTimeMillis() - staged.startMs(), ""));
            }
        };
    }

    private void exportStudioManifest() {
        try {
            StudioManifestExporter.export(plugin, plugin.getDataFolder().toPath(), null, hostServices.actionRegistry(),
                    new WeaveStudioManifestContributor(strandRegistry, snapshotRef.get(), uiHost));
        } catch (Exception ex) {
            plugin.getSLF4JLogger().warn("Failed to export Studio manifest", ex);
        }
    }

    List<Path> exportSchemas() throws IOException {
        return SchemaExporter.exportAll(plugin.getDataFolder().toPath().resolve(".schema"), strandRegistry, snapshotRef.get());
    }

    Reply castBoundSlot(Player player, String slot) {
        WeavePlayerManager.Session session = playerManager.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return Reply.error("cmd.player-not-loaded");
        LoadoutSpec active = session.state().loadouts().get(session.state().activeLoadout());
        WeaveKey skillId = active != null ? active.slotBindings().get(slot) : null;
        if (skillId == null) return Reply.error("cmd.slot-empty", "slot", slot);
        CompiledPlayerWeave.BoundBehavior bound = session.compiled().primaryActiveBehavior(skillId);
        if (bound == null) return Reply.error("cmd.slot-cast-no-active", "skill", skillId.asString());
        triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return Reply.silent();
    }

    private void registerCommands() {
        this.commands = AetherCommands.builder(plugin)
                .messages(AetherCommandBridge.messages(messages))
                .build();
        commands.registerSuggester("core", "weave:disciplines", SuggestionSource.strings(_ ->
                snapshotRef.get().disciplines().keySet().stream().map(WeaveKey::key).toList()));
        commands.registerSuggester("core", "weave:skills", SuggestionSource.strings(_ ->
                snapshotRef.get().skills().keySet().stream().map(WeaveKey::asString).toList()));
        commands.registerSuggester("core", "weave:augments", SuggestionSource.strings(_ -> {
            List<String> out = new ArrayList<>();
            snapshotRef.get().augments().keySet().forEach(k -> out.add(k.asString()));
            snapshotRef.get().conduits().keySet().forEach(k -> out.add(k.asString()));
            return out;
        }));
        commands.registerSuggester("core", "weave:trace-targets", SuggestionSource.strings(_ -> {
            List<String> out = new ArrayList<>();
            out.add("off");
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            return out;
        }));
        commands.registerSuggester("core", "weave:presets", SuggestionSource.staticStrings("passive", "active", "toggle", "keystone"));
        commands.register("core", new WeaveCommand(plugin));
        commands.attachToLifecycle();
    }

    private void reloadManagedBlockPolicies(WeaveRegistrySnapshot snapshot) {
        List<ManagedBlockPolicy> policies = new ArrayList<>();
        for (SkillDefinition s : snapshot.skills().values()) {
            for (ManagedBlockSpec mb : s.managedBlocks()) {
                policies.add(new ManagedBlockPolicy(
                        mb.id(), mb.externalBlocks(), mb.vanillaBlocks(),
                        mb.protectPiston(), mb.protectExplosion(), true));
            }
        }
        managedBlocks.reloadPolicies(policies);
    }

    private void syncSandboxListeners(WeaveRegistrySnapshot snap) {
        toggleListener(managedBlocks, managedListenerBound, snap.hasManagedBlocks());
        if (tempBlocks.activeCount() > 0 || tempBlocks.pendingRecoveryCount() > 0) {
            ensureTempBlockListener();
        }
    }

    private void ensureTempBlockListener() { toggleListener(tempBlocks, tempListenerBound, true); }
    private void ensureWorldSandboxListener() { toggleListener(worldSandbox, worldSandboxListenerBound, true); }

    private void toggleListener(Listener listener, AtomicBoolean flag, boolean shouldBind) {
        if (shouldBind) {
            if (flag.compareAndSet(false, true)) plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        } else if (flag.compareAndSet(true, false)) {
            HandlerList.unregisterAll(listener);
        }
    }

    private @Nullable InputStream openDefaultResource(String relPath) {
        String clean = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        if (!clean.startsWith("defaults/")) clean = "defaults/" + clean;
        return plugin.getClass().getClassLoader().getResourceAsStream(clean);
    }

    private void handlePreviewCast(WeaveMenuAndDialogHost.PreviewCastRequest req) {
        Player player = req.player();
        WeavePlayerManager.Session session = playerManager.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotRef.get();
        if (session == null || snap == null) return;
        DisciplineProgress dp = session.state().disciplines().get(req.skill().disciplineId());
        int discLv = dp != null ? dp.level() : 1;
        int masterLv = session.state().masterLevel();
        boolean discount = playerManager.hasAugmentDiscount(snap, session.state());
        var resolved = CompiledPlayerWeave.resolveSkillVars(req.skill(), req.level(), 0, discLv, masterLv, discLv, 0);

        for (BehaviorSpec raw : req.skill().behaviors()) {
            if (!raw.activeAtLevel(req.level())) continue;
            if (raw.trigger() instanceof TriggerSpec.PassiveState) continue;
            BehaviorSpec rewritten = req.augments().isEmpty()
                    ? raw : AugmentCompiler.applyAll(raw, req.augments(), discount, snap.runtimeRules().augmentPenaltyDiscount());
            CompiledBehaviorPlan plan = BehaviorPlanCompiler.compileBehavior(
                    snap, strandRegistry, compileSupportRef.get(), req.skill(), rewritten, req.level(), 1L,
                    resolved.constants(), resolved.dynamicExprs(), BoundNumber.zero(), 1);
            CompiledPlayerWeave.BoundBehavior synth = new CompiledPlayerWeave.BoundBehavior(
                    req.skill(), rewritten, req.level(), -1, resolved.constants(), resolved.dynamicExprs(),
                    BoundNumber.zero(), 1, 1L, plan);
            pipelineRunner.execute(synth, session, new TriggerPayload(player, "preview"));
            messages.sendArgs(player, "preview.cast-sent", "skill", req.skill().id().asString(), "level", req.level());
            return;
        }
        messages.send(player, "preview.no-behavior");
    }
}

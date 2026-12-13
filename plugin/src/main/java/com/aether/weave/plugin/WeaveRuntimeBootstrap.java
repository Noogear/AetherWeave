package com.aether.weave.plugin;

import com.aether.command.AetherCommands;
import com.aether.command.Reply;
import com.aether.command.argument.SuggestionSource;
import com.aether.command.bridge.AetherCommandBridge;
import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticEntry;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.node.ConfigNode;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.database.DatabaseConfig;
import com.aether.item.CustomContentReloadBridge;
import com.aether.kernel.ModuleContext;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.weave.engine.antiexploit.AntiExploitEngine;
import com.aether.weave.engine.antiexploit.NoveltyXpTracker;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.SchemaExporter;
import com.aether.weave.engine.compile.UnitParser;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.FxBudget;
import com.aether.weave.engine.trace.WeaveTraceRecorder;
import com.aether.weave.plugin.command.WeaveCommand;
import com.aether.weave.plugin.hook.WeaveAddonLoader;
import com.aether.weave.plugin.hook.WeavePlaceholderHook;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.LoomBlockListener;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.ChargeStateMachine;
import com.aether.weave.plugin.runtime.EventMappingBinder;
import com.aether.weave.plugin.runtime.EventSubscriptionHub;
import com.aether.weave.plugin.runtime.HostWeaveServices;
import com.aether.weave.plugin.runtime.MidairJumpGuard;
import com.aether.weave.plugin.runtime.PipelineRunner;
import com.aether.weave.plugin.runtime.PluginCompileSupport;
import com.aether.weave.plugin.runtime.ReadyWindowTracker;
import com.aether.weave.plugin.runtime.ToggleController;
import com.aether.weave.plugin.runtime.TriggerDispatcher;
import com.aether.weave.plugin.runtime.VanillaSmeltResolver;
import com.aether.weave.plugin.runtime.WeaveAdvancementSignals;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.runtime.XpSourceRouter;
import com.aether.weave.plugin.runtime.primitives.BuiltinPrimitives;
import com.aether.weave.plugin.runtime.triggers.BuiltinTriggerChannels;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.sandbox.HistoryRewindBuffer;
import com.aether.weave.plugin.sandbox.ManagedBlockService;
import com.aether.weave.plugin.sandbox.PrivateVisualService;
import com.aether.weave.plugin.sandbox.TempBlockService;
import com.aether.weave.plugin.sandbox.VirtualDecoyService;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.PacketEventsHudBridge;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Modular runtime bootstrap for {@link AetherWeavePlugin}, keeping the plugin entrypoint thin (&lt;=90 lines)
 * and decoupling {@link AetherWeaveApi} into {@link WeaveApiImpl}.
 */
final class WeaveRuntimeBootstrap {

    private final AetherWeavePlugin plugin;
    final DefaultStrandRegistry strandRegistry = new DefaultStrandRegistry();
    private final BuiltinContentPack builtinPack = new BuiltinContentPack();
    private final WeaveCompiler compiler = new WeaveCompiler(strandRegistry);
    final AtomicReference<WeaveRegistrySnapshot> snapshotRef = new AtomicReference<>();
    final AtomicReference<Map<WeaveKey, CompiledTree>> treesRef = new AtomicReference<>(Map.of());

    ConfigManager configManager;
    volatile MessageBundle messages;
    AetherScheduler scheduler;
    WeaveStorage storage;
    HudCompositor hud;
    WeaveProjectionProvider advTracker;
    WeaveAdvancementSignals advancementSignals;
    WeavePlayerManager playerManager;
    WeaveMenuAndDialogHost uiHost;
    EventMappingBinder eventMapper;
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
    AntiExploitEngine.PressureDecayTracker antiExploit;
    NoveltyXpTracker noveltyXp;
    WeaveTraceRecorder tracer;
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
    @Nullable PacketEventsHudBridge packetHudBridge;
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
        Path dataDir = plugin.getDataFolder().toPath();
        builtinPack.registerPrimitives(strandRegistry);
        BuiltinPrimitives.registerAll(strandRegistry);
        extractMissingDefaults(dataDir, builtinPack.defaultYamlResources());

        this.addonLoader = ctx.track(new WeaveAddonLoader(dataDir, plugin.getClass().getClassLoader(), strandRegistry, plugin.getSLF4JLogger()));
        this.bootAddonPacks = addonLoader.reloadAddons();

        this.configManager = ConfigManager.builder().format(YamlFormat.create()).build();
        ResourceProvider defaultsProvider = this::openDefaultResource;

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
                .defaultLocale(parseLocale(snap.settings().locale()))
                .plugin(plugin)
                .defaults(defaultsProvider, "lang/zh_CN.yml", "lang/en_US.yml")
                .load();

        this.scheduler = ctx.track(new AetherScheduler(plugin));
        this.hud = ctx.track(new HudCompositor());
        this.packetHudBridge = PacketEventsHudBridge.tryInstall(this.hud, plugin.getSLF4JLogger());
    }

    void startStorage(ModuleContext ctx) throws SQLException {
        Path dataDir = plugin.getDataFolder().toPath();
        DatabaseConfig dbConfig = readDatabaseConfig(dataDir.resolve("config.yml"));
        this.storage = ctx.track(new WeaveStorage(dataDir, dbConfig, plugin.getSLF4JLogger()));
        this.storage.initialize();
    }

    void startRuntime(ModuleContext ctx) {
        Path dataDir = plugin.getDataFolder().toPath();
        ResourceProvider defaultsProvider = this::openDefaultResource;
        WeaveRegistrySnapshot snap = snapshotRef.get();
        Map<WeaveKey, CompiledTree> trees = treesRef.get();

        this.advTracker = ctx.track(new WeaveProjectionProvider(
                plugin, scheduler, hud, snapshotRef::get, treesRef::get, () -> messages));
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
                plugin.getSLF4JLogger()
        ));
        this.eventMapper = new EventMappingBinder(plugin, plugin.getSLF4JLogger());

        this.blockProtection = ProtectionService.sharedOrLocal(plugin, plugin.getSLF4JLogger(), "aetherweave.bypass.protection");
        this.combatProtection = CombatProtectionProbe.sharedOrLocal(plugin, blockProtection, "aetherweave.bypass.protection");
        this.managedBlocks = new ManagedBlockService(plugin);
        this.managedBlocks.reloadSpecs(snap);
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

        this.fxBudget = new FxBudget();
        this.cuePlayer = new CuePlayer(fxBudget, hud);
        this.antiExploit = new AntiExploitEngine.PressureDecayTracker();
        this.noveltyXp = new NoveltyXpTracker();
        applyAntiExploitConfig(dataDir.resolve("config.yml"));
        this.tracer = new WeaveTraceRecorder(256);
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
        playerManager.setUnloadHook(p -> {
            triggerDispatcher.forgetPlayer(p);
            pipelineRunner.forgetPlayer(p.getUniqueId());
            if (noveltyXp != null) noveltyXp.forgetPlayer(p.getUniqueId());
        });
        uiHost.setPreviewCastHandler(this::handlePreviewCast);
    }

    void startLoom(ModuleContext ctx) {
        Path dataDir = plugin.getDataFolder().toPath();
        WeaveRegistrySnapshot snap = snapshotRef.get();
        this.castingStance = ctx.track(new CastingStanceManager(playerManager, triggerDispatcher, hud, snapshotRef::get, () -> messages));
        this.runeItems = new RuneItemService(plugin, playerManager, hud, snapshotRef::get, () -> messages);
        this.runeForge = new RuneForgeService(playerManager, runeItems);
        this.runeForge.setAdvancementSignals(advancementSignals);
        this.loomBlockListener = new LoomBlockListener(p -> uiHost.openLoom(p));
        uiHost.attachLoomServices(runeItems, runeForge, castingStance);
        applyHudConfig(dataDir.resolve("config.yml"));
        ctx.registerListener(castingStance);
        ctx.registerListener(runeItems);
        ctx.registerListener(loomBlockListener);
        this.customReloadHandle = ctx.track(CustomContentReloadBridge.attach(plugin, _ -> WeaveTextHelper.clearIconCache()));

        this.placeholderHook = ctx.track(new WeavePlaceholderHook(plugin, playerManager, snapshotRef::get, castingStance, noveltyXp));
        registerCommands();

        try {
            exportSchemas();
        } catch (IOException ex) {
            plugin.getSLF4JLogger().warn("Could not auto-export .schema files: {}", ex.getMessage());
        }

        long saveSec = snap.settings().autoSaveSeconds();
        ctx.scheduler().runAsyncTimer(_ -> playerManager.flushDirtyBatchAsync(256), saveSec, saveSec, TimeUnit.SECONDS);
        ctx.scheduler().runAsyncTimer(_ -> refreshFxBudgetFromTps(), 5L, 5L, TimeUnit.SECONDS);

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
            return new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, (int) res.diagnostics().warningCount(),
                    (int) res.diagnostics().errorCount(), System.currentTimeMillis() - start, firstLine);
        }
        if (res.diagnostics().hasWarnings()) {
            plugin.getSLF4JLogger().warn("AetherWeave reload warnings:\n{}", res.diagnostics().formatAll());
        }

        WeaveRegistrySnapshot next = res.snapshot();
        Map<WeaveKey, CompiledTree> nextTrees = GraphCompiler.compileAll(next);
        var nextRules = next.runtimeRules();
        PluginCompileSupport nextSupport = new PluginCompileSupport(nextRules, cuePlayer, hostServices, () -> messages);
        compileSupportRef.set(nextSupport);
        treesRef.set(nextTrees);
        snapshotRef.set(next);
        smeltResolver.invalidate();
        WeaveTextHelper.clearIconCache();
        rewindBuffer.configure(nextRules.historyRewindMaxEntries(), nextRules.historyRewindMinAgoMs());
        privateVisuals.setMaxPerViewer(nextRules.maxPrivateHighlightsPerViewer());
        messages.setDefaultLocale(parseLocale(next.settings().locale()));
        messages.reload();
        applyHudConfig(dataDir.resolve("config.yml"));
        applyAntiExploitConfig(dataDir.resolve("config.yml"));
        advTracker.rebuildRootIndex(nextTrees);
        if (advancementSignals != null) advancementSignals.reload();
        managedBlocks.reloadSpecs(next);
        syncSandboxListeners(next);
        triggerDispatcher.rebindAll(next, nextSupport);
        try {
            uiHost.reload();
        } catch (RuntimeException ex) {
            plugin.getSLF4JLogger().warn("UI reload reported errors (previous menus preserved): {}", ex.getMessage());
        }
        try {
            exportSchemas();
        } catch (IOException ex) {
            plugin.getSLF4JLogger().warn("Failed refreshing JSON Schemas: {}", ex.getMessage());
        }
        playerManager.rebuildAllOnline(next);
        Bukkit.getPluginManager().callEvent(new WeaveEvents.ReloadEvent(
                next.disciplines().size(), next.skills().size(), next.augments().size()));
        return new AetherWeavePlugin.ReloadReport(true, next.disciplines().size(), next.skills().size(), next.augments().size(),
                (int) res.diagnostics().warningCount(), 0, System.currentTimeMillis() - start, "");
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

    private void applyAntiExploitConfig(Path configFile) {
        double chunkSoftCap = 1200.0;
        double chunkMinMult = 0.40;
        int stationaryThreshold = 40;
        double stationaryMult = 0.50;
        if (Files.isRegularFile(configFile)) {
            try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
                ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new ConfigDiagnostics());
                if (root.child("anti-exploit") instanceof ConfigNode.MapNode am) {
                    if (am.child("chunk-soft-cap-xp") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) chunkSoftCap = n.doubleValue();
                    if (am.child("chunk-min-multiplier") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) chunkMinMult = n.doubleValue();
                    if (am.child("stationary-threshold") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) stationaryThreshold = n.intValue();
                    if (am.child("stationary-multiplier") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) stationaryMult = n.doubleValue();
                }
            } catch (IOException ignored) {}
        }
        antiExploit.configure(chunkSoftCap, chunkMinMult, stationaryThreshold, stationaryMult);
    }

    private void applyHudConfig(Path configFile) {
        if (!Files.isRegularFile(configFile)) return;
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new ConfigDiagnostics());
            if (root.child("hud") instanceof ConfigNode.MapNode hm) {
                boolean idle = !(hm.child("idle-actionbar-enabled") instanceof ConfigNode.ScalarNode s) || Boolean.parseBoolean(s.value().toString());
                boolean bb = !(hm.child("xp-bossbar-enabled") instanceof ConfigNode.ScalarNode s) || Boolean.parseBoolean(s.value().toString());
                long dur = hm.child("xp-bossbar-duration-ticks") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.longValue() : 60L;
                long hideAfterMs = hm.child("idle-hide-when-full-after") instanceof ConfigNode.ScalarNode s ? UnitParser.parseMillis(s.value(), 3000L) : 3000L;
                String rawOverlay = hm.child("xp-bossbar-overlay") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null;
                BossBar.Overlay overlay = HudCompositor.parseOverlay(rawOverlay);
                long abMinMs = hm.child("actionbar-min-interval") instanceof ConfigNode.ScalarNode s
                        ? UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS)
                        : HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS;
                long abKeepAliveMs = hm.child("actionbar-keep-alive") instanceof ConfigNode.ScalarNode s
                        ? UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS)
                        : HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS;
                long abExternalPauseMs = hm.child("actionbar-external-pause") instanceof ConfigNode.ScalarNode s
                        ? UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS)
                        : HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS;
                long bbMinMs = hm.child("xp-bossbar-min-interval") instanceof ConfigNode.ScalarNode s
                        ? UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS)
                        : HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS;
                long titleDedupMs = hm.child("title-dedup-window") instanceof ConfigNode.ScalarNode s
                        ? UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS)
                        : HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS;
                String extMgrRaw = hm.child("external-actionbar-manager") instanceof ConfigNode.ScalarNode s && s.value() != null
                        ? s.value().toString().trim().toLowerCase(Locale.ROOT) : "auto";
                boolean externalManaged = switch (extMgrRaw) {
                    case "force", "true", "on" -> true;
                    case "off", "false", "none" -> false;
                    default -> Bukkit.getPluginManager().isPluginEnabled("CustomNameplates")
                            || Bukkit.getPluginManager().isPluginEnabled("BetterHud");
                };
                if (packetHudBridge != null) packetHudBridge.setExternalActionBarManager(externalManaged);
                hud.configure(!externalManaged && idle, bb, dur, hideAfterMs, overlay, abMinMs, abKeepAliveMs,
                        externalManaged ? 0L : abExternalPauseMs, bbMinMs, titleDedupMs);
                if (castingStance != null) {
                    String stanceDisp = hm.child("stance-display") instanceof ConfigNode.ScalarNode s && s.value() != null
                            ? s.value().toString() : (externalManaged ? "bossbar" : "actionbar");
                    castingStance.setDisplayMode(CastingStanceManager.StanceDisplayMode.parse(stanceDisp));
                }
                if (chargeMachine != null && hm.child("charge-bar") instanceof ConfigNode.MapNode cb) {
                    int len = cb.child("length") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.intValue() : 10;
                    String filled = cb.child("filled-char") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : "█";
                    String empty = cb.child("empty-char") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : "░";
                    String fColor = cb.child("filled-color") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : "<#fbbf24>";
                    String eColor = cb.child("empty-color") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : "<#334155>";
                    chargeMachine.configureBar(len, filled, empty, fColor, eColor);
                }
            }
            if (root.child("loom") instanceof ConfigNode.MapNode lm) {
                if (loomBlockListener != null && lm.child("blocks") instanceof ConfigNode.ListNode bl) {
                    loomBlockListener.configureBlocks(bl.elements().stream()
                            .map(n -> n.rawValue() != null ? n.rawValue().toString() : "").toList());
                }
                if (runeItems != null && lm.child("dust-item") instanceof ConfigNode.ScalarNode ds && ds.value() != null) {
                    runeItems.setDustCustomItemId(ds.value().toString());
                }
                if (uiHost != null && lm.child("cell-icons") instanceof ConfigNode.MapNode ci) {
                    uiHost.configureLoomCellIcons(
                            ci.child("locked") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null,
                            ci.child("empty") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null,
                            ci.child("energized") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null,
                            ci.child("hub") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null,
                            ci.child("overload") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null,
                            ci.child("preview") instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null
                    );
                }
            }
        } catch (IOException ignored) {}
    }

    private static DatabaseConfig readDatabaseConfig(Path configFile) {
        DatabaseConfig base = DatabaseConfig.sqlite("data/storage.db", "weave_");
        if (!Files.isRegularFile(configFile)) return base;
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new ConfigDiagnostics());
            if (!(root.child("database") instanceof ConfigNode.MapNode dm)) return base;
            String type = dm.child("type") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "SQLITE";
            String file = dm.child("file") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "data/storage.db";
            String host = dm.child("host") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "127.0.0.1";
            int port = dm.child("port") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.intValue() : 3306;
            String database = dm.child("database") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "aetherweave";
            String user = dm.child("username") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "root";
            String pass = dm.child("password") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "";
            String prefix = dm.child("table-prefix") instanceof ConfigNode.ScalarNode s ? s.value().toString() : "weave_";
            int pool = dm.child("max-pool-size") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.intValue() : 8;
            return new DatabaseConfig(type, file, host, port, database, user, pass, prefix, false, true, pool, 600);
        } catch (IOException ex) {
            return base;
        }
    }

    private void extractMissingDefaults(Path dataDir, List<String> resources) {
        for (String rel : resources) {
            Path target = dataDir.resolve(rel);
            if (Files.exists(target)) continue;
            try (InputStream in = openDefaultResource(rel)) {
                if (in == null) continue;
                Files.createDirectories(target.getParent());
                Files.copy(in, target);
            } catch (IOException ex) {
                plugin.getSLF4JLogger().warn("Failed to extract default resource '{}': {}", rel, ex.getMessage());
            }
        }
    }

    private @Nullable InputStream openDefaultResource(String relPath) {
        String clean = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        if (!clean.startsWith("defaults/")) clean = "defaults/" + clean;
        return plugin.getClass().getClassLoader().getResourceAsStream(clean);
    }

    private static Locale parseLocale(String raw) {
        if (raw == null || raw.isBlank()) return Locale.SIMPLIFIED_CHINESE;
        String[] parts = raw.replace('-', '_').split("_");
        return parts.length >= 2 ? Locale.of(parts[0], parts[1]) : Locale.of(parts[0]);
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
                    resolved.constants(), resolved.dynamicExprs(), BoundNumber.ZERO, 1);
            CompiledPlayerWeave.BoundBehavior synth = new CompiledPlayerWeave.BoundBehavior(
                    req.skill(), rewritten, req.level(), -1, resolved.constants(), resolved.dynamicExprs(),
                    BoundNumber.ZERO, 1, 1L, plan);
            pipelineRunner.execute(synth, session, new TriggerPayload(player, "preview"));
            messages.sendArgs(player, "preview.cast-sent", "skill", req.skill().id().asString(), "level", req.level());
            return;
        }
        messages.send(player, "preview.no-behavior");
    }

    private void refreshFxBudgetFromTps() {
        if (fxBudget == null) return;
        try {
            double[] tps = Bukkit.getTPS();
            if (tps != null && tps.length > 0 && Double.isFinite(tps[0]) && tps[0] > 0.0) {
                fxBudget.updateFromTps(tps[0]);
                return;
            }
        } catch (UnsupportedOperationException | NoSuchMethodError ignored) {
        }
        try {
            double mspt = Bukkit.getAverageTickTime();
            if (Double.isFinite(mspt) && mspt > 0.0) {
                fxBudget.updateFromTps(Math.min(20.0, 1000.0 / mspt));
            }
        } catch (UnsupportedOperationException | NoSuchMethodError ignored) {
        }
    }
}

package com.aether.weave.plugin;

import com.aether.command.AetherCommands;
import com.aether.command.Reply;
import com.aether.command.argument.SuggestionSource;
import com.aether.command.bridge.AetherCommandBridge;
import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.node.ConfigNode;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.database.DatabaseConfig;
import com.aether.item.CustomContentReloadBridge;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.weave.engine.antiexploit.AntiExploitEngine;
import com.aether.weave.engine.antiexploit.NoveltyXpTracker;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.SchemaExporter;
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
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.runtime.XpSourceRouter;
import com.aether.weave.plugin.runtime.primitives.BuiltinPrimitives;
import com.aether.weave.plugin.runtime.triggers.BuiltinTriggerChannels;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.event.HandlerList;
import java.util.concurrent.atomic.AtomicBoolean;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.sandbox.HistoryRewindBuffer;
import com.aether.weave.plugin.sandbox.ManagedBlockService;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.plugin.sandbox.PrivateVisualService;
import com.aether.weave.plugin.sandbox.TempBlockService;
import com.aether.weave.plugin.sandbox.VirtualDecoyService;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Main Paper / Folia 26.3 host plugin for AetherWeave.
 */
public final class AetherWeavePlugin extends JavaPlugin implements AetherWeaveApi {

    public record ReloadReport(
            boolean success,
            int disciplines,
            int skills,
            int augments,
            int warnings,
            int errors,
            long elapsedMs,
            String summary
    ) {}

    private final DefaultStrandRegistry strandRegistry = new DefaultStrandRegistry();
    private final BuiltinContentPack builtinPack = new BuiltinContentPack();
    private final WeaveCompiler compiler = new WeaveCompiler(strandRegistry);
    private final AtomicReference<WeaveRegistrySnapshot> snapshotRef = new AtomicReference<>();
    private final AtomicReference<Map<WeaveKey, CompiledTree>> treesRef = new AtomicReference<>(Map.of());

    private ConfigManager configManager;
    private volatile MessageBundle messages;
    private AetherScheduler scheduler;
    private WeaveStorage storage;
    private HudCompositor hud;
    private WeaveProjectionProvider advTracker;
    private com.aether.weave.plugin.runtime.WeaveAdvancementSignals advancementSignals;
    private WeavePlayerManager playerManager;
    private WeaveMenuAndDialogHost uiHost;
    private EventMappingBinder eventMapper;
    private AetherCommands commands;

    // P3 + P4 runtime, sandbox & extension services
    private ProtectionService blockProtection;
    private CombatProtectionProbe combatProtection;
    private ManagedBlockService managedBlocks;
    private PlacedBlockTracker placedBlocks;
    private HistoryRewindBuffer rewindBuffer;
    private VirtualDecoyService decoyService;
    private TempBlockService tempBlocks;
    private PrivateVisualService privateVisuals;
    private WorldSandboxService worldSandbox;
    private FxBudget fxBudget;
    private CuePlayer cuePlayer;
    private AntiExploitEngine.PressureDecayTracker antiExploit;
    private NoveltyXpTracker noveltyXp;
    private WeaveTraceRecorder tracer;
    private final AtomicReference<PluginCompileSupport> compileSupportRef = new AtomicReference<>(new PluginCompileSupport(WeaveRegistrySnapshot.RuntimeRules.DEFAULTS));
    private final VanillaSmeltResolver smeltResolver = new VanillaSmeltResolver();
    private HostWeaveServices hostServices;
    private PipelineRunner pipelineRunner;
    private ChargeStateMachine chargeMachine;
    private EventSubscriptionHub eventHub;
    private BuiltinTriggerChannels builtinChannels;
    private TriggerDispatcher triggerDispatcher;
    private WeaveAddonLoader addonLoader;
    private WeavePlaceholderHook placeholderHook;
    private @Nullable com.aether.weave.plugin.ui.PacketEventsHudBridge packetHudBridge;
    private CastingStanceManager castingStance;
    private RuneItemService runeItems;
    private RuneForgeService runeForge;
    private LoomBlockListener loomBlockListener;
    private @Nullable CustomContentReloadBridge.Handle customReloadHandle;
    private final AtomicBoolean managedListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean tempListenerBound = new AtomicBoolean(false);
    private final AtomicBoolean worldSandboxListenerBound = new AtomicBoolean(false);

    @Override
    public void onEnable() {
        if (!AetherServiceHub.validateEnvironment(this)) {
            return;
        }
        Path dataDir = getDataFolder().toPath();
        builtinPack.registerPrimitives(strandRegistry);
        BuiltinPrimitives.registerAll(strandRegistry);
        extractMissingDefaults(dataDir, builtinPack.defaultYamlResources());

        this.addonLoader = new WeaveAddonLoader(dataDir, getClass().getClassLoader(), strandRegistry, getSLF4JLogger());
        int addonPacks = addonLoader.reloadAddons();

        this.configManager = ConfigManager.builder().format(YamlFormat.create()).build();
        ResourceProvider defaultsProvider = this::openDefaultResource;

        // Compile initial registry snapshot
        WeaveCompiler.CompileResult initial = compiler.compile(dataDir);
        if (!initial.isSuccess()) {
            getSLF4JLogger().error("Failed to compile AetherWeave YAML definitions:\n{}", initial.diagnostics().formatAll());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (initial.diagnostics().hasWarnings()) {
            getSLF4JLogger().warn("AetherWeave config warnings:\n{}", initial.diagnostics().formatAll());
        }
        WeaveRegistrySnapshot snap = initial.snapshot();
        Map<WeaveKey, CompiledTree> trees = GraphCompiler.compileAll(snap);
        snapshotRef.set(snap);
        treesRef.set(trees);
        compileSupportRef.set(new PluginCompileSupport(snap.runtimeRules()));

        this.messages = MessageBundle.builder(configManager, dataDir.resolve("lang"))
                .defaultLocale(parseLocale(snap.settings().locale()))
                .plugin(this)
                .defaults(defaultsProvider, "lang/zh_CN.yml", "lang/en_US.yml")
                .load();

        this.scheduler = new AetherScheduler(this);
        this.hud = new HudCompositor();
        this.packetHudBridge = com.aether.weave.plugin.ui.PacketEventsHudBridge.tryInstall(this.hud, getSLF4JLogger());
        applyHudConfig(dataDir.resolve("config.yml"));

        DatabaseConfig dbConfig = readDatabaseConfig(dataDir.resolve("config.yml"));
        this.storage = new WeaveStorage(dataDir, dbConfig, getSLF4JLogger());
        try {
            this.storage.initialize();
        } catch (SQLException ex) {
            getSLF4JLogger().error("Failed to initialize AetherWeave database", ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.advTracker = new WeaveProjectionProvider(
                this, scheduler, hud, snapshotRef::get, treesRef::get, () -> messages);
        this.advTracker.rebuildRootIndex(trees);
        this.advTracker.attachTabListener();

        this.playerManager = new WeavePlayerManager(
                storage, scheduler, hud, advTracker,
                strandRegistry, compileSupportRef::get,
                snapshotRef::get, () -> messages,
                pid -> { if (uiHost != null) uiHost.notifyViewerChanged(pid); },
                pid -> { if (uiHost != null) uiHost.forgetViewer(pid); },
                getSLF4JLogger()
        );
        getServer().getPluginManager().registerEvents(playerManager, this);
        com.aether.packet.advancement.LKeyProjectionHub.sharedOrLocal(this).register(this, advTracker);
        var advancements = com.aether.advancement.AdvancementService.find(this);
        advTracker.bindProfiles(id -> playerManager.profileView(id).orElse(null));
        advancementSignals = new com.aether.weave.plugin.runtime.WeaveAdvancementSignals(this, advancements, playerManager);
        playerManager.setAdvancementSignals(advancementSignals);
        advancementSignals.reload();

        this.uiHost = new WeaveMenuAndDialogHost(
                this, dataDir, configManager, defaultsProvider, messages,
                playerManager, advTracker, snapshotRef::get, treesRef::get, () -> messages,
                getSLF4JLogger()
        );

        this.eventMapper = new EventMappingBinder(this, getSLF4JLogger());

        // Wire P3 sandbox, protection probes, anti-exploit, tracer, behavior executor & lazy router
        this.blockProtection = ProtectionService.sharedOrLocal(this, getSLF4JLogger(), "aetherweave.bypass.protection");
        this.combatProtection = CombatProtectionProbe.sharedOrLocal(this, blockProtection, "aetherweave.bypass.protection");
        this.managedBlocks = new ManagedBlockService(this);
        this.managedBlocks.reloadSpecs(snap);
        this.placedBlocks = com.aether.trigger.TriggerService.sharedOrLocal(this).placedBlocks();

        var rules = snap.runtimeRules();
        this.rewindBuffer = new HistoryRewindBuffer(rules.historyRewindMaxEntries(), rules.historyRewindMinAgoMs());
        this.decoyService = new VirtualDecoyService(scheduler, () -> messages);
        this.tempBlocks = new TempBlockService(scheduler, combatProtection, dataDir.resolve("data/temp-blocks-journal.json"));
        this.tempBlocks.setOnActivate(this::ensureTempBlockListener);
        int pendingTemp = this.tempBlocks.loadJournal();
        if (pendingTemp > 0) {
            getSLF4JLogger().info("Queued {} temporary block(s) from recovery journal for ChunkLoad restoration.", pendingTemp);
        }
        this.privateVisuals = new PrivateVisualService(this, scheduler, rules.maxPrivateHighlightsPerViewer());
        this.worldSandbox = new WorldSandboxService(this, scheduler, combatProtection);
        this.worldSandbox.setOnLinksUsed(this::ensureWorldSandboxListener);
        syncSandboxListeners(snap);

        this.fxBudget = new FxBudget();
        this.cuePlayer = new CuePlayer(fxBudget, hud);
        this.antiExploit = new AntiExploitEngine.PressureDecayTracker();
        this.noveltyXp = new NoveltyXpTracker();
        applyAntiExploitConfig(dataDir.resolve("config.yml"));
        this.tracer = new WeaveTraceRecorder(256);
        this.hostServices = new HostWeaveServices(
                this, scheduler, playerManager,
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
        applyHudConfig(dataDir.resolve("config.yml"));
        ToggleController toggleController = new ToggleController(playerManager, pipelineRunner);
        hostServices.setToggleStopHandler(toggleController::stopTogglesForSkill);
        MidairJumpGuard midairGuard = new MidairJumpGuard(playerManager, snapshotRef::get);
        XpSourceRouter xpRouter = new XpSourceRouter(strandRegistry, playerManager, hostServices, antiExploit, noveltyXp);

        this.eventHub = new EventSubscriptionHub(this, getSLF4JLogger());
        this.builtinChannels = new BuiltinTriggerChannels(
                this, scheduler, hostServices, playerManager,
                placedBlocks, tempBlocks, worldSandbox, smeltResolver,
                chargeMachine, midairGuard, snapshotRef::get
        );
        this.triggerDispatcher = new TriggerDispatcher(
                this, strandRegistry, playerManager, pipelineRunner,
                readyTracker, chargeMachine, toggleController, midairGuard, xpRouter,
                worldSandbox, eventHub, builtinChannels, eventMapper, snapshotRef::get
        );
        playerManager.setCompiledChangeHook(eventHub::updatePlayerDemand);
        playerManager.setSkillXpGainSink(triggerDispatcher);
        playerManager.setCombatCheckHook(hostServices::isInCombat);
        playerManager.setRewindClearHook(rewindBuffer::clear);
        playerManager.setToggleCleanupHook(triggerDispatcher::stopUnequippedToggles);
        TriggerDispatcher.BindSummary bindSummary = triggerDispatcher.rebindAll(snap, compileSupportRef.get());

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

        // Wire Phase 3 Loom 2.0 services: Stance Casting, Physical Rune Items, Rune Forge, Physical Loom Block & CE Reload
        this.castingStance = new CastingStanceManager(playerManager, triggerDispatcher, hud, snapshotRef::get, () -> messages);
        this.runeItems = new RuneItemService(this, playerManager, hud, snapshotRef::get, () -> messages);
        this.runeForge = new RuneForgeService(playerManager, runeItems);
        this.runeForge.setAdvancementSignals(advancementSignals);
        this.loomBlockListener = new LoomBlockListener(p -> uiHost.openLoom(p));
        uiHost.attachLoomServices(runeItems, runeForge, castingStance);
        applyHudConfig(dataDir.resolve("config.yml"));
        getServer().getPluginManager().registerEvents(castingStance, this);
        getServer().getPluginManager().registerEvents(runeItems, this);
        getServer().getPluginManager().registerEvents(loomBlockListener, this);
        this.customReloadHandle = CustomContentReloadBridge.attach(this, _ -> WeaveTextHelper.clearIconCache());

        this.placeholderHook = new WeavePlaceholderHook(this, playerManager, snapshotRef::get, castingStance, noveltyXp);

        registerCommands();

        // Auto-export JSON Schemas on boot for instant IDE autocompletion
        try {
            exportSchemas();
        } catch (IOException ex) {
            getSLF4JLogger().warn("Could not auto-export .schema files: {}", ex.getMessage());
        }

        // Periodic batched dirty flush & TPS-adaptive FxBudget updates
        long saveSec = snap.settings().autoSaveSeconds();
        scheduler.runAsyncTimer(_ -> playerManager.flushDirtyBatchAsync(256), saveSec, saveSec, TimeUnit.SECONDS);
        scheduler.runAsyncTimer(_ -> refreshFxBudgetFromTps(), 5L, 5L, TimeUnit.SECONDS);

        // Load already-online players (hot plugman/reload resilience)
        for (Player p : Bukkit.getOnlinePlayers()) {
            playerManager.loadOnlinePlayer(p);
        }

        getServer().getServicesManager().register(AetherWeaveApi.class, this, this, ServicePriority.Normal);
        getSLF4JLogger().info("AetherWeave enabled: {} disciplines, {} skills, {} augments, {} event channel(s), {} addon pack(s) ({} trigger adapter(s)), {} mapped event(s).",
                snap.disciplines().size(), snap.skills().size(), snap.augments().size(),
                bindSummary.bukkitChannels(), addonPacks, bindSummary.addonAdapters(), bindSummary.mappedEvents());
    }

    @Override
    public void onDisable() {
        getServer().getServicesManager().unregisterAll(this);
        if (placeholderHook != null) placeholderHook.close();
        if (castingStance != null) castingStance.close();
        if (customReloadHandle != null) customReloadHandle.close();
        if (triggerDispatcher != null) triggerDispatcher.close();
        if (tempBlocks != null) tempBlocks.close();
        if (privateVisuals != null) privateVisuals.close();
        if (worldSandbox != null) worldSandbox.close();
        if (decoyService != null) decoyService.close();
        if (uiHost != null) uiHost.close();
        if (playerManager != null) playerManager.close();
        if (advTracker != null) advTracker.close();
        if (hud != null) hud.close();
        if (tracer != null) tracer.clearAll();
        if (rewindBuffer != null) rewindBuffer.clearAll();
        if (scheduler != null) scheduler.close();
        if (addonLoader != null) addonLoader.close();
        if (storage != null) storage.close();
        AetherServiceHub.closePluginScope(this);
    }

    public ReloadReport reloadAll() {
        long start = System.currentTimeMillis();
        Path dataDir = getDataFolder().toPath();
        if (addonLoader != null) {
            addonLoader.reloadAddons();
        }
        WeaveCompiler.CompileResult res = compiler.compile(dataDir);
        if (!res.isSuccess()) {
            String formatted = res.diagnostics().formatAll();
            getSLF4JLogger().error("AetherWeave reload aborted (old snapshot preserved):\n{}", formatted);
            String firstLine = res.diagnostics().entries().stream()
                    .filter(e -> e.severity() == com.aether.config.diagnostic.DiagnosticSeverity.ERROR)
                    .findFirst().map(com.aether.config.diagnostic.DiagnosticEntry::format).orElse("see console");
            return new ReloadReport(false, 0, 0, 0, (int) res.diagnostics().warningCount(),
                    (int) res.diagnostics().errorCount(), System.currentTimeMillis() - start, firstLine);
        }
        if (res.diagnostics().hasWarnings()) {
            getSLF4JLogger().warn("AetherWeave reload warnings:\n{}", res.diagnostics().formatAll());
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
            getSLF4JLogger().warn("UI reload reported errors (previous menus preserved): {}", ex.getMessage());
        }
        try {
            exportSchemas();
        } catch (IOException ex) {
            getSLF4JLogger().warn("Failed refreshing JSON Schemas: {}", ex.getMessage());
        }
        playerManager.rebuildAllOnline(next);
        Bukkit.getPluginManager().callEvent(new WeaveEvents.ReloadEvent(
                next.disciplines().size(), next.skills().size(), next.augments().size()));
        return new ReloadReport(true, next.disciplines().size(), next.skills().size(), next.augments().size(),
                (int) res.diagnostics().warningCount(), 0, System.currentTimeMillis() - start, "");
    }

    public List<Path> exportSchemas() throws IOException {
        return SchemaExporter.exportAll(getDataFolder().toPath().resolve(".schema"), strandRegistry, snapshot());
    }

    private void registerCommands() {
        this.commands = AetherCommands.builder(this)
                .messages(AetherCommandBridge.messages(messages))
                .build();
        commands.registerSuggester("core", "weave:disciplines", SuggestionSource.strings(_ ->
                snapshot().disciplines().keySet().stream().map(WeaveKey::key).toList()));
        commands.registerSuggester("core", "weave:skills", SuggestionSource.strings(_ ->
                snapshot().skills().keySet().stream().map(WeaveKey::asString).toList()));
        commands.registerSuggester("core", "weave:augments", SuggestionSource.strings(_ -> {
            java.util.List<String> out = new java.util.ArrayList<>();
            snapshot().augments().keySet().forEach(k -> out.add(k.asString()));
            snapshot().conduits().keySet().forEach(k -> out.add(k.asString()));
            return out;
        }));
        commands.registerSuggester("core", "weave:trace-targets", SuggestionSource.strings(_ -> {
            java.util.List<String> out = new java.util.ArrayList<>();
            out.add("off");
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            return out;
        }));
        commands.registerSuggester("core", "weave:presets", SuggestionSource.staticStrings("passive", "active", "toggle", "keystone"));
        commands.register("core", new WeaveCommand(this));
        commands.attachToLifecycle();
    }

    private void syncSandboxListeners(WeaveRegistrySnapshot snap) {
        toggleListener(managedBlocks, managedListenerBound, snap.hasManagedBlocks());
        if (tempBlocks.activeCount() > 0 || tempBlocks.pendingRecoveryCount() > 0) {
            ensureTempBlockListener();
        }
    }

    private void ensureTempBlockListener() {
        toggleListener(tempBlocks, tempListenerBound, true);
    }

    private void ensureWorldSandboxListener() {
        toggleListener(worldSandbox, worldSandboxListenerBound, true);
    }

    private void toggleListener(org.bukkit.event.Listener listener, AtomicBoolean flag, boolean shouldBind) {
        if (shouldBind) {
            if (flag.compareAndSet(false, true)) {
                getServer().getPluginManager().registerEvents(listener, this);
            }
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
                ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new com.aether.config.diagnostic.ConfigDiagnostics());
                if (root.child("anti-exploit") instanceof ConfigNode.MapNode am) {
                    if (am.child("chunk-soft-cap-xp") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) chunkSoftCap = n.doubleValue();
                    if (am.child("chunk-min-multiplier") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) chunkMinMult = n.doubleValue();
                    if (am.child("stationary-threshold") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) stationaryThreshold = n.intValue();
                    if (am.child("stationary-multiplier") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n) stationaryMult = n.doubleValue();
                }
            } catch (IOException ignored) {
            }
        }
        antiExploit.configure(chunkSoftCap, chunkMinMult, stationaryThreshold, stationaryMult);
    }

    private void applyHudConfig(Path configFile) {
        if (!Files.isRegularFile(configFile)) return;
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new com.aether.config.diagnostic.ConfigDiagnostics());
            if (root.child("hud") instanceof ConfigNode.MapNode hm) {
                boolean idle = !(hm.child("idle-actionbar-enabled") instanceof ConfigNode.ScalarNode s) || Boolean.parseBoolean(s.value().toString());
                boolean bb = !(hm.child("xp-bossbar-enabled") instanceof ConfigNode.ScalarNode s) || Boolean.parseBoolean(s.value().toString());
                long dur = hm.child("xp-bossbar-duration-ticks") instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n
                        ? n.longValue() : 60L;
                long hideAfterMs = hm.child("idle-hide-when-full-after") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), 3000L) : 3000L;
                String rawOverlay = hm.child("xp-bossbar-overlay") instanceof ConfigNode.ScalarNode s && s.value() != null
                        ? s.value().toString() : null;
                net.kyori.adventure.bossbar.BossBar.Overlay overlay = HudCompositor.parseOverlay(rawOverlay);
                long abMinMs = hm.child("actionbar-min-interval") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS)
                        : HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS;
                long abKeepAliveMs = hm.child("actionbar-keep-alive") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS)
                        : HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS;
                long abExternalPauseMs = hm.child("actionbar-external-pause") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS)
                        : HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS;
                long bbMinMs = hm.child("xp-bossbar-min-interval") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS)
                        : HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS;
                long titleDedupMs = hm.child("title-dedup-window") instanceof ConfigNode.ScalarNode s
                        ? com.aether.weave.engine.compile.UnitParser.parseMillis(s.value(), HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS)
                        : HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS;
                String extMgrRaw = hm.child("external-actionbar-manager") instanceof ConfigNode.ScalarNode s && s.value() != null
                        ? s.value().toString().trim().toLowerCase(Locale.ROOT) : "auto";
                boolean externalManaged = switch (extMgrRaw) {
                    case "force", "true", "on" -> true;
                    case "off", "false", "none" -> false;
                    default -> Bukkit.getPluginManager().isPluginEnabled("CustomNameplates")
                            || Bukkit.getPluginManager().isPluginEnabled("BetterHud");
                };
                if (packetHudBridge != null) {
                    packetHudBridge.setExternalActionBarManager(externalManaged);
                }
                boolean effectiveIdle = externalManaged ? false : idle;
                long effectiveExternalPause = externalManaged ? 0L : abExternalPauseMs;
                hud.configure(effectiveIdle, bb, dur, hideAfterMs, overlay, abMinMs, abKeepAliveMs, effectiveExternalPause, bbMinMs, titleDedupMs);
                if (castingStance != null) {
                    String stanceDisp = hm.child("stance-display") instanceof ConfigNode.ScalarNode s && s.value() != null
                            ? s.value().toString()
                            : (externalManaged ? "bossbar" : "actionbar");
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
        } catch (IOException ignored) {
        }
    }

    private static DatabaseConfig readDatabaseConfig(Path configFile) {
        DatabaseConfig base = DatabaseConfig.sqlite("data/storage.db", "weave_");
        if (!Files.isRegularFile(configFile)) return base;
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new com.aether.config.diagnostic.ConfigDiagnostics());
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
                getSLF4JLogger().warn("Failed to extract default resource '{}': {}", rel, ex.getMessage());
            }
        }
    }

    private @Nullable InputStream openDefaultResource(String relPath) {
        String clean = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        if (!clean.startsWith("defaults/")) clean = "defaults/" + clean;
        return getClass().getClassLoader().getResourceAsStream(clean);
    }

    private static Locale parseLocale(String raw) {
        if (raw == null || raw.isBlank()) return Locale.SIMPLIFIED_CHINESE;
        String[] parts = raw.replace('-', '_').split("_");
        return parts.length >= 2 ? Locale.of(parts[0], parts[1]) : Locale.of(parts[0]);
    }

    // ---- Internal accessors ----

    public WeaveRegistrySnapshot snapshot() { return snapshotRef.get(); }
    public Map<WeaveKey, CompiledTree> trees() { return treesRef.get(); }
    public AetherScheduler scheduler() { return scheduler; }
    public WeavePlayerManager players() { return playerManager; }
    public WeaveProjectionProvider advancements() { return advTracker; }
    public WeaveMenuAndDialogHost ui() { return uiHost; }
    public MessageBundle messages() { return messages; }
    public WeaveTraceRecorder tracer() { return tracer; }
    public PipelineRunner pipelineRunner() { return pipelineRunner; }
    public TriggerDispatcher triggerDispatcher() { return triggerDispatcher; }
    public FxBudget fxBudget() { return fxBudget; }
    public WeaveAddonLoader addonLoader() { return addonLoader; }
    public CastingStanceManager castingStance() { return castingStance; }
    public RuneItemService runeItems() { return runeItems; }
    public RuneForgeService runeForge() { return runeForge; }

    /** Casts the active skill bound to {@code slot} in the player's current loadout ({@code /weave cast <slot>}). */
    public Reply castBoundSlot(Player player, String slot) {
        WeavePlayerManager.Session session = playerManager.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return Reply.error("cmd.player-not-loaded");
        LoadoutSpec active = session.state().loadouts().get(session.state().activeLoadout());
        WeaveKey skillId = active != null ? active.slotBindings().get(slot) : null;
        if (skillId == null) {
            return Reply.error("cmd.slot-empty", "slot", slot);
        }
        CompiledPlayerWeave.BoundBehavior bound = session.compiled().primaryActiveBehavior(skillId);
        if (bound == null) {
            return Reply.error("cmd.slot-cast-no-active", "skill", skillId.asString());
        }
        triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return Reply.silent();
    }

    private void handlePreviewCast(WeaveMenuAndDialogHost.PreviewCastRequest req) {
        Player player = req.player();
        WeavePlayerManager.Session session = playerManager.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshot();
        if (session == null || snap == null) return;
        DisciplineProgress dp = session.state().disciplines().get(req.skill().disciplineId());
        int discLv = dp != null ? dp.level() : 1;
        int masterLv = session.state().masterLevel();
        boolean discount = playerManager.hasAugmentDiscount(snap, session.state());
        var resolved = CompiledPlayerWeave.resolveSkillVars(
                req.skill(), req.level(), 0, discLv, masterLv, discLv, 0);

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
            }
        } catch (UnsupportedOperationException | NoSuchMethodError ignored) {
            // Folia multi-region builds without global getTPS() keep FULL tier by default
        }
    }

    // ---- AetherWeaveApi implementation ----

    @Override public PrimitiveMetadata.StrandRegistry strandRegistry() { return strandRegistry; }
    @Override public Collection<DisciplineDefinition> disciplines() { return snapshot().disciplines().values(); }
    @Override public Optional<DisciplineDefinition> discipline(WeaveKey id) { return Optional.ofNullable(snapshot().discipline(id)); }
    @Override public Collection<SkillDefinition> skills() { return snapshot().skills().values(); }
    @Override public Optional<SkillDefinition> skill(WeaveKey id) { return Optional.ofNullable(snapshot().skill(id)); }
    @Override public Optional<PlayerWeaveView> profile(UUID playerId) { return playerManager.profileView(playerId); }
    @Override public TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId) { return playerManager.learnOrUpgrade(playerId, skillId); }
    @Override public TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade) { return playerManager.unlearn(playerId, skillId, cascade); }
    @Override public TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped) { return playerManager.setEquipped(playerId, skillId, equipped); }
    @Override public void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source) {
        playerManager.grantTempSkill(playerId, skillId, level, remember, duration, source);
    }
    @Override public boolean revokeTempSkill(UUID playerId, WeaveKey skillId) { return playerManager.revokeTempSkill(playerId, skillId); }
    @Override public void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount, String reason) {
        playerManager.grantDisciplineXp(playerId, disciplineId, amount);
    }
    @Override public boolean unlockAugment(UUID playerId, WeaveKey augmentId, int tier) {
        return playerManager.unlockAugment(playerId, augmentId, tier);
    }
    @Override public boolean castSkill(Player player, WeaveKey skillId) {
        WeavePlayerManager.Session session = playerManager.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return false;
        CompiledPlayerWeave.BoundBehavior bound = session.compiled().primaryActiveBehavior(skillId);
        if (bound == null) return false;
        triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return true;
    }
    @Override public boolean castBoundSlot(Player player, int slot) {
        return castingStance != null && castingStance.castSlot(player, slot);
    }
    @Override public @Nullable org.bukkit.inventory.ItemStack createRuneItem(WeaveKey runeOrConduitId, int amount) {
        WeaveRegistrySnapshot snap = snapshot();
        return (runeItems != null && snap != null) ? runeItems.createTileItem(snap, runeOrConduitId, amount) : null;
    }
    @Override public @Nullable com.aether.weave.api.model.LoomModels.AbsorbOutcome absorbRune(UUID playerId, WeaveKey runeOrConduitId, int copies) {
        return playerManager.absorbRune(playerId, runeOrConduitId, copies);
    }
}

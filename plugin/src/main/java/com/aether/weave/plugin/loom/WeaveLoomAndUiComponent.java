package com.aether.weave.plugin.loom;

import com.aether.command.AetherCommands;
import com.aether.command.Reply;
import com.aether.command.argument.SuggestionSource;
import com.aether.command.bridge.AetherCommandBridge;
import com.aether.item.CustomContentReloadBridge;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.registry.StudioManifestHub;
import com.aether.runtime.studio.StudioDevBridgeRegistry;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.trigger.meta.TriggerManifestContributor;
import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.FoldOptimizer;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.engine.fold.LoomPatchBinder;
import com.aether.weave.plugin.AetherWeavePlugin;
import com.aether.weave.plugin.WeaveApiImpl;
import com.aether.weave.plugin.command.WeaveCommand;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.SpiWeaveServicesAdapter;
import com.aether.weave.plugin.fold.WeaveFoldComponent;
import com.aether.weave.plugin.hook.WeavePlaceholderHook;
import com.aether.weave.plugin.player.AdvancementSignalService;
import com.aether.weave.plugin.player.PlayerLifecycleBus;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import com.aether.weave.plugin.studio.WeaveStudioManifestContributor;
import com.aether.weave.plugin.trigger.ChargeStateMachine;
import com.aether.weave.plugin.trigger.TriggerDispatcher;
import com.aether.weave.plugin.trigger.WeaveTriggerComponent;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.ServicePriority;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Autonomous component owning the UI/Dialog host, Casting Stance, Rune Item &amp; Forge services,
 * public {@link AetherWeaveApi} registration, commands, PlaceholderAPI hook, Studio bridge, and auto-save.
 */
public final class WeaveLoomAndUiComponent
        implements ComponentLifecycle.Enableable, ComponentLifecycle.PostEnableable, ComponentLifecycle.ReloadableComponent {

    private final AetherWeavePlugin plugin;
    private ContentRegistryService content;
    private PlayerSessionStore sessions;
    private ProgressionService progression;
    private WeaveFoldComponent foldComponent;
    private FoldRuntime foldRuntime;
    private SpiWeaveServicesAdapter spiServices;
    private WeaveTriggerComponent triggerComponent;
    private TriggerDispatcher triggerDispatcher;
    private ChargeStateMachine chargeMachine;
    private NoveltyXpTracker noveltyXp;

    private WeaveMenuAndDialogHost uiHost;
    private CastingStanceManager castingStance;
    private RuneItemService runeItems;
    private RuneForgeService runeForge;
    private LoomBlockListener loomBlockListener;

    public WeaveLoomAndUiComponent(AetherWeavePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void enable(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        this.sessions = ctx.get(PlayerSessionStore.class);
        SkillTransactionService skillTx = ctx.get(SkillTransactionService.class);
        this.progression = ctx.get(ProgressionService.class);
        PlayerLifecycleBus bus = ctx.get(PlayerLifecycleBus.class);
        WeaveProjectionProvider advTracker = ctx.get(WeaveProjectionProvider.class);
        AdvancementSignalService advSignals = ctx.get(AdvancementSignalService.class);
        this.foldComponent = ctx.get(WeaveFoldComponent.class);
        this.foldRuntime = ctx.get(FoldRuntime.class);
        this.spiServices = ctx.get(SpiWeaveServicesAdapter.class);
        this.triggerComponent = ctx.get(WeaveTriggerComponent.class);
        this.triggerDispatcher = ctx.get(TriggerDispatcher.class);
        this.chargeMachine = ctx.get(ChargeStateMachine.class);
        this.noveltyXp = ctx.get(NoveltyXpTracker.class);

        Path dataDir = plugin.getDataFolder().toPath();
        this.uiHost = ctx.track(new WeaveMenuAndDialogHost(
                plugin, dataDir, content.configManager(), content::openDefaultResource, content.messages(),
                sessions, skillTx, progression, advTracker,
                content::snapshot, content::trees, content::messages,
                content.iconCache(), plugin.getSLF4JLogger()
        ));
        this.castingStance = ctx.track(new CastingStanceManager(
                sessions, triggerDispatcher, content.hud(), content::snapshot, content::messages));
        this.runeItems = new RuneItemService(
                plugin, sessions, content.hud(), content::snapshot, content::messages);
        this.runeForge = new RuneForgeService(sessions, runeItems, advSignals);
        this.loomBlockListener = new LoomBlockListener(uiHost::openLoom);

        uiHost.attachLoomServices(runeItems, runeForge, castingStance);
        content.bootConfig().applyHudAndLoom(
                content.hud(), castingStance, chargeMachine, loomBlockListener, runeItems, uiHost);
        ctx.registerListener(castingStance);
        ctx.registerListener(runeItems);
        ctx.registerListener(loomBlockListener);

        ctx.track(CustomContentReloadBridge.attach(plugin, _ -> {
            content.iconCache().clear();
            advTracker.invalidateCaches();
        }));
        ctx.track(bus.onUiRefresh(uiHost::notifyViewerChanged));
        ctx.track(bus.onUiForget(uiHost::forgetViewer));
        ctx.track(bus.onPulse((player, session) -> {
            WeaveRegistrySnapshot cur = content.snapshot();
            if (cur != null) castingStance.tickPlayer(player, session, cur);
        }));
        uiHost.setPreviewCastHandler(this::handlePreviewCast);

        ctx.register(WeaveMenuAndDialogHost.class, uiHost);
        ctx.register(CastingStanceManager.class, castingStance);
        ctx.register(RuneItemService.class, runeItems);
        ctx.register(RuneForgeService.class, runeForge);

        AetherWeaveApi api = new WeaveApiImpl(
                content, sessions, skillTx, progression, triggerDispatcher, castingStance, runeItems);
        ctx.exportToBukkit(AetherWeaveApi.class, api, ServicePriority.Normal);
    }

    @Override
    public void postEnable(ComponentContext ctx) {
        WeaveRegistrySnapshot snap = content.snapshot();
        ctx.track(new WeavePlaceholderHook(
                plugin, sessions, progression, content::snapshot, castingStance, noveltyXp));
        registerCommands();
        ctx.track(StudioDevBridgeRegistry.sharedOrLocal(plugin).register(plugin,
                StudioDevBridgeRegistry.PluginEndpoint.builder(plugin.getName())
                        .reloadHandler(_ -> {
                            var report = content.reloadAll();
                            return report.success()
                                    ? StudioDevBridgeRegistry.ReloadOutcome.success("Reloaded " + report.skills() + " skills")
                                    : StudioDevBridgeRegistry.ReloadOutcome.failure(report.summary());
                        })
                        .dialogPreviewer(uiHost::previewDialogYaml)
                        .menuPreviewer(uiHost::previewMenuYaml)
                        .dialogIds(uiHost::dialogIds)
                        .menuIds(uiHost::menuIds)
                        .build()));
        ctx.registerListener(new Listener() {
            @EventHandler
            public void onServerLoad(ServerLoadEvent event) {
                exportStudioManifest();
            }
        });

        try {
            content.exportSchemas();
        } catch (IOException ex) {
            plugin.getSLF4JLogger().warn("Could not auto-export .schema files: {}", ex.getMessage());
        }

        long saveSec = snap.settings().autoSaveSeconds();
        ctx.scheduler().runAsyncTimer(_ -> sessions.flushDirtyBatchAsync(256), saveSec, saveSec, TimeUnit.SECONDS);

        for (Player p : Bukkit.getOnlinePlayers()) {
            sessions.loadOnlinePlayer(p);
        }

        ctx.registerDiagnostics("engine", () -> {
            WeaveRegistrySnapshot cur = content.snapshot();
            return Map.of(
                    "disciplines", cur == null ? 0 : cur.disciplines().size(),
                    "skills", cur == null ? 0 : cur.skills().size(),
                    "runes", cur == null ? 0 : cur.runes().size(),
                    "addons", content.bootAddonPacks()
            );
        });

        var summary = triggerComponent.bootBindSummary();
        plugin.getSLF4JLogger().info(
                "AetherWeave enabled: {} disciplines, {} skills, {} runes, {} event channel(s), {} addon pack(s) ({} trigger adapter(s)), {} mapped event(s).",
                snap.disciplines().size(), snap.skills().size(), snap.runes().size(),
                summary.bukkitChannels(), content.bootAddonPacks(), summary.addonAdapters(), summary.mappedEvents()
        );
    }

    @Override
    public ReloadPrepared prepareReload() {
        return ReloadPrepared.of(
                () -> {
                    try {
                        uiHost.reload();
                    } catch (RuntimeException ex) {
                        plugin.getSLF4JLogger().warn("UI reload reported errors (previous menus preserved): {}", ex.getMessage());
                    }
                    var staged = content.stagedReload();
                    if (staged != null) {
                        staged.config().applyHudAndLoom(
                                content.hud(), castingStance, chargeMachine, loomBlockListener, runeItems, uiHost);
                    }
                },
                () -> {
                    var staged = content.stagedReload();
                    if (staged == null) return;
                    try {
                        content.exportSchemas();
                    } catch (IOException ex) {
                        plugin.getSLF4JLogger().warn("Failed refreshing JSON Schemas: {}", ex.getMessage());
                    }
                    exportStudioManifest();
                    WeaveRegistrySnapshot next = staged.snapshot();
                    Bukkit.getPluginManager().callEvent(new WeaveEvents.ReloadEvent(
                            next.disciplines().size(), next.skills().size(), next.runes().size()));
                    content.recordReloadReport(new AetherWeavePlugin.ReloadReport(
                            true, next.disciplines().size(), next.skills().size(), next.runes().size(),
                            staged.warnings(), 0, System.currentTimeMillis() - staged.startMs(), ""));
                }
        );
    }

    public Reply castBoundSlot(Player player, String slot) {
        PlayerSession session = sessions.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return Reply.error("cmd.player-not-loaded");
        LoadoutSpec active = session.state().loadouts().get(session.state().activeLoadout());
        WeaveKey skillId = active != null ? active.slotBindings().get(slot) : null;
        if (skillId == null) return Reply.error("cmd.slot-empty", "slot", slot);
        SkillCastBinding bound = session.compiled().directSkillCast(skillId);
        if (bound == null) return Reply.error("cmd.slot-cast-no-active", "skill", skillId.asString());
        triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return Reply.silent();
    }

    public void exportStudioManifest() {
        try {
            StudioManifestHub.sharedOrLocal(plugin).export(
                    plugin.getDataFolder().toPath(),
                    plugin.getName(),
                    plugin.getPluginMeta().getVersion(),
                    new TriggerManifestContributor(null, spiServices.actionRegistry()),
                    new WeaveStudioManifestContributor(content.foldRegistry(), content.strandRegistry(), content.snapshot(), uiHost)
            );
        } catch (IOException ex) {
            plugin.getSLF4JLogger().warn("Failed exporting AetherStudio manifest: {}", ex.getMessage());
        }
    }

    private void handlePreviewCast(WeaveMenuAndDialogHost.PreviewCastRequest req) {
        Player player = req.player();
        PlayerSession session = sessions.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = content.snapshot();
        if (session == null || snap == null) return;
        var sk = req.skill().asSkill();
        DisciplineProgress dp = sk != null ? session.state().disciplines().get(sk.disciplineId()) : null;
        int discLv = dp != null ? dp.level() : 1;
        int masterLv = session.state().masterLevel();
        List<LoomPatchBinder.AppliedRune> runes = req.augments().stream()
                .map(r -> new LoomPatchBinder.AppliedRune(r, 1, false)).toList();
        var input = new AetherFoldCompiler.ActiveModuleInput(req.skill(), 0, req.level(), discLv, false, runes);
        var facts = new FoldOptimizer.ProfileFacts(
                masterLv, 0, Map.of(req.skill().id(), req.level()),
                sk != null ? Map.of(sk.disciplineId(), discLv) : Map.of(),
                Set.of(), Set.of(), Set.of(), Map.of()
        );
        CompiledPlayerBrain previewBrain = AetherFoldCompiler.compileBrain(
                snap.generation(), 0L, player.getWorld().getName(),
                List.of(input), List.of(), null, facts, snap.slots(), foldComponent.compileSupport());
        SkillCastBinding cast = previewBrain.directSkillCast(req.skill().id());
        if (cast != null) {
            foldRuntime.executeTrigger(player, session, snap, cast.trigger(), new TriggerPayload(player, "preview"));
            content.messages().sendArgs(player, "preview.cast-sent", "skill", req.skill().id().asString(), "level", req.level());
            return;
        }
        content.messages().send(player, "preview.no-behavior");
    }

    private void registerCommands() {
        AetherCommands commands = AetherCommands.builder(plugin)
                .messages(AetherCommandBridge.messages(content.messages()))
                .build();
        commands.registerSuggester("core", "weave:disciplines", SuggestionSource.strings(_ ->
                content.snapshot().disciplines().keySet().stream().map(WeaveKey::key).toList()));
        commands.registerSuggester("core", "weave:skills", SuggestionSource.strings(_ ->
                content.snapshot().skills().keySet().stream().map(WeaveKey::asString).toList()));
        commands.registerSuggester("core", "weave:augments", SuggestionSource.strings(_ -> {
            List<String> out = new ArrayList<>();
            content.snapshot().runes().keySet().forEach(k -> out.add(k.asString()));
            content.snapshot().conduits().keySet().forEach(k -> out.add(k.asString()));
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
}

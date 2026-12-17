package com.aether.weave.plugin.ui;

import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogModule;
import com.aether.gui.menu.ContextKey;
import com.aether.gui.menu.DeclarativeMenuHost;
import com.aether.gui.menu.KeyedAetherSignal;
import com.aether.gui.menu.MenuSession;
import com.aether.gui.menu.SparrowItems;
import com.aether.item.CustomItemRegistry;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.CellKind;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/**
 * Dual-track interactive UI coordinator wiring SparrowUI declarative menus and Paper native dialogs.
 * Delegates action registration to {@link WeaveMenuActionBinder} and Loom/confirmation dialogs to {@link LoomDialogController}.
 */
public final class WeaveMenuAndDialogHost implements AutoCloseable {

    public record PreviewCastRequest(Player player, FoldModule skill, int level, List<FoldModule> augments) {}

    static final ContextKey<WeaveKey> KEY_DISCIPLINE = ContextKey.of("weave:discipline", WeaveKey.class);
    static final ContextKey<WeaveKey> KEY_SKILL = ContextKey.of("weave:skill", WeaveKey.class);
    static final ContextKey<String> KEY_LOADOUT = ContextKey.of("weave:loadout", String.class);
    static final ContextKey<String> KEY_BIND_SLOT = ContextKey.of("weave:bind-slot", String.class);
    static final ContextKey<GridPos> KEY_LOOM_POS = ContextKey.of("weave:loom-pos", GridPos.class);
    static final ContextKey<WeaveKey> KEY_RECIPE = ContextKey.of("weave:recipe", WeaveKey.class);

    private final Plugin plugin;
    private final Logger logger;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final IconPrototypeCache iconCache;
    private final SparrowItems.ViewerRevisionTracker viewerRevision = new SparrowItems.ViewerRevisionTracker();
    private final ConcurrentHashMap<UUID, GridPos> inspectedRunePos = new ConcurrentHashMap<>();
    private final DeclarativeMenuHost menuHost;
    private final DeclarativeDialogHost dialogHost;
    private final LoomDialogController loomDialogs;
    private final WeaveDialogViews.HostCallbacks dialogCallbacks;
    private volatile @Nullable Consumer<PreviewCastRequest> previewCastHandler;
    private volatile @Nullable RuneItemService runeItems;
    private volatile @Nullable RuneForgeService runeForge;
    private volatile @Nullable CastingStanceManager castingStance;
    private volatile String iconLocked = "GRAY_STAINED_GLASS_PANE";
    private volatile String iconEmpty = "LIGHT_GRAY_STAINED_GLASS_PANE";
    private volatile String iconEnergized = "WHITE_STAINED_GLASS_PANE";
    private volatile String iconHub = "CYAN_STAINED_GLASS_PANE";
    private volatile String iconOverload = "ORANGE_STAINED_GLASS_PANE";
    private volatile String iconPreview = "LIME_STAINED_GLASS_PANE";

    public WeaveMenuAndDialogHost(
            Plugin plugin,
            Path dataDir,
            ConfigManager configManager,
            ResourceProvider resourceProvider,
            MessageBundle messages,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            ProgressionService progression,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<Map<WeaveKey, CompiledTree>> treesSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache,
            Logger logger
    ) {
        this.plugin = plugin;
        this.logger = logger;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.snapshotSupplier = snapshotSupplier;
        this.treesSupplier = treesSupplier;
        this.messagesSupplier = messagesSupplier;
        this.iconCache = iconCache;
        this.dialogCallbacks = new WeaveDialogViews.HostCallbacks() {
            @Override public void openTree(Player player, WeaveKey disciplineId) { WeaveMenuAndDialogHost.this.openTree(player, disciplineId); }
            @Override public void openDetail(Player player, WeaveKey skillId) { openSkillDetailDialog(player, skillId); }
            @Override public void openSocketBench(Player player, WeaveKey skillId) { openSocketBenchDialog(player, skillId); }
            @Override public void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult result) {
                WeaveMenuAndDialogHost.this.sendTxResult(player, skillId, result);
            }
        };

        this.loomDialogs = new LoomDialogController(this, sessions, skillTx, progression, snapshotSupplier, messagesSupplier);
        WeaveMenuSourceRegistrar sourceRegistrar = new WeaveMenuSourceRegistrar(this, sessions, skillTx, snapshotSupplier, treesSupplier, messagesSupplier, iconCache);
        WeaveMenuActionBinder actionBinder = new WeaveMenuActionBinder(this, loomDialogs, sessions, skillTx, progression, advTracker, snapshotSupplier, messagesSupplier);
        WeaveDialogActionRegistrar dialogActionRegistrar = new WeaveDialogActionRegistrar(this, sessions, skillTx, progression, advTracker, snapshotSupplier, messagesSupplier);

        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages, messages::resolveLocale)
                .menusDirectory(
                        dataDir.resolve("menus"), configManager, resourceProvider,
                        List.of("menus/hub.yml", "menus/tree.yml", "menus/loadouts.yml", "menus/bindings.yml", "menus/loom.yml", "menus/forge.yml")
                )
                .install(sourceRegistrar::registerAll, actionBinder::registerAll)
                .buildAndLoad();

        this.dialogHost = DialogModule.host(plugin, dataDir.resolve("dialogs"), messages);
        dialogActionRegistrar.registerAll(this.dialogHost.registry());
        ConfigDiagnostics dDiag = this.dialogHost.reload();
        if (dDiag.hasErrors()) logger.warn("Dialog diagnostics on startup:\n{}", dDiag.formatAll());
    }

    public void notifyViewerChanged(UUID playerId) { viewerRevision.markDirty(playerId); }
    public void forgetViewer(UUID playerId) {
        viewerRevision.clear(playerId);
        inspectedRunePos.remove(playerId);
    }
    public void setPreviewCastHandler(@Nullable Consumer<PreviewCastRequest> handler) { this.previewCastHandler = handler; }

    DeclarativeDialogHost dialogHost() { return dialogHost; }
    @Nullable Consumer<PreviewCastRequest> previewCastHandler() { return previewCastHandler; }
    @Nullable RuneItemService runeItems() { return runeItems; }
    @Nullable RuneForgeService runeForge() { return runeForge; }
    KeyedAetherSignal<UUID, Long> viewerSignal() { return viewerRevision.signal(); }
    @Nullable GridPos inspectedRunePos(UUID playerId) { return inspectedRunePos.get(playerId); }
    void setInspectedRunePos(UUID playerId, GridPos pos) { inspectedRunePos.put(playerId, pos); }
    void clearInspectedRunePos(UUID playerId) { inspectedRunePos.remove(playerId); }
    void removeInspectedRunePos(UUID playerId, GridPos pos) { inspectedRunePos.remove(playerId, pos); }
    ItemStack buildLockedIcon() { return buildCellIcon(iconLocked, Material.GRAY_STAINED_GLASS_PANE); }

    ItemStack buildEmptyCellIcon(CellKind kind, boolean inFocusRange, boolean energized) {
        if (inFocusRange) return buildCellIcon(iconPreview, Material.LIME_STAINED_GLASS_PANE);
        return switch (kind) {
            case HUB -> buildCellIcon(iconHub, Material.CYAN_STAINED_GLASS_PANE);
            case OVERLOAD -> buildCellIcon(iconOverload, Material.ORANGE_STAINED_GLASS_PANE);
            case NORMAL -> energized
                    ? buildCellIcon(iconEnergized, Material.WHITE_STAINED_GLASS_PANE)
                    : buildCellIcon(iconEmpty, Material.LIGHT_GRAY_STAINED_GLASS_PANE);
        };
    }

    public void attachLoomServices(RuneItemService runeItems, RuneForgeService runeForge, CastingStanceManager castingStance) {
        this.runeItems = runeItems;
        this.runeForge = runeForge;
        this.castingStance = castingStance;
    }

    public void configureLoomCellIcons(
            @Nullable String locked, @Nullable String empty, @Nullable String energized,
            @Nullable String hub, @Nullable String overload, @Nullable String preview
    ) {
        if (locked != null && !locked.isBlank()) this.iconLocked = locked.trim();
        if (empty != null && !empty.isBlank()) this.iconEmpty = empty.trim();
        if (energized != null && !energized.isBlank()) this.iconEnergized = energized.trim();
        if (hub != null && !hub.isBlank()) this.iconHub = hub.trim();
        if (overload != null && !overload.isBlank()) this.iconOverload = overload.trim();
        if (preview != null && !preview.isBlank()) this.iconPreview = preview.trim();
    }

    private static ItemStack buildCellIcon(String spec, Material fallback) {
        if (spec != null && !spec.isBlank()) {
            if (CustomItemRegistry.hasPrefix(spec)) {
                ItemStack custom = CustomItemRegistry.build(spec);
                if (custom != null && !custom.getType().isAir()) return custom;
            }
            Material mat = Material.matchMaterial(spec.trim().toUpperCase(Locale.ROOT));
            if (mat != null && mat.isItem()) return new ItemStack(mat);
        }
        return new ItemStack(fallback);
    }

    public boolean openLoom(Player player) {
        if (sessions.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        inspectedRunePos.remove(player.getUniqueId());
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = sessions.session(p.getUniqueId());
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    if (s == null || snap == null) return;
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(p);
                    var cb = LoomGridCompiler.compile(snap, s.state().toView());
                    sink.var("load_used", cb.loadUsed());
                    sink.var("load_max", cb.maxLoad());
                    sink.var("master_level", s.state().masterLevel());
                    sink.var("active_loadout", s.state().activeLoadout());
                    sink.var("loom_dust", s.state().loomDust());
                    sink.var("owned_runes", s.state().runes().size());
                    String resName = cb.activeResonance() != null
                            ? WeaveTextHelper.resolveMarkup(msgs, loc, cb.activeResonance().baseDisplay().name())
                            : msg(msgs, loc, "ui.loom.resonance-none", "<#64748b>Inactive</#64748b>");
                    sink.parsedVar("active_resonance", resName);
                    sink.var("eligible_resonances", cb.eligibleResonances().size());
                    String onLabel = msg(msgs, loc, "ui.common.state-on", "ON");
                    String offLabel = msg(msgs, loc, "ui.common.state-off", "OFF");
                    sink.var("auto_exit", s.state().stancePrefs().autoExitAfterCast() ? onLabel : offLabel);
                    sink.var("shift_f", s.state().stancePrefs().toggleOnShiftSwap() ? onLabel : offLabel);
                })
                .build();
        return menuHost.open("loom", player, ms);
    }

    public boolean openForge(Player player) {
        if (sessions.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = sessions.session(p.getUniqueId());
                    if (s == null) return;
                    sink.var("loom_dust", s.state().loomDust());
                    sink.var("exp_level", p.getLevel());
                })
                .build();
        return menuHost.open("forge", player, ms);
    }

    public Set<String> dialogIds() { return dialogHost.registry().dialogIds(); }
    public Set<String> dialogActionIds() { return dialogHost.registry().actionHandlerIds(); }
    public Set<String> menuIds() { return menuHost.registry().menuIds(); }

    public void previewDialogYaml(Player player, String id, String yamlContent, Map<String, Object> variables) {
        player.showDialog(dialogHost.registry().previewYaml(id, yamlContent, player,
                messagesSupplier.get().resolveLocale(player), variables));
    }

    public void previewMenuYaml(Player player, String id, String yamlContent) {
        menuHost.registry().compileDraftYaml(id, yamlContent).open(player, MenuSession.EMPTY);
    }

    public void reload() {
        menuHost.reload();
        ConfigDiagnostics dDiag = dialogHost.reload();
        if (dDiag.hasErrors()) logger.warn("Dialog reload diagnostics:\n{}", dDiag.formatAll());
    }

    public boolean openHub(Player player) {
        if (sessions.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = sessions.session(p.getUniqueId());
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    if (s == null || snap == null) return;
                    sink.var("master_level", s.state().masterLevel());
                    sink.var("global_points", s.state().globalPoints());
                    sink.var("cap_used", LearningTransactionEngine.usedCapacity(snap, s.state(), null));
                    sink.var("cap_max", LearningTransactionEngine.maxCapacity(snap, s.state(), null));
                    sink.var("active_loadout", s.state().activeLoadout());
                })
                .build();
        return menuHost.open("hub", player, ms);
    }

    public boolean openTree(Player player, WeaveKey disciplineId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        DisciplineDefinition disc = snap != null ? snap.discipline(disciplineId) : null;
        if (disc == null) {
            messagesSupplier.get().sendArgs(player, "cmd.unknown-discipline", "discipline", disciplineId.asString());
            return false;
        }
        MenuSession ms = MenuSession.builder()
                .attr(KEY_DISCIPLINE, disciplineId)
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = sessions.session(p.getUniqueId());
                    WeaveRegistrySnapshot cur = snapshotSupplier.get();
                    if (s == null || cur == null) return;
                    DisciplineDefinition dd = cur.discipline(disciplineId);
                    if (dd == null) return;
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(p);
                    DisciplineProgress dp = s.state().disciplines().get(disciplineId);
                    int dLv = dp != null ? dp.level() : 1;
                    int dPts = dp != null ? dp.spendablePoints() : 0;
                    int gPts = s.state().globalPoints();
                    BudgetMode mode = dd.effectiveBudgetMode(cur.settings().defaultBudgetMode());
                    WeaveKey capScope = dd.capacityFormula() != null ? dd.id() : null;
                    sink.parsedVar("discipline_name", WeaveTextHelper.resolveMarkup(msgs, loc, dd.display().name()));
                    sink.var("disc_level", dLv);
                    sink.var("points", dPts + gPts);
                    sink.var("global_points", gPts);
                    sink.parsedVar("budget_mode", SkillCardFormatter.budgetModeLabel(msgs, loc, mode));
                    sink.var("cap_used", LearningTransactionEngine.usedCapacity(cur, s.state(), capScope));
                    sink.var("cap_max", LearningTransactionEngine.maxCapacity(cur, s.state(), capScope != null ? dd : null));
                })
                .build();
        return menuHost.open("tree", player, ms);
    }

    public boolean openLoadouts(Player player) {
        return menuHost.open("loadouts", player, MenuSession.builder().viewerSignal(viewerRevision.signal()).build());
    }

    public boolean openBindings(Player player) {
        return menuHost.open("bindings", player, MenuSession.builder().viewerSignal(viewerRevision.signal()).build());
    }

    public void openSkillDetailDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var s = sessions.session(player.getUniqueId());
        if (snap == null || s == null) return;
        FoldModule skill = snap.skill(skillId);
        if (skill == null || skill.asSkill() == null) return;
        WeaveDialogViews.openSkillDetail(
                dialogHost, snap, treesSupplier.get().get(skill.asSkill().disciplineId()),
                messagesSupplier.get(), skillTx, s, player, skill, iconCache, dialogCallbacks);
    }

    public void openPreferenceDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var s = sessions.session(player.getUniqueId());
        if (snap == null || s == null) return;
        FoldModule skill = snap.skill(skillId);
        SkillProgress sp = s.state().skills().get(skillId);
        if (skill == null || sp == null) return;
        WeaveDialogViews.openPreferences(plugin, messagesSupplier.get(), skillTx, skill, sp, player, dialogCallbacks);
    }

    public void openSocketBenchDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var s = sessions.session(player.getUniqueId());
        if (snap == null || s == null) return;
        FoldModule skill = snap.skill(skillId);
        SkillProgress sp = s.state().skills().get(skillId);
        if (skill == null || sp == null || sp.learnedLevel() <= 0) return;
        WeaveDialogViews.openSocketBench(dialogHost, snap, messagesSupplier.get(), skillTx, s, skill, sp, player, dialogCallbacks);
    }

    public void openPreviewDialog(Player player, WeaveKey skillId, int level, List<WeaveKey> augmentIds) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null) return;
        FoldModule skill = snap.skill(skillId);
        if (skill == null) {
            messagesSupplier.get().sendArgs(player, "cmd.unknown-skill", "skill", skillId.asString());
            return;
        }
        WeaveDialogViews.openPreview(dialogHost, snap, messagesSupplier.get(), sessions, skillTx, player, skill, level, augmentIds, previewCastHandler);
    }

    List<Map<String, Object>> buildLoomPickerRows(Player p, GridPos pos) { return loomDialogs.buildLoomPickerRows(p, pos); }
    void openRespecConfirmDialog(Player player, WeaveKey skillId) { loomDialogs.openRespecConfirmDialog(player, skillId); }
    void openDeleteLoadoutConfirmDialog(Player player, String loadoutId) { loomDialogs.openDeleteLoadoutConfirmDialog(player, loadoutId); }

    void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult res) {
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(player);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        List<Object> kv = new ArrayList<>();
        kv.add("level"); kv.add(String.valueOf(res.newLevel()));
        kv.add("points"); kv.add(String.valueOf(Math.abs(res.pointsDelta())));
        if (skillId != null && snap != null) {
            FoldModule sd = snap.skill(skillId);
            if (sd != null) {
                kv.add("skill");
                kv.add(WeaveTextHelper.resolveMarkup(msgs, loc, sd.baseDisplay().name()));
            }
        }
        res.placeholders().forEach((k, v) -> { kv.add(k); kv.add(v); });
        msgs.sendArgs(player, res.messageKey(), kv.toArray());
    }

    @Override
    public void close() {
        viewerRevision.clearAll();
        dialogHost.close();
    }
}

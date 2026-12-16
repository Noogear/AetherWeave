package com.aether.weave.plugin.ui;

import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogModule;
import com.aether.dialog.DialogSession;
import com.aether.gui.menu.ActionContext;
import com.aether.gui.menu.ContextKey;
import com.aether.gui.menu.DeclarativeMenuHost;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.gui.menu.SparrowItems;
import com.aether.item.CustomItemRegistry;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.AugmentSummaryFormatter.msg;

/**
 * Dual-track interactive UI coordinator wiring SparrowUI declarative menus and
 * Paper 26.3 native dialog views ({@link WeaveDialogViews}) atop {@link SkillCardFormatter}.
 */
public final class WeaveMenuAndDialogHost implements AutoCloseable {

    public record PreviewCastRequest(Player player, SkillDefinition skill, int level, List<AugmentDefinition> augments) {}

    static final ContextKey<WeaveKey> KEY_DISCIPLINE = ContextKey.of("weave:discipline", WeaveKey.class);
    static final ContextKey<WeaveKey> KEY_SKILL = ContextKey.of("weave:skill", WeaveKey.class);
    static final ContextKey<String> KEY_LOADOUT = ContextKey.of("weave:loadout", String.class);
    static final ContextKey<String> KEY_BIND_SLOT = ContextKey.of("weave:bind-slot", String.class);
    static final ContextKey<GridPos> KEY_LOOM_POS = ContextKey.of("weave:loom-pos", GridPos.class);
    static final ContextKey<WeaveKey> KEY_RECIPE = ContextKey.of("weave:recipe", WeaveKey.class);

    private final Plugin plugin;
    private final Logger logger;
    private final WeavePlayerManager players;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final IconPrototypeCache iconCache;
    private final SparrowItems.ViewerRevisionTracker viewerRevision = new SparrowItems.ViewerRevisionTracker();
    private final java.util.concurrent.ConcurrentHashMap<UUID, GridPos> inspectedRunePos = new java.util.concurrent.ConcurrentHashMap<>();
    private final DeclarativeMenuHost menuHost;
    private final DeclarativeDialogHost dialogHost;
    private final WeaveMenuSourceRegistrar sourceRegistrar;
    private final WeaveDialogActionRegistrar dialogActionRegistrar;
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
            WeavePlayerManager players,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<Map<WeaveKey, CompiledTree>> treesSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache,
            Logger logger
    ) {
        this.plugin = plugin;
        this.logger = logger;
        this.players = players;
        this.advTracker = advTracker;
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

        this.sourceRegistrar = new WeaveMenuSourceRegistrar(this, players, snapshotSupplier, treesSupplier, messagesSupplier, iconCache);
        this.dialogActionRegistrar = new WeaveDialogActionRegistrar(this, players, advTracker, snapshotSupplier, messagesSupplier);
        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages, messages::resolveLocale)
                .menusDirectory(
                        dataDir.resolve("menus"),
                        configManager,
                        resourceProvider,
                        List.of("menus/hub.yml", "menus/tree.yml", "menus/loadouts.yml", "menus/bindings.yml", "menus/loom.yml", "menus/forge.yml")
                )
                .install(this.sourceRegistrar::registerAll, this::registerMenuActions)
                .buildAndLoad();

        this.dialogHost = DialogModule.host(plugin, dataDir.resolve("dialogs"), messages);
        this.dialogActionRegistrar.registerAll(this.dialogHost.registry());
        ConfigDiagnostics dDiag = this.dialogHost.reload();
        if (dDiag.hasErrors()) {
            logger.warn("Dialog diagnostics on startup:\n{}", dDiag.formatAll());
        }
    }

    public void notifyViewerChanged(UUID playerId) { viewerRevision.markDirty(playerId); }
    public void forgetViewer(UUID playerId) {
        viewerRevision.clear(playerId);
        inspectedRunePos.remove(playerId);
    }
    public void setPreviewCastHandler(@Nullable Consumer<PreviewCastRequest> handler) { this.previewCastHandler = handler; }

    @Nullable Consumer<PreviewCastRequest> previewCastHandler() { return previewCastHandler; }
    @Nullable RuneItemService runeItems() { return runeItems; }
    @Nullable RuneForgeService runeForge() { return runeForge; }
    com.aether.gui.menu.KeyedAetherSignal<UUID, Long> viewerSignal() { return viewerRevision.signal(); }
    @Nullable GridPos inspectedRunePos(UUID playerId) { return inspectedRunePos.get(playerId); }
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
            @Nullable String locked,
            @Nullable String empty,
            @Nullable String energized,
            @Nullable String hub,
            @Nullable String overload,
            @Nullable String preview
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
        if (players.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        inspectedRunePos.remove(player.getUniqueId());
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = players.session(p.getUniqueId());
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
                            ? WeaveTextHelper.resolveMarkup(msgs, loc, cb.activeResonance().display().name())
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
        if (players.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = players.session(p.getUniqueId());
                    if (s == null) return;
                    sink.var("loom_dust", s.state().loomDust());
                    sink.var("exp_level", p.getLevel());
                })
                .build();
        return menuHost.open("forge", player, ms);
    }

    public java.util.Set<String> dialogIds() { return dialogHost.registry().dialogIds(); }
    public java.util.Set<String> dialogActionIds() { return dialogHost.registry().actionHandlerIds(); }
    public java.util.Set<String> menuIds() { return menuHost.registry().menuIds(); }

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
        if (dDiag.hasErrors()) {
            logger.warn("Dialog reload diagnostics:\n{}", dDiag.formatAll());
        }
    }

    public boolean openHub(Player player) {
        if (players.session(player.getUniqueId()) == null) {
            messagesSupplier.get().send(player, "cmd.player-not-loaded");
            return false;
        }
        MenuSession ms = MenuSession.builder()
                .viewerSignal(viewerRevision.signal())
                .liveVars((p, sink) -> {
                    var s = players.session(p.getUniqueId());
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
                    var s = players.session(p.getUniqueId());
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
        var s = players.session(player.getUniqueId());
        if (snap == null || s == null) return;
        SkillDefinition skill = snap.skill(skillId);
        if (skill == null) return;
        WeaveDialogViews.openSkillDetail(
                dialogHost, snap, treesSupplier.get().get(skill.disciplineId()),
                messagesSupplier.get(), players, s, player, skill, iconCache, dialogCallbacks);
    }

    public void openPreferenceDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var s = players.session(player.getUniqueId());
        if (snap == null || s == null) return;
        SkillDefinition skill = snap.skill(skillId);
        SkillProgress sp = s.state().skills().get(skillId);
        if (skill == null || sp == null) return;
        WeaveDialogViews.openPreferences(plugin, messagesSupplier.get(), players, skill, sp, player, dialogCallbacks);
    }

    public void openSocketBenchDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        var s = players.session(player.getUniqueId());
        if (snap == null || s == null) return;
        SkillDefinition skill = snap.skill(skillId);
        SkillProgress sp = s.state().skills().get(skillId);
        if (skill == null || sp == null || sp.learnedLevel() <= 0) return;
        WeaveDialogViews.openSocketBench(dialogHost, snap, messagesSupplier.get(), players, s, skill, sp, player, dialogCallbacks);
    }

    public void openPreviewDialog(Player player, WeaveKey skillId, int level, List<WeaveKey> augmentIds) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null) return;
        SkillDefinition skill = snap.skill(skillId);
        if (skill == null) {
            messagesSupplier.get().sendArgs(player, "cmd.unknown-skill", "skill", skillId.asString());
            return;
        }
        WeaveDialogViews.openPreview(dialogHost, snap, messagesSupplier.get(), players, player, skill, level, augmentIds, previewCastHandler);
    }

    private void registerMenuActions(MenuRegistry registry) {
        registry.registerAction("weave:open-hub", (ActionContext ctx) -> openHub(ctx.player()));
        registry.registerAction("weave:open-loom", (ActionContext ctx) -> openLoom(ctx.player()));
        registry.registerAction("weave:open-forge", (ActionContext ctx) -> openForge(ctx.player()));
        registry.registerAction("weave:open-loadouts", (ActionContext ctx) -> openLoadouts(ctx.player()));
        registry.registerAction("weave:open-bindings", (ActionContext ctx) -> openBindings(ctx.player()));
        registry.registerAction("weave:loom-cell", (ActionContext ctx) -> handleLoomCellClick(ctx));
        registry.registerAction("weave:loom-auto", (ActionContext ctx) -> {
            Player p = ctx.player();
            inspectedRunePos.remove(p.getUniqueId());
            var s = players.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return;
            LoomBoardSpec rec = LoomGridCompiler.recommendBoard(snap, s.state());
            sendTxResult(p, null, players.applyLoomBoard(p, rec, false));
        });
        registry.registerAction("weave:loom-clear", (ActionContext ctx) -> {
            Player p = ctx.player();
            inspectedRunePos.remove(p.getUniqueId());
            sendTxResult(p, null, players.applyLoomBoard(p, LoomBoardSpec.EMPTY, false));
        });
        registry.registerAction("weave:loom-resonance", (ActionContext ctx) -> openLoomResonanceDialog(ctx.player()));
        registry.registerAction("weave:loom-stance-prefs", (ActionContext ctx) -> openStancePrefsDialog(ctx.player()));
        registry.registerAction("weave:forge-craft", (ActionContext ctx) -> {
            WeaveKey rid = ctx.get(KEY_RECIPE);
            if (rid == null || runeForge == null) return;
            Player p = ctx.player();
            var s = players.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            RuneRecipeSpec spec = snap != null ? snap.recipe(rid) : null;
            if (s == null || spec == null) return;
            var out = runeForge.craft(p, snap, s, spec);
            if (out.success()) {
                messagesSupplier.get().send(p, out.messageKey());
            } else {
                messagesSupplier.get().sendArgs(p, out.messageKey(), out.placeholders().entrySet().stream()
                        .flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray());
            }
            notifyViewerChanged(p.getUniqueId());
        });
        registry.registerAction("weave:forge-withdraw-dust", (ActionContext ctx) -> {
            if (runeItems == null) return;
            Player p = ctx.player();
            var s = players.session(p.getUniqueId());
            if (s == null) return;
            int want = Math.max(1, Integer.parseInt(ctx.arg(0, "1")));
            int take = Math.min(want, s.state().loomDust());
            if (take <= 0) return;
            s.state().addLoomDust(-take);
            players.markDirtyAndRefresh(p.getUniqueId(), ProfileState.DIRTY_PLAYER);
            var overflow = p.getInventory().addItem(runeItems.createDustItem(take));
            overflow.values().forEach(d -> p.getWorld().dropItemNaturally(p.getLocation(), d));
        });
        registry.registerAction("weave:sync-advancements", (ActionContext ctx) -> {
            var s = players.session(ctx.player().getUniqueId());
            if (s != null) {
                advTracker.syncPlayer(ctx.player(), false);
                messagesSupplier.get().send(ctx.player(), "cmd.adv-synced");
            }
        });
        registry.registerAction("weave:open-tree", (ActionContext ctx) -> {
            WeaveKey discId = ctx.get(KEY_DISCIPLINE);
            if (discId != null) openTree(ctx.player(), discId);
        });
        registry.registerAction("weave:skill-click", (ActionContext ctx) -> {
            WeaveKey skillId = ctx.get(KEY_SKILL);
            if (skillId == null) return;
            Player p = ctx.player();
            switch (ctx.arg(0, "LEFT")) {
                case "LEFT" -> sendTxResult(p, skillId, players.learnOrUpgrade(p.getUniqueId(), skillId));
                case "RIGHT" -> { p.closeInventory(); openSkillDetailDialog(p, skillId); }
                case "SHIFT_LEFT" -> {
                    var s = players.session(p.getUniqueId());
                    SkillProgress sp = s != null ? s.state().skills().get(skillId) : null;
                    sendTxResult(p, skillId, players.setEquipped(p.getUniqueId(), skillId, sp == null || !sp.equipped()));
                }
                case "SHIFT_RIGHT" -> {
                    p.closeInventory();
                    openRespecConfirmDialog(p, skillId);
                }
                default -> {}
            }
        });
        registry.registerAction("weave:loadout-click", (ActionContext ctx) -> {
            String lid = ctx.get(KEY_LOADOUT);
            if (lid == null) return;
            Player p = ctx.player();
            String mode = ctx.arg(0, "LEFT");
            if ("SHIFT_RIGHT".equals(mode)) {
                p.closeInventory();
                openDeleteLoadoutConfirmDialog(p, lid);
                return;
            }
            if ("RIGHT".equals(mode)) {
                var s = players.session(p.getUniqueId());
                LoadoutSpec cur = s != null ? s.state().loadouts().get(lid) : null;
                String name = cur != null ? cur.name() : lid;
                players.saveLoadout(p.getUniqueId(), lid, name);
                messagesSupplier.get().sendArgs(p, "cmd.loadout-saved", "name", name);
            } else {
                sendTxResult(p, null, players.switchLoadout(p.getUniqueId(), lid));
            }
        });
        registry.registerAction("weave:loadout-create", (ActionContext ctx) -> {
            Player p = ctx.player();
            p.closeInventory();
            dialogHost.open(p, "loadout_create", new DialogSession(Map.of(), () -> openLoadouts(p), null));
        });
        registry.registerAction("weave:binding-click", (ActionContext ctx) -> {
            String slot = ctx.get(KEY_BIND_SLOT);
            if (slot == null) return;
            Player p = ctx.player();
            if ("RIGHT".equals(ctx.arg(0, "LEFT"))) {
                players.bindSlot(p.getUniqueId(), slot, null);
                return;
            }
            var s = players.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return;
            boolean hasAny = s.state().skills().values().stream().anyMatch(sp -> {
                if (sp.learnedLevel() <= 0 || !sp.equipped()) return false;
                SkillDefinition sd = snap.skill(sp.skillId());
                return sd != null && !SkillCardFormatter.isPurePassive(sd);
            });
            if (!hasAny) {
                messagesSupplier.get().send(p, "cmd.no-bindable-active");
                return;
            }
            p.closeInventory();
            dialogHost.open(p, "bind_slot", new DialogSession(Map.of("slot", slot), () -> openBindings(p), null));
        });
    }

    private void handleLoomCellClick(ActionContext ctx) {
        GridPos pos = ctx.get(KEY_LOOM_POS);
        if (pos == null) return;
        Player p = ctx.player();
        var s = players.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        if (!pos.isUnlocked(s.state().masterLevel()) && !p.hasPermission("aetherweave.admin")) return;

        LoomBoardSpec cur = s.state().activeLoomBoard();
        LoomPlacement existing = cur.placements().get(pos);
        String click = ctx.arg(0, "LEFT");

        if ("RIGHT".equals(click)) {
            if (existing != null) {
                inspectedRunePos.remove(p.getUniqueId(), pos);
                sendTxResult(p, null, players.applyLoomBoard(p, cur.withoutPlacement(pos), p.hasPermission("aetherweave.admin")));
            }
            return;
        }
        if ("SHIFT_LEFT".equals(click) && existing != null && existing.kind() == TileKind.RUNE) {
            GridPos prev = inspectedRunePos.get(p.getUniqueId());
            if (pos.equals(prev)) {
                inspectedRunePos.remove(p.getUniqueId());
                p.playSound(p.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.5f, 0.9f);
            } else {
                inspectedRunePos.put(p.getUniqueId(), pos);
                p.playSound(p.getLocation(), org.bukkit.Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.35f);
            }
            notifyViewerChanged(p.getUniqueId());
            return;
        }
        if ("SHIFT_LEFT".equals(click) && existing != null && existing.kind() == TileKind.CONDUIT) {
            sendTxResult(p, null, players.applyLoomBoard(p, cur.withPlacement(pos, existing.rotatedClockwise()), p.hasPermission("aetherweave.admin")));
            return;
        }
        if ("SHIFT_RIGHT".equals(click) && existing != null && existing.kind() == TileKind.FORM) {
            p.closeInventory();
            openSkillDetailDialog(p, existing.tileId());
            return;
        }
        // LEFT click -> open tile category/tile picker Paper Dialog
        p.closeInventory();
        openLoomTilePickerDialog(p, pos);
    }

    private void openLoomTilePickerDialog(Player p, GridPos pos) {
        var rows = buildLoomPickerRows(p, pos);
        if (rows.isEmpty()) {
            messagesSupplier.get().send(p, "ui.loom.no-tiles");
            openLoom(p);
            return;
        }
        Map<String, Object> vars = new java.util.LinkedHashMap<>();
        vars.put("row", pos.row());
        vars.put("col", pos.col());
        vars.put("loom_pos", pos);
        dialogHost.open(p, "loom_tile_picker", new DialogSession(vars, () -> openLoom(p), null));
    }

    List<Map<String, Object>> buildLoomPickerRows(Player p, GridPos pos) {
        var s = players.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return List.of();
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(p);
        boolean admin = p.hasPermission("aetherweave.admin");

        List<Map<String, Object>> rows = new ArrayList<>();
        LoomBoardSpec board = s.state().activeLoomBoard();
        java.util.Set<WeaveKey> placedForms = new java.util.HashSet<>();
        board.placements().forEach((gp, pl) -> {
            if (pl.kind() == TileKind.FORM && !gp.equals(pos)) placedForms.add(pl.tileId());
        });
        String formTpl = msg(msgs, loc, "ui.dialog.loom-picker-form", "<#38bdf8>[Form]</#38bdf8> {name} <#94a3b8>Lv.{level}</#94a3b8>");
        for (SkillProgress sp : s.state().skills().values()) {
            if (sp.learnedLevel() <= 0 || placedForms.contains(sp.skillId())) continue;
            SkillDefinition sd = snap.skill(sp.skillId());
            if (sd == null || sd.tags().stream().anyMatch(t -> "skill.resonance".equals(t.value()))) continue;
            String label = formTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, sd.display().name()))
                    .replace("{level}", String.valueOf(sp.learnedLevel()));
            rows.add(Map.of("id", "form:" + sd.id().asString(), "label", label));
        }
        String runeTpl = msg(msgs, loc, "ui.dialog.loom-picker-rune", "<#fbbf24>[Rune]</#fbbf24> {name} <#94a3b8>Lv.{rank} · {topology}</#94a3b8>");
        for (AugmentDefinition ad : snap.augments().values()) {
            if (!admin && !s.state().hasRune(ad.id())) continue;
            int rank = Math.max(1, s.state().runeRank(ad.id()));
            String label = runeTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, ad.display().name()))
                    .replace("{rank}", String.valueOf(rank))
                    .replace("{topology}", RuneItemService.topologyLabel(msgs, loc, ad.topology()));
            rows.add(Map.of("id", "rune:" + ad.id().asString(), "label", label));
        }
        String conTpl = msg(msgs, loc, "ui.dialog.loom-picker-conduit", "<#f59e0b>[Conduit]</#f59e0b> {name} <#94a3b8>Lv.{rank}</#94a3b8>");
        for (ConduitDefinition cd : snap.conduits().values()) {
            if (!admin && !s.state().hasRune(cd.id())) continue;
            int rank = Math.max(1, s.state().runeRank(cd.id()));
            String label = conTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, cd.display().name()))
                    .replace("{rank}", String.valueOf(rank));
            rows.add(Map.of("id", "conduit:" + cd.id().asString(), "label", label));
        }
        return rows;
    }

    private void openLoomResonanceDialog(Player p) {
        var s = players.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        var cb = LoomGridCompiler.compile(snap, s.state().toView());
        if (cb.eligibleResonances().isEmpty()) {
            messagesSupplier.get().send(p, "ui.loom.no-resonance");
            return;
        }
        p.closeInventory();
        dialogHost.open(p, "loom_resonance", new DialogSession(Map.of(), () -> openLoom(p), null));
    }

    private void openStancePrefsDialog(Player p) {
        var s = players.session(p.getUniqueId());
        if (s == null) return;
        StancePreferences cur = s.state().stancePrefs();
        p.closeInventory();
        Map<String, Object> vars = new java.util.LinkedHashMap<>();
        vars.put("shift_f", String.valueOf(cur.toggleOnShiftSwap()));
        vars.put("auto_exit", String.valueOf(cur.autoExitAfterCast()));
        dialogHost.open(p, "loom_stance_prefs", new DialogSession(vars, () -> openLoom(p), null));
    }

    void openRespecConfirmDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        SkillDefinition skill = snap != null ? snap.skill(skillId) : null;
        if (skill == null) return;
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(player);
        String skillName = WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name());
        Map<String, Object> vars = new java.util.LinkedHashMap<>();
        vars.put("skill", skillName);
        vars.put("skill_id", skillId.asString());
        vars.put("discipline_id", skill.disciplineId().asString());
        dialogHost.open(player, "confirm_respec", new DialogSession(vars, () -> openTree(player, skill.disciplineId()), null));
    }

    void openDeleteLoadoutConfirmDialog(Player player, String loadoutId) {
        if ("default".equalsIgnoreCase(loadoutId)) {
            sendTxResult(player, null, players.deleteLoadout(player.getUniqueId(), loadoutId));
            openLoadouts(player);
            return;
        }
        var s = players.session(player.getUniqueId());
        LoadoutSpec cur = s != null ? s.state().loadouts().get(loadoutId) : null;
        String name = cur != null ? cur.name() : loadoutId;
        Map<String, Object> vars = new java.util.LinkedHashMap<>();
        vars.put("name", name);
        vars.put("loadout_id", loadoutId);
        dialogHost.open(player, "confirm_delete_loadout", new DialogSession(vars, () -> openLoadouts(player), null));
    }

    void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult res) {
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(player);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        List<Object> kv = new ArrayList<>();
        kv.add("level"); kv.add(String.valueOf(res.newLevel()));
        kv.add("points"); kv.add(String.valueOf(Math.abs(res.pointsDelta())));
        if (skillId != null && snap != null) {
            SkillDefinition sd = snap.skill(skillId);
            if (sd != null) {
                kv.add("skill");
                kv.add(WeaveTextHelper.resolveMarkup(msgs, loc, sd.display().name()));
            }
        }
        res.placeholders().forEach((k, v) -> {
            kv.add(k);
            kv.add(v);
        });
        msgs.sendArgs(player, res.messageKey(), kv.toArray());
    }

    @Override
    public void close() {
        viewerRevision.clearAll();
        dialogHost.close();
    }
}

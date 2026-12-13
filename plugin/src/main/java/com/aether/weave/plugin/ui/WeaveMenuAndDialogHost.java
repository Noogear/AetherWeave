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

    private static final ContextKey<WeaveKey> KEY_DISCIPLINE = ContextKey.of("weave:discipline", WeaveKey.class);
    private static final ContextKey<WeaveKey> KEY_SKILL = ContextKey.of("weave:skill", WeaveKey.class);
    private static final ContextKey<String> KEY_LOADOUT = ContextKey.of("weave:loadout", String.class);
    private static final ContextKey<String> KEY_BIND_SLOT = ContextKey.of("weave:bind-slot", String.class);
    private static final ContextKey<GridPos> KEY_LOOM_POS = ContextKey.of("weave:loom-pos", GridPos.class);
    private static final ContextKey<WeaveKey> KEY_RECIPE = ContextKey.of("weave:recipe", WeaveKey.class);

    private final Plugin plugin;
    private final Logger logger;
    private final WeavePlayerManager players;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final SparrowItems.ViewerRevisionTracker viewerRevision = new SparrowItems.ViewerRevisionTracker();
    private final java.util.concurrent.ConcurrentHashMap<UUID, GridPos> inspectedRunePos = new java.util.concurrent.ConcurrentHashMap<>();
    private final DeclarativeMenuHost menuHost;
    private final DeclarativeDialogHost dialogHost;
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
            Logger logger
    ) {
        this.plugin = plugin;
        this.logger = logger;
        this.players = players;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.treesSupplier = treesSupplier;
        this.messagesSupplier = messagesSupplier;
        this.dialogCallbacks = new WeaveDialogViews.HostCallbacks() {
            @Override public void openTree(Player player, WeaveKey disciplineId) { WeaveMenuAndDialogHost.this.openTree(player, disciplineId); }
            @Override public void openDetail(Player player, WeaveKey skillId) { openSkillDetailDialog(player, skillId); }
            @Override public void openSocketBench(Player player, WeaveKey skillId) { openSocketBenchDialog(player, skillId); }
            @Override public void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult result) {
                WeaveMenuAndDialogHost.this.sendTxResult(player, skillId, result);
            }
        };

        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages, messages::resolveLocale)
                .menusDirectory(
                        dataDir.resolve("menus"),
                        configManager,
                        resourceProvider,
                        List.of("menus/hub.yml", "menus/tree.yml", "menus/loadouts.yml", "menus/bindings.yml", "menus/loom.yml", "menus/forge.yml")
                )
                .install(this::registerMenuSources, this::registerMenuActions)
                .buildAndLoad();

        this.dialogHost = DialogModule.host(plugin, dataDir.resolve("dialogs"), messages);
        registerDialogActions();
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
                messagesSupplier.get(), players, s, player, skill, dialogCallbacks);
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

    private void registerMenuSources(MenuRegistry registry) {
        registry.registerDataSource("weave:disciplines", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap == null ? List.<DisciplineDefinition>of()
                            : snap.sortedDisciplines().stream().filter(DisciplineDefinition::enabled).toList();
                },
                (viewer, parent, disc) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    var s = players.session(viewer.getUniqueId());
                    DisciplineProgress dp = s != null ? s.state().disciplines().get(disc.id()) : null;
                    int lv = dp != null ? dp.level() : 1;
                    int pts = dp != null ? dp.spendablePoints() : 0;
                    double xp = dp != null ? dp.xp() : 0.0;
                    double req = LearningTransactionEngine.xpRequiredForLevel(disc.xpFormula(), lv);
                    List<SkillDefinition> inDisc = snap != null ? snap.skillsInDiscipline(disc.id()) : List.of();
                    int learnedCount = 0;
                    if (s != null) {
                        PlayerWeaveView view = s.state().toView();
                        for (SkillDefinition sk : inDisc) {
                            if (view.effectiveLevel(sk.id()) > 0) learnedCount++;
                        }
                    }
                    String brief = disc.display().effectiveLore(true).isEmpty()
                            ? "" : WeaveTextHelper.resolveMarkup(msgs, loc, disc.display().effectiveLore(true).getFirst());
                    return EntryData.builder(parent)
                            .prototype(WeaveTextHelper.buildBukkitIcon(disc.display(), viewer))
                            .attr(KEY_DISCIPLINE, disc.id())
                            .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, disc.display().name()))
                            .parsedVar("brief", brief)
                            .var("level", lv)
                            .var("points", pts)
                            .var("learned", learnedCount)
                            .var("total", inDisc.size())
                            .var("xp", WeaveTextHelper.fmt(xp))
                            .var("xp_req", WeaveTextHelper.fmt(req))
                            .build();
                }
        ));

        registry.registerDataSource("weave:tree-skills", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (_, session) -> {
                    WeaveKey discId = session.get(KEY_DISCIPLINE);
                    CompiledTree tree = discId != null ? treesSupplier.get().get(discId) : null;
                    if (tree == null) return List.<CompiledNode>of();
                    List<CompiledNode> list = new ArrayList<>(tree.skillNodes().values());
                    list.sort(Comparator.comparingInt(CompiledNode::depth).thenComparingDouble(CompiledNode::y));
                    return list;
                },
                (viewer, parent, node) -> {
                    SkillDefinition skill = node.skill();
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = players.session(viewer.getUniqueId());
                    PlayerWeaveView view = s != null ? s.state().toView() : null;
                    SkillProgress sp = view != null ? view.skills().get(skill.id()) : null;
                    int lv = view != null ? view.effectiveLevel(skill.id()) : 0;
                    int max = skill.progression().maxLevel();
                    boolean learned = sp != null && sp.learnedLevel() > 0;
                    boolean equipped = !learned || sp.equipped();
                    DisciplineDefinition disc = snap != null ? snap.discipline(skill.disciplineId()) : null;
                    BudgetMode mode = (disc != null && snap != null)
                            ? disc.effectiveBudgetMode(snap.settings().defaultBudgetMode())
                            : BudgetMode.SKILL_POINTS;
                    int maxSockets = (learned && snap != null)
                            ? LearningTransactionEngine.maxSocketsFor(snap, s.state(), skill, sp.learnedLevel()) : 0;
                    List<AugmentDefinition> socketed = (sp != null && snap != null)
                            ? LearningTransactionEngine.resolveSocketedAugments(snap, sp.socketedAugments()) : List.of();
                    boolean discount = s != null && snap != null && players.hasAugmentDiscount(snap, s.state());
                    DisciplineProgress dp = view != null ? view.disciplines().get(skill.disciplineId()) : null;
                    int discLv = dp != null ? dp.level() : 1;
                    int masterLv = view != null ? view.masterLevel() : 1;

                    List<String> cardLines = snap != null
                            ? SkillCardFormatter.formatTreeCard(snap, msgs, loc, view, node, mode, maxSockets, socketed, discount)
                            : WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, masterLv);
                    String status = SkillCardFormatter.statusPill(msgs, loc, view, node, skill, lv, max, equipped);
                    int nextCost = lv < max ? LearningTransactionEngine.pointCostForLevel(skill, lv + 1) : 0;
                    int capCost = LearningTransactionEngine.skillCapacityCost(skill, Math.max(1, lv));

                    var icon = WeaveTextHelper.buildBukkitIcon(skill.display(), viewer);
                    if (lv > 0) icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
                    return EntryData.builder(parent)
                            .prototype(icon)
                            .attr(KEY_SKILL, skill.id())
                            .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name()))
                            .parsedVar("level_pips", SkillCardFormatter.levelIndicator(lv, max))
                            .var("level", lv)
                            .var("max", max)
                            .parsedVar("status", status)
                            .parsedVar("card_lore", String.join("\n", cardLines))
                            .parsedVar("vars_lore", String.join("\n", WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, masterLv)))
                            .var("cost_points", nextCost)
                            .var("cap_cost", capCost)
                            .build();
                }
        ));

        registry.registerDataSource("weave:loadouts", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (viewer, _) -> {
                    var s = players.session(viewer.getUniqueId());
                    return s != null ? List.copyOf(s.state().loadouts().values()) : List.<LoadoutSpec>of();
                },
                (viewer, parent, loadout) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = players.session(viewer.getUniqueId());
                    boolean active = s != null && loadout.loadoutId().equals(s.state().activeLoadout());
                    String badge = active ? msg(msgs, loc, "ui.loadouts.active-badge", "<#4ade80>[Active]</#4ade80>") : "";
                    return EntryData.builder(parent)
                            .attr(KEY_LOADOUT, loadout.loadoutId())
                            .var("name", loadout.name())
                            .parsedVar("active_badge", badge)
                            .var("count", loadout.equippedSkills().size())
                            .build();
                }
        ));

        registry.registerDataSource("weave:bindings", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap != null ? snap.runtimeRules().bindSlots() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.bindSlots();
                },
                (viewer, parent, slot) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = players.session(viewer.getUniqueId());
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    WeaveKey bound = null;
                    if (s != null) {
                        LoadoutSpec active = s.state().loadouts().get(s.state().activeLoadout());
                        if (active != null) bound = active.slotBindings().get(slot);
                    }
                    SkillDefinition sd = (bound != null && snap != null) ? snap.skill(bound) : null;
                    String boundName = sd != null
                            ? WeaveTextHelper.resolveMarkup(msgs, loc, sd.display().name())
                            : msg(msgs, loc, "ui.bindings.unbound", "<#64748b>Unbound</#64748b>");
                    return EntryData.builder(parent)
                            .attr(KEY_BIND_SLOT, slot)
                            .var("slot", slot)
                            .parsedVar("bound_name", boundName)
                            .build();
                }
        ));

        registry.registerDataSource("weave:loom-grid", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (_, _) -> {
                    List<GridPos> cells = new ArrayList<>(LoomModels.GRID_CELL_COUNT);
                    for (int r = 0; r < LoomModels.GRID_ROWS; r++) {
                        for (int c = 0; c < LoomModels.GRID_COLS; c++) {
                            cells.add(new GridPos(r, c));
                        }
                    }
                    return cells;
                },
                (viewer, parent, pos) -> buildLoomCellEntry(viewer, parent, pos)
        ));

        registry.registerDataSource("weave:forge-recipes", MenuDataSource.ofViewerSignal(
                viewerRevision.signal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap == null ? List.<RuneRecipeSpec>of() : List.copyOf(snap.recipes().values());
                },
                (viewer, parent, recipe) -> buildForgeRecipeEntry(viewer, parent, recipe)
        ));
    }

    private EntryData buildLoomCellEntry(Player viewer, MenuSession parent, GridPos pos) {
        var s = players.session(viewer.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) {
            return EntryData.builder(parent).attr(KEY_LOOM_POS, pos).var("name", " ").var("lore", "").build();
        }
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(viewer);
        int masterLv = s.state().masterLevel();
        LoomBoardSpec board = s.state().activeLoomBoard();
        var compiled = LoomGridCompiler.compile(snap, s.state().toView(), board, false);
        LoomPlacement placed = board.placements().get(pos);

        // Resolve optional focused Rune preview (Shift+Left-Click on any placed Rune)
        GridPos focusPos = inspectedRunePos.get(viewer.getUniqueId());
        LoomGridCompiler.ResolvedRune focusRune = focusPos != null ? compiled.runesByPos().get(focusPos) : null;
        if (focusPos != null && focusRune == null) {
            inspectedRunePos.remove(viewer.getUniqueId(), focusPos);
            focusPos = null;
        }
        boolean inFocusRange = focusRune != null && focusRune.coveredCells().contains(pos);

        // Collect all placed Runes whose spatial topology covers this cell (always-on energize highlight)
        List<LoomGridCompiler.ResolvedRune> coveringRunes = new ArrayList<>();
        for (var rr : compiled.runesByPos().values()) {
            if (rr.coveredCells().contains(pos)) coveringRunes.add(rr);
        }

        if (!pos.isUnlocked(masterLv)) {
            return EntryData.builder(parent)
                    .prototype(buildCellIcon(iconLocked, Material.GRAY_STAINED_GLASS_PANE))
                    .attr(KEY_LOOM_POS, pos)
                    .parsedVar("name", msg(msgs, loc, "ui.loom.cell-locked-name", "<#64748b>🔒 Locked ({row},{col})</#64748b>")
                            .replace("{row}", String.valueOf(pos.row())).replace("{col}", String.valueOf(pos.col())))
                    .parsedVar("lore", msg(msgs, loc, "ui.loom.cell-locked-lore", "<#94a3b8>Unlocks at Master Lv.{level}</#94a3b8>")
                            .replace("{level}", String.valueOf(pos.unlockMasterLevel())))
                    .build();
        }
        if (placed == null) {
            CellKind kind = pos.cellKind();
            boolean energized = !coveringRunes.isEmpty();
            ItemStack emptyStack;
            boolean glint = false;
            if (inFocusRange) {
                emptyStack = buildCellIcon(iconPreview, Material.LIME_STAINED_GLASS_PANE);
                glint = true;
            } else if (energized) {
                emptyStack = switch (kind) {
                    case HUB -> buildCellIcon(iconHub, Material.CYAN_STAINED_GLASS_PANE);
                    case OVERLOAD -> buildCellIcon(iconOverload, Material.ORANGE_STAINED_GLASS_PANE);
                    case NORMAL -> buildCellIcon(iconEnergized, Material.WHITE_STAINED_GLASS_PANE);
                };
                glint = kind != CellKind.NORMAL;
            } else {
                emptyStack = switch (kind) {
                    case HUB -> buildCellIcon(iconHub, Material.CYAN_STAINED_GLASS_PANE);
                    case OVERLOAD -> buildCellIcon(iconOverload, Material.ORANGE_STAINED_GLASS_PANE);
                    case NORMAL -> buildCellIcon(iconEmpty, Material.LIGHT_GRAY_STAINED_GLASS_PANE);
                };
            }
            String baseTitle = switch (kind) {
                case HUB -> msg(msgs, loc, "ui.loom.cell-hub-name", "<#22d3ee>★ Hub Cell</#22d3ee>");
                case OVERLOAD -> msg(msgs, loc, "ui.loom.cell-overload-name", "<#f97316>✦ Overload Cell</#f97316>");
                case NORMAL -> energized
                        ? msg(msgs, loc, "ui.loom.cell-energized-name", "<#e2e8f0>◇ Energized Slot</#e2e8f0>")
                        : msg(msgs, loc, "ui.loom.cell-empty-name", "<#94a3b8>□ Empty Cell</#94a3b8>");
            };
            String title = inFocusRange
                    ? msg(msgs, loc, "ui.loom.cell-preview-prefix", "<#4ade80>▣ [Preview]</#4ade80> {title}").replace("{title}", baseTitle)
                    : (energized
                            ? msg(msgs, loc, "ui.loom.cell-energized-suffix", "{title} <#38bdf8>⚡</#38bdf8>").replace("{title}", baseTitle)
                            : baseTitle);

            List<String> emptyLines = new ArrayList<>();
            if (inFocusRange) {
                String fName = WeaveTextHelper.resolveMarkup(msgs, loc, focusRune.rawDef().display().name());
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-preview-banner", "<#4ade80>✦ Inside [{rune}] reach!</#4ade80>").replace("{rune}", fName));
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-preview-hint", "<#cbd5e1>Place a compatible Form here</#cbd5e1>"));
            } else if (energized) {
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-energized-header", "<#38bdf8>⚡ Energized by:</#38bdf8>"));
                String itemTpl = msg(msgs, loc, "ui.loom.cell-energized-item", "  <#e2e8f0>• {name} <#fbbf24>Lv.{rank}</#fbbf24></#e2e8f0>");
                for (var rr : coveringRunes) {
                    emptyLines.add(itemTpl
                            .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, rr.rawDef().display().name()))
                            .replace("{rank}", String.valueOf(rr.rank())));
                }
            }
            if (kind == CellKind.HUB) {
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-hub-desc", "<#bae6fd>Hub Anchor: Rune reach +1</#bae6fd>"));
            } else if (kind == CellKind.OVERLOAD) {
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-overload-desc", "<#fed7aa>Overload Corner: +20% power (+1 load)</#fed7aa>"));
            } else if (!energized && !inFocusRange) {
                emptyLines.add(msg(msgs, loc, "ui.loom.cell-normal-desc", "<#cbd5e1>Place Forms and Runes adjacent</#cbd5e1>"));
            }
            emptyLines.add(msg(msgs, loc, "ui.loom.cell-empty-action", "<#4ade80>▶ Left-click to place</#4ade80>"));

            if (glint) emptyStack.editMeta(m -> m.setEnchantmentGlintOverride(true));
            return EntryData.builder(parent).prototype(emptyStack).attr(KEY_LOOM_POS, pos)
                    .parsedVar("name", title).parsedVar("lore", String.join("\n", emptyLines)).build();
        }

        List<String> lines = new ArrayList<>();
        ItemStack icon;
        String name;
        if (placed.kind() == TileKind.FORM) {
            SkillDefinition sd = snap.skill(placed.tileId());
            var rf = compiled.formsByPos().get(pos);
            icon = sd != null ? WeaveTextHelper.buildBukkitIcon(sd.display(), viewer) : new ItemStack(Material.BOOK);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            String rawName = sd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, sd.display().name()) : placed.tileId().asString();
            if (inFocusRange && sd != null) {
                String fName = WeaveTextHelper.resolveMarkup(msgs, loc, focusRune.rawDef().display().name());
                boolean activeFromFocus = rf != null && rf.appliedRunes().stream().anyMatch(lr -> lr.sourcePos().equals(focusRune.pos()));
                boolean compat = AugmentCompiler.checkCompatible(sd, focusRune.rawDef(), List.of()).compatible();
                if (activeFromFocus) {
                    name = msg(msgs, loc, "ui.loom.form-focus-active-name", "<#4ade80>✔</#4ade80> {name}").replace("{name}", rawName);
                    lines.add(msg(msgs, loc, "ui.loom.form-focus-active-line", "<#4ade80>✔ Empowered by [{rune}]!</#4ade80>").replace("{rune}", fName));
                } else if (compat) {
                    name = msg(msgs, loc, "ui.loom.form-focus-superseded-name", "<#fbbf24>⚠</#fbbf24> {name}").replace("{name}", rawName);
                    lines.add(msg(msgs, loc, "ui.loom.form-focus-superseded-line", "<#fbbf24>⚠ Superseded by higher-rank same-group Rune</#fbbf24>"));
                } else {
                    name = msg(msgs, loc, "ui.loom.form-focus-incompat-name", "<#f87171>✖</#f87171> {name}").replace("{name}", rawName);
                    lines.add(msg(msgs, loc, "ui.loom.form-focus-incompat-line", "<#f87171>✖ In [{rune}] range, incompatible tags</#f87171>").replace("{rune}", fName));
                }
            } else {
                name = rawName;
            }
            if (rf != null) {
                String ovBadge = rf.overloaded() ? msg(msgs, loc, "ui.loom.overload-badge", " <#f97316>[Overload +20%]</#f97316>") : "";
                lines.add(msg(msgs, loc, "ui.loom.form-stats-line", "<#94a3b8>Lv.{level} · Load {load}{overload}</#94a3b8>")
                        .replace("{level}", String.valueOf(rf.skillLevel()))
                        .replace("{load}", String.valueOf(rf.loadCost()))
                        .replace("{overload}", ovBadge));
                if (!rf.appliedRunes().isEmpty()) {
                    lines.add(msg(msgs, loc, "ui.loom.form-runes-header", "<#38bdf8>Linked Runes:</#38bdf8>"));
                    String itemTpl = msg(msgs, loc, "ui.loom.cell-energized-item", "  <#e2e8f0>• {name} <#fbbf24>Lv.{rank}</#fbbf24></#e2e8f0>");
                    for (var lr : rf.appliedRunes()) {
                        lines.add(itemTpl
                                .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, lr.rawDef().display().name()))
                                .replace("{rank}", String.valueOf(lr.rank())));
                    }
                } else {
                    lines.add(msg(msgs, loc, "ui.loom.form-runes-empty", "<#64748b>No linked Runes</#64748b>"));
                }
                if (!rf.outgoingConduits().isEmpty()) {
                    lines.add(msg(msgs, loc, "ui.loom.form-conduits-header", "<#f59e0b>Conduit Outputs:</#f59e0b>"));
                    String cTpl = msg(msgs, loc, "ui.loom.form-conduits-item", "  <#fde68a>{arrow} triggers {target}</#fde68a>");
                    for (var lc : rf.outgoingConduits()) {
                        SkillDefinition dst = snap.skill(lc.downstreamSkill());
                        String dstName = dst != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dst.display().name()) : lc.downstreamSkill().asString();
                        lines.add(cTpl.replace("{arrow}", lc.direction().arrow()).replace("{target}", dstName));
                    }
                }
            }
            lines.add(msg(msgs, loc, "ui.loom.form-actions-hint", "<#64748b>Left: Replace | Right: Remove | Shift+Right: Details</#64748b>"));
        } else if (placed.kind() == TileKind.RUNE) {
            AugmentDefinition ad = snap.augment(placed.tileId());
            var rr = compiled.runesByPos().get(pos);
            boolean isFocused = pos.equals(focusPos);
            icon = ad != null ? WeaveTextHelper.buildBukkitIcon(ad.display(), viewer) : new ItemStack(Material.AMETHYST_SHARD);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            int rank = rr != null ? rr.rank() : Math.max(1, s.state().runeRank(placed.tileId()));
            String rawRuneName = ad != null ? ad.rarity().colorTag() + WeaveTextHelper.resolveMarkup(msgs, loc, ad.display().name()) : placed.tileId().asString();
            String baseName = rawRuneName + " <#fbbf24>Lv." + rank + "</#fbbf24>";
            name = isFocused
                    ? msg(msgs, loc, "ui.loom.rune-focus-prefix", "<#4ade80>[🔍 Previewing]</#4ade80> {name}").replace("{name}", baseName)
                    : baseName;
            if (ad != null) {
                String hubBadge = rr != null && rr.onHub() ? msg(msgs, loc, "ui.loom.hub-badge", " <#22d3ee>[Hub +1]</#22d3ee>") : "";
                String ovBadge = rr != null && rr.overloaded() ? msg(msgs, loc, "ui.loom.overload-badge", " <#f97316>[Overload +20%]</#f97316>") : "";
                lines.add(msg(msgs, loc, "ui.loom.rune-stats-line", "<#94a3b8>Pattern: {topology} · Load {load}{hub}{overload}</#94a3b8>")
                        .replace("{topology}", RuneItemService.topologyLabel(msgs, loc, ad.topology()))
                        .replace("{load}", String.valueOf(rr != null ? rr.loadCost() : ad.loadCost()))
                        .replace("{hub}", hubBadge)
                        .replace("{overload}", ovBadge));
                for (String dl : ad.display().effectiveLore(true)) {
                    lines.add(WeaveTextHelper.resolveMarkup(msgs, loc, dl));
                }
                if (rr != null) {
                    java.util.Set<GridPos> empPos = new java.util.HashSet<>();
                    for (GridPos cp : rr.coveredCells()) {
                        var rf = compiled.formsByPos().get(cp);
                        if (rf != null && rf.appliedRunes().stream().anyMatch(lr -> lr.sourcePos().equals(pos))) {
                            empPos.add(cp);
                        }
                    }
                    lines.add(msg(msgs, loc, "ui.loom.rune-map-header", "<#64748b>Board Coverage (◈Self ★Active ▣Reach):</#64748b>"));
                    for (String mapRow : RuneItemService.renderBoardCoverageDiagram(pos, rr.coveredCells(), empPos)) {
                        lines.add("  " + mapRow);
                    }
                    if (!rr.empoweredForms().isEmpty()) {
                        List<String> formNames = new ArrayList<>();
                        for (WeaveKey fid : rr.empoweredForms()) {
                            SkillDefinition fsd = snap.skill(fid);
                            formNames.add(fsd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, fsd.display().name()) : fid.key());
                        }
                        String sep = msg(msgs, loc, "ui.loom.rune-empowering-sep", "<#64748b>, </#64748b>");
                        lines.add(msg(msgs, loc, "ui.loom.rune-empowering", "<#4ade80>✔ Empowering:</#4ade80> {forms}")
                                .replace("{forms}", String.join(sep, formNames)));
                    } else {
                        lines.add(msg(msgs, loc, "ui.loom.rune-empowering-empty", "<#f87171>⚠ No compatible Forms in reach</#f87171>"));
                    }
                }
            }
            lines.add(isFocused
                    ? msg(msgs, loc, "ui.loom.rune-actions-focused", "<#4ade80>Shift+Left: Hide Range</#4ade80>")
                    : msg(msgs, loc, "ui.loom.rune-actions-normal", "<#38bdf8>Shift+Left: Highlight Range</#38bdf8>"));
        } else {
            ConduitDefinition cd = snap.conduit(placed.tileId());
            var rc = compiled.conduitsByPos().get(pos);
            icon = cd != null ? WeaveTextHelper.buildBukkitIcon(cd.display(), viewer) : new ItemStack(Material.REPEATER);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            String cName = cd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, cd.display().name()) : placed.tileId().asString();
            name = cName + " <#fbbf24>[" + placed.direction().arrow() + "]</#fbbf24>";
            if (rc != null && rc.linked()) {
                SkillDefinition up = snap.skill(rc.upstreamForm());
                SkillDefinition dn = snap.skill(rc.downstreamForm());
                String upName = up != null ? WeaveTextHelper.resolveMarkup(msgs, loc, up.display().name()) : rc.upstreamForm().asString();
                String dnName = dn != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dn.display().name()) : rc.downstreamForm().asString();
                lines.add(msg(msgs, loc, "ui.loom.conduit-linked", "<#4ade80>✔ Linked:</#4ade80> {upstream} {arrow} {downstream}")
                        .replace("{upstream}", upName)
                        .replace("{arrow}", placed.direction().arrow())
                        .replace("{downstream}", dnName));
            } else {
                lines.add(msg(msgs, loc, "ui.loom.conduit-unlinked", "<#f87171>⚠ Unlinked Conduit</#f87171>"));
            }
            lines.add(msg(msgs, loc, "ui.loom.conduit-actions-hint", "<#64748b>Shift+Left: Rotate | Left: Replace | Right: Remove</#64748b>"));
        }

        return EntryData.builder(parent).prototype(icon).attr(KEY_LOOM_POS, pos)
                .parsedVar("name", name).parsedVar("lore", String.join("\n", lines)).build();
    }

    private EntryData buildForgeRecipeEntry(Player viewer, MenuSession parent, RuneRecipeSpec recipe) {
        var s = players.session(viewer.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(viewer);
        ItemStack icon = (runeItems != null && snap != null)
                ? runeItems.createTileItem(snap, recipe.resultId(), 1)
                : new ItemStack(Material.AMETHYST_SHARD);
        if (icon == null) icon = new ItemStack(Material.AMETHYST_SHARD);

        List<String> lore = new ArrayList<>();
        boolean can = s != null && runeForge != null && runeForge.canCraft(viewer, s, recipe);
        lore.add(can
                ? msg(msgs, loc, "ui.forge.status-ready", "<#4ade80>✔ Ready — click to forge</#4ade80>")
                : msg(msgs, loc, "ui.forge.status-missing", "<#f87171>✖ Requirements not met</#f87171>"));
        if (recipe.requiredAspect() != null && recipe.requiredAspectLevel() > 0) {
            DisciplineProgress dp = s != null ? s.state().disciplines().get(recipe.requiredAspect()) : null;
            int lv = dp != null ? dp.level() : 1;
            String c = lv >= recipe.requiredAspectLevel() ? "<#4ade80>" : "<#f87171>";
            DisciplineDefinition dd = snap != null ? snap.discipline(recipe.requiredAspect()) : null;
            String aspectName = dd != null ? WeaveTextHelper.stripTags(WeaveTextHelper.resolveMarkup(msgs, loc, dd.display().name())) : recipe.requiredAspect().key();
            lore.add(msg(msgs, loc, "ui.forge.req-aspect", "{color}• Aspect: {aspect} Lv.{have}/{need}</color>")
                    .replace("{color}", c)
                    .replace("{aspect}", aspectName)
                    .replace("{have}", String.valueOf(lv))
                    .replace("{need}", String.valueOf(recipe.requiredAspectLevel())));
        }
        if (recipe.dustCost() > 0) {
            int have = s != null ? s.state().loomDust() : 0;
            String c = have >= recipe.dustCost() ? "<#4ade80>" : "<#f87171>";
            lore.add(msg(msgs, loc, "ui.forge.req-dust", "{color}• Loom Dust: {have}/{need}</color>")
                    .replace("{color}", c)
                    .replace("{have}", String.valueOf(have))
                    .replace("{need}", String.valueOf(recipe.dustCost())));
        }
        if (recipe.expLevelCost() > 0) {
            String c = viewer.getLevel() >= recipe.expLevelCost() ? "<#4ade80>" : "<#f87171>";
            lore.add(msg(msgs, loc, "ui.forge.req-exp", "{color}• EXP Level: {have}/{need}</color>")
                    .replace("{color}", c)
                    .replace("{have}", String.valueOf(viewer.getLevel()))
                    .replace("{need}", String.valueOf(recipe.expLevelCost())));
        }
        String itemTpl = msg(msgs, loc, "ui.forge.req-item", "{color}• {item}: {have}/{need}</color>");
        for (var e : recipe.ingredients().entrySet()) {
            int have = RuneForgeService.countMatching(viewer.getInventory(), e.getKey());
            String c = have >= e.getValue() ? "<#4ade80>" : "<#f87171>";
            lore.add(itemTpl.replace("{color}", c)
                    .replace("{item}", e.getKey())
                    .replace("{have}", String.valueOf(have))
                    .replace("{need}", String.valueOf(e.getValue())));
        }
        return EntryData.builder(parent).prototype(icon).attr(KEY_RECIPE, recipe.id())
                .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, recipe.display().name()))
                .parsedVar("lore", String.join("\n", lore))
                .build();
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

    private List<Map<String, Object>> buildLoomPickerRows(Player p, GridPos pos) {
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

    private void registerDialogActions() {
        var reg = dialogHost.registry();
        reg.registerActionHandle("weave:open-hub", ctx -> {
            if (ctx.player() != null) openHub(ctx.player());
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-loom", ctx -> {
            if (ctx.player() != null) openLoom(ctx.player());
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-forge", ctx -> {
            if (ctx.player() != null) openForge(ctx.player());
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-loadouts", ctx -> {
            if (ctx.player() != null) openLoadouts(ctx.player());
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-bindings", ctx -> {
            if (ctx.player() != null) openBindings(ctx.player());
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:sync-adv", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                var s = players.session(p.getUniqueId());
                if (s != null) advTracker.syncPlayer(p, false);
                messagesSupplier.get().send(p, "cmd.adv-synced");
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:loom-picker-tiles", ctx -> {
            Player p = ctx.player();
            Object rawPos = ctx.value("loom_pos");
            if (p == null || !(rawPos instanceof GridPos pos)) return List.of();
            return buildLoomPickerRows(p, pos);
        });
        reg.registerActionHandle("weave:loom-pick-tile", ctx -> {
            Player p = ctx.player();
            Object rawPos = ctx.value("loom_pos");
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null && rawPos instanceof GridPos pos && chosen != null) {
                var s = players.session(p.getUniqueId());
                int idx = chosen.indexOf(':');
                if (s != null && idx > 0) {
                    String prefix = chosen.substring(0, idx);
                    String idRaw = chosen.substring(idx + 1);
                    LoomPlacement pl = switch (prefix) {
                        case "rune" -> LoomPlacement.rune(WeaveKey.parse(idRaw, "augment"));
                        case "conduit" -> LoomPlacement.conduit(WeaveKey.parse(idRaw, "conduit"), Direction.RIGHT);
                        default -> LoomPlacement.form(WeaveKey.parse(idRaw, WeaveKey.DEFAULT_NAMESPACE));
                    };
                    sendTxResult(p, null, players.applyLoomBoard(p, s.state().activeLoomBoard().withPlacement(pos, pl),
                            p.hasPermission("aetherweave.admin")));
                }
                openLoom(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:loom-resonances", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            var s = players.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return List.of();
            var cb = LoomGridCompiler.compile(snap, s.state().toView());
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs.resolveLocale(p);
            String activeTpl = msg(msgs, loc, "ui.dialog.loom-resonance-active", "<#4ade80>[✔ Active]</#4ade80> {name}");
            String switchTpl = msg(msgs, loc, "ui.dialog.loom-resonance-switch", "<#94a3b8>[Switch]</#94a3b8> {name}");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (SkillDefinition res : cb.eligibleResonances()) {
                boolean active = cb.activeResonance() != null && cb.activeResonance().id().equals(res.id());
                String label = (active ? activeTpl : switchTpl)
                        .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, res.display().name()));
                rows.add(Map.of("id", res.id().asString(), "label", label));
            }
            return rows;
        });
        reg.registerActionHandle("weave:loom-pick-resonance", ctx -> {
            Player p = ctx.player();
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null) {
                var s = players.session(p.getUniqueId());
                WeaveKey rk = WeaveKey.tryParse(chosen, "codex");
                if (s != null && rk != null) {
                    sendTxResult(p, null, players.applyLoomBoard(p, s.state().activeLoomBoard().withActiveResonance(rk),
                            p.hasPermission("aetherweave.admin")));
                }
                openLoom(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:loom-save-stance", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                var s = players.session(p.getUniqueId());
                if (s != null) {
                    Object rawShift = ctx.submission().values().get("shift_f");
                    Object rawAuto = ctx.submission().values().get("auto_exit");
                    boolean shiftF = rawShift instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(rawShift));
                    boolean autoExit = rawAuto instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(rawAuto));
                    s.state().setStancePrefs(new StancePreferences(autoExit, shiftF));
                    players.markDirtyAndRefresh(p.getUniqueId(), ProfileState.DIRTY_PLAYER);
                }
                openLoom(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:loadout-save", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                Object rawName = ctx.submission().values().get("name");
                String clean = rawName != null ? rawName.toString().trim() : "";
                if (!clean.isEmpty()) {
                    String id = clean.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
                    if (id.replace("_", "").replace("-", "").isEmpty()) {
                        id = "preset_" + Integer.toHexString(clean.hashCode()) + "_" + (System.currentTimeMillis() & 0xFFFFL);
                    }
                    players.saveLoadout(p.getUniqueId(), id, clean);
                    messagesSupplier.get().sendArgs(p, "cmd.loadout-saved", "name", clean);
                }
                openLoadouts(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:bindable-skills", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            var s = players.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return List.of();
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs.resolveLocale(p);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (SkillProgress sp : s.state().skills().values()) {
                if (sp.learnedLevel() <= 0 || !sp.equipped()) continue;
                SkillDefinition sd = snap.skill(sp.skillId());
                if (sd == null || SkillCardFormatter.isPurePassive(sd)) continue;
                rows.add(Map.of("id", sd.id().asString(), "label", WeaveTextHelper.resolveMarkup(msgs, loc, sd.display().name())));
            }
            return rows;
        });
        reg.registerActionHandle("weave:bind-slot-pick", ctx -> {
            Player p = ctx.player();
            Object rawSlot = ctx.value("slot");
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null && rawSlot != null) {
                WeaveKey key = WeaveKey.tryParse(chosen, WeaveKey.DEFAULT_NAMESPACE);
                if (key != null) players.bindSlot(p.getUniqueId(), rawSlot.toString(), key);
                openBindings(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:confirm-respec", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                String op = String.valueOf(ctx.value("row.argument"));
                WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
                WeaveKey discId = WeaveKey.tryParse(String.valueOf(ctx.value("discipline_id")), WeaveKey.DEFAULT_NAMESPACE);
                if ("yes".equals(op) && skillId != null) {
                    sendTxResult(p, skillId, players.unlearn(p.getUniqueId(), skillId,
                            snapshotSupplier.get().settings().cascadeUnlearnByDefault()));
                }
                if (discId != null) openTree(p, discId);
                else openHub(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:confirm-delete-loadout", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                String op = String.valueOf(ctx.value("row.argument"));
                Object lid = ctx.value("loadout_id");
                if ("yes".equals(op) && lid != null) {
                    sendTxResult(p, null, players.deleteLoadout(p.getUniqueId(), lid.toString()));
                }
                openLoadouts(p);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:socket-bench-entries", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var s = players.session(p.getUniqueId());
            WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
            if (snap == null || s == null || skillId == null) return List.of();
            SkillDefinition sd = snap.skill(skillId);
            SkillProgress sp = s.state().skills().get(skillId);
            if (sd == null || sp == null) return List.of();
            return WeaveDialogViews.buildSocketBenchRows(snap, messagesSupplier.get(), players, s, sd, sp, p);
        });
        reg.registerActionHandle("weave:socket-bench-pick", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
                String picked = String.valueOf(ctx.value("row.argument"));
                if (skillId != null && picked != null) {
                    boolean adminBypass = p.hasPermission("aetherweave.admin");
                    if (picked.startsWith("remove:")) {
                        WeaveKey ak = WeaveKey.tryParse(picked.substring("remove:".length()), "augment");
                        if (ak != null) sendTxResult(p, skillId, players.unsocketAugment(p.getUniqueId(), skillId, ak));
                    } else if (picked.startsWith("add:")) {
                        WeaveKey ak = WeaveKey.tryParse(picked.substring("add:".length()), "augment");
                        if (ak != null) sendTxResult(p, skillId, players.socketAugment(p.getUniqueId(), skillId, ak, !adminBypass));
                    }
                    openSocketBenchDialog(p, skillId);
                }
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:socket-bench-back", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
                if (skillId != null) openSkillDetailDialog(p, skillId);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:preview-cast", ctx -> {
            Object req = ctx.value("preview_request");
            if (req instanceof PreviewCastRequest pr && previewCastHandler != null) {
                previewCastHandler.accept(pr);
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:detail-action", ctx -> {
            Player p = ctx.player();
            if (p == null) return com.aether.action.ActionResult.CONTINUE;
            String op = String.valueOf(ctx.value("row.argument"));
            WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
            WeaveKey discId = WeaveKey.tryParse(String.valueOf(ctx.value("discipline_id")), WeaveKey.DEFAULT_NAMESPACE);
            switch (op) {
                case "upgrade" -> {
                    if (skillId != null) {
                        sendTxResult(p, skillId, players.learnOrUpgrade(p.getUniqueId(), skillId));
                        openSkillDetailDialog(p, skillId);
                    }
                }
                case "toggle-equip" -> {
                    if (skillId != null) {
                        var s = players.session(p.getUniqueId());
                        SkillProgress sp = s != null ? s.state().skills().get(skillId) : null;
                        sendTxResult(p, skillId, players.setEquipped(p.getUniqueId(), skillId, sp == null || !sp.equipped()));
                        openSkillDetailDialog(p, skillId);
                    }
                }
                case "prefs" -> { if (skillId != null) openPreferenceDialog(p, skillId); }
                case "sockets" -> { if (skillId != null) openSocketBenchDialog(p, skillId); }
                case "respec" -> {
                    if (skillId != null) {
                        openRespecConfirmDialog(p, skillId);
                    }
                }
                default -> {
                    if (discId != null) openTree(p, discId);
                    else openHub(p);
                }
            }
            return com.aether.action.ActionResult.CONTINUE;
        });
    }

    private void openRespecConfirmDialog(Player player, WeaveKey skillId) {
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

    private void openDeleteLoadoutConfirmDialog(Player player, String loadoutId) {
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

    private void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult res) {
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

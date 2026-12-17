package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuRegistry;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.SkillTransactionService;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/** Registers declarative SparrowUI menu data sources for {@link WeaveMenuAndDialogHost}. */
final class WeaveMenuSourceRegistrar {

    private final WeaveMenuAndDialogHost host;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final IconPrototypeCache iconCache;
    private final LoomCellEntryBuilder loomEntries;

    WeaveMenuSourceRegistrar(
            WeaveMenuAndDialogHost host,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<Map<WeaveKey, CompiledTree>> treesSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache
    ) {
        this.host = host;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.snapshotSupplier = snapshotSupplier;
        this.treesSupplier = treesSupplier;
        this.messagesSupplier = messagesSupplier;
        this.iconCache = iconCache;
        this.loomEntries = new LoomCellEntryBuilder(host, sessions, snapshotSupplier, messagesSupplier, iconCache);
    }

    void registerAll(MenuRegistry registry) {
        registry.registerDataSource("weave:disciplines", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap == null ? List.<DisciplineDefinition>of()
                            : snap.sortedDisciplines().stream().filter(DisciplineDefinition::enabled).toList();
                },
                (viewer, parent, disc) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    var s = sessions.session(viewer.getUniqueId());
                    DisciplineProgress dp = s != null ? s.state().disciplines().get(disc.id()) : null;
                    int lv = dp != null ? dp.level() : 1;
                    int pts = dp != null ? dp.spendablePoints() : 0;
                    double xp = dp != null ? dp.xp() : 0.0;
                    double req = LearningTransactionEngine.xpRequiredForLevel(disc.xpFormula(), lv);
                    List<FoldModule> inDisc = snap != null ? snap.skillsInDiscipline(disc.id()) : List.of();
                    int learnedCount = 0;
                    if (s != null) {
                        PlayerWeaveView view = s.state().toView();
                        for (FoldModule sk : inDisc) {
                            if (view.effectiveLevel(sk.id()) > 0) learnedCount++;
                        }
                    }
                    String brief = disc.display().effectiveLore(true).isEmpty()
                            ? "" : WeaveTextHelper.resolveMarkup(msgs, loc, disc.display().effectiveLore(true).getFirst());
                    return EntryData.builder(parent)
                            .prototype(WeaveTextHelper.buildBukkitIcon(disc.display(), viewer, iconCache))
                            .attr(WeaveMenuAndDialogHost.KEY_DISCIPLINE, disc.id())
                            .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, disc.display().name()))
                            .parsedVar("brief", brief)
                            .var("level", lv).var("points", pts)
                            .var("learned", learnedCount).var("total", inDisc.size())
                            .var("xp", WeaveTextHelper.fmt(xp)).var("xp_req", WeaveTextHelper.fmt(req))
                            .build();
                }
        ));

        registry.registerDataSource("weave:tree-skills", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, session) -> {
                    WeaveKey discId = session.get(WeaveMenuAndDialogHost.KEY_DISCIPLINE);
                    CompiledTree tree = discId != null ? treesSupplier.get().get(discId) : null;
                    if (tree == null) return List.<CompiledNode>of();
                    List<CompiledNode> list = new ArrayList<>(tree.skillNodes().values());
                    list.sort(Comparator.comparingInt(CompiledNode::depth).thenComparingDouble(CompiledNode::y));
                    return list;
                },
                (viewer, parent, node) -> {
                    FoldModule skill = node.skill();
                    AttachmentSpec.Skill skAttr = skill.asSkill();
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = sessions.session(viewer.getUniqueId());
                    PlayerWeaveView view = s != null ? s.state().toView() : null;
                    SkillProgress sp = view != null ? view.skills().get(skill.id()) : null;
                    int lv = view != null ? view.effectiveLevel(skill.id()) : 0;
                    int max = skill.maxLevel();
                    boolean learned = sp != null && sp.learnedLevel() > 0;
                    boolean equipped = !learned || sp.equipped();
                    DisciplineDefinition disc = (snap != null && skAttr != null) ? snap.discipline(skAttr.disciplineId()) : null;
                    BudgetMode mode = (disc != null && snap != null)
                            ? disc.effectiveBudgetMode(snap.settings().defaultBudgetMode()) : BudgetMode.SKILL_POINTS;
                    int maxSockets = (learned && snap != null)
                            ? LearningTransactionEngine.maxSocketsFor(snap, s.state(), skill, sp.learnedLevel()) : 0;
                    List<FoldModule> socketed = (sp != null && snap != null)
                            ? LearningTransactionEngine.resolveSocketedRunes(snap, sp.socketedAugments()) : List.of();
                    boolean discount = s != null && snap != null && skillTx.hasAugmentDiscount(snap, s.state());
                    DisciplineProgress dp = (view != null && skAttr != null) ? view.disciplines().get(skAttr.disciplineId()) : null;
                    int discLv = dp != null ? dp.level() : 1;
                    int masterLv = view != null ? view.masterLevel() : 1;

                    List<String> cardLines = snap != null
                            ? SkillCardFormatter.formatTreeCard(snap, msgs, loc, view, node, mode, maxSockets, socketed, discount)
                            : WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, masterLv);
                    String status = SkillCardFormatter.statusPill(msgs, loc, view, node, skill, lv, max, equipped);
                    int nextCost = lv < max ? LearningTransactionEngine.pointCostForLevel(skill, lv + 1) : 0;
                    int capCost = LearningTransactionEngine.skillCapacityCost(skill, Math.max(1, lv));

                    var icon = WeaveTextHelper.buildBukkitIcon(skill.baseDisplay(), viewer, iconCache);
                    if (lv > 0) icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
                    return EntryData.builder(parent)
                            .prototype(icon)
                            .attr(WeaveMenuAndDialogHost.KEY_SKILL, skill.id())
                            .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name()))
                            .parsedVar("level_pips", SkillCardFormatter.levelIndicator(lv, max))
                            .var("level", lv).var("max", max)
                            .parsedVar("status", status)
                            .parsedVar("card_lore", String.join("\n", cardLines))
                            .parsedVar("vars_lore", String.join("\n", WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, masterLv)))
                            .var("cost_points", nextCost).var("cap_cost", capCost)
                            .build();
                }
        ));

        registry.registerDataSource("weave:loadouts", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (viewer, _) -> {
                    var s = sessions.session(viewer.getUniqueId());
                    return s != null ? List.copyOf(s.state().loadouts().values()) : List.<LoadoutSpec>of();
                },
                (viewer, parent, loadout) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = sessions.session(viewer.getUniqueId());
                    boolean active = s != null && loadout.loadoutId().equals(s.state().activeLoadout());
                    String badge = active ? msg(msgs, loc, "ui.loadouts.active-badge", "<#4ade80>[Active]</#4ade80>") : "";
                    return EntryData.builder(parent)
                            .attr(WeaveMenuAndDialogHost.KEY_LOADOUT, loadout.loadoutId())
                            .var("name", loadout.name())
                            .parsedVar("active_badge", badge)
                            .var("count", loadout.equippedSkills().size())
                            .build();
                }
        ));

        registry.registerDataSource("weave:bindings", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap != null ? snap.runtimeRules().bindSlots() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.bindSlots();
                },
                (viewer, parent, slot) -> {
                    MessageBundle msgs = messagesSupplier.get();
                    Locale loc = msgs.resolveLocale(viewer);
                    var s = sessions.session(viewer.getUniqueId());
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    WeaveKey bound = null;
                    if (s != null) {
                        LoadoutSpec active = s.state().loadouts().get(s.state().activeLoadout());
                        if (active != null) bound = active.slotBindings().get(slot);
                    }
                    FoldModule sd = (bound != null && snap != null) ? snap.skill(bound) : null;
                    String boundName = sd != null
                            ? WeaveTextHelper.resolveMarkup(msgs, loc, sd.baseDisplay().name())
                            : msg(msgs, loc, "ui.bindings.unbound", "<#64748b>Unbound</#64748b>");
                    return EntryData.builder(parent)
                            .attr(WeaveMenuAndDialogHost.KEY_BIND_SLOT, slot)
                            .var("slot", slot).parsedVar("bound_name", boundName)
                            .build();
                }
        ));

        registry.registerDataSource("weave:loom-grid", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    List<GridPos> cells = new ArrayList<>(LoomModels.GRID_CELL_COUNT);
                    for (int r = 0; r < LoomModels.GRID_ROWS; r++) {
                        for (int c = 0; c < LoomModels.GRID_COLS; c++) cells.add(new GridPos(r, c));
                    }
                    return cells;
                },
                loomEntries::buildLoomCellEntry
        ));

        registry.registerDataSource("weave:forge-recipes", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap == null ? List.<RuneRecipeSpec>of() : List.copyOf(snap.recipes().values());
                },
                loomEntries::buildForgeRecipeEntry
        ));
    }
}

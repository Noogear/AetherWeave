package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.LoomModels.CellKind;
import com.aether.weave.api.model.LoomModels.ConduitDefinition;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.LoomPlacement;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.model.LoomModels.TileKind;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.AugmentSummaryFormatter.msg;

/**
 * Registers declarative SparrowUI menu data sources and builds Loom/Forge entries
 * for {@link WeaveMenuAndDialogHost}.
 */
final class WeaveMenuSourceRegistrar {

    private final WeaveMenuAndDialogHost host;
    private final WeavePlayerManager players;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final IconPrototypeCache iconCache;

    WeaveMenuSourceRegistrar(
            WeaveMenuAndDialogHost host,
            WeavePlayerManager players,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<Map<WeaveKey, CompiledTree>> treesSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache
    ) {
        this.host = host;
        this.players = players;
        this.snapshotSupplier = snapshotSupplier;
        this.treesSupplier = treesSupplier;
        this.messagesSupplier = messagesSupplier;
        this.iconCache = iconCache;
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
                            .prototype(WeaveTextHelper.buildBukkitIcon(disc.display(), viewer, iconCache))
                            .attr(WeaveMenuAndDialogHost.KEY_DISCIPLINE, disc.id())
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

                    var icon = WeaveTextHelper.buildBukkitIcon(skill.display(), viewer, iconCache);
                    if (lv > 0) icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
                    return EntryData.builder(parent)
                            .prototype(icon)
                            .attr(WeaveMenuAndDialogHost.KEY_SKILL, skill.id())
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
                host.viewerSignal(),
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
                            .attr(WeaveMenuAndDialogHost.KEY_BIND_SLOT, slot)
                            .var("slot", slot)
                            .parsedVar("bound_name", boundName)
                            .build();
                }
        ));

        registry.registerDataSource("weave:loom-grid", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    List<GridPos> cells = new ArrayList<>(LoomModels.GRID_CELL_COUNT);
                    for (int r = 0; r < LoomModels.GRID_ROWS; r++) {
                        for (int c = 0; c < LoomModels.GRID_COLS; c++) {
                            cells.add(new GridPos(r, c));
                        }
                    }
                    return cells;
                },
                this::buildLoomCellEntry
        ));

        registry.registerDataSource("weave:forge-recipes", MenuDataSource.ofViewerSignal(
                host.viewerSignal(),
                (_, _) -> {
                    WeaveRegistrySnapshot snap = snapshotSupplier.get();
                    return snap == null ? List.<RuneRecipeSpec>of() : List.copyOf(snap.recipes().values());
                },
                this::buildForgeRecipeEntry
        ));
    }

    private EntryData buildLoomCellEntry(Player viewer, MenuSession parent, GridPos pos) {
        var s = players.session(viewer.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) {
            return EntryData.builder(parent).attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos).var("name", " ").var("lore", "").build();
        }
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(viewer);
        int masterLv = s.state().masterLevel();
        LoomBoardSpec board = s.state().activeLoomBoard();
        var compiled = LoomGridCompiler.compile(snap, s.state().toView(), board, false);
        LoomPlacement placed = board.placements().get(pos);

        GridPos focusPos = host.inspectedRunePos(viewer.getUniqueId());
        LoomGridCompiler.ResolvedRune focusRune = focusPos != null ? compiled.runesByPos().get(focusPos) : null;
        if (focusPos != null && focusRune == null) {
            host.removeInspectedRunePos(viewer.getUniqueId(), focusPos);
            focusPos = null;
        }
        boolean inFocusRange = focusRune != null && focusRune.coveredCells().contains(pos);

        List<LoomGridCompiler.ResolvedRune> coveringRunes = new ArrayList<>();
        for (var rr : compiled.runesByPos().values()) {
            if (rr.coveredCells().contains(pos)) coveringRunes.add(rr);
        }

        if (!pos.isUnlocked(masterLv)) {
            return EntryData.builder(parent)
                    .prototype(host.buildLockedIcon())
                    .attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos)
                    .parsedVar("name", msg(msgs, loc, "ui.loom.cell-locked-name", "<#64748b>🔒 Locked ({row},{col})</#64748b>")
                            .replace("{row}", String.valueOf(pos.row())).replace("{col}", String.valueOf(pos.col())))
                    .parsedVar("lore", msg(msgs, loc, "ui.loom.cell-locked-lore", "<#94a3b8>Unlocks at Master Lv.{level}</#94a3b8>")
                            .replace("{level}", String.valueOf(pos.unlockMasterLevel())))
                    .build();
        }
        if (placed == null) {
            return buildEmptyCellEntry(parent, pos, msgs, loc, focusRune, inFocusRange, coveringRunes);
        }

        List<String> lines = new ArrayList<>();
        ItemStack icon;
        String name;
        if (placed.kind() == TileKind.FORM) {
            SkillDefinition sd = snap.skill(placed.tileId());
            var rf = compiled.formsByPos().get(pos);
            icon = sd != null ? WeaveTextHelper.buildBukkitIcon(sd.display(), viewer, iconCache) : new ItemStack(Material.BOOK);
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
            icon = ad != null ? WeaveTextHelper.buildBukkitIcon(ad.display(), viewer, iconCache) : new ItemStack(Material.AMETHYST_SHARD);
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
            icon = cd != null ? WeaveTextHelper.buildBukkitIcon(cd.display(), viewer, iconCache) : new ItemStack(Material.REPEATER);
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

        return EntryData.builder(parent).prototype(icon).attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos)
                .parsedVar("name", name).parsedVar("lore", String.join("\n", lines)).build();
    }

    private EntryData buildEmptyCellEntry(
            MenuSession parent,
            GridPos pos,
            MessageBundle msgs,
            Locale loc,
            LoomGridCompiler.ResolvedRune focusRune,
            boolean inFocusRange,
            List<LoomGridCompiler.ResolvedRune> coveringRunes
    ) {
        CellKind kind = pos.cellKind();
        boolean energized = !coveringRunes.isEmpty();
        ItemStack emptyStack = host.buildEmptyCellIcon(kind, inFocusRange, energized);
        boolean glint = inFocusRange || (energized && kind != CellKind.NORMAL);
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
        return EntryData.builder(parent).prototype(emptyStack).attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos)
                .parsedVar("name", title).parsedVar("lore", String.join("\n", emptyLines)).build();
    }

    private EntryData buildForgeRecipeEntry(Player viewer, MenuSession parent, RuneRecipeSpec recipe) {
        var s = players.session(viewer.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(viewer);
        RuneItemService runeItems = host.runeItems();
        RuneForgeService runeForge = host.runeForge();
        ItemStack icon = (runeItems != null && snap != null)
                ? runeItems.createRecipeOutput(snap, recipe, 1)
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
        return EntryData.builder(parent).prototype(icon).attr(WeaveMenuAndDialogHost.KEY_RECIPE, recipe.id())
                .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, recipe.display().name()))
                .parsedVar("lore", String.join("\n", lore))
                .build();
    }
}

package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuSession;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.CellKind;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.LoomPlacement;
import com.aether.weave.api.model.LoomModels.RuneRarity;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.model.LoomModels.RuneTopology;
import com.aether.weave.api.model.LoomModels.TileKind;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.player.PlayerSessionStore;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/** Renders 2D Loom Grid cell entries and Rune Forge recipe entries for {@link WeaveMenuSourceRegistrar}. */
final class LoomCellEntryBuilder {

    private final WeaveMenuAndDialogHost host;
    private final PlayerSessionStore sessions;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final IconPrototypeCache iconCache;

    LoomCellEntryBuilder(
            WeaveMenuAndDialogHost host,
            PlayerSessionStore sessions,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache
    ) {
        this.host = host;
        this.sessions = sessions;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        this.iconCache = iconCache;
    }

    EntryData buildLoomCellEntry(Player viewer, MenuSession parent, GridPos pos) {
        var s = sessions.session(viewer.getUniqueId());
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
            FoldModule sd = snap.skill(placed.tileId());
            var rf = compiled.formsByPos().get(pos);
            icon = sd != null ? WeaveTextHelper.buildBukkitIcon(sd.baseDisplay(), viewer, iconCache) : new ItemStack(Material.BOOK);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            String rawName = sd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, sd.baseDisplay().name()) : placed.tileId().asString();
            if (inFocusRange && sd != null) {
                String fName = WeaveTextHelper.resolveMarkup(msgs, loc, focusRune.runeModule().baseDisplay().name());
                boolean activeFromFocus = rf != null && rf.appliedRunes().stream().anyMatch(lr -> lr.sourcePos().equals(focusRune.pos()));
                boolean compat = LoomGridCompiler.checkCompatible(sd, focusRune.runeModule(), List.of()).compatible();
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
                                .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, lr.runeModule().baseDisplay().name()))
                                .replace("{rank}", String.valueOf(lr.rank())));
                    }
                } else {
                    lines.add(msg(msgs, loc, "ui.loom.form-runes-empty", "<#64748b>No linked Runes</#64748b>"));
                }
                if (!rf.outgoingConduits().isEmpty()) {
                    lines.add(msg(msgs, loc, "ui.loom.form-conduits-header", "<#f59e0b>Conduit Outputs:</#f59e0b>"));
                    String cTpl = msg(msgs, loc, "ui.loom.form-conduits-item", "  <#fde68a>{arrow} triggers {target}</#fde68a>");
                    for (var lc : rf.outgoingConduits()) {
                        FoldModule dst = snap.skill(lc.downstreamSkill());
                        String dstName = dst != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dst.baseDisplay().name()) : lc.downstreamSkill().asString();
                        lines.add(cTpl.replace("{arrow}", lc.direction().arrow()).replace("{target}", dstName));
                    }
                }
            }
            lines.add(msg(msgs, loc, "ui.loom.form-actions-hint", "<#64748b>Left: Replace | Right: Remove | Shift+Right: Details</#64748b>"));
        } else if (placed.kind() == TileKind.RUNE) {
            FoldModule ad = snap.rune(placed.tileId());
            AttachmentSpec.Rune rs = ad != null ? ad.asRune() : null;
            var rr = compiled.runesByPos().get(pos);
            boolean isFocused = pos.equals(focusPos);
            icon = ad != null ? WeaveTextHelper.buildBukkitIcon(ad.baseDisplay(), viewer, iconCache) : new ItemStack(Material.AMETHYST_SHARD);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            int rank = rr != null ? rr.rank() : Math.max(1, s.state().runeRank(placed.tileId()));
            RuneRarity rarity = rs != null ? rs.rarity() : RuneRarity.COMMON;
            String rawRuneName = ad != null ? rarity.colorTag() + WeaveTextHelper.resolveMarkup(msgs, loc, ad.baseDisplay().name()) : placed.tileId().asString();
            String baseName = rawRuneName + " <#fbbf24>Lv." + rank + "</#fbbf24>";
            name = isFocused
                    ? msg(msgs, loc, "ui.loom.rune-focus-prefix", "<#4ade80>[🔍 Previewing]</#4ade80> {name}").replace("{name}", baseName)
                    : baseName;
            if (ad != null) {
                String hubBadge = rr != null && rr.onHub() ? msg(msgs, loc, "ui.loom.hub-badge", " <#22d3ee>[Hub +1]</#22d3ee>") : "";
                String ovBadge = rr != null && rr.overloaded() ? msg(msgs, loc, "ui.loom.overload-badge", " <#f97316>[Overload +20%]</#f97316>") : "";
                lines.add(msg(msgs, loc, "ui.loom.rune-stats-line", "<#94a3b8>Pattern: {topology} · Load {load}{hub}{overload}</#94a3b8>")
                        .replace("{topology}", RuneItemService.topologyLabel(msgs, loc, rs != null ? rs.topology() : RuneTopology.CROSS))
                        .replace("{load}", String.valueOf(rr != null ? rr.loadCost() : (rs != null ? rs.loadCost() : 1)))
                        .replace("{hub}", hubBadge)
                        .replace("{overload}", ovBadge));
                for (String dl : ad.baseDisplay().effectiveLore(true)) lines.add(WeaveTextHelper.resolveMarkup(msgs, loc, dl));
                if (rr != null) {
                    Set<GridPos> empPos = new HashSet<>();
                    for (GridPos cp : rr.coveredCells()) {
                        var rf = compiled.formsByPos().get(cp);
                        if (rf != null && rf.appliedRunes().stream().anyMatch(lr -> lr.sourcePos().equals(pos))) empPos.add(cp);
                    }
                    lines.add(msg(msgs, loc, "ui.loom.rune-map-header", "<#64748b>Board Coverage (◈Self ★Active ▣Reach):</#64748b>"));
                    for (String mapRow : RuneItemService.renderBoardCoverageDiagram(pos, rr.coveredCells(), empPos)) lines.add("  " + mapRow);
                    if (!rr.empoweredForms().isEmpty()) {
                        List<String> formNames = new ArrayList<>();
                        for (WeaveKey fid : rr.empoweredForms()) {
                            FoldModule fsd = snap.skill(fid);
                            formNames.add(fsd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, fsd.baseDisplay().name()) : fid.key());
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
            FoldModule cd = snap.conduit(placed.tileId());
            var rc = compiled.conduitsByPos().get(pos);
            icon = cd != null ? WeaveTextHelper.buildBukkitIcon(cd.baseDisplay(), viewer, iconCache) : new ItemStack(Material.REPEATER);
            icon.editMeta(m -> m.setEnchantmentGlintOverride(true));
            String cName = cd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, cd.baseDisplay().name()) : placed.tileId().asString();
            name = cName + " <#fbbf24>[" + placed.direction().arrow() + "]</#fbbf24>";
            if (rc != null && rc.linked()) {
                FoldModule up = snap.skill(rc.upstreamForm());
                FoldModule dn = snap.skill(rc.downstreamForm());
                String upName = up != null ? WeaveTextHelper.resolveMarkup(msgs, loc, up.baseDisplay().name()) : rc.upstreamForm().asString();
                String dnName = dn != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dn.baseDisplay().name()) : rc.downstreamForm().asString();
                lines.add(msg(msgs, loc, "ui.loom.conduit-linked", "<#4ade80>✔ Linked:</#4ade80> {upstream} {arrow} {downstream}")
                        .replace("{upstream}", upName).replace("{arrow}", placed.direction().arrow()).replace("{downstream}", dnName));
            } else {
                lines.add(msg(msgs, loc, "ui.loom.conduit-unlinked", "<#f87171>⚠ Unlinked Conduit</#f87171>"));
            }
            lines.add(msg(msgs, loc, "ui.loom.conduit-actions-hint", "<#64748b>Shift+Left: Rotate | Left: Replace | Right: Remove</#64748b>"));
        }

        return EntryData.builder(parent).prototype(icon).attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos)
                .parsedVar("name", name).parsedVar("lore", String.join("\n", lines)).build();
    }

    private EntryData buildEmptyCellEntry(
            MenuSession parent, GridPos pos, MessageBundle msgs, Locale loc,
            LoomGridCompiler.ResolvedRune focusRune, boolean inFocusRange, List<LoomGridCompiler.ResolvedRune> coveringRunes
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
                : (energized ? msg(msgs, loc, "ui.loom.cell-energized-suffix", "{title} <#38bdf8>⚡</#38bdf8>").replace("{title}", baseTitle) : baseTitle);

        List<String> emptyLines = new ArrayList<>();
        if (inFocusRange) {
            String fName = WeaveTextHelper.resolveMarkup(msgs, loc, focusRune.runeModule().baseDisplay().name());
            emptyLines.add(msg(msgs, loc, "ui.loom.cell-preview-banner", "<#4ade80>✦ Inside [{rune}] reach!</#4ade80>").replace("{rune}", fName));
            emptyLines.add(msg(msgs, loc, "ui.loom.cell-preview-hint", "<#cbd5e1>Place a compatible Form here</#cbd5e1>"));
        } else if (energized) {
            emptyLines.add(msg(msgs, loc, "ui.loom.cell-energized-header", "<#38bdf8>⚡ Energized by:</#38bdf8>"));
            String itemTpl = msg(msgs, loc, "ui.loom.cell-energized-item", "  <#e2e8f0>• {name} <#fbbf24>Lv.{rank}</#fbbf24></#e2e8f0>");
            for (var rr : coveringRunes) {
                emptyLines.add(itemTpl
                        .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, rr.runeModule().baseDisplay().name()))
                        .replace("{rank}", String.valueOf(rr.rank())));
            }
        }
        if (kind == CellKind.HUB) emptyLines.add(msg(msgs, loc, "ui.loom.cell-hub-desc", "<#bae6fd>Hub Anchor: Rune reach +1</#bae6fd>"));
        else if (kind == CellKind.OVERLOAD) emptyLines.add(msg(msgs, loc, "ui.loom.cell-overload-desc", "<#fed7aa>Overload Corner: +20% power (+1 load)</#fed7aa>"));
        else if (!energized && !inFocusRange) emptyLines.add(msg(msgs, loc, "ui.loom.cell-normal-desc", "<#cbd5e1>Place Forms and Runes adjacent</#cbd5e1>"));
        emptyLines.add(msg(msgs, loc, "ui.loom.cell-empty-action", "<#4ade80>▶ Left-click to place</#4ade80>"));

        if (glint) emptyStack.editMeta(m -> m.setEnchantmentGlintOverride(true));
        return EntryData.builder(parent).prototype(emptyStack).attr(WeaveMenuAndDialogHost.KEY_LOOM_POS, pos)
                .parsedVar("name", title).parsedVar("lore", String.join("\n", emptyLines)).build();
    }

    EntryData buildForgeRecipeEntry(Player viewer, MenuSession parent, RuneRecipeSpec recipe) {
        var s = sessions.session(viewer.getUniqueId());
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
                    .replace("{color}", c).replace("{aspect}", aspectName)
                    .replace("{have}", String.valueOf(lv)).replace("{need}", String.valueOf(recipe.requiredAspectLevel())));
        }
        if (recipe.dustCost() > 0) {
            int have = s != null ? s.state().loomDust() : 0;
            String c = have >= recipe.dustCost() ? "<#4ade80>" : "<#f87171>";
            lore.add(msg(msgs, loc, "ui.forge.req-dust", "{color}• Loom Dust: {have}/{need}</color>")
                    .replace("{color}", c).replace("{have}", String.valueOf(have)).replace("{need}", String.valueOf(recipe.dustCost())));
        }
        if (recipe.expLevelCost() > 0) {
            String c = viewer.getLevel() >= recipe.expLevelCost() ? "<#4ade80>" : "<#f87171>";
            lore.add(msg(msgs, loc, "ui.forge.req-exp", "{color}• EXP Level: {have}/{need}</color>")
                    .replace("{color}", c).replace("{have}", String.valueOf(viewer.getLevel())).replace("{need}", String.valueOf(recipe.expLevelCost())));
        }
        String itemTpl = msg(msgs, loc, "ui.forge.req-item", "{color}• {item}: {have}/{need}</color>");
        for (var e : recipe.ingredients().entrySet()) {
            int have = RuneForgeService.countMatching(viewer.getInventory(), e.getKey());
            String c = have >= e.getValue() ? "<#4ade80>" : "<#f87171>";
            lore.add(itemTpl.replace("{color}", c).replace("{item}", e.getKey())
                    .replace("{have}", String.valueOf(have)).replace("{need}", String.valueOf(e.getValue())));
        }
        return EntryData.builder(parent).prototype(icon).attr(WeaveMenuAndDialogHost.KEY_RECIPE, recipe.id())
                .parsedVar("name", WeaveTextHelper.resolveMarkup(msgs, loc, recipe.display().name()))
                .parsedVar("lore", String.join("\n", lore))
                .build();
    }
}

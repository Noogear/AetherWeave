package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DialogSession;
import com.aether.gui.menu.ActionContext;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.LoomPlacement;
import com.aether.weave.api.model.LoomModels.RuneTopology;
import com.aether.weave.api.model.LoomModels.StancePreferences;
import com.aether.weave.api.model.LoomModels.TileKind;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/** Handles Loom cell interactions and Paper native picker/confirmation dialogs for {@link WeaveMenuAndDialogHost}. */
final class LoomDialogController {

    private final WeaveMenuAndDialogHost host;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final ProgressionService progression;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;

    LoomDialogController(
            WeaveMenuAndDialogHost host,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            ProgressionService progression,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.host = host;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.progression = progression;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    void handleLoomCellClick(ActionContext ctx) {
        GridPos pos = ctx.get(WeaveMenuAndDialogHost.KEY_LOOM_POS);
        if (pos == null) return;
        Player p = ctx.player();
        var s = sessions.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        if (!pos.isUnlocked(s.state().masterLevel()) && !p.hasPermission("aetherweave.admin")) return;

        LoomBoardSpec cur = s.state().activeLoomBoard();
        LoomPlacement existing = cur.placements().get(pos);
        String click = ctx.arg(0, "LEFT");

        if ("RIGHT".equals(click)) {
            if (existing != null) {
                host.removeInspectedRunePos(p.getUniqueId(), pos);
                host.sendTxResult(p, null, progression.applyLoomBoard(p, cur.withoutPlacement(pos), p.hasPermission("aetherweave.admin")));
            }
            return;
        }
        if ("SHIFT_LEFT".equals(click) && existing != null && existing.kind() == TileKind.RUNE) {
            GridPos prev = host.inspectedRunePos(p.getUniqueId());
            if (pos.equals(prev)) {
                host.clearInspectedRunePos(p.getUniqueId());
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 0.9f);
            } else {
                host.setInspectedRunePos(p.getUniqueId(), pos);
                p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.35f);
            }
            host.notifyViewerChanged(p.getUniqueId());
            return;
        }
        if ("SHIFT_LEFT".equals(click) && existing != null && existing.kind() == TileKind.CONDUIT) {
            host.sendTxResult(p, null, progression.applyLoomBoard(p, cur.withPlacement(pos, existing.rotatedClockwise()), p.hasPermission("aetherweave.admin")));
            return;
        }
        if ("SHIFT_RIGHT".equals(click) && existing != null && existing.kind() == TileKind.FORM) {
            p.closeInventory();
            host.openSkillDetailDialog(p, existing.tileId());
            return;
        }
        p.closeInventory();
        openLoomTilePickerDialog(p, pos);
    }

    private void openLoomTilePickerDialog(Player p, GridPos pos) {
        var rows = buildLoomPickerRows(p, pos);
        if (rows.isEmpty()) {
            messagesSupplier.get().send(p, "ui.loom.no-tiles");
            host.openLoom(p);
            return;
        }
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("row", pos.row());
        vars.put("col", pos.col());
        vars.put("loom_pos", pos);
        host.dialogHost().open(p, "loom_tile_picker", new DialogSession(vars, () -> host.openLoom(p), null));
    }

    List<Map<String, Object>> buildLoomPickerRows(Player p, GridPos pos) {
        var s = sessions.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return List.of();
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(p);
        boolean admin = p.hasPermission("aetherweave.admin");

        List<Map<String, Object>> rows = new ArrayList<>();
        LoomBoardSpec board = s.state().activeLoomBoard();
        Set<WeaveKey> placedForms = new HashSet<>();
        board.placements().forEach((gp, pl) -> {
            if (pl.kind() == TileKind.FORM && !gp.equals(pos)) placedForms.add(pl.tileId());
        });
        String formTpl = msg(msgs, loc, "ui.dialog.loom-picker-form", "<#38bdf8>[Form]</#38bdf8> {name} <#94a3b8>Lv.{level}</#94a3b8>");
        for (SkillProgress sp : s.state().skills().values()) {
            if (sp.learnedLevel() <= 0 || placedForms.contains(sp.skillId())) continue;
            FoldModule sd = snap.skill(sp.skillId());
            if (sd == null || sd.baseTags().stream().anyMatch(t -> "skill.resonance".equals(t.value()))) continue;
            String label = formTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, sd.baseDisplay().name()))
                    .replace("{level}", String.valueOf(sp.learnedLevel()));
            rows.add(Map.of("id", "form:" + sd.id().asString(), "label", label));
        }
        String runeTpl = msg(msgs, loc, "ui.dialog.loom-picker-rune", "<#fbbf24>[Rune]</#fbbf24> {name} <#94a3b8>Lv.{rank} · {topology}</#94a3b8>");
        for (FoldModule ad : snap.runes().values()) {
            if (!admin && !s.state().hasRune(ad.id())) continue;
            int rank = Math.max(1, s.state().runeRank(ad.id()));
            AttachmentSpec.Rune rs = ad.asRune();
            String label = runeTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, ad.baseDisplay().name()))
                    .replace("{rank}", String.valueOf(rank))
                    .replace("{topology}", RuneItemService.topologyLabel(msgs, loc, rs != null ? rs.topology() : RuneTopology.CROSS));
            rows.add(Map.of("id", "rune:" + ad.id().asString(), "label", label));
        }
        String conTpl = msg(msgs, loc, "ui.dialog.loom-picker-conduit", "<#f59e0b>[Conduit]</#f59e0b> {name} <#94a3b8>Lv.{rank}</#94a3b8>");
        for (FoldModule cd : snap.conduits().values()) {
            if (!admin && !s.state().hasRune(cd.id())) continue;
            int rank = Math.max(1, s.state().runeRank(cd.id()));
            String label = conTpl
                    .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, cd.baseDisplay().name()))
                    .replace("{rank}", String.valueOf(rank));
            rows.add(Map.of("id", "conduit:" + cd.id().asString(), "label", label));
        }
        return rows;
    }

    void openLoomResonanceDialog(Player p) {
        var s = sessions.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        var cb = LoomGridCompiler.compile(snap, s.state().toView());
        if (cb.eligibleResonances().isEmpty()) {
            messagesSupplier.get().send(p, "ui.loom.no-resonance");
            return;
        }
        p.closeInventory();
        host.dialogHost().open(p, "loom_resonance", new DialogSession(Map.of(), () -> host.openLoom(p), null));
    }

    void openStancePrefsDialog(Player p) {
        var s = sessions.session(p.getUniqueId());
        if (s == null) return;
        StancePreferences cur = s.state().stancePrefs();
        p.closeInventory();
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("shift_f", String.valueOf(cur.toggleOnShiftSwap()));
        vars.put("auto_exit", String.valueOf(cur.autoExitAfterCast()));
        host.dialogHost().open(p, "loom_stance_prefs", new DialogSession(vars, () -> host.openLoom(p), null));
    }

    void openRespecConfirmDialog(Player player, WeaveKey skillId) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        FoldModule skill = snap != null ? snap.skill(skillId) : null;
        if (skill == null || skill.asSkill() == null) return;
        WeaveKey discId = skill.asSkill().disciplineId();
        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs.resolveLocale(player);
        String skillName = WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name());
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill", skillName);
        vars.put("skill_id", skillId.asString());
        vars.put("discipline_id", discId.asString());
        host.dialogHost().open(player, "confirm_respec", new DialogSession(vars, () -> host.openTree(player, discId), null));
    }

    void openDeleteLoadoutConfirmDialog(Player player, String loadoutId) {
        if ("default".equalsIgnoreCase(loadoutId)) {
            host.sendTxResult(player, null, skillTx.deleteLoadout(player.getUniqueId(), loadoutId));
            host.openLoadouts(player);
            return;
        }
        var s = sessions.session(player.getUniqueId());
        LoadoutSpec cur = s != null ? s.state().loadouts().get(loadoutId) : null;
        String name = cur != null ? cur.name() : loadoutId;
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("name", name);
        vars.put("loadout_id", loadoutId);
        host.dialogHost().open(player, "confirm_delete_loadout", new DialogSession(vars, () -> host.openLoadouts(player), null));
    }
}

package com.aether.weave.plugin.ui;

import com.aether.action.ActionResult;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DialogRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels.Direction;
import com.aether.weave.api.model.LoomModels.GridPos;
import com.aether.weave.api.model.LoomModels.LoomPlacement;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.api.model.LoomModels.StancePreferences;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/**
 * Registers Paper 26.3 declarative dialog actions and data sources for {@link WeaveMenuAndDialogHost}.
 */
final class WeaveDialogActionRegistrar {

    private final WeaveMenuAndDialogHost host;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final ProgressionService progression;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;

    WeaveDialogActionRegistrar(
            WeaveMenuAndDialogHost host,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            ProgressionService progression,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.host = host;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.progression = progression;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    void registerAll(DialogRegistry reg) {
        reg.registerActionHandle("weave:open-hub", ctx -> {
            if (ctx.player() != null) host.openHub(ctx.player());
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-loom", ctx -> {
            if (ctx.player() != null) host.openLoom(ctx.player());
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-forge", ctx -> {
            if (ctx.player() != null) host.openForge(ctx.player());
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-loadouts", ctx -> {
            if (ctx.player() != null) host.openLoadouts(ctx.player());
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:open-bindings", ctx -> {
            if (ctx.player() != null) host.openBindings(ctx.player());
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:sync-adv", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                var s = sessions.session(p.getUniqueId());
                if (s != null) advTracker.syncPlayer(p, false);
                messagesSupplier.get().send(p, "cmd.adv-synced");
            }
            return ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:loom-picker-tiles", ctx -> {
            Player p = ctx.player();
            Object rawPos = ctx.value("loom_pos");
            if (p == null || !(rawPos instanceof GridPos pos)) return List.of();
            return host.buildLoomPickerRows(p, pos);
        });
        reg.registerActionHandle("weave:loom-pick-tile", ctx -> {
            Player p = ctx.player();
            Object rawPos = ctx.value("loom_pos");
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null && rawPos instanceof GridPos pos && chosen != null) {
                var s = sessions.session(p.getUniqueId());
                int idx = chosen.indexOf(':');
                if (s != null && idx > 0) {
                    String prefix = chosen.substring(0, idx);
                    String idRaw = chosen.substring(idx + 1);
                    LoomPlacement pl = switch (prefix) {
                        case "rune" -> LoomPlacement.rune(WeaveKey.parse(idRaw, "augment"));
                        case "conduit" -> LoomPlacement.conduit(WeaveKey.parse(idRaw, "conduit"), Direction.RIGHT);
                        default -> LoomPlacement.form(WeaveKey.parse(idRaw, WeaveKey.DEFAULT_NAMESPACE));
                    };
                    host.sendTxResult(p, null, progression.applyLoomBoard(p, s.state().activeLoomBoard().withPlacement(pos, pl),
                            p.hasPermission("aetherweave.admin")));
                }
                host.openLoom(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:loom-resonances", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            var s = sessions.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return List.of();
            var cb = LoomGridCompiler.compile(snap, s.state().toView());
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs.resolveLocale(p);
            String activeTpl = msg(msgs, loc, "ui.dialog.loom-resonance-active", "<#4ade80>[✔ Active]</#4ade80> {name}");
            String switchTpl = msg(msgs, loc, "ui.dialog.loom-resonance-switch", "<#94a3b8>[Switch]</#94a3b8> {name}");
            List<Map<String, Object>> rows = new ArrayList<>();
            for (FoldModule res : cb.eligibleResonances()) {
                boolean active = cb.activeResonance() != null && cb.activeResonance().id().equals(res.id());
                String label = (active ? activeTpl : switchTpl)
                        .replace("{name}", WeaveTextHelper.resolveMarkup(msgs, loc, res.baseDisplay().name()));
                rows.add(Map.of("id", res.id().asString(), "label", label));
            }
            return rows;
        });
        reg.registerActionHandle("weave:loom-pick-resonance", ctx -> {
            Player p = ctx.player();
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null) {
                var s = sessions.session(p.getUniqueId());
                WeaveKey rk = WeaveKey.tryParse(chosen, "codex");
                if (s != null && rk != null) {
                    host.sendTxResult(p, null, progression.applyLoomBoard(p, s.state().activeLoomBoard().withActiveResonance(rk),
                            p.hasPermission("aetherweave.admin")));
                }
                host.openLoom(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:loom-save-stance", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                var s = sessions.session(p.getUniqueId());
                if (s != null) {
                    Object rawShift = ctx.submission().values().get("shift_f");
                    Object rawAuto = ctx.submission().values().get("auto_exit");
                    boolean shiftF = rawShift instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(rawShift));
                    boolean autoExit = rawAuto instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(rawAuto));
                    s.state().setStancePrefs(new StancePreferences(autoExit, shiftF));
                    sessions.markDirtyAndRefresh(p.getUniqueId(), ProfileState.DIRTY_PLAYER);
                }
                host.openLoom(p);
            }
            return ActionResult.CONTINUE;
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
                    skillTx.saveLoadout(p.getUniqueId(), id, clean);
                    messagesSupplier.get().sendArgs(p, "cmd.loadout-saved", "name", clean);
                }
                host.openLoadouts(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:bindable-skills", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            var s = sessions.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return List.of();
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs.resolveLocale(p);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (SkillProgress sp : s.state().skills().values()) {
                if (sp.learnedLevel() <= 0 || !sp.equipped()) continue;
                FoldModule sd = snap.skill(sp.skillId());
                if (sd == null || SkillCardFormatter.isPurePassive(sd)) continue;
                rows.add(Map.of("id", sd.id().asString(), "label", WeaveTextHelper.resolveMarkup(msgs, loc, sd.baseDisplay().name())));
            }
            return rows;
        });
        reg.registerActionHandle("weave:bind-slot-pick", ctx -> {
            Player p = ctx.player();
            Object rawSlot = ctx.value("slot");
            String chosen = String.valueOf(ctx.value("row.argument"));
            if (p != null && rawSlot != null) {
                WeaveKey key = WeaveKey.tryParse(chosen, WeaveKey.DEFAULT_NAMESPACE);
                if (key != null) skillTx.bindSlot(p.getUniqueId(), rawSlot.toString(), key);
                host.openBindings(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:confirm-respec", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                String op = String.valueOf(ctx.value("row.argument"));
                WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
                WeaveKey discId = WeaveKey.tryParse(String.valueOf(ctx.value("discipline_id")), WeaveKey.DEFAULT_NAMESPACE);
                if ("yes".equals(op) && skillId != null) {
                    host.sendTxResult(p, skillId, skillTx.unlearn(p.getUniqueId(), skillId,
                            snapshotSupplier.get().settings().cascadeUnlearnByDefault()));
                }
                if (discId != null) host.openTree(p, discId);
                else host.openHub(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:confirm-delete-loadout", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                String op = String.valueOf(ctx.value("row.argument"));
                Object lid = ctx.value("loadout_id");
                if ("yes".equals(op) && lid != null) {
                    host.sendTxResult(p, null, skillTx.deleteLoadout(p.getUniqueId(), lid.toString()));
                }
                host.openLoadouts(p);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerDataSourceHandle("weave:socket-bench-entries", ctx -> {
            Player p = ctx.player();
            if (p == null) return List.of();
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var s = sessions.session(p.getUniqueId());
            WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
            if (snap == null || s == null || skillId == null) return List.of();
            FoldModule sd = snap.skill(skillId);
            SkillProgress sp = s.state().skills().get(skillId);
            if (sd == null || sp == null) return List.of();
            return WeaveDialogViews.buildSocketBenchRows(snap, messagesSupplier.get(), skillTx, s, sd, sp, p);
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
                        if (ak != null) host.sendTxResult(p, skillId, progression.unsocketAugment(p.getUniqueId(), skillId, ak));
                    } else if (picked.startsWith("add:")) {
                        WeaveKey ak = WeaveKey.tryParse(picked.substring("add:".length()), "augment");
                        if (ak != null) host.sendTxResult(p, skillId, progression.socketAugment(p.getUniqueId(), skillId, ak, !adminBypass));
                    }
                    host.openSocketBenchDialog(p, skillId);
                }
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:socket-bench-back", ctx -> {
            Player p = ctx.player();
            if (p != null) {
                WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
                if (skillId != null) host.openSkillDetailDialog(p, skillId);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:preview-cast", ctx -> {
            Object req = ctx.value("preview_request");
            var handler = host.previewCastHandler();
            if (req instanceof WeaveMenuAndDialogHost.PreviewCastRequest pr && handler != null) {
                handler.accept(pr);
            }
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("weave:detail-action", ctx -> {
            Player p = ctx.player();
            if (p == null) return ActionResult.CONTINUE;
            String op = String.valueOf(ctx.value("row.argument"));
            WeaveKey skillId = WeaveKey.tryParse(String.valueOf(ctx.value("skill_id")), WeaveKey.DEFAULT_NAMESPACE);
            WeaveKey discId = WeaveKey.tryParse(String.valueOf(ctx.value("discipline_id")), WeaveKey.DEFAULT_NAMESPACE);
            switch (op) {
                case "upgrade" -> {
                    if (skillId != null) {
                        host.sendTxResult(p, skillId, skillTx.learnOrUpgrade(p.getUniqueId(), skillId));
                        host.openSkillDetailDialog(p, skillId);
                    }
                }
                case "toggle-equip" -> {
                    if (skillId != null) {
                        var s = sessions.session(p.getUniqueId());
                        SkillProgress sp = s != null ? s.state().skills().get(skillId) : null;
                        host.sendTxResult(p, skillId, skillTx.setEquipped(p.getUniqueId(), skillId, sp == null || !sp.equipped()));
                        host.openSkillDetailDialog(p, skillId);
                    }
                }
                case "prefs" -> { if (skillId != null) host.openPreferenceDialog(p, skillId); }
                case "sockets" -> { if (skillId != null) host.openSocketBenchDialog(p, skillId); }
                case "respec" -> { if (skillId != null) host.openRespecConfirmDialog(p, skillId); }
                default -> {
                    if (discId != null) host.openTree(p, discId);
                    else host.openHub(p);
                }
            }
            return ActionResult.CONTINUE;
        });
    }
}

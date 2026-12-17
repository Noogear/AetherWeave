package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DialogSession;
import com.aether.gui.menu.ActionContext;
import com.aether.gui.menu.MenuRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Registers all SparrowUI menu click actions for {@link WeaveMenuAndDialogHost}. */
final class WeaveMenuActionBinder {

    private final WeaveMenuAndDialogHost host;
    private final LoomDialogController loomDialogs;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final ProgressionService progression;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;

    WeaveMenuActionBinder(
            WeaveMenuAndDialogHost host,
            LoomDialogController loomDialogs,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            ProgressionService progression,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.host = host;
        this.loomDialogs = loomDialogs;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.progression = progression;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    void registerAll(MenuRegistry registry) {
        registry.registerAction("weave:open-hub", (ActionContext ctx) -> host.openHub(ctx.player()));
        registry.registerAction("weave:open-loom", (ActionContext ctx) -> host.openLoom(ctx.player()));
        registry.registerAction("weave:open-forge", (ActionContext ctx) -> host.openForge(ctx.player()));
        registry.registerAction("weave:open-loadouts", (ActionContext ctx) -> host.openLoadouts(ctx.player()));
        registry.registerAction("weave:open-bindings", (ActionContext ctx) -> host.openBindings(ctx.player()));
        registry.registerAction("weave:loom-cell", loomDialogs::handleLoomCellClick);
        registry.registerAction("weave:loom-auto", (ActionContext ctx) -> {
            Player p = ctx.player();
            host.clearInspectedRunePos(p.getUniqueId());
            var s = sessions.session(p.getUniqueId());
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (s == null || snap == null) return;
            LoomBoardSpec rec = LoomGridCompiler.recommendBoard(snap, s.state());
            host.sendTxResult(p, null, progression.applyLoomBoard(p, rec, false));
        });
        registry.registerAction("weave:loom-clear", (ActionContext ctx) -> {
            Player p = ctx.player();
            host.clearInspectedRunePos(p.getUniqueId());
            host.sendTxResult(p, null, progression.applyLoomBoard(p, LoomBoardSpec.EMPTY, false));
        });
        registry.registerAction("weave:loom-resonance", (ActionContext ctx) -> loomDialogs.openLoomResonanceDialog(ctx.player()));
        registry.registerAction("weave:loom-stance-prefs", (ActionContext ctx) -> loomDialogs.openStancePrefsDialog(ctx.player()));
        registry.registerAction("weave:forge-craft", this::handleForgeCraft);
        registry.registerAction("weave:forge-withdraw-dust", this::handleWithdrawDust);
        registry.registerAction("weave:sync-advancements", (ActionContext ctx) -> {
            if (sessions.session(ctx.player().getUniqueId()) != null) {
                advTracker.syncPlayer(ctx.player(), false);
                messagesSupplier.get().send(ctx.player(), "cmd.adv-synced");
            }
        });
        registry.registerAction("weave:open-tree", (ActionContext ctx) -> {
            WeaveKey discId = ctx.get(WeaveMenuAndDialogHost.KEY_DISCIPLINE);
            if (discId != null) host.openTree(ctx.player(), discId);
        });
        registry.registerAction("weave:skill-click", this::handleSkillClick);
        registry.registerAction("weave:loadout-click", this::handleLoadoutClick);
        registry.registerAction("weave:loadout-create", (ActionContext ctx) -> {
            Player p = ctx.player();
            p.closeInventory();
            host.dialogHost().open(p, "loadout_create", new DialogSession(Map.of(), () -> host.openLoadouts(p), null));
        });
        registry.registerAction("weave:binding-click", this::handleBindingClick);
    }

    private void handleForgeCraft(ActionContext ctx) {
        WeaveKey rid = ctx.get(WeaveMenuAndDialogHost.KEY_RECIPE);
        RuneForgeService runeForge = host.runeForge();
        if (rid == null || runeForge == null) return;
        Player p = ctx.player();
        var s = sessions.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        RuneRecipeSpec spec = snap != null ? snap.recipe(rid) : null;
        if (s == null || spec == null) return;
        var out = runeForge.craft(p, snap, s, spec);
        if (out.success()) {
            messagesSupplier.get().send(p, out.messageKey());
        } else {
            messagesSupplier.get().sendArgs(p, out.messageKey(), out.placeholders().entrySet().stream()
                    .flatMap(e -> Stream.of(e.getKey(), e.getValue())).toArray());
        }
        host.notifyViewerChanged(p.getUniqueId());
    }

    private void handleWithdrawDust(ActionContext ctx) {
        RuneItemService runeItems = host.runeItems();
        if (runeItems == null) return;
        Player p = ctx.player();
        var s = sessions.session(p.getUniqueId());
        if (s == null) return;
        int want = Math.max(1, Integer.parseInt(ctx.arg(0, "1")));
        int take = Math.min(want, s.state().loomDust());
        if (take <= 0) return;
        s.state().addLoomDust(-take);
        sessions.markDirtyAndRefresh(p.getUniqueId(), ProfileState.DIRTY_PLAYER);
        var overflow = p.getInventory().addItem(runeItems.createDustItem(take));
        overflow.values().forEach(d -> p.getWorld().dropItemNaturally(p.getLocation(), d));
    }

    private void handleSkillClick(ActionContext ctx) {
        WeaveKey skillId = ctx.get(WeaveMenuAndDialogHost.KEY_SKILL);
        if (skillId == null) return;
        Player p = ctx.player();
        switch (ctx.arg(0, "LEFT")) {
            case "LEFT" -> host.sendTxResult(p, skillId, skillTx.learnOrUpgrade(p.getUniqueId(), skillId));
            case "RIGHT" -> { p.closeInventory(); host.openSkillDetailDialog(p, skillId); }
            case "SHIFT_LEFT" -> {
                var s = sessions.session(p.getUniqueId());
                SkillProgress sp = s != null ? s.state().skills().get(skillId) : null;
                host.sendTxResult(p, skillId, skillTx.setEquipped(p.getUniqueId(), skillId, sp == null || !sp.equipped()));
            }
            case "SHIFT_RIGHT" -> { p.closeInventory(); loomDialogs.openRespecConfirmDialog(p, skillId); }
            default -> {}
        }
    }

    private void handleLoadoutClick(ActionContext ctx) {
        String lid = ctx.get(WeaveMenuAndDialogHost.KEY_LOADOUT);
        if (lid == null) return;
        Player p = ctx.player();
        String mode = ctx.arg(0, "LEFT");
        if ("SHIFT_RIGHT".equals(mode)) {
            p.closeInventory();
            loomDialogs.openDeleteLoadoutConfirmDialog(p, lid);
            return;
        }
        if ("RIGHT".equals(mode)) {
            var s = sessions.session(p.getUniqueId());
            LoadoutSpec cur = s != null ? s.state().loadouts().get(lid) : null;
            String name = cur != null ? cur.name() : lid;
            skillTx.saveLoadout(p.getUniqueId(), lid, name);
            messagesSupplier.get().sendArgs(p, "cmd.loadout-saved", "name", name);
        } else {
            host.sendTxResult(p, null, skillTx.switchLoadout(p.getUniqueId(), lid));
        }
    }

    private void handleBindingClick(ActionContext ctx) {
        String slot = ctx.get(WeaveMenuAndDialogHost.KEY_BIND_SLOT);
        if (slot == null) return;
        Player p = ctx.player();
        if ("RIGHT".equals(ctx.arg(0, "LEFT"))) {
            skillTx.bindSlot(p.getUniqueId(), slot, null);
            return;
        }
        var s = sessions.session(p.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        boolean hasAny = s.state().skills().values().stream().anyMatch(sp -> {
            if (sp.learnedLevel() <= 0 || !sp.equipped()) return false;
            FoldModule sd = snap.skill(sp.skillId());
            return sd != null && !SkillCardFormatter.isPurePassive(sd);
        });
        if (!hasAny) {
            messagesSupplier.get().send(p, "cmd.no-bindable-active");
            return;
        }
        p.closeInventory();
        host.dialogHost().open(p, "bind_slot", new DialogSession(Map.of("slot", slot), () -> host.openBindings(p), null));
    }
}

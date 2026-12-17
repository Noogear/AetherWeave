package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogPresenter;
import com.aether.dialog.DialogSession;
import com.aether.dialog.QuickDialogs;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.LoomPatchBinder;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.SkillTransactionService;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Consumer;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/** Paper native dialog views separated from {@link WeaveMenuAndDialogHost}. */
final class WeaveDialogViews {

    interface HostCallbacks {
        void openTree(Player player, WeaveKey disciplineId);
        void openDetail(Player player, WeaveKey skillId);
        void openSocketBench(Player player, WeaveKey skillId);
        void sendTxResult(Player player, @Nullable WeaveKey skillId, TransactionResult result);
    }

    private WeaveDialogViews() {}

    static void openSkillDetail(
            DeclarativeDialogHost dialogHost,
            WeaveRegistrySnapshot snap,
            @Nullable CompiledTree tree,
            MessageBundle msgs,
            SkillTransactionService skillTx,
            PlayerSession session,
            Player player,
            FoldModule skill,
            @Nullable IconPrototypeCache iconCache,
            HostCallbacks host
    ) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return;
        Locale loc = msgs.resolveLocale(player);
        PlayerWeaveView view = session.state().toView();
        SkillProgress sp = view.skills().get(skill.id());
        int lv = view.effectiveLevel(skill.id());
        int max = skill.maxLevel();
        boolean learned = sp != null && sp.learnedLevel() > 0;
        boolean equipped = !learned || sp.equipped();
        DisciplineProgress dp = view.disciplines().get(sk.disciplineId());
        int discLv = dp != null ? dp.level() : 1;
        int nextCost = lv < max ? LearningTransactionEngine.pointCostForLevel(skill, lv + 1) : 0;
        CompiledNode node = tree != null ? tree.skillNodes().get(skill.id()) : null;

        List<String> lines = new ArrayList<>();
        String header = SkillCardFormatter.typeBadge(msgs, loc, skill) + "  " + SkillCardFormatter.levelIndicator(lv, max);
        if (node != null) header += "  " + SkillCardFormatter.statusPill(msgs, loc, view, node, skill, lv, max, equipped);
        lines.add(header);
        String meta = SkillCardFormatter.buildMetaLine(snap, msgs, loc, skill, Math.max(1, lv), discLv, view.masterLevel());
        if (!meta.isEmpty()) lines.add(meta);
        lines.add("");
        lines.addAll(WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, view.masterLevel()));

        if (node != null) {
            List<String> reqs = SkillCardFormatter.formatRequirementsAndConflicts(snap, msgs, loc, view, node, skill, false);
            if (!reqs.isEmpty()) { lines.add(""); lines.addAll(reqs); }
        }

        int maxSockets = learned ? LearningTransactionEngine.maxSocketsFor(snap, session.state(), skill, sp.learnedLevel()) : 0;
        List<FoldModule> socketed = sp != null ? LearningTransactionEngine.resolveSocketedRunes(snap, sp.socketedAugments()) : List.of();
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        if (maxSockets > 0 || !socketed.isEmpty()) {
            lines.add("");
            lines.add(msg(msgs, loc, "ui.dialog.sockets-header", "<#c084fc>◈ Augment Sockets ({used}/{max})</#c084fc>")
                    .replace("{used}", String.valueOf(socketed.size()))
                    .replace("{max}", String.valueOf(maxSockets)));
            if (socketed.isEmpty()) {
                lines.add(msg(msgs, loc, "ui.dialog.sockets-empty", "<#64748b>  (Empty)</#64748b>"));
            } else {
                for (FoldModule ad : socketed) {
                    lines.add("  <#38bdf8>✦</#38bdf8> " + WeaveTextHelper.resolveMarkup(msgs, loc, ad.baseDisplay().name()));
                }
                String delta = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, socketed,
                        skillTx.hasAugmentDiscount(snap, session.state()), discountFactor);
                if (!delta.isEmpty()) {
                    lines.add(msg(msgs, loc, "ui.dialog.sockets-summary", "  <#94a3b8>Total Bonus:</#94a3b8> {summary}").replace("{summary}", delta));
                }
            }
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill_id", skill.id().asString());
        vars.put("discipline_id", sk.disciplineId().asString());
        vars.put("skill_name", WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name()));
        vars.put("detail_text", String.join("\n", lines));
        vars.put("item", WeaveTextHelper.buildBukkitIcon(skill.baseDisplay(), player, iconCache));
        vars.put("can_upgrade", lv < max);
        vars.put("is_learned", learned);
        vars.put("has_prefs", learned);
        vars.put("has_sockets", maxSockets > 0);
        vars.put("socket_used", socketed.size());
        vars.put("socket_max", maxSockets);
        vars.put("cost", nextCost);
        vars.put("equip_label", msg(msgs, loc, equipped ? "ui.dialog.unequip" : "ui.dialog.equip", equipped ? "Unequip" : "Equip"));

        DialogSession ds = new DialogSession(vars, () -> host.openTree(player, sk.disciplineId()), null);
        dialogHost.open(player, "skill_detail", ds);
    }

    static void openPreferences(
            Plugin plugin,
            MessageBundle msgs,
            SkillTransactionService skillTx,
            FoldModule skill,
            SkillProgress sp,
            Player player,
            HostCallbacks host
    ) {
        Locale loc = msgs.resolveLocale(player);
        Map<String, Object> saved = sp.preferences();
        int lv = sp.learnedLevel();

        List<DialogPresenter.FormField> fields = new ArrayList<>();
        boolean curEnabled = !(saved.get("enabled") instanceof Boolean b) || b;
        fields.add(new DialogPresenter.BooleanField(
                "enabled",
                WeaveTextHelper.renderForPlayer(msgs, player, msg(msgs, loc, "ui.dialog.pref-enabled", "Enable Skill")),
                curEnabled
        ));

        for (StateDecl sd : skill.states()) {
            StateDecl.UiSpec ui = sd.ui();
            if (ui == null) continue;
            if (ui.visibleWhen() != null && ui.visibleWhen().startsWith("level>=")) {
                try {
                    int req = Integer.parseInt(ui.visibleWhen().substring("level>=".length()).trim());
                    if (lv < req) continue;
                } catch (NumberFormatException ignored) {}
            }
            Component label = WeaveTextHelper.renderForPlayer(msgs, player, ui.label());
            Object cur = saved.containsKey(sd.key()) ? saved.get(sd.key()) : sd.defaultValue();
            switch (ui.kind()) {
                case TOGGLE -> fields.add(new DialogPresenter.BooleanField(
                        sd.key(), label, cur instanceof Boolean bool ? bool : (cur instanceof Number n ? n.doubleValue() > 0 : Boolean.parseBoolean(String.valueOf(cur)))));
                case SLIDER -> {
                    float init = cur instanceof Number n ? n.floatValue() : (float) sd.defaultValue();
                    fields.add(new DialogPresenter.NumberRangeField(
                            sd.key(), label, (float) sd.min(), (float) sd.max(), init, (float) ui.step()));
                }
                case CHOICE -> {
                    List<DialogPresenter.SelectOption> opts = new ArrayList<>();
                    String curStr = String.valueOf(cur);
                    for (StateDecl.UiOption opt : ui.options()) {
                        if (lv < opt.minLevel()) continue;
                        opts.add(new DialogPresenter.SelectOption(
                                opt.id(), WeaveTextHelper.renderForPlayer(msgs, player, opt.label()), opt.id().equals(curStr)));
                    }
                    if (!opts.isEmpty()) fields.add(new DialogPresenter.SelectField(sd.key(), label, opts));
                }
            }
        }

        String titleTpl = msg(msgs, loc, "ui.dialog.pref-title", "{skill} <#94a3b8>· Preferences</#94a3b8>");
        Component title = WeaveTextHelper.renderForPlayer(msgs, player,
                titleTpl.replace("{skill}", WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name())));
        QuickDialogs.forPlayer(plugin, player, title)
                .options(DialogPresenter.DialogOptions.DEFAULT.withOnCancel(() -> host.openDetail(player, skill.id())))
                .form(fields, submitted -> {
                    skillTx.updatePreferences(player.getUniqueId(), skill.id(), submitted);
                    host.openDetail(player, skill.id());
                });
    }

    static void openSocketBench(
            DeclarativeDialogHost dialogHost,
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            SkillTransactionService skillTx,
            PlayerSession session,
            FoldModule skill,
            SkillProgress sp,
            Player player,
            HostCallbacks host
    ) {
        Locale loc = msgs.resolveLocale(player);
        int maxSockets = LearningTransactionEngine.maxSocketsFor(snap, session.state(), skill, sp.learnedLevel());
        boolean discount = skillTx.hasAugmentDiscount(snap, session.state());
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        int discountPct = Math.max(0, (int) Math.round((1.0 - discountFactor) * 100.0));
        List<FoldModule> socketed = LearningTransactionEngine.resolveSocketedRunes(snap, sp.socketedAugments());

        List<String> bodyLines = new ArrayList<>();
        String discountBadge = discount
                ? msg(msgs, loc, "ui.dialog.socket-discount", "  <#fbbf24>✦ Penalty -{pct}%</#fbbf24>")
                        .replace("{pct}", String.valueOf(discountPct))
                : "";
        bodyLines.add(msg(msgs, loc, "ui.dialog.socket-count", "<#94a3b8>Sockets:</#94a3b8> <#fbbf24>{used}/{max}</#fbbf24>")
                .replace("{used}", String.valueOf(socketed.size()))
                .replace("{max}", String.valueOf(maxSockets)) + discountBadge);
        if (!socketed.isEmpty()) {
            String summary = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, socketed, discount, discountFactor);
            if (!summary.isEmpty()) {
                bodyLines.add(msg(msgs, loc, "ui.dialog.sockets-summary", "<#94a3b8>Total Bonus:</#94a3b8> {summary}").replace("{summary}", summary));
            }
        }
        bodyLines.add(msg(msgs, loc, "ui.dialog.socket-hint", "<#64748b>Click to remove or socket a rune.</#64748b>"));

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill_id", skill.id().asString());
        vars.put("skill", WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name()));
        vars.put("body_text", String.join("\n", bodyLines));
        dialogHost.open(player, "socket_bench", new DialogSession(vars, () -> host.openDetail(player, skill.id()), null));
    }

    static List<Map<String, Object>> buildSocketBenchRows(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            SkillTransactionService skillTx,
            PlayerSession session,
            FoldModule skill,
            SkillProgress sp,
            Player player
    ) {
        Locale loc = msgs.resolveLocale(player);
        boolean discount = skillTx.hasAugmentDiscount(snap, session.state());
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        boolean adminBypass = player.hasPermission("aetherweave.admin");
        List<FoldModule> socketed = LearningTransactionEngine.resolveSocketedRunes(snap, sp.socketedAugments());

        List<Map<String, Object>> rows = new ArrayList<>();
        for (FoldModule ad : socketed) {
            String name = WeaveTextHelper.resolveMarkup(msgs, loc, ad.baseDisplay().name());
            String d = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, List.of(ad), discount, discountFactor);
            String label = msg(msgs, loc, "ui.dialog.socket-remove", "<#f87171>[- Remove]</#f87171>")
                    + " " + name + (d.isEmpty() ? "" : " <#94a3b8>(" + d + ")</#94a3b8>");
            rows.add(Map.of("id", "remove:" + ad.id().asString(), "label", label));
        }
        List<FoldModule> sortedAll = new ArrayList<>(snap.runes().values());
        sortedAll.sort(Comparator.comparing(a -> a.id().asString()));
        for (FoldModule cand : sortedAll) {
            if (!LoomGridCompiler.checkCompatible(skill, cand, socketed).compatible()) continue;
            boolean unlocked = adminBypass || session.state().hasRune(cand.id());
            String badge;
            if (unlocked) {
                badge = msg(msgs, loc, "ui.dialog.socket-add", "<#4ade80>[+ Socket]</#4ade80>");
            } else {
                String reqHint = formatAugmentUnlockHint(snap, msgs, loc, cand);
                badge = reqHint.isEmpty()
                        ? msg(msgs, loc, "ui.dialog.socket-locked", "<#64748b>[🔒 Locked]</#64748b>")
                        : "<#64748b>[🔒 " + reqHint + "]</#64748b>";
            }
            String name = WeaveTextHelper.resolveMarkup(msgs, loc, cand.baseDisplay().name());
            String d = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, List.of(cand), discount, discountFactor);
            rows.add(Map.of("id", "add:" + cand.id().asString(),
                    "label", badge + " " + name + (d.isEmpty() ? "" : " <#94a3b8>(" + d + ")</#94a3b8>")));
        }
        return rows;
    }

    static void openPreview(
            DeclarativeDialogHost dialogHost,
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            Player player,
            FoldModule skill,
            int level,
            List<WeaveKey> augmentIds,
            @Nullable Consumer<WeaveMenuAndDialogHost.PreviewCastRequest> castHandler
    ) {
        int clampedLv = Math.max(1, Math.min(skill.maxLevel(), level));
        var s = sessions.session(player.getUniqueId());
        int masterLv = s != null ? s.state().masterLevel() : 1;
        AttachmentSpec.Skill sk = skill.asSkill();
        DisciplineProgress dp = (s != null && sk != null) ? s.state().disciplines().get(sk.disciplineId()) : null;
        int discLv = dp != null ? dp.level() : 1;
        boolean discount = s != null && skillTx.hasAugmentDiscount(snap, s.state());

        List<FoldModule> augs = new ArrayList<>();
        for (WeaveKey ak : augmentIds) {
            FoldModule ad = snap.rune(ak);
            if (ad != null) augs.add(ad);
        }

        Locale loc = msgs.resolveLocale(player);
        List<String> lines = new ArrayList<>();
        lines.add(SkillCardFormatter.typeBadge(msgs, loc, skill) + "  " + SkillCardFormatter.levelIndicator(clampedLv, skill.maxLevel()));
        String meta = SkillCardFormatter.buildMetaLine(snap, msgs, loc, skill, clampedLv, discLv, masterLv);
        if (!meta.isEmpty()) lines.add(meta);

        List<LoomPatchBinder.AppliedRune> applied = augs.stream().map(r -> new LoomPatchBinder.AppliedRune(r, 1, false)).toList();
        var view = AetherFoldCompiler.evaluateModuleViewPreview(skill, clampedLv, discLv, masterLv, applied, FoldCompileSupport.HEADLESS);
        for (String l : view.staticLore()) lines.add(WeaveTextHelper.resolveMarkup(msgs, loc, l));
        for (String l : view.lockedPreviewLore()) lines.add(WeaveTextHelper.resolveMarkup(msgs, loc, l));

        if (!augs.isEmpty()) {
            String names = String.join(", ", augs.stream().map(a -> WeaveTextHelper.resolveMarkup(msgs, loc, a.baseDisplay().name())).toList());
            lines.add(msg(msgs, loc, "preview.augments-line", "<#c084fc>Runes:</#c084fc> {augments}").replace("{augments}", names));
            String delta = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, augs, discount, snap.runtimeRules().augmentPenaltyDiscount());
            if (!delta.isEmpty()) {
                lines.add(msg(msgs, loc, "preview.summary-line", "<#94a3b8>Combined Effect:</#94a3b8> {summary}").replace("{summary}", delta));
            }
        }

        boolean hasCastable = false;
        String noneLabel = msg(msgs, loc, "preview.cost-none", "None");
        for (FoldRule rule : skill.rules()) {
            if (rule.trigger() instanceof FoldTrigger.ActiveInput || rule.trigger() instanceof FoldTrigger.Toggle || rule.trigger() instanceof FoldTrigger.Charge) {
                hasCastable = true;
            }
            String cd = rule.gate().cooldown().durationFormula() != null ? rule.gate().cooldown().durationFormula() : "0";
            String cost = rule.gate().cost().resources().isEmpty() ? noneLabel : rule.gate().cost().resources().toString();
            String trigLabel = msg(msgs, loc, "trigger." + rule.trigger().triggerKey(), rule.trigger().triggerKey());
            lines.add("<#475569>•</#475569> <#fbbf24>" + trigLabel + "</#fbbf24> <#94a3b8>(cd=" + cd + ", cost=" + cost + ")</#94a3b8>");
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill", WeaveTextHelper.resolveMarkup(msgs, loc, skill.baseDisplay().name()));
        vars.put("level", clampedLv);
        vars.put("body_text", String.join("\n", lines));
        vars.put("can_cast", hasCastable && castHandler != null);
        vars.put("preview_request", new WeaveMenuAndDialogHost.PreviewCastRequest(player, skill, clampedLv, List.copyOf(augs)));
        dialogHost.open(player, "skill_preview", new DialogSession(vars, null, null));
    }

    private static String formatAugmentUnlockHint(WeaveRegistrySnapshot snap, MessageBundle msgs, Locale loc, FoldModule aug) {
        AttachmentSpec.Rune rs = aug.asRune();
        var rule = rs != null ? rs.unlockRule() : null;
        if (rule == null || !rule.isAutoUnlockable()) return "";
        if (rule.disciplineId() != null && rule.disciplineLevel() > 0) {
            var dd = snap.discipline(rule.disciplineId());
            String dn = dd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dd.display().name()) : rule.disciplineId().key();
            return msg(msgs, loc, "augment.req-discipline", "{name} Lv.{level}")
                    .replace("{name}", dn).replace("{level}", String.valueOf(rule.disciplineLevel()));
        }
        if (rule.masterLevel() > 0) {
            return msg(msgs, loc, "augment.req-master", "Master Lv.{level}")
                    .replace("{level}", String.valueOf(rule.masterLevel()));
        }
        return "";
    }
}

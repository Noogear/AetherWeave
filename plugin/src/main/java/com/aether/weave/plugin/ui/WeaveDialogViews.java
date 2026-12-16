package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogPresenter;
import com.aether.dialog.DialogSession;
import com.aether.dialog.QuickDialogs;
import com.aether.item.IconPrototypeCache;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.VarSpec;
import com.aether.weave.api.model.WeaveSpecs.PreferenceOption;
import com.aether.weave.api.model.WeaveSpecs.PreferenceSpec;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import static com.aether.weave.plugin.ui.AugmentSummaryFormatter.msg;

/** Paper 26.3 native dialog views separated from {@link WeaveMenuAndDialogHost}: detail, preference, socket bench, and sandbox preview. */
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
            WeavePlayerManager players,
            WeavePlayerManager.Session session,
            Player player,
            SkillDefinition skill,
            @Nullable IconPrototypeCache iconCache,
            HostCallbacks host
    ) {
        Locale loc = msgs.resolveLocale(player);
        PlayerWeaveView view = session.state().toView();
        SkillProgress sp = view.skills().get(skill.id());
        int lv = view.effectiveLevel(skill.id());
        int max = skill.progression().maxLevel();
        boolean learned = sp != null && sp.learnedLevel() > 0;
        boolean equipped = !learned || sp.equipped();
        DisciplineProgress dp = view.disciplines().get(skill.disciplineId());
        int discLv = dp != null ? dp.level() : 1;
        int nextCost = lv < max ? LearningTransactionEngine.pointCostForLevel(skill, lv + 1) : 0;
        CompiledNode node = tree != null ? tree.skillNodes().get(skill.id()) : null;

        List<String> lines = new ArrayList<>();
        String header = SkillCardFormatter.typeBadge(msgs, loc, skill) + "  " + SkillCardFormatter.levelIndicator(lv, max);
        if (node != null) {
            header += "  " + SkillCardFormatter.statusPill(msgs, loc, view, node, skill, lv, max, equipped);
        }
        lines.add(header);
        String meta = SkillCardFormatter.buildMetaLine(snap, msgs, loc, skill, Math.max(1, lv), discLv, view.masterLevel());
        if (!meta.isEmpty()) lines.add(meta);
        lines.add("");
        lines.addAll(WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, view.masterLevel()));

        if (node != null) {
            List<String> reqs = SkillCardFormatter.formatRequirementsAndConflicts(snap, msgs, loc, view, node, skill, false);
            if (!reqs.isEmpty()) {
                lines.add("");
                lines.addAll(reqs);
            }
        }

        int maxSockets = learned ? LearningTransactionEngine.maxSocketsFor(snap, session.state(), skill, sp.learnedLevel()) : 0;
        List<AugmentDefinition> socketed = sp != null ? LearningTransactionEngine.resolveSocketedAugments(snap, sp.socketedAugments()) : List.of();
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        if (maxSockets > 0 || !socketed.isEmpty()) {
            lines.add("");
            lines.add(msg(msgs, loc, "ui.dialog.sockets-header", "<#c084fc>◈ Augment Sockets ({used}/{max})</#c084fc>")
                    .replace("{used}", String.valueOf(socketed.size()))
                    .replace("{max}", String.valueOf(maxSockets)));
            if (socketed.isEmpty()) {
                lines.add(msg(msgs, loc, "ui.dialog.sockets-empty", "<#64748b>  (Empty)</#64748b>"));
            } else {
                for (AugmentDefinition ad : socketed) {
                    lines.add("  <#38bdf8>✦</#38bdf8> " + WeaveTextHelper.resolveMarkup(msgs, loc, ad.display().name()));
                }
                String delta = AugmentSummaryFormatter.format(snap, msgs, loc,
                        AugmentCompiler.summarize(socketed, players.hasAugmentDiscount(snap, session.state()), discountFactor));
                if (!delta.isEmpty()) {
                    lines.add(msg(msgs, loc, "ui.dialog.sockets-summary", "  <#94a3b8>Total Bonus:</#94a3b8> {summary}").replace("{summary}", delta));
                }
            }
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill_id", skill.id().asString());
        vars.put("discipline_id", skill.disciplineId().asString());
        vars.put("skill_name", WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name()));
        vars.put("detail_text", String.join("\n", lines));
        vars.put("item", WeaveTextHelper.buildBukkitIcon(skill.display(), player, iconCache));
        vars.put("can_upgrade", lv < max);
        vars.put("is_learned", learned);
        vars.put("has_prefs", learned);
        vars.put("has_sockets", maxSockets > 0);
        vars.put("socket_used", socketed.size());
        vars.put("socket_max", maxSockets);
        vars.put("cost", nextCost);
        vars.put("equip_label", msg(msgs, loc, equipped ? "ui.dialog.unequip" : "ui.dialog.equip", equipped ? "Unequip" : "Equip"));

        DialogSession ds = new DialogSession(vars, () -> host.openTree(player, skill.disciplineId()), null);
        dialogHost.open(player, "skill_detail", ds);
    }

    static void openPreferences(
            Plugin plugin,
            MessageBundle msgs,
            WeavePlayerManager players,
            SkillDefinition skill,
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

        for (PreferenceSpec ps : skill.preferences()) {
            if (ps.visibleWhen() != null && ps.visibleWhen().startsWith("level>=")) {
                try {
                    int req = Integer.parseInt(ps.visibleWhen().substring("level>=".length()).trim());
                    if (lv < req) continue;
                } catch (NumberFormatException ignored) {}
            }
            Component label = WeaveTextHelper.renderForPlayer(msgs, player, ps.label());
            Object cur = saved.containsKey(ps.key()) ? saved.get(ps.key()) : ps.defaultValue();
            switch (ps.type()) {
                case TOGGLE -> fields.add(new DialogPresenter.BooleanField(
                        ps.key(), label, cur instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(cur))));
                case SLIDER -> {
                    float init = cur instanceof Number n ? n.floatValue() : (float) ps.min();
                    fields.add(new DialogPresenter.NumberRangeField(
                            ps.key(), label, (float) ps.min(), (float) ps.max(), init, (float) ps.step()));
                }
                case CHOICE -> {
                    List<DialogPresenter.SelectOption> opts = new ArrayList<>();
                    String curStr = String.valueOf(cur);
                    for (PreferenceOption opt : ps.options()) {
                        if (lv < opt.minLevel()) continue;
                        opts.add(new DialogPresenter.SelectOption(
                                opt.id(), WeaveTextHelper.renderForPlayer(msgs, player, opt.label()), opt.id().equals(curStr)));
                    }
                    if (!opts.isEmpty()) fields.add(new DialogPresenter.SelectField(ps.key(), label, opts));
                }
            }
        }

        String titleTpl = msg(msgs, loc, "ui.dialog.pref-title", "{skill} <#94a3b8>· Preferences</#94a3b8>");
        Component title = WeaveTextHelper.renderForPlayer(msgs, player,
                titleTpl.replace("{skill}", WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name())));
        QuickDialogs.forPlayer(plugin, player, title)
                .options(DialogPresenter.DialogOptions.DEFAULT.withOnCancel(() -> host.openDetail(player, skill.id())))
                .form(fields, submitted -> {
                    players.updatePreferences(player.getUniqueId(), skill.id(), submitted);
                    host.openDetail(player, skill.id());
                });
    }

    static void openSocketBench(
            DeclarativeDialogHost dialogHost,
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            WeavePlayerManager players,
            WeavePlayerManager.Session session,
            SkillDefinition skill,
            SkillProgress sp,
            Player player,
            HostCallbacks host
    ) {
        Locale loc = msgs.resolveLocale(player);
        int maxSockets = LearningTransactionEngine.maxSocketsFor(snap, session.state(), skill, sp.learnedLevel());
        boolean discount = players.hasAugmentDiscount(snap, session.state());
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        int discountPct = Math.max(0, (int) Math.round((1.0 - discountFactor) * 100.0));
        List<AugmentDefinition> socketed = LearningTransactionEngine.resolveSocketedAugments(snap, sp.socketedAugments());

        List<String> bodyLines = new ArrayList<>();
        String discountBadge = discount
                ? msg(msgs, loc, "ui.dialog.socket-discount", "  <#fbbf24>✦ Penalty -{pct}%</#fbbf24>")
                        .replace("{pct}", String.valueOf(discountPct))
                : "";
        bodyLines.add(msg(msgs, loc, "ui.dialog.socket-count", "<#94a3b8>Sockets:</#94a3b8> <#fbbf24>{used}/{max}</#fbbf24>")
                .replace("{used}", String.valueOf(socketed.size()))
                .replace("{max}", String.valueOf(maxSockets)) + discountBadge);
        if (!socketed.isEmpty()) {
            String summary = AugmentSummaryFormatter.format(snap, msgs, loc, AugmentCompiler.summarize(socketed, discount, discountFactor));
            if (!summary.isEmpty()) {
                bodyLines.add(msg(msgs, loc, "ui.dialog.sockets-summary", "<#94a3b8>Total Bonus:</#94a3b8> {summary}").replace("{summary}", summary));
            }
        }
        bodyLines.add(msg(msgs, loc, "ui.dialog.socket-hint", "<#64748b>Click to remove or socket an augment.</#64748b>"));

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill_id", skill.id().asString());
        vars.put("skill", WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name()));
        vars.put("body_text", String.join("\n", bodyLines));
        dialogHost.open(player, "socket_bench", new DialogSession(vars, () -> host.openDetail(player, skill.id()), null));
    }

    static List<Map<String, Object>> buildSocketBenchRows(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            WeavePlayerManager players,
            WeavePlayerManager.Session session,
            SkillDefinition skill,
            SkillProgress sp,
            Player player
    ) {
        Locale loc = msgs.resolveLocale(player);
        boolean discount = players.hasAugmentDiscount(snap, session.state());
        double discountFactor = snap.runtimeRules().augmentPenaltyDiscount();
        boolean adminBypass = player.hasPermission("aetherweave.admin");
        List<AugmentDefinition> socketed = LearningTransactionEngine.resolveSocketedAugments(snap, sp.socketedAugments());

        List<Map<String, Object>> rows = new ArrayList<>();
        for (AugmentDefinition ad : socketed) {
            String name = WeaveTextHelper.resolveMarkup(msgs, loc, ad.display().name());
            String d = AugmentSummaryFormatter.format(snap, msgs, loc, AugmentCompiler.summarize(List.of(ad), discount, discountFactor));
            String label = msg(msgs, loc, "ui.dialog.socket-remove", "<#f87171>[- Remove]</#f87171>")
                    + " " + name + (d.isEmpty() ? "" : " <#94a3b8>(" + d + ")</#94a3b8>");
            rows.add(Map.of("id", "remove:" + ad.id().asString(), "label", label));
        }
        List<AugmentDefinition> sortedAll = new ArrayList<>(snap.augments().values());
        sortedAll.sort(Comparator.comparing(a -> a.id().asString()));
        for (AugmentDefinition cand : sortedAll) {
            if (!AugmentCompiler.checkCompatible(skill, cand, socketed).compatible()) continue;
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
            String name = WeaveTextHelper.resolveMarkup(msgs, loc, cand.display().name());
            String d = AugmentSummaryFormatter.format(snap, msgs, loc, AugmentCompiler.summarize(List.of(cand), discount, discountFactor));
            rows.add(Map.of("id", "add:" + cand.id().asString(),
                    "label", badge + " " + name + (d.isEmpty() ? "" : " <#94a3b8>(" + d + ")</#94a3b8>")));
        }
        return rows;
    }

    static void openPreview(
            DeclarativeDialogHost dialogHost,
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            WeavePlayerManager players,
            Player player,
            SkillDefinition skill,
            int level,
            List<WeaveKey> augmentIds,
            @Nullable Consumer<WeaveMenuAndDialogHost.PreviewCastRequest> castHandler
    ) {
        int clampedLv = Math.max(1, Math.min(skill.progression().maxLevel(), level));
        var s = players.session(player.getUniqueId());
        int masterLv = s != null ? s.state().masterLevel() : 1;
        DisciplineProgress dp = s != null ? s.state().disciplines().get(skill.disciplineId()) : null;
        int discLv = dp != null ? dp.level() : 1;
        boolean discount = s != null && players.hasAugmentDiscount(snap, s.state());

        List<AugmentDefinition> augs = new ArrayList<>();
        for (WeaveKey ak : augmentIds) {
            AugmentDefinition ad = snap.augment(ak);
            if (ad != null) augs.add(ad);
        }

        Locale loc = msgs.resolveLocale(player);
        List<String> lines = new ArrayList<>();
        lines.add(SkillCardFormatter.typeBadge(msgs, loc, skill) + "  " + SkillCardFormatter.levelIndicator(clampedLv, skill.progression().maxLevel()));
        String meta = SkillCardFormatter.buildMetaLine(snap, msgs, loc, skill, clampedLv, discLv, masterLv);
        if (!meta.isEmpty()) lines.add(meta);

        Map<String, Double> env = CompiledPlayerWeave.evaluateStaticVars(skill, clampedLv, 0, discLv, masterLv, discLv, 0);
        if (!skill.vars().isEmpty()) {
            List<String> varParts = new ArrayList<>();
            for (VarSpec vs : skill.vars().values()) {
                Double v = env.get(vs.name());
                varParts.add("<#38bdf8>" + vs.name() + "</#38bdf8>=<#f8fafc>" + (v != null ? vs.format(v) : vs.expressionForLevel(clampedLv)) + "</#f8fafc>");
            }
            lines.add(msg(msgs, loc, "preview.vars-line", "<#94a3b8>Values:</#94a3b8> {vars}").replace("{vars}", String.join("  ", varParts)));
        }

        if (!augs.isEmpty()) {
            String names = String.join(", ", augs.stream().map(a -> WeaveTextHelper.resolveMarkup(msgs, loc, a.display().name())).toList());
            lines.add(msg(msgs, loc, "preview.augments-line", "<#c084fc>Augments:</#c084fc> {augments}").replace("{augments}", names));
            String delta = AugmentSummaryFormatter.format(snap, msgs, loc,
                    AugmentCompiler.summarize(augs, discount, snap.runtimeRules().augmentPenaltyDiscount()));
            if (!delta.isEmpty()) {
                lines.add(msg(msgs, loc, "preview.summary-line", "<#94a3b8>Combined Effect:</#94a3b8> {summary}").replace("{summary}", delta));
            }
        }

        boolean hasCastable = false;
        String noneLabel = msg(msgs, loc, "preview.cost-none", "None");
        for (BehaviorSpec raw : skill.behaviors()) {
            if (!raw.activeAtLevel(clampedLv)) continue;
            BehaviorSpec rewritten = augs.isEmpty() ? raw
                    : AugmentCompiler.applyAll(raw, augs, discount, snap.runtimeRules().augmentPenaltyDiscount());
            if (!(rewritten.trigger() instanceof TriggerSpec.PassiveState)) hasCastable = true;
            String cd = rewritten.cooldown().durationFormula() != null ? rewritten.cooldown().durationFormula() : "0";
            String cost = rewritten.cost().resources().isEmpty() ? noneLabel : rewritten.cost().resources().toString();
            String trigLabel = msg(msgs, loc, "trigger." + rewritten.trigger().triggerKey(), rewritten.trigger().triggerKey());
            lines.add("<#475569>•</#475569> <#fbbf24>" + trigLabel + "</#fbbf24> <#94a3b8>(cd=" + cd + ", cost=" + cost + ")</#94a3b8>");
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("skill", WeaveTextHelper.resolveMarkup(msgs, loc, skill.display().name()));
        vars.put("level", clampedLv);
        vars.put("body_text", String.join("\n", lines));
        vars.put("can_cast", hasCastable && castHandler != null);
        vars.put("preview_request", new WeaveMenuAndDialogHost.PreviewCastRequest(player, skill, clampedLv, List.copyOf(augs)));
        dialogHost.open(player, "skill_preview", new DialogSession(vars, null, null));
    }

    private static String formatAugmentUnlockHint(WeaveRegistrySnapshot snap, MessageBundle msgs, Locale loc, AugmentDefinition aug) {
        var rule = aug.unlockRule();
        if (rule == null || !rule.isAutoUnlockable()) return "";
        if (rule.disciplineId() != null && rule.disciplineLevel() > 0) {
            var dd = snap.discipline(rule.disciplineId());
            String dn = dd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dd.display().name()) : rule.disciplineId().key();
            return msg(msgs, loc, "augment.req-discipline", "{name} Lv.{level}")
                    .replace("{name}", dn)
                    .replace("{level}", String.valueOf(rule.disciplineLevel()));
        }
        if (rule.masterLevel() > 0) {
            return msg(msgs, loc, "augment.req-master", "Master Lv.{level}")
                    .replace("{level}", String.valueOf(rule.masterLevel()));
        }
        return "";
    }
}

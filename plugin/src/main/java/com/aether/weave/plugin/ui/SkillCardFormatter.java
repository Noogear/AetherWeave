package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.math.MathEngine;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import org.bukkit.Material;
import org.jetbrains.annotations.Nullable;

import java.util.*;

import static com.aether.weave.plugin.ui.WeaveTextHelper.msg;

/**
 * Shared player-facing skill card typography builder for SparrowUI menus, Paper 26.3 dialogs, and advancements.
 * Renders {@link FoldModule} views, active/locked rule hints, triggers, cooldowns, and resource chips.
 */
public final class SkillCardFormatter {

    private static final int DEFAULT_WRAP_WIDTH = 34;

    private SkillCardFormatter() {}

    public static String budgetModeLabel(MessageBundle msgs, Locale loc, BudgetMode mode) {
        return msg(msgs, loc, "budget-mode." + mode.name().toLowerCase(Locale.ROOT), mode.name());
    }

    public static String levelIndicator(int lv, int max) {
        if (max <= 1) return lv > 0 ? "<#fbbf24>★</#fbbf24>" : "<#475569>☆</#475569>";
        if (max <= 5) {
            int filled = Math.max(0, Math.min(max, lv));
            return "<#fbbf24>" + "●".repeat(filled) + "</#fbbf24><#334155>" + "○".repeat(max - filled)
                    + "</#334155> <#94a3b8>" + lv + "/" + max + "</#94a3b8>";
        }
        return "<#cbd5e1>Lv." + lv + "/" + max + "</#cbd5e1>";
    }

    public static String typeBadge(MessageBundle msgs, Locale loc, FoldModule skill) {
        for (var tag : skill.baseTags()) {
            if ("skill.keystone".equals(tag.value())) {
                return msg(msgs, loc, "card.badge-keystone", "<#c084fc>[Keystone]</#c084fc>");
            }
        }
        for (FoldRule r : skill.rules()) {
            FoldTrigger t = r.trigger();
            if (t instanceof FoldTrigger.Toggle) return msg(msgs, loc, "card.badge-toggle", "<#fbbf24>[Toggle]</#fbbf24>");
            if (t instanceof FoldTrigger.Charge) return msg(msgs, loc, "card.badge-charge", "<#38bdf8>[Charge]</#38bdf8>");
            if (t instanceof FoldTrigger.ActiveInput) return msg(msgs, loc, "card.badge-active", "<#60a5fa>[Active]</#60a5fa>");
        }
        return msg(msgs, loc, "card.badge-passive", "<#4ade80>[Passive]</#4ade80>");
    }

    public static boolean isPurePassive(FoldModule skill) {
        for (FoldRule r : skill.rules()) {
            FoldTrigger t = r.trigger();
            if (t instanceof FoldTrigger.ActiveInput || t instanceof FoldTrigger.Toggle || t instanceof FoldTrigger.Charge) {
                return false;
            }
        }
        return true;
    }

    public static String statusPill(
            MessageBundle msgs,
            Locale loc,
            @Nullable PlayerWeaveView view,
            CompiledNode node,
            FoldModule skill,
            int lv,
            int max,
            boolean equipped
    ) {
        if (lv >= max) {
            return equipped ? msg(msgs, loc, "card.status-max", "<#fbbf24>★ MAX</#fbbf24>")
                    : msg(msgs, loc, "card.status-disabled", "<#94a3b8>○ Unequipped</#94a3b8>");
        }
        if (lv > 0) {
            return equipped ? msg(msgs, loc, "card.status-active", "<#4ade80>● Active</#4ade80>")
                    : msg(msgs, loc, "card.status-disabled", "<#94a3b8>○ Unequipped</#94a3b8>");
        }
        if (view != null && isConflicting(view, node)) return msg(msgs, loc, "card.status-conflict", "<#f87171>⊘ Conflict</#f87171>");
        if (view != null && arePrereqsMet(view, skill)) return msg(msgs, loc, "card.status-unlockable", "<#38bdf8>◆ Unlockable</#38bdf8>");
        return msg(msgs, loc, "card.status-locked", "<#64748b>🔒 Locked</#64748b>");
    }

    public static String buildMetaLine(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            FoldModule skill,
            int evalLevel,
            int discLevel,
            int masterLevel
    ) {
        FoldRule primary = pickPrimaryRule(skill);
        if (primary == null) return "";
        Map<String, Double> env = Map.of(
                "level", (double) Math.max(1, evalLevel),
                "max_level", (double) skill.maxLevel(),
                "discipline_level", (double) discLevel,
                "master_level", (double) masterLevel
        );
        List<String> chips = new ArrayList<>(4);

        String trigKey = primary.trigger().triggerKey();
        String trigLabel = msg(msgs, loc, "trigger." + trigKey, "");
        if (!trigLabel.isEmpty()) chips.add("<#cbd5e1>" + trigLabel + "</#cbd5e1>");

        String held = extractHeldItemLabel(primary.predicates(), msgs, loc);
        if (!held.isEmpty()) chips.add("<#94a3b8>" + held + "</#94a3b8>");

        GateSpec gate = primary.gate();
        if (gate.cooldown().durationFormula() != null && !gate.cooldown().durationFormula().isBlank()) {
            String cdText = formatTicksExpr(gate.cooldown().durationFormula(), env);
            if (!cdText.isEmpty() && !"0s".equals(cdText)) {
                chips.add(msg(msgs, loc, "card.chip-cd", "<#fbbf24>⏱ {cd}</#fbbf24>").replace("{cd}", cdText));
            }
        }
        for (var rc : gate.cost().resources().entrySet()) {
            ResourceDefinition rd = snap.resources().get(rc.getKey());
            String amtText = formatNumExpr(rc.getValue(), env);
            if (amtText.isEmpty() || "0".equals(amtText)) continue;
            String color = rd != null ? rd.color() : "<#38bdf8>";
            String name = rd != null ? (rd.symbol().isEmpty() ? WeaveTextHelper.resolveMarkup(msgs, loc, rd.displayName()) : rd.symbol()) : rc.getKey();
            String chip = color + name + " " + amtText;
            if (gate.cost().refundOnMiss()) chip += msg(msgs, loc, "card.refund-on-miss", "");
            chips.add(chip);
        }
        return String.join(" <#334155>·</#334155> ", chips);
    }

    public static List<String> formatTreeCard(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            @Nullable PlayerWeaveView view,
            CompiledNode node,
            BudgetMode budgetMode,
            int maxSockets,
            List<FoldModule> socketed,
            boolean hasDiscount
    ) {
        FoldModule skill = node.skill();
        AttachmentSpec.Skill sk = skill.asSkill();
        SkillProgress sp = view != null ? view.skills().get(skill.id()) : null;
        int lv = view != null ? view.effectiveLevel(skill.id()) : 0;
        int max = skill.maxLevel();
        boolean learned = sp != null && sp.learnedLevel() > 0;
        boolean equipped = !learned || sp.equipped();
        DisciplineProgress dp = (view != null && sk != null) ? view.disciplines().get(sk.disciplineId()) : null;
        int discLv = dp != null ? dp.level() : 1;
        int masterLv = view != null ? view.masterLevel() : 1;

        List<String> out = new ArrayList<>(12);
        out.add(typeBadge(msgs, loc, skill) + "  " + statusPill(msgs, loc, view, node, skill, lv, max, equipped));
        String meta = buildMetaLine(snap, msgs, loc, skill, Math.max(1, lv), discLv, masterLv);
        if (!meta.isEmpty()) out.add(meta);

        List<String> prose = WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, masterLv);
        if (!prose.isEmpty()) {
            out.add("");
            for (String line : prose) {
                for (String wrapped : softWrapMiniMessage(line, DEFAULT_WRAP_WIDTH)) {
                    out.add("<#cbd5e1>" + wrapped + "</#cbd5e1>");
                }
            }
        }

        List<String> reqs = formatRequirementsAndConflicts(snap, msgs, loc, view, node, skill, true);
        if (!reqs.isEmpty()) { out.add(""); out.addAll(reqs); }

        if (maxSockets > 0 || !socketed.isEmpty()) {
            out.add("");
            String sockLine = msg(msgs, loc, "card.sockets-inline", "<#c084fc>◈ Sockets {used}/{max}</#c084fc>")
                    .replace("{used}", String.valueOf(socketed.size()))
                    .replace("{max}", String.valueOf(maxSockets));
            if (!socketed.isEmpty()) {
                String summary = WeaveTextHelper.formatAugmentSummary(snap, msgs, loc, socketed, hasDiscount, snap.runtimeRules().augmentPenaltyDiscount());
                if (!summary.isEmpty()) sockLine += " <#334155>·</#334155> " + summary;
            }
            out.add(sockLine);
        }

        out.add("<#334155>────────────────────</#334155>");
        boolean showCap = budgetMode != BudgetMode.SKILL_POINTS;
        if (lv < max) {
            int nextCost = LearningTransactionEngine.pointCostForLevel(skill, lv + 1);
            String costKey = lv == 0 ? "card.cost-learn" : "card.cost-upgrade";
            String costLine = msg(msgs, loc, costKey, "<#fbbf24>Cost: {points}</#fbbf24>")
                    .replace("{points}", String.valueOf(nextCost));
            if (showCap) {
                int capCost = LearningTransactionEngine.skillCapacityCost(skill, Math.max(1, lv));
                costLine += " <#334155>·</#334155> " + msg(msgs, loc, "card.cost-cap", "<#94a3b8>Cap {cap}</#94a3b8>")
                        .replace("{cap}", String.valueOf(capCost));
            }
            out.add(costLine);
        } else if (showCap) {
            int capCost = LearningTransactionEngine.skillCapacityCost(skill, Math.max(1, lv));
            out.add(msg(msgs, loc, "card.cost-cap", "<#94a3b8>Cap {cap}</#94a3b8>").replace("{cap}", String.valueOf(capCost)));
        }

        List<String> hints = new ArrayList<>(4);
        if (lv == 0 && (view == null || (!isConflicting(view, node) && arePrereqsMet(view, skill)))) {
            hints.add(msg(msgs, loc, "card.hint-learn", "<#4ade80>Left</#4ade80> <#94a3b8>Learn</#94a3b8>"));
        } else if (lv > 0 && lv < max) {
            hints.add(msg(msgs, loc, "card.hint-upgrade", "<#4ade80>Left</#4ade80> <#94a3b8>Upgrade</#94a3b8>"));
        }
        hints.add(msg(msgs, loc, "card.hint-detail", "<#38bdf8>Right</#38bdf8> <#94a3b8>Details</#94a3b8>"));
        if (learned && (showCap || !isPurePassive(skill))) {
            hints.add(msg(msgs, loc, equipped ? "card.hint-unequip" : "card.hint-equip",
                    equipped ? "<#c084fc>Shift+L</#c084fc> <#94a3b8>Unequip</#94a3b8>" : "<#c084fc>Shift+L</#c084fc> <#94a3b8>Equip</#94a3b8>"));
        }
        if (learned) hints.add(msg(msgs, loc, "card.hint-respec", "<#f87171>Shift+R</#f87171> <#94a3b8>Reset</#94a3b8>"));
        for (int i = 0; i < hints.size(); i += 2) {
            if (i + 1 < hints.size()) out.add(hints.get(i) + "   " + hints.get(i + 1));
            else out.add(hints.get(i));
        }
        return out;
    }

    public static List<String> formatAdvancementLines(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            PlayerWeaveView view,
            CompiledNode node
    ) {
        FoldModule skill = node.skill();
        AttachmentSpec.Skill sk = skill.asSkill();
        SkillProgress sp = view.skills().get(skill.id());
        int lv = view.effectiveLevel(skill.id());
        int max = skill.maxLevel();
        boolean equipped = sp == null || sp.learnedLevel() <= 0 || sp.equipped();
        DisciplineProgress dp = sk != null ? view.disciplines().get(sk.disciplineId()) : null;
        int discLv = dp != null ? dp.level() : 1;

        List<String> out = new ArrayList<>(8);
        out.add(typeBadge(msgs, loc, skill) + "  " + statusPill(msgs, loc, view, node, skill, lv, max, equipped));
        String meta = buildMetaLine(snap, msgs, loc, skill, Math.max(1, lv), discLv, view.masterLevel());
        if (!meta.isEmpty()) out.add(meta);
        out.addAll(WeaveTextHelper.renderSkillLoreLines(msgs, loc, skill, lv, true, discLv, view.masterLevel()));
        out.addAll(formatRequirementsAndConflicts(snap, msgs, loc, view, node, skill, false));
        return out;
    }

    public static List<String> formatRequirementsAndConflicts(
            WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            @Nullable PlayerWeaveView view,
            CompiledNode node,
            FoldModule skill,
            boolean includeAllParents
    ) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return List.of();
        List<String> out = new ArrayList<>();
        List<WeaveKey> parents = includeAllParents ? sk.graph().parents() : node.extraParents();
        for (WeaveKey pk : parents) {
            boolean met = view != null && view.effectiveLevel(pk) > 0;
            if (includeAllParents && met) continue;
            FoldModule pd = snap.skill(pk);
            String pn = pd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, pd.baseDisplay().name()) : pk.key();
            out.add(msg(msgs, loc, met ? "advancement.req-met" : "advancement.req-unmet", "{name}").replace("{name}", pn));
        }
        for (WeaveKey rk : sk.unlockGate().requiredSkills()) {
            if (parents.contains(rk)) continue;
            boolean met = view != null && view.effectiveLevel(rk) > 0;
            if (includeAllParents && met) continue;
            FoldModule rd = snap.skill(rk);
            String rn = rd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, rd.baseDisplay().name()) : rk.key();
            out.add(msg(msgs, loc, met ? "advancement.req-met" : "advancement.req-unmet", "{name}").replace("{name}", rn));
        }
        for (var rd : sk.unlockGate().requiredDisciplines().entrySet()) {
            DisciplineProgress rdp = view != null ? view.disciplines().get(rd.getKey()) : null;
            boolean met = (rdp != null ? rdp.level() : 1) >= rd.getValue();
            if (includeAllParents && met) continue;
            DisciplineDefinition dd = snap.discipline(rd.getKey());
            String dn = dd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, dd.display().name()) : rd.getKey().key();
            out.add(msg(msgs, loc, met ? "advancement.req-disc-met" : "advancement.req-disc-unmet", "{name} Lv.{level}")
                    .replace("{name}", dn).replace("{level}", String.valueOf(rd.getValue())));
        }
        for (WeaveKey ck : node.allConflicts()) {
            FoldModule cd = snap.skill(ck);
            String cn = cd != null ? WeaveTextHelper.resolveMarkup(msgs, loc, cd.baseDisplay().name()) : ck.key();
            out.add(msg(msgs, loc, "advancement.conflict-line", "<#f87171>✖ {name}</#f87171>").replace("{name}", cn));
        }
        return out;
    }

    public static boolean isConflicting(PlayerWeaveView view, CompiledNode node) {
        for (WeaveKey c : node.allConflicts()) {
            if (view.effectiveLevel(c) > 0) return true;
        }
        return false;
    }

    public static boolean arePrereqsMet(PlayerWeaveView view, FoldModule skill) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return true;
        for (WeaveKey p : sk.graph().parents()) {
            if (view.effectiveLevel(p) <= 0) return false;
        }
        for (var rd : sk.unlockGate().requiredDisciplines().entrySet()) {
            DisciplineProgress rdp = view.disciplines().get(rd.getKey());
            if ((rdp != null ? rdp.level() : 1) < rd.getValue()) return false;
        }
        for (WeaveKey rs : sk.unlockGate().requiredSkills()) {
            if (view.effectiveLevel(rs) <= 0) return false;
        }
        return true;
    }

    private static @Nullable FoldRule pickPrimaryRule(FoldModule skill) {
        FoldRule fallback = null;
        for (FoldRule r : skill.rules()) {
            FoldTrigger t = r.trigger();
            if (t instanceof FoldTrigger.ActiveInput || t instanceof FoldTrigger.Toggle || t instanceof FoldTrigger.Charge) return r;
            if (fallback == null && !(t instanceof FoldTrigger.Always)) fallback = r;
        }
        return fallback != null ? fallback : (skill.rules().isEmpty() ? null : skill.rules().getFirst());
    }

    private static String extractHeldItemLabel(List<PredicateNode> preds, MessageBundle msgs, Locale loc) {
        for (PredicateNode p : preds) {
            if (p instanceof PredicateNode.BitmaskFact bf) {
                if ("empty_hand".equals(bf.kind())) return msg(msgs, loc, "item-group.empty_hand", "空手");
                if ("dual_wielding".equals(bf.kind())) return msg(msgs, loc, "item-group.dual_wielding", "双持武器");
                if ("holding".equals(bf.kind()) && !bf.arg().isEmpty()) {
                    String arg = bf.arg();
                    if (arg.startsWith("#")) {
                        String g = arg.substring(1).toLowerCase(Locale.ROOT).replace('-', '_');
                        return msg(msgs, loc, "item-group." + g, arg);
                    }
                    Material mat = Material.matchMaterial(arg);
                    if (mat != null) {
                        String key = (mat.isBlock() ? "block.minecraft." : "item.minecraft.") + mat.getKey().getKey();
                        return "<lang:" + key + ">";
                    }
                    return arg;
                }
            }
        }
        return "";
    }

    private static String formatTicksExpr(String expr, Map<String, Double> env) {
        if (PapiSlotBinder.hasDynamicMarkers(expr)) return expr;
        OptionalDouble v = tryFold(expr, env);
        if (v.isEmpty()) return expr;
        double ticks = v.getAsDouble();
        if (ticks <= 0.0) return "0s";
        return WeaveTextHelper.fmt(ticks / 20.0) + "s";
    }

    private static String formatNumExpr(String expr, Map<String, Double> env) {
        if (PapiSlotBinder.hasDynamicMarkers(expr)) return expr;
        OptionalDouble v = tryFold(expr, env);
        return v.isPresent() ? WeaveTextHelper.fmt(v.getAsDouble()) : expr;
    }

    private static OptionalDouble tryFold(String expr, Map<String, Double> env) {
        try { return MathEngine.tryFoldConstant(expr, env, true); }
        catch (RuntimeException ex) { return OptionalDouble.empty(); }
    }

    static List<String> softWrapMiniMessage(String text, int maxCols) {
        if (text == null || text.isEmpty() || visibleWidth(text) <= maxCols) return List.of(text != null ? text : "");
        List<String> lines = new ArrayList<>(2);
        StringBuilder cur = new StringBuilder(text.length());
        int col = 0;
        boolean inTag = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            cur.append(c);
            if (c == '<') { inTag = true; continue; }
            if (inTag) { if (c == '>') inTag = false; continue; }
            col += isWide(c) ? 2 : 1;
            if (col >= maxCols && i + 1 < len && canBreakAfter(c)) {
                lines.add(cur.toString().trim());
                cur.setLength(0);
                col = 0;
            }
        }
        if (!cur.isEmpty()) lines.add(cur.toString().trim());
        return lines;
    }

    private static int visibleWidth(String s) {
        int col = 0; boolean inTag = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') { inTag = true; continue; }
            if (inTag) { if (c == '>') inTag = false; continue; }
            col += isWide(c) ? 2 : 1;
        }
        return col;
    }

    private static boolean isWide(char c) {
        return c >= 0x2E80 && c <= 0x9FFF || c >= 0xF900 && c <= 0xFAFF || c >= 0xFF00 && c <= 0xFFEF;
    }

    private static boolean canBreakAfter(char c) {
        return isWide(c) || c == ' ' || c == ',' || c == ';' || c == '.' || c == '!' || c == '?';
    }
}

package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.diagnostic.SpellingSuggester;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.ProgressionMode;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.VarSpec;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.runtime.tag.HierarchicalTag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.weave.engine.compile.WeaveNormalizer.*;

/** Normalizes {@link SkillDefinition} YAML documents including vars, graph metadata, gates, preferences, and milestones. */
final class SkillNormalizer {

    private static final Pattern RANGE_KEY = Pattern.compile("^(\\d+)\\s*\\.\\.\\s*(\\d+)$");
    private static final Pattern PLUS_KEY = Pattern.compile("^(\\d+)\\+$");

    private static final Set<String> KNOWN_SKILL_KEYS = Set.of(
            "id", "tree", "discipline", "extends", "abstract", "name", "lore", "icon", "head",
            "custom-model-data", "glow", "tags", "priority", "disable-worlds", "vars",
            "max-level", "mode", "mastery", "mastery-xp", "sockets", "capacity-cost", "capacity",
            "parents", "conflicts", "conflict-group", "max-in-group", "x", "y", "pos", "advancement",
            "require", "point-cost", "money-cost", "item-cost", "refund-ratio",
            "managed-blocks", "preferences", "milestones", "skills"
    );

    private SkillNormalizer() {}

    static @Nullable SkillDefinition normalizeSkill(
            String defaultNamespace,
            String defaultKey,
            @Nullable String sourcePath,
            ConfigNode.MapNode root,
            ConfigDiagnostics diag
    ) {
        for (ConfigNode.MapEntry entry : root.entries().values()) {
            String k = entry.key();
            if (!k.startsWith("on-") && !KNOWN_SKILL_KEYS.contains(k)) {
                String hint = SpellingSuggester.suggest(k, KNOWN_SKILL_KEYS);
                diag.warn(DiagnosticCategory.SCHEMA, entry.keySpan(), k,
                        "Unknown skill property '" + k + "'",
                        hint != null ? "Did you mean '" + hint + "'?" : null);
            }
        }

        String explicitTree = str(root, "tree", str(root, "discipline", null));
        String discNs = explicitTree != null ? explicitTree.trim() : defaultNamespace;
        WeaveKey disciplineId = WeaveKey.parse(discNs, WeaveKey.DEFAULT_NAMESPACE);
        String idDefaultNs = disciplineId.key();

        String rawId = str(root, "id", null);
        WeaveKey skillId;
        try {
            skillId = rawId != null ? WeaveKey.parse(rawId, idDefaultNs) : WeaveKey.of(idDefaultNs, defaultKey);
        } catch (IllegalArgumentException ex) {
            diag.error(DiagnosticCategory.VALIDATION, spanOf(root, "id"), "id", ex.getMessage());
            return null;
        }

        DisplayMeta display = DomainNormalizer.parseDisplay(root, skillId.key());
        Set<HierarchicalTag> tags = parseTags(root.child("tags"), diag, "tags");
        int priority = intVal(root, "priority", 0);
        Set<String> disableWorlds = new LinkedHashSet<>();
        for (String w : stringList(root.child("disable-worlds"))) {
            disableWorlds.add(w.toLowerCase(Locale.ROOT));
        }

        Map<String, VarSpec> vars = parseVars(root.child("vars"), diag);
        List<BehaviorSpec> behaviors = new ArrayList<>();
        boolean hasTieredMinLevel = false;
        for (ConfigNode.MapEntry entry : root.entries().values()) {
            if (!entry.key().startsWith("on-")) continue;
            if (!(entry.value() instanceof ConfigNode.MapNode bm)) {
                diag.error(DiagnosticCategory.TYPE, entry.value().span(), entry.key(),
                        "Trigger block '" + entry.key() + "' must be a YAML mapping");
                continue;
            }
            BehaviorSpec b = BehaviorNormalizer.parseBehavior(entry.key(), bm, priority,
                    "skill." + disciplineId.key() + "." + skillId.key(), diag);
            if (b != null) {
                if (b.minLevel() > 1) hasTieredMinLevel = true;
                behaviors.add(b);
            }
        }

        int maxLevel = Math.max(1, intVal(root, "max-level", 1));
        boolean masteryEnabled = boolVal(root, "mastery", false) || root.child("mastery-xp") != null;
        String masteryXpFormula = root.child("mastery-xp") != null
                ? normalizeExprPreservingPapi(str(root, "mastery-xp", "50 * level"), false) : null;

        ProgressionMode mode = resolveMode(root, maxLevel, hasTieredMinLevel, masteryEnabled, diag);
        String socketsFormula = rawScalarStr(root.child("sockets"));
        if (socketsFormula != null) socketsFormula = normalizeExprPreservingPapi(socketsFormula, false);
        int capacityCost = intVal(root, "capacity-cost", 1);
        String capacityFormula = rawScalarStr(root.child("capacity"));
        if (capacityFormula != null) capacityFormula = normalizeExprPreservingPapi(capacityFormula, false);

        ProgressionSpec progression = new ProgressionSpec(mode, maxLevel, masteryEnabled, masteryXpFormula, socketsFormula, capacityCost, capacityFormula);
        GraphNodeSpec graph = parseGraph(root, idDefaultNs, diag);
        UnlockGateSpec unlockGate = parseUnlockGate(root, idDefaultNs, diag);

        return new SkillDefinition(
                skillId, disciplineId, display, tags, priority, disableWorlds,
                vars, progression, graph, unlockGate,
                parseManagedBlocks(root.child("managed-blocks")),
                parsePreferences(root.child("preferences")),
                parseMilestones(root.child("milestones")),
                behaviors, sourcePath
        );
    }

    private static ProgressionMode resolveMode(ConfigNode.MapNode root, int maxLevel, boolean hasTiered, boolean mastery, ConfigDiagnostics diag) {
        String explicitMode = str(root, "mode", null);
        if (explicitMode != null) {
            try {
                return ProgressionMode.valueOf(explicitMode.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                diag.error(DiagnosticCategory.VALIDATION, spanOf(root, "mode"), "mode",
                        "Invalid progression mode '" + explicitMode + "' (expected FIXED, LEVELED, TIERED, MASTERY)");
            }
        }
        if (hasTiered && maxLevel > 1) return ProgressionMode.TIERED;
        if (maxLevel > 1) return ProgressionMode.LEVELED;
        return mastery ? ProgressionMode.MASTERY : ProgressionMode.FIXED;
    }

    private static GraphNodeSpec parseGraph(ConfigNode.MapNode root, String idDefaultNs, ConfigDiagnostics diag) {
        List<WeaveKey> parents = parseKeyList(root.child("parents"), idDefaultNs, diag, "parents");
        List<WeaveKey> conflicts = parseKeyList(root.child("conflicts"), idDefaultNs, diag, "conflicts");
        String conflictGroup = str(root, "conflict-group", null);
        if (conflictGroup != null) conflictGroup = conflictGroup.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        int maxInGroup = intVal(root, "max-in-group", 1);
        Float x = nullableFloat(root.child("x"));
        Float y = nullableFloat(root.child("y"));
        if (root.child("pos") instanceof ConfigNode.ListNode pl && pl.elements().size() >= 2) {
            if (x == null) x = nullableFloat(pl.elements().get(0));
            if (y == null) y = nullableFloat(pl.elements().get(1));
        } else if (root.child("pos") instanceof ConfigNode.MapNode pm) {
            if (x == null) x = nullableFloat(pm.child("x"));
            if (y == null) y = nullableFloat(pm.child("y"));
        }
        AdvancementMeta advMeta = AdvancementMeta.DEFAULT;
        if (root.child("advancement") instanceof ConfigNode.MapNode m) {
            advMeta = new AdvancementMeta(
                    AdvancementFrame.parse(str(m, "frame", null), AdvancementFrame.AUTO),
                    boolVal(m, "hidden", false),
                    boolVal(m, "toast", boolVal(m, "show-toast", true)),
                    str(m, "background", null), str(m, "tab", null));
        }
        return new GraphNodeSpec(parents, conflicts, conflictGroup, maxInGroup, x, y, advMeta);
    }

    private static Map<String, VarSpec> parseVars(@Nullable ConfigNode node, ConfigDiagnostics diag) {
        if (!(node instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, VarSpec> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            String key = UnitParser.normalizeVarName(e.key());
            ConfigNode val = e.value();
            if (val instanceof ConfigNode.ScalarNode s) {
                String raw = s.value().toString().trim();
                boolean hasPapi = PapiSlotBinder.hasFormulaTokens(raw);
                boolean pct = !hasPapi && UnitParser.looksLikePercentage(raw);
                boolean time = !hasPapi && UnitParser.looksLikeTime(raw);
                out.put(key, new VarSpec(key, normalizeExprPreservingPapi(raw, time), null, null, pct, time, raw));
            } else if (val instanceof ConfigNode.MapNode vm) {
                String unit = str(vm, "unit", null);
                ConfigNode valueNode = vm.child("value");
                if (valueNode != null) {
                    String raw = rawScalarStr(valueNode);
                    boolean hasPapi = PapiSlotBinder.hasFormulaTokens(raw);
                    boolean pct = !hasPapi && UnitParser.looksLikePercentage(raw);
                    boolean time = !hasPapi && UnitParser.looksLikeTime(raw);
                    out.put(key, new VarSpec(key, normalizeExprPreservingPapi(raw, time), null, unit, pct, time, raw));
                } else {
                    NavigableMap<Integer, String> table = new TreeMap<>();
                    boolean pct = false, time = false;
                    for (var te : vm.entries().values()) {
                        String tk = te.key().trim();
                        if ("unit".equals(tk)) continue;
                        String rawExpr = rawScalarStr(te.value());
                        if (rawExpr == null) continue;
                        boolean hasPapi = PapiSlotBinder.hasFormulaTokens(rawExpr);
                        if (!hasPapi && UnitParser.looksLikePercentage(rawExpr)) pct = true;
                        boolean entryTime = !hasPapi && UnitParser.looksLikeTime(rawExpr);
                        if (entryTime) time = true;
                        String norm = normalizeExprPreservingPapi(rawExpr, entryTime);
                        Matcher rm = RANGE_KEY.matcher(tk);
                        Matcher pm = PLUS_KEY.matcher(tk);
                        if (rm.matches()) {
                            int lo = Integer.parseInt(rm.group(1));
                            int hi = Math.min(lo + 512, Integer.parseInt(rm.group(2)));
                            for (int lv = lo; lv <= hi; lv++) table.put(lv, norm);
                        } else if (pm.matches()) {
                            table.put(Integer.parseInt(pm.group(1)), norm);
                        } else {
                            try {
                                table.put(Integer.parseInt(tk), norm);
                            } catch (NumberFormatException ex) {
                                diag.error(DiagnosticCategory.SYNTAX, te.keySpan(), "vars." + e.key() + "." + tk,
                                        "Invalid level table key '" + tk + "' (expected e.g. 1, 2..4, or 5+)");
                            }
                        }
                    }
                    out.put(key, new VarSpec(key, null, table, unit, pct, time, null));
                }
            }
        }
        return out;
    }

    private static UnlockGateSpec parseUnlockGate(ConfigNode.MapNode root, String defaultNs, ConfigDiagnostics diag) {
        Map<WeaveKey, Integer> reqDiscs = new LinkedHashMap<>();
        List<WeaveKey> reqSkills = new ArrayList<>();
        List<String> reqPerms = new ArrayList<>();
        List<String> reqAdvs = new ArrayList<>();
        if (root.child("require") instanceof ConfigNode.MapNode rm) {
            if (rm.child("disciplines") instanceof ConfigNode.MapNode dm) {
                for (var e : dm.entries().values()) {
                    Integer lv = nullableInt(e.value());
                    if (lv != null) reqDiscs.put(WeaveKey.parse(e.key(), WeaveKey.DEFAULT_NAMESPACE), lv);
                }
            }
            reqSkills.addAll(parseKeyList(rm.child("skills"), defaultNs, diag, "require.skills"));
            reqPerms.addAll(stringList(rm.child("permissions")));
            reqAdvs.addAll(stringList(rm.child("advancements")));
        }
        String ptCost = rawScalarStr(root.child("point-cost"));
        ptCost = ptCost != null ? normalizeExprPreservingPapi(ptCost, false) : "1";
        String moneyCost = rawScalarStr(root.child("money-cost"));
        if (moneyCost != null) moneyCost = normalizeExprPreservingPapi(moneyCost, false);
        return new UnlockGateSpec(reqDiscs, reqSkills, reqPerms, reqAdvs, ptCost, moneyCost,
                stringList(root.child("item-cost")), doubleVal(root, "refund-ratio", -1.0));
    }

    private static List<ManagedBlockSpec> parseManagedBlocks(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<ManagedBlockSpec> out = new ArrayList<>();
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode bm)) continue;
            out.add(new ManagedBlockSpec(
                    UnitParser.normalizeVarName(e.key()),
                    stringList(bm.child("external-blocks")),
                    stringList(bm.child("vanilla-blocks")),
                    boolVal(bm, "allow-manual-mark", false),
                    boolVal(bm, "protect-piston", true),
                    boolVal(bm, "protect-explosion", true)));
        }
        return out;
    }

    private static List<PreferenceSpec> parsePreferences(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<PreferenceSpec> out = new ArrayList<>();
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode pm)) continue;
            String rawType = str(pm, "type", "TOGGLE").toUpperCase(Locale.ROOT);
            PreferenceSpec.Kind kind = switch (rawType) {
                case "CHOICE", "SELECT" -> PreferenceSpec.Kind.CHOICE;
                case "SLIDER", "NUMBER", "RANGE" -> PreferenceSpec.Kind.SLIDER;
                default -> PreferenceSpec.Kind.TOGGLE;
            };
            Object defVal = pm.child("default") != null ? pm.child("default").rawValue() : (kind == PreferenceSpec.Kind.TOGGLE ? Boolean.TRUE : "");
            List<PreferenceOption> options = new ArrayList<>();
            if (pm.child("options") instanceof ConfigNode.ListNode ol) {
                for (ConfigNode on : ol.elements()) {
                    if (on instanceof ConfigNode.ScalarNode os) {
                        String id = os.value().toString();
                        options.add(new PreferenceOption(id, id, 1));
                    } else if (on instanceof ConfigNode.MapNode om) {
                        String oid = str(om, "id", "");
                        options.add(new PreferenceOption(oid, str(om, "label", oid), intVal(om, "min-level", 1)));
                    }
                }
            }
            out.add(new PreferenceSpec(
                    UnitParser.normalizeVarName(e.key()), kind, str(pm, "label", e.key()),
                    str(pm, "description", null), defVal, options,
                    doubleVal(pm, "min", 0.0), doubleVal(pm, "max", 100.0), doubleVal(pm, "step", 1.0),
                    str(pm, "when", null)));
        }
        return out;
    }

    private static List<MilestoneSpec> parseMilestones(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<MilestoneSpec> out = new ArrayList<>();
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode mm)) continue;
            String rawType = str(mm, "type", mm.child("counter") != null ? "COUNTER" : "EVENT").toUpperCase(Locale.ROOT);
            MilestoneSpec.Kind kind = "EVENT".equals(rawType) ? MilestoneSpec.Kind.EVENT : MilestoneSpec.Kind.COUNTER;
            out.add(new MilestoneSpec(
                    UnitParser.normalizeVarName(e.key()), kind, str(mm, "counter", null),
                    doubleVal(mm, "target", 1.0),
                    AdvancementFrame.parse(str(mm, "frame", null), AdvancementFrame.GOAL),
                    str(mm, "parent", null),
                    doubleVal(mm, "reward-xp", 0.0), stringList(mm.child("reward-actions")),
                    str(mm, "title", str(mm, "name", null)), str(mm, "description", str(mm, "lore", null))));
        }
        return out;
    }
}

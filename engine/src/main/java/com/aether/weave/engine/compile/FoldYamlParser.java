package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.DomainDefinitions;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.weave.engine.compile.parser.*;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;

/**
 * Thin facade coordinating module/rule YAML parsing across focused parsers under
 * {@code com.aether.weave.engine.compile.parser}.
 */
public final class FoldYamlParser {

    private static final Map<String, Function<ConfigNode.MapNode, AttachmentSpec>> ATTACHMENT_PARSERS = Map.of(
            "ITEM", m -> new AttachmentSpec.Item(
                    str(m, "matcher", str(m, "item", "")),
                    AttachmentSpec.Item.Slot.valueOf(str(m, "slot", "MAIN_HAND").trim().toUpperCase(Locale.ROOT).replace('-', '_'))),
            "ITEM_SET", m -> new AttachmentSpec.ItemSet(
                    str(m, "group", str(m, "matcher", "")), Math.max(1, intVal(m, "min-pieces", 2))),
            "SET", m -> new AttachmentSpec.ItemSet(
                    str(m, "group", str(m, "matcher", "")), Math.max(1, intVal(m, "min-pieces", 2))),
            "STATUS", m -> new AttachmentSpec.Status(
                    str(m, "tag", ""), UnitParser.parseTicks(rawScalarStr(m.child("duration")), 100L, false)),
            "BUFF", m -> new AttachmentSpec.Status(
                    str(m, "tag", ""), UnitParser.parseTicks(rawScalarStr(m.child("duration")), 100L, false)),
            "ENTITY", m -> new AttachmentSpec.Entity(str(m, "matcher", "")),
            "MOB", m -> new AttachmentSpec.Entity(str(m, "matcher", "")),
            "BOSS", m -> new AttachmentSpec.Entity(str(m, "matcher", ""))
    );

    private FoldYamlParser() {}

    public static FoldModule parseSkillModule(
            String defaultKey, WeaveKey defaultDiscipline, @Nullable String sourcePath,
            ConfigNode.MapNode root, ConfigDiagnostics diag
    ) {
        return parseSkillModule(defaultKey, defaultDiscipline, sourcePath, root, diag, BuiltinFoldRegistry.sharedDefaults());
    }

    public static FoldModule parseSkillModule(
            String defaultKey, WeaveKey defaultDiscipline, @Nullable String sourcePath,
            ConfigNode.MapNode root, ConfigDiagnostics diag, FoldRegistry registry
    ) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), defaultDiscipline.key());
        WeaveKey discId = WeaveKey.parse(str(root, "tree", str(root, "discipline", defaultDiscipline.asString())), WeaveKey.DEFAULT_NAMESPACE);
        DisplayMeta display = DomainNormalizer.parseDisplay(root, id.key());
        Set<HierarchicalTag> tags = ConfigNodeReaders.parseTags(root.child("tags"), diag, id + ".tags");
        int maxLevel = Math.max(1, intVal(root, "max-level", 1));
        int priority = intVal(root, "priority", 0);
        Set<String> disableWorlds = ConfigNodeReaders.lowerSet(stringList(root.child("disable-worlds")));

        AttachmentSpec.Skill skillAttach = new AttachmentSpec.Skill(
                discId, Math.max(0, intVal(root, "capacity-cost", 1)),
                rawScalarStr(root.child("capacity-formula")), rawScalarStr(root.child("sockets")),
                boolVal(root, "mastery-enabled", root.child("mastery-xp") != null), rawScalarStr(root.child("mastery-xp")),
                ModuleSubSpecParser.parseGraph(root, id.namespace()),
                ModuleSubSpecParser.parseUnlockGate(root, id.namespace()),
                ModuleSubSpecParser.parseMilestones(root.child("milestones")));

        return new FoldModule(id, skillAttach, display, tags, maxLevel, priority, disableWorlds,
                ModuleSubSpecParser.parseStates(root.child("states")),
                ModuleSubSpecParser.parseAnchors(root.child("anchors")),
                parseRules(root.child("rules"), diag, id.asString(), registry), sourcePath);
    }

    public static FoldModule parseRuneModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag
    ) {
        return parseRuneModule(defaultKey, sourcePath, root, diag, BuiltinFoldRegistry.sharedDefaults());
    }

    public static FoldModule parseRuneModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag, FoldRegistry registry
    ) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "augment");
        DisplayMeta display = DomainNormalizer.parseDisplay(root, id.key());
        Set<HierarchicalTag> compat = ConfigNodeReaders.parseTags(root.child("compatible-tags"), diag, id + ".compatible-tags");
        Set<HierarchicalTag> incompat = ConfigNodeReaders.parseTags(root.child("incompatible-tags"), diag, id + ".incompatible-tags");
        LoomModels.RuneRarity rarity = LoomModels.RuneRarity.parse(str(root, "rarity", null));
        LoomModels.RuneTopology topology = LoomModels.RuneTopology.parse(str(root, "topology", null));
        int loadCost = Math.max(0, intVal(root, "load-cost", rarity == LoomModels.RuneRarity.MASTERWORK ? 2 : 1));
        double rankScale = Math.max(0.0, doubleVal(root, "rank-scale", 0.15));
        DomainDefinitions.AugmentUnlockRule unlock = DomainNormalizer.parseAugmentUnlock(root.child("unlock"));

        AttachmentSpec.Rune runeAttach = new AttachmentSpec.Rune(
                rarity, topology, loadCost, rankScale, compat, incompat,
                str(root, "unique-group", null), str(root, "item", null), unlock);

        return new FoldModule(id, runeAttach, display, compat, 5, 0, Set.of(),
                ModuleSubSpecParser.parseStates(root.child("states")),
                ModuleSubSpecParser.parseAnchors(root.child("anchors")),
                parseRules(root.child("rules"), diag, id.asString(), registry), sourcePath);
    }

    public static FoldModule parseConduitModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag
    ) {
        return parseConduitModule(defaultKey, sourcePath, root, diag, BuiltinFoldRegistry.sharedDefaults());
    }

    public static FoldModule parseConduitModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag, FoldRegistry registry
    ) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "conduit");
        DisplayMeta display = DomainNormalizer.parseDisplay(root, id.key());
        AttachmentSpec.Conduit conduitAttach = new AttachmentSpec.Conduit(
                LoomModels.ConduitTrigger.parse(str(root, "trigger", "on-hit")),
                LoomModels.RuneRarity.parse(str(root, "rarity", "EPIC")),
                Math.max(0, intVal(root, "load-cost", 2)),
                doubleVal(root, "power-scale", 0.65),
                doubleVal(root, "cooldown", 2.5),
                doubleVal(root, "chance", 1.0),
                str(root, "item", null),
                DomainNormalizer.parseAugmentUnlock(root.child("unlock")));
        return new FoldModule(id, conduitAttach, display, Set.of(), 5, 0, Set.of(),
                List.of(), List.of(), parseRules(root.child("rules"), diag, id.asString(), registry), sourcePath);
    }

    public static FoldModule parseCarrierModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag
    ) {
        return parseCarrierModule(defaultKey, sourcePath, root, diag, BuiltinFoldRegistry.sharedDefaults());
    }

    public static FoldModule parseCarrierModule(
            String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag, FoldRegistry registry
    ) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "module");
        return new FoldModule(id, parseAttachmentSpec(root.child("attach")),
                DomainNormalizer.parseDisplay(root, id.key()),
                ConfigNodeReaders.parseTags(root.child("tags"), diag, id + ".tags"),
                Math.max(1, intVal(root, "max-level", 1)), intVal(root, "priority", 0),
                ConfigNodeReaders.lowerSet(stringList(root.child("disable-worlds"))),
                ModuleSubSpecParser.parseStates(root.child("states")),
                ModuleSubSpecParser.parseAnchors(root.child("anchors")),
                parseRules(root.child("rules"), diag, id.asString(), registry), sourcePath);
    }

    private static AttachmentSpec parseAttachmentSpec(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return new AttachmentSpec.Global(Set.of());
        String kind = str(m, "kind", "GLOBAL").trim().toUpperCase(Locale.ROOT).replace('-', '_');
        var parser = ATTACHMENT_PARSERS.get(kind);
        return parser != null ? parser.apply(m) : new AttachmentSpec.Global(ConfigNodeReaders.lowerSet(stringList(m.child("worlds"))));
    }

    public static List<FoldRule> parseRules(@Nullable ConfigNode node, ConfigDiagnostics diag, String ownerPath) {
        return parseRules(node, diag, ownerPath, BuiltinFoldRegistry.sharedDefaults());
    }

    public static List<FoldRule> parseRules(@Nullable ConfigNode node, ConfigDiagnostics diag, String ownerPath, FoldRegistry registry) {
        if (!(node instanceof ConfigNode.ListNode list)) return List.of();
        List<FoldRule> out = new ArrayList<>(list.elements().size());
        int idx = 0;
        for (ConfigNode elem : list.elements()) {
            idx++;
            if (!(elem instanceof ConfigNode.MapNode rm)) continue;
            out.add(new FoldRule(
                    str(rm, "id", "rule_" + idx),
                    parseTrigger(rm),
                    intVal(rm, "priority", 0),
                    PredicateExprParser.parseAll(rm.child("when"), registry),
                    ModuleSubSpecParser.parseGate(rm, diag),
                    str(rm, "locked-preview", str(rm, "locked-lore", null)),
                    MutationYamlParser.parseAll(rm.child("do"), rm.child("modifiers"), rm.child("vfx"), rm.child("module"), rm.child("config"), registry)
            ));
        }
        return out;
    }

    private static FoldTrigger parseTrigger(ConfigNode.MapNode rm) {
        String raw = str(rm, "on", "always").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (raw.equals("always") || raw.equals("passive") || raw.equals("view")) return FoldTrigger.Always.INSTANCE;
        if (raw.equals("tick") || raw.startsWith("tick(")) {
            long interval = 20L;
            if (raw.startsWith("tick(") && raw.endsWith(")")) {
                interval = UnitParser.parseTicks(raw.substring(5, raw.length() - 1), 20L, false);
            } else if (rm.child("every") != null || rm.child("interval") != null) {
                interval = UnitParser.parseTicks(rawScalarStr(rm.child("every") != null ? rm.child("every") : rm.child("interval")), 20L, false);
            }
            return new FoldTrigger.Tick(interval);
        }
        if (raw.startsWith("signal(") && raw.endsWith(")")) return new FoldTrigger.Signal(raw.substring(7, raw.length() - 1));
        if (raw.startsWith("signal:")) return new FoldTrigger.Signal(raw.substring(7));
        if (raw.startsWith("anchor.") || raw.startsWith("anchor:")) {
            String rest = raw.substring(7);
            int lp = rest.indexOf('('), rp = rest.lastIndexOf(')');
            if (lp > 0 && rp > lp) {
                String phaseStr = rest.substring(0, lp).trim().toUpperCase(Locale.ROOT);
                String[] parts = rest.substring(lp + 1, rp).split(",");
                long iv = parts.length > 1 ? UnitParser.parseTicks(parts[1].trim(), 20L, false) : 20L;
                FoldTrigger.AnchorEvent.Phase phase = switch (phaseStr) {
                    case "TICK" -> FoldTrigger.AnchorEvent.Phase.TICK;
                    case "EXPIRE" -> FoldTrigger.AnchorEvent.Phase.EXPIRE;
                    case "CLEAR" -> FoldTrigger.AnchorEvent.Phase.CLEAR;
                    default -> FoldTrigger.AnchorEvent.Phase.SPAWN;
                };
                return new FoldTrigger.AnchorEvent(parts[0].trim(), phase, iv);
            }
        }
        if (raw.startsWith("lifecycle:")) return new FoldTrigger.Lifecycle(raw.substring(10));
        if (raw.startsWith("charge:")) {
            return new FoldTrigger.Charge(raw.substring(7),
                    UnitParser.parseTicks(rawScalarStr(rm.child("max-charge")), 40L, false),
                    UnitParser.parseTicks(rawScalarStr(rm.child("interval")), 5L, false));
        }
        if (raw.equals("toggle") || raw.startsWith("toggle:")) {
            String gesture = raw.startsWith("toggle:") ? raw.substring(7) : str(rm, "gesture", "slot_cast");
            long ivT = UnitParser.parseTicks(rawScalarStr(rm.child("interval")), 20L, false);
            Map<String, String> reserve = new LinkedHashMap<>();
            if (rm.child("reserve") instanceof ConfigNode.MapNode resMap) {
                for (var e : resMap.entries().values()) {
                    String s = rawScalarStr(e.value());
                    if (s != null) reserve.put(e.key().toLowerCase(Locale.ROOT), s);
                }
            }
            return new FoldTrigger.Toggle(gesture, ivT, reserve);
        }
        if (FoldTrigger.builtinInputIds().contains(raw)) {
            return new FoldTrigger.ActiveInput(raw, str(rm, "ready-target", null),
                    UnitParser.parseTicks(rawScalarStr(rm.child("ready-window")), 100L, false));
        }
        return new FoldTrigger.Event(raw);
    }

    // ---- Delegated Entrypoints & Package Helpers ----
    static AntiAbuseSpec parseAntiAbuse(@Nullable ConfigNode node, AntiAbuseSpec fallback, ConfigDiagnostics diag) { return ModuleSubSpecParser.parseAntiAbuse(node, fallback, diag); }
    static @Nullable CountSpec parseCount(ConfigNode.MapNode rm) { return ModuleSubSpecParser.parseCount(rm); }
    static List<CueSpec> parseCues(@Nullable ConfigNode node) { return ModuleSubSpecParser.parseCues(node); }
    static List<String> parseWhenStrings(@Nullable ConfigNode node) { return ConfigNodeReaders.parseWhenStrings(node); }
    static Set<HierarchicalTag> parseTags(@Nullable ConfigNode node, ConfigDiagnostics diag, String path) { return ConfigNodeReaders.parseTags(node, diag, path); }
    static List<WeaveKey> parseKeyList(@Nullable ConfigNode node, String defaultNs) { return ConfigNodeReaders.parseKeyList(node, defaultNs); }
    static String normalizeExprPreservingPapi(String raw, boolean timeToTicks) { return (raw == null || raw.isBlank()) ? "0" : raw.trim(); }
    static String str(ConfigNode.MapNode map, String key, @Nullable String fallback) { return ConfigNodeReaders.str(map, key, fallback); }
    static @Nullable String rawScalarStr(@Nullable ConfigNode node) { return ConfigNodeReaders.rawScalarStr(node); }
    static int intVal(ConfigNode.MapNode map, String key, int fallback) { return ConfigNodeReaders.intVal(map, key, fallback); }
    static @Nullable Integer nullableInt(@Nullable ConfigNode node) { return ConfigNodeReaders.nullableInt(node); }
    static @Nullable Float nullableFloat(@Nullable ConfigNode node) { return ConfigNodeReaders.nullableFloat(node); }
    static double doubleVal(ConfigNode.MapNode map, String key, double fallback) { return ConfigNodeReaders.doubleVal(map, key, fallback); }
    static @Nullable Double nullableDouble(@Nullable ConfigNode node) { return ConfigNodeReaders.nullableDouble(node); }
    static boolean boolVal(ConfigNode.MapNode map, String key, boolean fallback) { return ConfigNodeReaders.boolVal(map, key, fallback); }
    static List<String> stringList(@Nullable ConfigNode node) { return ConfigNodeReaders.stringList(node); }
    static Map<String, Object> toRawMap(ConfigNode.MapNode map) { return ConfigNodeReaders.toRawMap(map); }
}

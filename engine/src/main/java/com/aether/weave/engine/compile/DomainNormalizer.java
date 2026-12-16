package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.DomainDefinitions;
import com.aether.weave.api.model.DomainDefinitions.*;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.runtime.tag.HierarchicalTag;
import net.kyori.adventure.bossbar.BossBar;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.aether.weave.engine.compile.WeaveNormalizer.*;

/** Normalizes disciplines, augments, loot pools, damage types, XP sources, stats, resources, event mappings, and strands. */
final class DomainNormalizer {

    private DomainNormalizer() {}

    static DisplayMeta parseDisplay(ConfigNode.MapNode root, String fallbackName) {
        String name = str(root, "name", fallbackName);
        String brief = "";
        List<String> detail = List.of();
        ConfigNode loreNode = root.child("lore");
        if (loreNode instanceof ConfigNode.ScalarNode s) {
            detail = List.of(s.value().toString());
        } else if (loreNode instanceof ConfigNode.ListNode l) {
            detail = stringList(l);
        } else if (loreNode instanceof ConfigNode.MapNode lm) {
            brief = str(lm, "brief", "");
            ConfigNode dn = lm.child("detail");
            if (dn instanceof ConfigNode.ScalarNode ds) detail = List.of(ds.value().toString());
            else if (dn instanceof ConfigNode.ListNode dl) detail = stringList(dl);
        }
        return new DisplayMeta(name, brief, detail, str(root, "icon", "BOOK"),
                str(root, "head", null), nullableInt(root.child("custom-model-data")), boolVal(root, "glow", false));
    }

    static DisciplineDefinition normalizeDiscipline(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), WeaveKey.DEFAULT_NAMESPACE);
        DisplayMeta display = parseDisplay(root, id.key());
        String rawBudget = str(root, "budget-mode", null);
        BudgetMode budgetMode = rawBudget != null ? BudgetMode.parseOrDefault(rawBudget, BudgetMode.SKILL_POINTS) : null;
        String capFormula = rawScalarStr(root.child("capacity-formula"));
        if (capFormula != null) capFormula = normalizeExprPreservingPapi(capFormula, false);
        String bg = str(root, "advancement-background", "minecraft:gui/advancements/backgrounds/stone");
        boolean advEnabled = boolVal(root, "advancement-enabled", true);
        if (root.child("advancement") instanceof ConfigNode.MapNode am) {
            bg = str(am, "background", bg);
            advEnabled = boolVal(am, "enabled", advEnabled);
        }
        return new DisciplineDefinition(
                id, str(root, "domain", "general"), display, intVal(root, "order", 100),
                Math.max(1, intVal(root, "max-level", 100)),
                normalizeExprPreservingPapi(str(root, "xp-formula", "100 * (level ^ 1.5)"), false),
                normalizeExprPreservingPapi(str(root, "points-per-level", "1"), false),
                budgetMode, capFormula, bg, advEnabled,
                DomainDefinitions.parseBossBarColor(str(root, "bossbar-color", str(root, "boss-bar-color", null)), BossBar.Color.BLUE),
                boolVal(root, "enabled", true), sourcePath);
    }

    static AugmentDefinition normalizeAugment(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "augment");
        DisplayMeta display = parseDisplay(root, id.key());
        Set<HierarchicalTag> compat = parseTags(root.child("compatible-tags"), diag, "compatible-tags");
        Set<HierarchicalTag> incompat = parseTags(root.child("incompatible-tags"), diag, "incompatible-tags");
        Map<String, Double> mults = new LinkedHashMap<>();
        if (root.child("multipliers") instanceof ConfigNode.MapNode mm) {
            for (var e : mm.entries().values()) {
                Double d = nullableDouble(e.value());
                if (d != null) mults.put(UnitParser.normalizeVarName(e.key()), d);
            }
        }
        for (String shortKey : List.of("cost-multiplier", "cooldown-multiplier", "damage-multiplier", "radius-multiplier", "duration-multiplier", "charge-bonus")) {
            Double d = nullableDouble(root.child(shortKey));
            if (d != null) mults.put(UnitParser.normalizeVarName(shortKey), d);
        }
        Map<String, Object> targetRewrite = new LinkedHashMap<>();
        if (root.child("rewrite") instanceof ConfigNode.MapNode rm) targetRewrite.putAll(toRawMap(rm));
        for (String rwKey : List.of("chain-entities", "chain", "split-projectile", "split", "pierce", "homing", "expand-aoe", "echo-delay", "echo-power")) {
            ConfigNode rn = root.child(rwKey);
            if (rn == null) continue;
            String nk = UnitParser.normalizeVarName(rwKey);
            targetRewrite.put("echo_delay".equals(nk) ? "echo_delay_ticks" : nk,
                    "echo_delay".equals(nk) ? UnitParser.parseTicks(rn.rawValue(), 6L, false) : rn.rawValue());
        }
        List<EffectNode> appendEffects = TargetDeliveryNormalizer.parseEffects(root.child("append-effects"), diag);
        List<CueSpec> overrideCues = CueAndModifierNormalizer.parseCues(root.child("vfx-override") != null ? root.child("vfx-override") : root.child("override-cues"));
        List<CueSpec> appendCues = CueAndModifierNormalizer.parseCues(root.child("vfx-append") != null ? root.child("vfx-append") : root.child("append-cues"));
        DomainDefinitions.AugmentUnlockRule unlockRule = parseAugmentUnlock(root.child("unlock"));
        RuneRarity rarity = RuneRarity.parse(str(root, "rarity", null));
        RuneTopology topology = RuneTopology.parse(str(root, "topology", null));
        int loadCost = Math.max(0, intVal(root, "load-cost", rarity == RuneRarity.MASTERWORK ? 2 : 1));
        double rankScale = Math.max(0.0, doubleVal(root, "rank-scale", 0.15));
        String itemId = str(root, "item", null);
        return new AugmentDefinition(id, display, compat, incompat, str(root, "unique-group", null),
                mults, targetRewrite, str(root, "convert-damage-type", null), doubleVal(root, "convert-ratio", 1.0),
                appendEffects, overrideCues, appendCues, sourcePath, unlockRule,
                rarity, topology, loadCost, rankScale, itemId);
    }

    static ConduitDefinition normalizeConduit(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "conduit");
        DisplayMeta display = parseDisplay(root, id.key());
        ConduitTrigger trigger = ConduitTrigger.parse(str(root, "trigger", "on-hit"));
        RuneRarity rarity = RuneRarity.parse(str(root, "rarity", "EPIC"));
        int loadCost = Math.max(0, intVal(root, "load-cost", 2));
        double powerScale = doubleVal(root, "power-scale", 0.65);
        double cdSec = doubleVal(root, "cooldown", 2.5);
        double chance = doubleVal(root, "chance", 1.0);
        String itemId = str(root, "item", null);
        DomainDefinitions.AugmentUnlockRule unlockRule = parseAugmentUnlock(root.child("unlock"));
        return new ConduitDefinition(id, display, trigger, rarity, loadCost, powerScale, cdSec, chance, itemId, unlockRule, sourcePath);
    }

    static RuneRecipeSpec normalizeRecipe(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        WeaveKey id = WeaveKey.parse(str(root, "id", defaultKey), "recipe");
        DisplayMeta display = parseDisplay(root, id.key());
        RecipeKind resultKind = RecipeKind.valueOf(str(root, "result-kind", "RUNE").trim().toUpperCase(Locale.ROOT));
        String defaultResultNs = resultKind == RecipeKind.CONDUIT ? "conduit" : "augment";
        String rawResult = str(root, "result", id.key());
        WeaveKey resultId = resultKind == RecipeKind.ITEM ? id : WeaveKey.parse(rawResult, defaultResultNs);
        int amount = Math.max(1, intVal(root, "amount", 1));
        int expLevels = Math.max(0, intVal(root, "exp-levels", 0));
        int dustCost = Math.max(0, intVal(root, "dust", 0));
        Map<String, Integer> ingredients = new LinkedHashMap<>();
        if (root.child("ingredients") instanceof ConfigNode.MapNode im) {
            for (var e : im.entries().values()) {
                Integer qty = nullableInt(e.value());
                if (qty != null && qty > 0) ingredients.put(e.key().trim(), qty);
            }
        }
        String reqAspectRaw = str(root, "require-aspect", str(root, "require-discipline", null));
        WeaveKey reqAspect = (reqAspectRaw != null && !reqAspectRaw.isBlank())
                ? WeaveKey.tryParse(reqAspectRaw, WeaveKey.DEFAULT_NAMESPACE) : null;
        int reqLevel = Math.max(0, intVal(root, "require-level", 0));
        return new RuneRecipeSpec(id, display, resultId, resultKind, resultKind == RecipeKind.ITEM ? rawResult : null, amount, expLevels, dustCost, ingredients, reqAspect, reqLevel, sourcePath);
    }

    private static DomainDefinitions.AugmentUnlockRule parseAugmentUnlock(@Nullable ConfigNode node) {
        if (node == null) return DomainDefinitions.AugmentUnlockRule.MANUAL;
        if (node instanceof ConfigNode.ScalarNode s && s.value() != null) {
            String raw = s.value().toString().trim().toLowerCase(Locale.ROOT);
            if ("default".equals(raw) || "free".equals(raw) || "true".equals(raw)) {
                return new DomainDefinitions.AugmentUnlockRule(true, null, 0, 0);
            }
            return DomainDefinitions.AugmentUnlockRule.MANUAL;
        }
        if (node instanceof ConfigNode.MapNode m) {
            boolean def = boolVal(m, "default", boolVal(m, "unlocked-by-default", false));
            String discRaw = str(m, "discipline", null);
            WeaveKey dk = (discRaw != null && !discRaw.isBlank()) ? WeaveKey.tryParse(discRaw, WeaveKey.DEFAULT_NAMESPACE) : null;
            int discLv = Math.max(0, intVal(m, "level", intVal(m, "discipline-level", 0)));
            int masterLv = Math.max(0, intVal(m, "master-level", 0));
            return new DomainDefinitions.AugmentUnlockRule(def, dk, discLv, masterLv);
        }
        return DomainDefinitions.AugmentUnlockRule.MANUAL;
    }

    static Map<WeaveKey, LootPoolDefinition> normalizeLootPools(String defaultNs, ConfigNode.MapNode root) {
        ConfigNode target = root.child("pools") instanceof ConfigNode.MapNode m ? m : root;
        if (!(target instanceof ConfigNode.MapNode map)) return Map.of();
        Map<WeaveKey, LootPoolDefinition> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode pm)) continue;
            WeaveKey id = WeaveKey.parse(e.key(), defaultNs);
            List<LootEntry> entries = new ArrayList<>();
            if (pm.child("entries") instanceof ConfigNode.ListNode el) {
                for (ConfigNode node : el.elements()) {
                    if (!(node instanceof ConfigNode.MapNode em)) continue;
                    int min = intVal(em, "min", intVal(em, "amount", 1));
                    entries.add(new LootEntry(str(em, "item", "AIR"), min, intVal(em, "max", min),
                            doubleVal(em, "weight", 1.0), doubleVal(em, "chance", 1.0), str(em, "when", null)));
                }
            }
            out.put(id, new LootPoolDefinition(id, Math.max(1, intVal(pm, "rolls", 1)), doubleVal(pm, "bonus-chance-per-level", 0.0), entries));
        }
        return out;
    }

    static Map<String, DamageTypeDefinition> normalizeDamageTypes(ConfigNode.MapNode root) {
        if (!(root.child("damage-types") instanceof ConfigNode.MapNode dm)) return Map.of();
        Map<String, DamageTypeDefinition> out = new LinkedHashMap<>();
        for (var e : dm.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode tm)) continue;
            DamageTypeDefinition def = new DamageTypeDefinition(
                    e.key(), str(tm, "name", e.key()), str(tm, "color", "<white>"),
                    boolVal(tm, "bypass-armor", false), str(tm, "resistance-stat", null));
            out.put(def.id(), def);
        }
        return out;
    }

    static List<XpSourceDefinition> normalizeXpSources(String fileDefaultDisc, ConfigNode.MapNode root, ConfigDiagnostics diag) {
        WeaveKey disciplineId = WeaveKey.parse(str(root, "discipline", fileDefaultDisc), WeaveKey.DEFAULT_NAMESPACE);
        BossBar.Color bossBarColor = (root.child("progress-feedback") instanceof ConfigNode.MapNode pf
                && pf.child("bossbar") instanceof ConfigNode.MapNode bb)
                ? DomainDefinitions.parseBossBarColorOrNull(str(bb, "color", null))
                : null;
        AntiAbuseSpec defaultAbuse = root.child("default") instanceof ConfigNode.MapNode dm
                ? BehaviorNormalizer.parseAntiAbuse(dm.child("anti-abuse"), AntiAbuseSpec.NONE, diag)
                : AntiAbuseSpec.NONE;
        List<XpSourceDefinition> list = new ArrayList<>();
        if (root.child("sources") instanceof ConfigNode.MapNode sm) {
            for (var e : sm.entries().values()) {
                if (!(e.value() instanceof ConfigNode.MapNode entry)) continue;
                String rawXp = rawScalarStr(entry.child("xp"));
                String xp = normalizeExprPreservingPapi(rawXp != null ? rawXp : "0", false);
                AntiAbuseSpec abuse = entry.child("anti-abuse") != null
                        ? BehaviorNormalizer.parseAntiAbuse(entry.child("anti-abuse"), defaultAbuse, diag)
                        : defaultAbuse;
                list.add(new XpSourceDefinition(
                        WeaveKey.of(disciplineId.key(), e.key()), disciplineId,
                        str(entry, "on", "block_break"), BehaviorNormalizer.parseWhen(entry.child("when")),
                        BehaviorNormalizer.parseCount(entry), xp, abuse, bossBarColor));
            }
        }
        return list;
    }

    static Map<String, StatDefinition> normalizeStats(ConfigNode.MapNode root) {
        ConfigNode target = root.child("stats") instanceof ConfigNode.MapNode m ? m : root;
        if (!(target instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, StatDefinition> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode sm)) continue;
            Map<String, Double> weights = new LinkedHashMap<>();
            if (sm.child("traits") instanceof ConfigNode.MapNode tm) {
                for (var te : tm.entries().values()) {
                    Double w = nullableDouble(te.value());
                    if (w != null) weights.put(UnitParser.normalizeVarName(te.key()), w);
                }
            }
            StatDefinition def = new StatDefinition(
                    e.key(), str(sm, "name", e.key()), str(sm, "symbol", ""), str(sm, "color", "<white>"),
                    doubleVal(sm, "base", 0.0), doubleVal(sm, "min", Double.NEGATIVE_INFINITY),
                    doubleVal(sm, "max", Double.POSITIVE_INFINITY),
                    str(sm, "vanilla-attribute", null),
                    DomainDefinitions.parseAttributeOperation(str(sm, "operation", null)), weights);
            out.put(def.id(), def);
        }
        return out;
    }

    static Map<String, ResourceDefinition> normalizeResources(ConfigNode.MapNode root) {
        ConfigNode target = root.child("resources") instanceof ConfigNode.MapNode m ? m : root;
        if (!(target instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, ResourceDefinition> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode rm)) continue;
            long interval = rm.child("regen-interval") != null
                    ? Math.max(1L, UnitParser.parseTicks(rm.child("regen-interval").rawValue(), 20L, false))
                    : 20L;
            ResourceDefinition def = new ResourceDefinition(
                    e.key(), str(rm, "name", e.key()), str(rm, "color", "<aqua>"), str(rm, "symbol", ""),
                    normalizeExprPreservingPapi(str(rm, "max", "100"), false),
                    normalizeExprPreservingPapi(str(rm, "regen", "2"), false),
                    interval, boolVal(rm, "start-full", true), boolVal(rm, "persistent", false));
            out.put(def.id(), def);
        }
        return out;
    }

    static Map<String, EventMappingSpec> normalizeEventMappings(ConfigNode.MapNode root, ConfigDiagnostics diag) {
        ConfigNode target = root.child("events") instanceof ConfigNode.MapNode m ? m : root;
        if (!(target instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, EventMappingSpec> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode em)) continue;
            String cls = str(em, "class", null);
            if (cls == null || cls.isBlank()) {
                diag.error(DiagnosticCategory.VALIDATION, e.keySpan(), e.key(),
                        "External event mapping '" + e.key() + "' requires 'class'");
                continue;
            }
            EventMappingSpec spec = new EventMappingSpec(
                    e.key(), cls.trim(), str(em, "player", "getPlayer").trim(),
                    str(em, "target", null), str(em, "block", null), str(em, "damage", null),
                    DomainDefinitions.parseEventPriority(str(em, "priority", null)),
                    boolVal(em, "ignore-cancelled", true));
            out.put(spec.alias(), spec);
        }
        return out;
    }

    static WeaveRegistrySnapshot.StrandLibrary normalizeStrands(List<ConfigNode.MapNode> docs, ConfigDiagnostics diag) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, TargeterSpec> targets = new LinkedHashMap<>();
        Map<String, List<EffectNode>> effects = new LinkedHashMap<>();
        Map<String, List<CueSpec>> cues = new LinkedHashMap<>();
        for (ConfigNode.MapNode doc : docs) {
            if (doc.child("conditions") instanceof ConfigNode.MapNode cm) {
                for (var e : cm.entries().values()) conditions.put(e.key(), BehaviorNormalizer.parseWhen(e.value()));
            }
            if (doc.child("targets") instanceof ConfigNode.MapNode tm) {
                for (var e : tm.entries().values()) {
                    TargeterSpec t = TargetDeliveryNormalizer.parseTargeter(e.value(), diag);
                    if (t != null) targets.put(e.key(), t);
                }
            }
            if (doc.child("effects") instanceof ConfigNode.MapNode em) {
                for (var e : em.entries().values()) effects.put(e.key(), TargetDeliveryNormalizer.parseEffects(e.value(), diag));
            }
            if (doc.child("cues") instanceof ConfigNode.MapNode qm) {
                for (var e : qm.entries().values()) cues.put(e.key(), CueAndModifierNormalizer.parseCues(e.value()));
            }
        }
        return new WeaveRegistrySnapshot.StrandLibrary(
                Collections.unmodifiableMap(conditions), Collections.unmodifiableMap(targets),
                Collections.unmodifiableMap(effects), Collections.unmodifiableMap(cues));
    }
}

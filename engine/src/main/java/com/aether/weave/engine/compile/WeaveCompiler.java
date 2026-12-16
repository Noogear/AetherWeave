package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.config.node.SourceSpan;
import com.aether.config.yaml.YamlFormat;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.api.model.DomainDefinitions.LootPoolDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition;
import com.aether.weave.api.model.LoomModels.ConduitDefinition;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.runtime.tag.HierarchicalTag;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * End-to-end YAML → normalized AST → validated immutable {@link WeaveRegistrySnapshot} compiler
 * with {@code extends:} inheritance resolution, cycle protection, and zero side effects on failure.
 */
public final class WeaveCompiler {

    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private final YamlFormat yaml = YamlFormat.create();
    private final PrimitiveMetadata.StrandRegistry strandRegistry;

    public WeaveCompiler(PrimitiveMetadata.StrandRegistry strandRegistry) {
        this.strandRegistry = strandRegistry;
    }

    public record CompileResult(@Nullable WeaveRegistrySnapshot snapshot, ConfigDiagnostics diagnostics) {
        public boolean isSuccess() {
            return snapshot != null && !diagnostics.hasErrors();
        }
    }

    public CompileResult compile(Path dataDir) {
        ConfigDiagnostics diag = new ConfigDiagnostics();

        ConfigNode.MapNode configRoot = Files.isRegularFile(dataDir.resolve("config.yml"))
                ? parseYaml(dataDir.resolve("config.yml"), "config.yml", diag) : ConfigNode.MapNode.EMPTY;
        WeaveRegistrySnapshot.GlobalSettings settings = loadSettings(configRoot);
        WeaveRegistrySnapshot.RuntimeRules runtimeRules = loadRuntimeRules(configRoot);
        ConfigNode.MapNode statsRoot = Files.isRegularFile(dataDir.resolve("stats.yml"))
                ? parseYaml(dataDir.resolve("stats.yml"), "stats.yml", diag) : ConfigNode.MapNode.EMPTY;
        Map<String, StatDefinition> stats = WeaveNormalizer.normalizeStats(statsRoot);
        Map<String, DamageTypeDefinition> damageTypes = WeaveNormalizer.normalizeDamageTypes(statsRoot);
        Map<WeaveKey, LootPoolDefinition> lootPools = loadLootPools(dataDir.resolve("loot"), diag);
        Map<String, ResourceDefinition> resources = loadResources(dataDir.resolve("resources.yml"), diag);
        Map<String, EventMappingSpec> eventMappings = loadEventMappings(dataDir.resolve("event-mapping.yml"), diag);
        WeaveRegistrySnapshot.StrandLibrary strands = loadStrands(dataDir.resolve("strands"), diag);
        Map<WeaveKey, DisciplineDefinition> disciplines = loadDisciplines(dataDir.resolve("disciplines"), diag);
        Map<WeaveKey, SkillDefinition> skills = loadSkills(dataDir.resolve("skills"), diag);
        Map<WeaveKey, AugmentDefinition> augments = loadAugments(dataDir.resolve("augments"), diag);
        Map<WeaveKey, ConduitDefinition> conduits = loadConduits(dataDir.resolve("conduits"), diag);
        Map<WeaveKey, RuneRecipeSpec> recipes = loadRecipes(dataDir.resolve("recipes"), diag);
        List<XpSourceDefinition> xpSources = loadXpSources(dataDir.resolve("sources"), diag);

        WeaveValidator.validate(disciplines, skills, stats, resources, xpSources, eventMappings, strands, strandRegistry, settings, diag);
        if (diag.hasErrors()) {
            return new CompileResult(null, diag);
        }

        // Collect all triggers & tags for dense slot tables and lazy listener registration
        Set<String> allTriggers = new LinkedHashSet<>();
        allTriggers.add("passive");
        allTriggers.add("tick");
        allTriggers.addAll(TriggerSpec.builtinReactiveIds());
        allTriggers.addAll(TriggerSpec.builtinInputIds());
        for (String lc : TriggerSpec.builtinLifecycleIds()) allTriggers.add("lifecycle:" + lc);
        allTriggers.addAll(eventMappings.keySet());
        allTriggers.addAll(strandRegistry.ids(PrimitiveMetadata.Category.TRIGGER));

        Set<String> activeTriggers = new LinkedHashSet<>();
        for (SkillDefinition s : skills.values()) {
            for (BehaviorSpec b : s.behaviors()) {
                String key = b.trigger().triggerKey();
                allTriggers.add(key);
                activeTriggers.add(key);
                if (b.trigger() instanceof TriggerSpec.ActiveInput ai && ai.isTwoStageReady()) {
                    allTriggers.add(ai.readyTargetEvent());
                    activeTriggers.add(ai.readyTargetEvent());
                }
                if (b.trigger() instanceof TriggerSpec.Charge ch) {
                    allTriggers.add(ch.inputId());
                    activeTriggers.add(ch.inputId());
                }
            }
        }
        for (XpSourceDefinition xs : xpSources) {
            allTriggers.add(xs.triggerEvent());
            activeTriggers.add(xs.triggerEvent());
        }

        Set<HierarchicalTag> allTags = new LinkedHashSet<>();
        for (SkillDefinition s : skills.values()) {
            allTags.addAll(s.tags());
            for (BehaviorSpec b : s.behaviors()) {
                collectConditionTags(b.when(), allTags);
                collectEffectTags(b.effects(), allTags);
                collectEffectTags(b.onStart(), allTags);
                collectEffectTags(b.onTick(), allTags);
                collectEffectTags(b.onStop(), allTags);
                collectEffectTags(b.onCancel(), allTags);
            }
        }
        for (AugmentDefinition a : augments.values()) {
            allTags.addAll(a.compatibleTags());
            allTags.addAll(a.incompatibleTags());
        }

        SlotTables slots = SlotTables.build(stats.values(), resources.values(), allTriggers, allTags, skills.values());
        WeaveRegistrySnapshot snapshot = new WeaveRegistrySnapshot(
                GENERATION.incrementAndGet(),
                settings, runtimeRules, disciplines, skills, augments, conduits, recipes, stats, damageTypes, lootPools, resources,
                xpSources, eventMappings, strands, slots, activeTriggers
        );
        return new CompileResult(snapshot, diag);
    }

    private WeaveRegistrySnapshot.GlobalSettings loadSettings(ConfigNode.MapNode root) {
        if (root.isEmpty()) {
            return WeaveRegistrySnapshot.GlobalSettings.DEFAULTS;
        }
        var def = WeaveRegistrySnapshot.GlobalSettings.DEFAULTS;
        String locale = WeaveNormalizer.str(root, "locale", def.locale());
        BudgetMode mode = BudgetMode.parseOrDefault(WeaveNormalizer.str(root, "budget-mode", null), def.defaultBudgetMode());
        String capFormula = UnitParser.normalizeFormula(WeaveNormalizer.str(root, "capacity-formula", def.globalCapacityFormula()), false);
        String masterXp = UnitParser.normalizeFormula(WeaveNormalizer.str(root, "master-xp-formula", def.masterXpFormula()), false);
        String masterPts = UnitParser.normalizeFormula(WeaveNormalizer.str(root, "master-points-per-level", def.masterPointsPerLevelFormula()), false);
        double refund = Math.max(0.0, Math.min(1.0, WeaveNormalizer.doubleVal(root, "default-refund-ratio", def.defaultRefundRatio())));
        boolean cascade = WeaveNormalizer.boolVal(root, "cascade-unlearn", def.cascadeUnlearnByDefault());

        String advNs = def.advancementNamespace();
        boolean advEnabled = def.advancementsEnabled();
        boolean advHint = def.advancementTabHintEnabled();
        if (root.child("advancements") instanceof ConfigNode.MapNode am) {
            advNs = WeaveNormalizer.str(am, "namespace", advNs);
            advEnabled = WeaveNormalizer.boolVal(am, "enabled", advEnabled);
            advHint = WeaveNormalizer.boolVal(am, "tab-open-hint", advHint);
        }

        Map<String, Double> cdPriv = new LinkedHashMap<>();
        if (root.child("cooldown") instanceof ConfigNode.MapNode cm
                && cm.child("privilege") instanceof ConfigNode.MapNode pm) {
            for (var e : pm.entries().values()) {
                Double d = WeaveNormalizer.nullableDouble(e.value());
                if (d != null && d > 0.0) cdPriv.put(e.key(), d);
            }
        }
        Map<String, Integer> groupLimits = new LinkedHashMap<>(def.conflictGroupLimits());
        if (root.child("conflict-groups") instanceof ConfigNode.MapNode gm) {
            for (var e : gm.entries().values()) {
                Integer v = WeaveNormalizer.nullableInt(e.value());
                if (v != null && v >= 1) groupLimits.put(UnitParser.normalizeVarName(e.key()), v);
            }
        }
        long autoSave = Math.max(5L, WeaveNormalizer.intVal(root, "auto-save-seconds", (int) def.autoSaveSeconds()));
        long budgetMicros = Math.max(200L, WeaveNormalizer.intVal(root, "pulse-tick-budget-micros", (int) def.pulseTickBudgetMicros()));
        return new WeaveRegistrySnapshot.GlobalSettings(
                locale, mode, capFormula, masterXp, masterPts, refund, cascade,
                advNs, advEnabled, advHint, Map.copyOf(cdPriv), Map.copyOf(groupLimits), autoSave, budgetMicros
        );
    }

    private WeaveRegistrySnapshot.RuntimeRules loadRuntimeRules(ConfigNode.MapNode root) {
        var d = WeaveRegistrySnapshot.RuntimeRules.DEFAULTS;
        if (!(root.child("runtime") instanceof ConfigNode.MapNode rt)) {
            return d;
        }
        long combatTimeout = Math.max(500L, WeaveNormalizer.intVal(rt, "combat-timeout-ms", (int) d.combatTimeoutMs()));
        long doubleSneak = Math.max(100L, WeaveNormalizer.intVal(rt, "double-sneak-window-ms", (int) d.doubleSneakWindowMs()));
        String defaultElement = UnitParser.normalizeVarName(WeaveNormalizer.str(rt, "default-element", d.defaultElement()));
        if (defaultElement.isEmpty()) defaultElement = d.defaultElement();
        String entityTagPrefix = WeaveNormalizer.str(rt, "entity-tag-prefix", d.entityTagPrefix());
        int maxEntityTagStacks = Math.max(1, WeaveNormalizer.intVal(rt, "max-entity-tag-stacks", d.maxEntityTagStacks()));
        long pulsePeriodTicks = Math.max(1L, WeaveNormalizer.intVal(rt, "pulse-period-ticks", (int) d.pulsePeriodTicks()));
        long advSyncDebounceTicks = Math.max(1L, WeaveNormalizer.intVal(rt, "adv-sync-debounce-ticks", (int) d.advSyncDebounceTicks()));
        int historyMax = Math.max(2, WeaveNormalizer.intVal(rt, "history-rewind-max-entries", d.historyRewindMaxEntries()));
        long historyMinAgo = Math.max(50L, WeaveNormalizer.intVal(rt, "history-rewind-min-ago-ms", (int) d.historyRewindMinAgoMs()));
        int maxPrivateHighlights = Math.max(1, WeaveNormalizer.intVal(rt, "max-private-highlights-per-viewer", d.maxPrivateHighlightsPerViewer()));
        double moveMinBlocks = Math.max(0.01, WeaveNormalizer.doubleVal(rt, "move-min-blocks", d.moveMinBlocks()));
        long moveMinIntervalMs = Math.max(20L, WeaveNormalizer.intVal(rt, "move-min-interval-ms", (int) d.moveMinIntervalMs()));
        int actionCacheSize = Math.max(32, WeaveNormalizer.intVal(rt, "action-cache-size", d.actionCacheSize()));
        int dynamicValueCacheSize = Math.max(16, WeaveNormalizer.intVal(rt, "dynamic-value-cache-size", d.dynamicValueCacheSize()));
        String augmentDiscountTag = WeaveNormalizer.str(rt, "augment-discount-tag", d.augmentDiscountTag()).trim();
        String bonusSocketTag = WeaveNormalizer.str(rt, "bonus-socket-tag", d.bonusSocketTag()).trim();
        List<String> bindSlots = rt.child("bind-slots") != null
                ? List.copyOf(WeaveNormalizer.stringList(rt.child("bind-slots")))
                : d.bindSlots();
        if (bindSlots.isEmpty()) bindSlots = d.bindSlots();

        String critChanceStat = d.critChanceStat();
        String critDamageStat = d.critDamageStat();
        double defCritChance = d.defaultCritChance();
        double defCritDamage = d.defaultCritDamage();
        String dodgeStat = d.dodgeStat();
        double maxDodge = d.maxDodgeChance();
        String hasteStat = d.cooldownHasteStat();
        double maxHaste = d.maxCooldownHaste();
        if (rt.child("stats") instanceof ConfigNode.MapNode sm) {
            critChanceStat = UnitParser.normalizeVarName(WeaveNormalizer.str(sm, "crit-chance", critChanceStat));
            critDamageStat = UnitParser.normalizeVarName(WeaveNormalizer.str(sm, "crit-damage", critDamageStat));
            defCritChance = WeaveNormalizer.doubleVal(sm, "default-crit-chance", defCritChance);
            defCritDamage = WeaveNormalizer.doubleVal(sm, "default-crit-damage", defCritDamage);
            dodgeStat = UnitParser.normalizeVarName(WeaveNormalizer.str(sm, "dodge-chance", dodgeStat));
            maxDodge = Math.max(0.0, Math.min(0.95, WeaveNormalizer.doubleVal(sm, "max-dodge-chance", maxDodge)));
            hasteStat = UnitParser.normalizeVarName(WeaveNormalizer.str(sm, "cooldown-haste", hasteStat));
            maxHaste = Math.max(0.0, Math.min(0.95, WeaveNormalizer.doubleVal(sm, "max-cooldown-haste", maxHaste)));
        }

        int maxBlocks = d.hardMaxBlocks();
        int maxEntities = d.hardMaxEntities();
        int maxMaster = d.maxMasterLevel();
        double augDiscount = d.augmentPenaltyDiscount();
        double allyR = d.allyDamageRadius();
        double allyY = d.allyDamageVerticalRadius();
        double deathR = d.deathNearRadius();
        double deathY = d.deathNearVerticalRadius();
        double snareR = d.snareScanRadius();
        double snareY = d.snareScanVerticalRadius();
        long chalkMaxVol = d.chalkMaxVolume();
        double blinkMaxDist = d.blinkMaxDistance();
        double raycastMaxDist = d.raycastMaxDistance();
        int locateMaxRad = d.locateStructureMaxRadius();
        if (rt.child("limits") instanceof ConfigNode.MapNode lm) {
            maxBlocks = Math.max(1, WeaveNormalizer.intVal(lm, "hard-max-blocks", maxBlocks));
            maxEntities = Math.max(1, WeaveNormalizer.intVal(lm, "hard-max-entities", maxEntities));
            maxMaster = Math.max(1, WeaveNormalizer.intVal(lm, "max-master-level", maxMaster));
            augDiscount = Math.max(0.0, Math.min(1.0, WeaveNormalizer.doubleVal(lm, "augment-penalty-discount", augDiscount)));
            allyR = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "ally-damage-radius", allyR));
            allyY = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "ally-damage-vertical-radius", allyY));
            deathR = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "death-near-radius", deathR));
            deathY = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "death-near-vertical-radius", deathY));
            snareR = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "snare-scan-radius", snareR));
            snareY = Math.max(1.0, WeaveNormalizer.doubleVal(lm, "snare-scan-vertical-radius", snareY));
            chalkMaxVol = Math.max(64L, WeaveNormalizer.intVal(lm, "chalk-max-volume", (int) chalkMaxVol));
            blinkMaxDist = Math.max(4.0, WeaveNormalizer.doubleVal(lm, "blink-max-distance", blinkMaxDist));
            raycastMaxDist = Math.max(4.0, WeaveNormalizer.doubleVal(lm, "raycast-max-distance", raycastMaxDist));
            locateMaxRad = Math.max(8, WeaveNormalizer.intVal(lm, "locate-structure-max-radius", locateMaxRad));
        }

        Set<String> exclShare = rt.child("excluded-share-xp-disciplines") != null
                ? Set.copyOf(WeaveNormalizer.stringList(rt.child("excluded-share-xp-disciplines")).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList())
                : d.excludedShareXpDisciplines();
        Set<String> stations = rt.child("allowed-stations") != null
                ? Set.copyOf(WeaveNormalizer.stringList(rt.child("allowed-stations")).stream().map(UnitParser::normalizeVarName).toList())
                : d.allowedStations();
        Map<String, String> aliases = readStringMap(rt.child("status-aliases"), d.statusAliases());
        Map<String, List<String>> cycles = readStringListMap(rt.child("block-cycles"));
        Map<String, List<String>> blockGroups = readStringListMap(rt.child("block-groups"));
        Map<String, List<String>> itemGroups = readStringListMap(rt.child("item-groups"));

        return new WeaveRegistrySnapshot.RuntimeRules(
                combatTimeout, doubleSneak,
                defaultElement, entityTagPrefix, maxEntityTagStacks,
                pulsePeriodTicks, advSyncDebounceTicks,
                historyMax, historyMinAgo, maxPrivateHighlights,
                chalkMaxVol, blinkMaxDist, raycastMaxDist, locateMaxRad,
                moveMinBlocks, moveMinIntervalMs, actionCacheSize, dynamicValueCacheSize,
                augmentDiscountTag, bonusSocketTag, bindSlots,
                critChanceStat, critDamageStat, defCritChance, defCritDamage,
                dodgeStat, maxDodge, hasteStat, maxHaste,
                maxBlocks, maxEntities, maxMaster, augDiscount,
                allyR, allyY, deathR, deathY, snareR, snareY,
                exclShare, stations, aliases, cycles, blockGroups, itemGroups
        );
    }

    private static Map<String, String> readStringMap(@Nullable ConfigNode node, Map<String, String> fallback) {
        if (!(node instanceof ConfigNode.MapNode map)) return fallback;
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            if (e.value() instanceof ConfigNode.ScalarNode s && s.value() != null) {
                out.put(UnitParser.normalizeVarName(e.key()), s.value().toString().trim().toLowerCase(Locale.ROOT));
            }
        }
        return Map.copyOf(out);
    }

    private static Map<String, List<String>> readStringListMap(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            List<String> items = WeaveNormalizer.stringList(e.value());
            if (!items.isEmpty()) {
                out.put(e.key().trim().toLowerCase(Locale.ROOT).replace('-', '_'), List.copyOf(items));
            }
        }
        return Map.copyOf(out);
    }

    private Map<WeaveKey, LootPoolDefinition> loadLootPools(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, LootPoolDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            out.putAll(WeaveNormalizer.normalizeLootPools(base, parseYaml(f, "loot/" + rel, diag)));
        }
        return out;
    }

    private Map<String, ResourceDefinition> loadResources(Path file, ConfigDiagnostics diag) {
        if (!Files.isRegularFile(file)) return Map.of();
        return WeaveNormalizer.normalizeResources(parseYaml(file, "resources.yml", diag));
    }

    private Map<String, EventMappingSpec> loadEventMappings(Path file, ConfigDiagnostics diag) {
        if (!Files.isRegularFile(file)) return Map.of();
        return WeaveNormalizer.normalizeEventMappings(parseYaml(file, "event-mapping.yml", diag), diag);
    }

    private WeaveRegistrySnapshot.StrandLibrary loadStrands(Path dir, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return WeaveRegistrySnapshot.StrandLibrary.EMPTY;
        List<ConfigNode.MapNode> docs = new ArrayList<>();
        for (Path f : listYamlFiles(dir)) {
            docs.add(parseYaml(f, "strands/" + relativeSlash(dir, f), diag));
        }
        return WeaveNormalizer.normalizeStrands(docs, diag);
    }

    private Map<WeaveKey, DisciplineDefinition> loadDisciplines(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, DisciplineDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "disciplines/" + rel, diag);
            if (root.child("disciplines") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode dm) {
                        putUniqueDiscipline(out, WeaveNormalizer.normalizeDiscipline(e.key(), "disciplines/" + rel, dm), e.keySpan(), diag);
                    }
                }
            } else {
                putUniqueDiscipline(out, WeaveNormalizer.normalizeDiscipline(base, "disciplines/" + rel, root), root.span(), diag);
            }
        }
        return out;
    }

    private void putUniqueDiscipline(Map<WeaveKey, DisciplineDefinition> map, DisciplineDefinition def, SourceSpan span, ConfigDiagnostics diag) {
        if (map.containsKey(def.id())) {
            diag.error(DiagnosticCategory.VALIDATION, span, def.id().asString(), "Duplicate discipline id '" + def.id() + "'");
            return;
        }
        map.put(def.id(), def);
    }

    private record RawSkillEntry(String templateKey, String defaultNs, String defaultKey, String sourcePath, ConfigNode.MapNode node, boolean isAbstract) {}

    private Map<WeaveKey, SkillDefinition> loadSkills(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, SkillDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;

        Map<String, RawSkillEntry> templates = new LinkedHashMap<>();
        List<RawSkillEntry> concrete = new ArrayList<>();

        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String relNoExt = stripExt(rel);
            String sourcePath = "skills/" + rel;
            ConfigNode.MapNode root = parseYaml(f, sourcePath, diag);
            if (root.isEmpty()) continue;

            int slash = relNoExt.indexOf('/');
            String defaultNs = slash > 0 ? relNoExt.substring(0, slash) : WeaveKey.DEFAULT_NAMESPACE;
            String defaultKey = stripExt(f.getFileName().toString());
            boolean inTemplateDir = rel.startsWith("_templates/");

            if (root.child("skills") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (!(e.value() instanceof ConfigNode.MapNode sm)) continue;
                    boolean abs = inTemplateDir || WeaveNormalizer.boolVal(sm, "abstract", false);
                    String tk = defaultNs + "/" + e.key();
                    RawSkillEntry entry = new RawSkillEntry(tk, defaultNs, e.key(), sourcePath, sm, abs);
                    templates.put(tk, entry);
                    if (!abs) concrete.add(entry);
                }
            } else {
                boolean abs = inTemplateDir || WeaveNormalizer.boolVal(root, "abstract", false);
                RawSkillEntry entry = new RawSkillEntry(relNoExt, defaultNs, defaultKey, sourcePath, root, abs);
                templates.put(relNoExt, entry);
                if (slash > 0 && !templates.containsKey(defaultKey)) {
                    templates.put(defaultKey, entry);
                }
                if (!abs) concrete.add(entry);
            }
        }

        Map<String, ConfigNode.MapNode> resolvedCache = new HashMap<>();
        for (RawSkillEntry entry : concrete) {
            ConfigNode.MapNode merged = resolveInheritance(entry, templates, resolvedCache, new LinkedHashSet<>(), diag);
            if (merged == null) continue;
            SkillDefinition def = WeaveNormalizer.normalizeSkill(entry.defaultNs(), entry.defaultKey(), entry.sourcePath(), merged, diag);
            if (def == null) continue;
            if (out.containsKey(def.id())) {
                diag.error(DiagnosticCategory.VALIDATION, entry.node().span(), def.id().asString(),
                        "Duplicate skill id '" + def.id() + "' (also defined in " + out.get(def.id()).sourcePath() + ")");
                continue;
            }
            out.put(def.id(), def);
        }
        return out;
    }

    private @Nullable ConfigNode.MapNode resolveInheritance(
            RawSkillEntry entry,
            Map<String, RawSkillEntry> templates,
            Map<String, ConfigNode.MapNode> cache,
            Set<String> stack,
            ConfigDiagnostics diag
    ) {
        ConfigNode.MapNode cached = cache.get(entry.templateKey());
        if (cached != null) return cached;
        if (!stack.add(entry.templateKey())) {
            diag.error(DiagnosticCategory.VALIDATION, entry.node().span(), "extends",
                    "Cyclic template inheritance detected: " + String.join(" -> ", stack) + " -> " + entry.templateKey());
            return null;
        }
        List<String> parents = WeaveNormalizer.stringList(entry.node().child("extends"));
        ConfigNode.MapNode base = ConfigNode.MapNode.EMPTY;
        for (String parentRef : parents) {
            String clean = stripExt(parentRef.replace('\\', '/').trim());
            RawSkillEntry parent = templates.get(clean);
            if (parent == null) {
                parent = templates.get("_templates/" + clean);
            }
            if (parent == null) {
                diag.error(DiagnosticCategory.VALIDATION, WeaveNormalizer.spanOf(entry.node(), "extends"), "extends",
                        "Skill template '" + parentRef + "' not found");
                stack.remove(entry.templateKey());
                return null;
            }
            ConfigNode.MapNode resolvedParent = resolveInheritance(parent, templates, cache, stack, diag);
            if (resolvedParent == null) {
                stack.remove(entry.templateKey());
                return null;
            }
            base = base.isEmpty() ? resolvedParent : WeaveNormalizer.deepMerge(base, resolvedParent);
        }
        ConfigNode.MapNode result = base.isEmpty() ? entry.node() : WeaveNormalizer.deepMerge(base, entry.node());
        stack.remove(entry.templateKey());
        cache.put(entry.templateKey(), result);
        return result;
    }

    private Map<WeaveKey, AugmentDefinition> loadAugments(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, AugmentDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "augments/" + rel, diag);
            if (root.child("augments") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (!(e.value() instanceof ConfigNode.MapNode am)) continue;
                    AugmentDefinition def = WeaveNormalizer.normalizeAugment(e.key(), "augments/" + rel, am, diag);
                    if (out.containsKey(def.id())) {
                        diag.error(DiagnosticCategory.VALIDATION, e.keySpan(), def.id().asString(), "Duplicate augment id '" + def.id() + "'");
                        continue;
                    }
                    out.put(def.id(), def);
                }
            } else {
                AugmentDefinition def = WeaveNormalizer.normalizeAugment(base, "augments/" + rel, root, diag);
                if (out.containsKey(def.id())) {
                    diag.error(DiagnosticCategory.VALIDATION, root.span(), def.id().asString(), "Duplicate augment id '" + def.id() + "'");
                    continue;
                }
                out.put(def.id(), def);
            }
        }
        return out;
    }

    private Map<WeaveKey, ConduitDefinition> loadConduits(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, ConduitDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "conduits/" + rel, diag);
            if (root.child("conduits") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (!(e.value() instanceof ConfigNode.MapNode cm)) continue;
                    ConduitDefinition def = WeaveNormalizer.normalizeConduit(e.key(), "conduits/" + rel, cm);
                    if (out.containsKey(def.id())) {
                        diag.error(DiagnosticCategory.VALIDATION, e.keySpan(), def.id().asString(), "Duplicate conduit id '" + def.id() + "'");
                        continue;
                    }
                    out.put(def.id(), def);
                }
            } else {
                ConduitDefinition def = WeaveNormalizer.normalizeConduit(base, "conduits/" + rel, root);
                if (out.containsKey(def.id())) {
                    diag.error(DiagnosticCategory.VALIDATION, root.span(), def.id().asString(), "Duplicate conduit id '" + def.id() + "'");
                    continue;
                }
                out.put(def.id(), def);
            }
        }
        return out;
    }

    private Map<WeaveKey, RuneRecipeSpec> loadRecipes(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, RuneRecipeSpec> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "recipes/" + rel, diag);
            if (root.child("recipes") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (!(e.value() instanceof ConfigNode.MapNode rm)) continue;
                    RuneRecipeSpec def = WeaveNormalizer.normalizeRecipe(e.key(), "recipes/" + rel, rm);
                    if (out.containsKey(def.id())) {
                        diag.error(DiagnosticCategory.VALIDATION, e.keySpan(), def.id().asString(), "Duplicate recipe id '" + def.id() + "'");
                        continue;
                    }
                    out.put(def.id(), def);
                }
            } else {
                RuneRecipeSpec def = WeaveNormalizer.normalizeRecipe(base, "recipes/" + rel, root);
                if (out.containsKey(def.id())) {
                    diag.error(DiagnosticCategory.VALIDATION, root.span(), def.id().asString(), "Duplicate recipe id '" + def.id() + "'");
                    continue;
                }
                out.put(def.id(), def);
            }
        }
        return out;
    }

    private List<XpSourceDefinition> loadXpSources(Path dir, ConfigDiagnostics diag) {
        List<XpSourceDefinition> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "sources/" + rel, diag);
            out.addAll(WeaveNormalizer.normalizeXpSources(base, root, diag));
        }
        return out;
    }

    private ConfigNode.MapNode parseYaml(Path file, String sourceName, ConfigDiagnostics diag) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return yaml.parse(sourceName, reader, diag);
        } catch (IOException ex) {
            diag.error(DiagnosticCategory.IO, SourceSpan.ofSource(sourceName), "", "Failed to read file: " + ex.getMessage());
            return ConfigNode.MapNode.EMPTY;
        }
    }

    private static List<Path> listYamlFiles(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".yml") || n.endsWith(".yaml");
                    })
                    .sorted(Comparator.comparing(p -> dir.relativize(p).toString().replace('\\', '/')))
                    .toList();
        } catch (IOException ex) {
            return List.of();
        }
    }

    private static String relativeSlash(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static void collectConditionTags(List<String> conds, Set<HierarchicalTag> out) {
        for (String raw : conds) {
            if (raw == null) continue;
            String s = raw.trim();
            while (s.startsWith("!")) s = s.substring(1).trim();
            String low = s.toLowerCase(Locale.ROOT);
            if ((low.startsWith("has-tag(") || low.startsWith("has_tag(")
                    || low.startsWith("target.has-tag(") || low.startsWith("target.has_tag(")) && s.endsWith(")")) {
                int l = s.indexOf('(');
                String body = s.substring(l + 1, s.length() - 1).trim();
                if (!body.isBlank()) out.add(HierarchicalTag.of(body));
            }
        }
    }

    private static void collectEffectTags(List<com.aether.weave.api.model.WeaveSpecs.EffectNode> nodes, Set<HierarchicalTag> out) {
        for (var n : nodes) {
            if ("tag".equals(n.type())) {
                Object raw = n.params().get("value");
                if (raw != null) {
                    String s = raw.toString().trim();
                    if (s.startsWith("+") || s.startsWith("-")) s = s.substring(1).trim();
                    int sp = s.indexOf(' ');
                    String tok = sp > 0 ? s.substring(0, sp) : s;
                    if (!tok.isBlank()) out.add(HierarchicalTag.of(tok));
                }
            } else if ("spread_tag".equals(n.type())) {
                Object raw = n.params().getOrDefault("tag", n.params().get("value"));
                if (raw != null && !raw.toString().isBlank()) out.add(HierarchicalTag.of(raw.toString().trim()));
            } else if ("absorb_with_resource".equals(n.type())) {
                Object raw = n.params().get("clear-tag");
                if (raw != null && !raw.toString().isBlank()) out.add(HierarchicalTag.of(raw.toString().trim()));
            }
            if (n.params().get("when") instanceof List<?> whenList) {
                collectConditionTags(whenList.stream().map(Object::toString).toList(), out);
            }
            if (n.targetOverride() != null) {
                Object ht = n.targetOverride().params().get("has-tag");
                if (ht != null && !ht.toString().isBlank()) out.add(HierarchicalTag.of(ht.toString().trim()));
                Object lt = n.targetOverride().params().get("lacks-tag");
                if (lt != null && !lt.toString().isBlank()) out.add(HierarchicalTag.of(lt.toString().trim()));
                collectEffectTags(n.targetOverride().after(), out);
            }
            collectEffectTags(n.children(), out);
            collectEffectTags(n.elseChildren(), out);
        }
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}

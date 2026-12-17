package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.config.node.SourceSpan;
import com.aether.config.yaml.YamlFormat;
import com.aether.math.bound.UnitParser;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.fold.FoldRule;
import com.aether.weave.api.fold.FoldTrigger;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.*;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static com.aether.weave.engine.compile.FoldYamlParser.*;

/**
 * End-to-end YAML compiler producing a validated immutable {@link WeaveRegistrySnapshot}.
 * Loads disciplines, stats, resources, XP sources, recipes, and all {@link FoldModule} carriers
 * ({@code skills/}, {@code augments/}, {@code conduits/}, {@code modules/}).
 */
public final class WeaveCompiler {

    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private final YamlFormat yaml = YamlFormat.create();
    private final PrimitiveMetadata.StrandRegistry strandRegistry;
    private final FoldRegistry foldRegistry;

    public WeaveCompiler(PrimitiveMetadata.StrandRegistry strandRegistry) {
        this(strandRegistry, BuiltinFoldRegistry.sharedDefaults());
    }

    public WeaveCompiler(PrimitiveMetadata.StrandRegistry strandRegistry, FoldRegistry foldRegistry) {
        this.strandRegistry = strandRegistry;
        this.foldRegistry = foldRegistry != null ? foldRegistry : BuiltinFoldRegistry.sharedDefaults();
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
        WeaveRegistrySnapshot.GlobalSettings settings = WeaveConfigLoader.loadSettings(configRoot);
        WeaveRegistrySnapshot.RuntimeRules runtimeRules = WeaveConfigLoader.loadRuntimeRules(configRoot);

        ConfigNode.MapNode statsRoot = Files.isRegularFile(dataDir.resolve("stats.yml"))
                ? parseYaml(dataDir.resolve("stats.yml"), "stats.yml", diag) : ConfigNode.MapNode.EMPTY;
        Map<String, StatDefinition> stats = DomainNormalizer.normalizeStats(statsRoot);
        Map<String, DamageTypeDefinition> damageTypes = DomainNormalizer.normalizeDamageTypes(statsRoot);
        Map<WeaveKey, LootPoolDefinition> lootPools = loadLootPools(dataDir.resolve("loot"), diag);
        Map<String, ResourceDefinition> resources = loadResources(dataDir.resolve("resources.yml"), diag);
        Map<String, EventMappingSpec> eventMappings = loadEventMappings(dataDir.resolve("event-mapping.yml"), diag);
        WeaveRegistrySnapshot.StrandLibrary strands = loadStrands(dataDir.resolve("strands"), diag);
        Map<WeaveKey, DisciplineDefinition> disciplines = loadDisciplines(dataDir.resolve("disciplines"), diag);
        Map<WeaveKey, RuneRecipeSpec> recipes = loadRecipes(dataDir.resolve("recipes"), diag);
        List<XpSourceDefinition> xpSources = loadXpSources(dataDir.resolve("sources"), diag);

        Map<WeaveKey, FoldModule> allModules = new LinkedHashMap<>();
        loadSkillModules(dataDir.resolve("skills"), allModules, diag);
        loadRuneModules(dataDir.resolve("augments"), allModules, diag);
        loadConduitModules(dataDir.resolve("conduits"), allModules, diag);
        loadCarrierModules(dataDir.resolve("modules"), allModules, diag);

        WeaveValidator.validate(disciplines, allModules, stats, resources, xpSources, eventMappings, strands, strandRegistry, settings, diag);
        if (diag.hasErrors()) {
            return new CompileResult(null, diag);
        }

        Set<String> allTriggers = new LinkedHashSet<>();
        allTriggers.add("always");
        allTriggers.add("tick");
        allTriggers.addAll(FoldTrigger.builtinReactiveIds());
        allTriggers.addAll(FoldTrigger.builtinInputIds());
        for (String lc : FoldTrigger.builtinLifecycleIds()) allTriggers.add("lifecycle:" + lc);
        allTriggers.addAll(eventMappings.keySet());
        allTriggers.addAll(strandRegistry.ids(PrimitiveMetadata.Category.TRIGGER));

        Set<String> activeTriggers = new LinkedHashSet<>();
        for (FoldModule mod : allModules.values()) {
            for (FoldRule r : mod.rules()) {
                FoldTrigger t = r.trigger();
                if (t instanceof FoldTrigger.Always || t instanceof FoldTrigger.Signal) continue;
                String key = t.triggerKey();
                allTriggers.add(key);
                activeTriggers.add(key);
                if (t instanceof FoldTrigger.ActiveInput ai && ai.isTwoStageReady()) {
                    allTriggers.add(ai.readyTargetEvent());
                    activeTriggers.add(ai.readyTargetEvent());
                } else if (t instanceof FoldTrigger.Charge ch) {
                    allTriggers.add(ch.inputId());
                    activeTriggers.add(ch.inputId());
                }
            }
        }
        for (XpSourceDefinition xs : xpSources) {
            allTriggers.add(xs.triggerEvent());
            activeTriggers.add(xs.triggerEvent());
        }

        SlotTables slots = SlotTables.build(stats.values(), resources.values(), allTriggers, List.of(), allModules.values(), foldRegistry);
        WeaveRegistrySnapshot snapshot = new WeaveRegistrySnapshot(
                GENERATION.incrementAndGet(),
                settings, runtimeRules, disciplines, allModules, recipes, stats, damageTypes, lootPools, resources,
                xpSources, eventMappings, strands, slots, activeTriggers
        );
        return new CompileResult(snapshot, diag);
    }

    private void loadSkillModules(Path dir, Map<WeaveKey, FoldModule> out, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            if (rel.startsWith("_templates/") || rel.contains("/_templates/")) continue;
            String folder = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : WeaveKey.DEFAULT_NAMESPACE;
            WeaveKey defaultDisc = WeaveKey.parse(folder, WeaveKey.DEFAULT_NAMESPACE);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "skills/" + rel, diag);
            if (root.child("skills") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode sm) {
                        FoldModule mod = FoldYamlParser.parseSkillModule(e.key(), defaultDisc, "skills/" + rel, sm, diag, foldRegistry);
                        putUniqueModule(out, mod, e.keySpan(), diag);
                    }
                }
            } else if (!root.isEmpty()) {
                FoldModule mod = FoldYamlParser.parseSkillModule(base, defaultDisc, "skills/" + rel, root, diag, foldRegistry);
                putUniqueModule(out, mod, root.span(), diag);
            }
        }
    }

    private void loadRuneModules(Path dir, Map<WeaveKey, FoldModule> out, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "augments/" + rel, diag);
            ConfigNode packNode = root.child("runes") != null ? root.child("runes") : root.child("augments");
            if (packNode instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode rm) {
                        putUniqueModule(out, FoldYamlParser.parseRuneModule(e.key(), "augments/" + rel, rm, diag, foldRegistry), e.keySpan(), diag);
                    }
                }
            } else if (!root.isEmpty()) {
                putUniqueModule(out, FoldYamlParser.parseRuneModule(base, "augments/" + rel, root, diag, foldRegistry), root.span(), diag);
            }
        }
    }

    private void loadConduitModules(Path dir, Map<WeaveKey, FoldModule> out, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "conduits/" + rel, diag);
            if (root.child("conduits") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode cm) {
                        putUniqueModule(out, FoldYamlParser.parseConduitModule(e.key(), "conduits/" + rel, cm, diag, foldRegistry), e.keySpan(), diag);
                    }
                }
            } else if (!root.isEmpty()) {
                putUniqueModule(out, FoldYamlParser.parseConduitModule(base, "conduits/" + rel, root, diag, foldRegistry), root.span(), diag);
            }
        }
    }

    private void loadCarrierModules(Path dir, Map<WeaveKey, FoldModule> out, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "modules/" + rel, diag);
            if (root.child("modules") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode mm) {
                        putUniqueModule(out, FoldYamlParser.parseCarrierModule(e.key(), "modules/" + rel, mm, diag, foldRegistry), e.keySpan(), diag);
                    }
                }
            } else if (!root.isEmpty()) {
                putUniqueModule(out, FoldYamlParser.parseCarrierModule(base, "modules/" + rel, root, diag, foldRegistry), root.span(), diag);
            }
        }
    }

    private void putUniqueModule(Map<WeaveKey, FoldModule> map, FoldModule mod, SourceSpan span, ConfigDiagnostics diag) {
        if (map.containsKey(mod.id())) {
            diag.error(DiagnosticCategory.VALIDATION, span, mod.id().asString(), "Duplicate module id '" + mod.id() + "'");
            return;
        }
        map.put(mod.id(), mod);
    }

    private Map<WeaveKey, LootPoolDefinition> loadLootPools(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, LootPoolDefinition> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            out.putAll(DomainNormalizer.normalizeLootPools(stripExt(f.getFileName().toString()), parseYaml(f, "loot/" + rel, diag)));
        }
        return out;
    }

    private Map<String, ResourceDefinition> loadResources(Path file, ConfigDiagnostics diag) {
        return Files.isRegularFile(file) ? DomainNormalizer.normalizeResources(parseYaml(file, "resources.yml", diag)) : Map.of();
    }

    private Map<String, EventMappingSpec> loadEventMappings(Path file, ConfigDiagnostics diag) {
        return Files.isRegularFile(file) ? DomainNormalizer.normalizeEventMappings(parseYaml(file, "event-mapping.yml", diag), diag) : Map.of();
    }

    private WeaveRegistrySnapshot.StrandLibrary loadStrands(Path dir, ConfigDiagnostics diag) {
        if (!Files.isDirectory(dir)) return WeaveRegistrySnapshot.StrandLibrary.EMPTY;
        List<ConfigNode.MapNode> docs = new ArrayList<>();
        for (Path f : listYamlFiles(dir)) docs.add(parseYaml(f, "strands/" + relativeSlash(dir, f), diag));
        return DomainNormalizer.normalizeStrands(docs);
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
                        putUniqueDiscipline(out, DomainNormalizer.normalizeDiscipline(e.key(), "disciplines/" + rel, dm), e.keySpan(), diag);
                    }
                }
            } else {
                putUniqueDiscipline(out, DomainNormalizer.normalizeDiscipline(base, "disciplines/" + rel, root), root.span(), diag);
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

    private Map<WeaveKey, RuneRecipeSpec> loadRecipes(Path dir, ConfigDiagnostics diag) {
        Map<WeaveKey, RuneRecipeSpec> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            String base = stripExt(f.getFileName().toString());
            ConfigNode.MapNode root = parseYaml(f, "recipes/" + rel, diag);
            if (root.child("recipes") instanceof ConfigNode.MapNode pack) {
                for (var e : pack.entries().values()) {
                    if (e.value() instanceof ConfigNode.MapNode rm) {
                        RuneRecipeSpec rec = DomainNormalizer.normalizeRecipe(e.key(), "recipes/" + rel, rm);
                        out.put(rec.id(), rec);
                    }
                }
            } else if (!root.isEmpty()) {
                RuneRecipeSpec rec = DomainNormalizer.normalizeRecipe(base, "recipes/" + rel, root);
                out.put(rec.id(), rec);
            }
        }
        return out;
    }

    private List<XpSourceDefinition> loadXpSources(Path dir, ConfigDiagnostics diag) {
        List<XpSourceDefinition> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        for (Path f : listYamlFiles(dir)) {
            String rel = relativeSlash(dir, f);
            out.addAll(DomainNormalizer.normalizeXpSources(stripExt(f.getFileName().toString()), parseYaml(f, "sources/" + rel, diag), diag));
        }
        return out;
    }

    private ConfigNode.MapNode parseYaml(Path file, String sourceName, ConfigDiagnostics diag) {
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return yaml.parse(sourceName, r, diag);
        } catch (Exception ex) {
            diag.error(DiagnosticCategory.SYNTAX, SourceSpan.ofSource(sourceName), sourceName, "Failed to parse YAML: " + ex.getMessage());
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
                    .sorted(Comparator.comparing(p -> relativeSlash(dir, p)))
                    .toList();
        } catch (IOException ex) {
            return List.of();
        }
    }

    private static String relativeSlash(Path base, Path file) {
        return base.relativize(file).toString().replace('\\', '/');
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}

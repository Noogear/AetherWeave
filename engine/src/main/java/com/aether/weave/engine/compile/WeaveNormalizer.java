package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.config.node.SourceSpan;
import com.aether.math.bound.UnitParser;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.*;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.runtime.tag.HierarchicalTag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Facade and shared {@link ConfigNode} conversion utilities delegating DSL v2 normalization to
 * {@link SkillNormalizer}, {@link DomainNormalizer}, {@link BehaviorNormalizer},
 * {@link TargetDeliveryNormalizer}, and {@link CueAndModifierNormalizer}.
 */
public final class WeaveNormalizer {

    private WeaveNormalizer() {}

    /** Deep-merges child onto parent; {@link ConfigNode.NullNode} tombstones remove inherited keys. */
    public static ConfigNode.MapNode deepMerge(ConfigNode.MapNode parent, ConfigNode.MapNode child) {
        Map<String, ConfigNode.MapEntry> merged = new LinkedHashMap<>(parent.entries());
        for (ConfigNode.MapEntry entry : child.entries().values()) {
            String key = entry.key();
            if ("extends".equals(key) || "abstract".equals(key)) continue;
            ConfigNode val = entry.value();
            if (val instanceof ConfigNode.NullNode) {
                merged.remove(key);
                continue;
            }
            ConfigNode.MapEntry existing = merged.get(key);
            if (existing != null
                    && existing.value() instanceof ConfigNode.MapNode pm
                    && val instanceof ConfigNode.MapNode cm) {
                merged.put(key, entry.withValue(deepMerge(pm, cm)));
            } else {
                merged.put(key, entry);
            }
        }
        return ConfigNode.MapNode.ofEntries(new ArrayList<>(merged.values()), child.span(), child.comments());
    }

    public static @Nullable SkillDefinition normalizeSkill(
            String defaultNamespace, String defaultKey, @Nullable String sourcePath,
            ConfigNode.MapNode root, ConfigDiagnostics diag) {
        return SkillNormalizer.normalizeSkill(defaultNamespace, defaultKey, sourcePath, root, diag);
    }

    public static DisciplineDefinition normalizeDiscipline(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeDiscipline(defaultKey, sourcePath, root);
    }

    public static AugmentDefinition normalizeAugment(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root, ConfigDiagnostics diag) {
        return DomainNormalizer.normalizeAugment(defaultKey, sourcePath, root, diag);
    }

    public static ConduitDefinition normalizeConduit(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeConduit(defaultKey, sourcePath, root);
    }

    public static RuneRecipeSpec normalizeRecipe(String defaultKey, @Nullable String sourcePath, ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeRecipe(defaultKey, sourcePath, root);
    }

    public static Map<WeaveKey, LootPoolDefinition> normalizeLootPools(String defaultNs, ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeLootPools(defaultNs, root);
    }

    public static Map<String, DamageTypeDefinition> normalizeDamageTypes(ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeDamageTypes(root);
    }

    public static List<XpSourceDefinition> normalizeXpSources(String fileDefaultDisc, ConfigNode.MapNode root, ConfigDiagnostics diag) {
        return DomainNormalizer.normalizeXpSources(fileDefaultDisc, root, diag);
    }

    public static Map<String, StatDefinition> normalizeStats(ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeStats(root);
    }

    public static Map<String, ResourceDefinition> normalizeResources(ConfigNode.MapNode root) {
        return DomainNormalizer.normalizeResources(root);
    }

    public static Map<String, EventMappingSpec> normalizeEventMappings(ConfigNode.MapNode root, ConfigDiagnostics diag) {
        return DomainNormalizer.normalizeEventMappings(root, diag);
    }

    public static WeaveRegistrySnapshot.StrandLibrary normalizeStrands(List<ConfigNode.MapNode> docs, ConfigDiagnostics diag) {
        return DomainNormalizer.normalizeStrands(docs, diag);
    }

    public static @Nullable TargeterSpec parseTargeter(@Nullable ConfigNode node, ConfigDiagnostics diag) {
        return TargetDeliveryNormalizer.parseTargeter(node, diag);
    }

    /** Defers unit normalization when raw formula contains PlaceholderAPI tokens so {@link FormulaBinder} extracts them intact. */
    static @Nullable String normalizeExprPreservingPapi(@Nullable String raw, boolean timeToTicks) {
        if (raw == null) return null;
        if (PapiSlotBinder.hasFormulaTokens(raw)) return raw.trim();
        return FormulaBinder.normalizeWeaveFormula(raw, timeToTicks);
    }

    static Set<HierarchicalTag> parseTags(@Nullable ConfigNode node, ConfigDiagnostics diag, String path) {
        Set<HierarchicalTag> out = new LinkedHashSet<>();
        for (String raw : stringList(node)) {
            try {
                out.add(HierarchicalTag.of(raw));
            } catch (IllegalArgumentException ex) {
                diag.error(DiagnosticCategory.VALIDATION, node != null ? node.span() : SourceSpan.UNKNOWN, path, ex.getMessage());
            }
        }
        return out;
    }

    static List<WeaveKey> parseKeyList(@Nullable ConfigNode node, String defaultNs, ConfigDiagnostics diag, String path) {
        List<WeaveKey> out = new ArrayList<>();
        for (String raw : stringList(node)) {
            try {
                out.add(WeaveKey.parse(raw, defaultNs));
            } catch (IllegalArgumentException ex) {
                diag.error(DiagnosticCategory.VALIDATION, node != null ? node.span() : SourceSpan.UNKNOWN, path, ex.getMessage());
            }
        }
        return out;
    }

    static long safeParseTicks(@Nullable Object raw, long fallback, SourceSpan span, String path, ConfigDiagnostics diag) {
        if (raw == null) return fallback;
        try {
            return UnitParser.parseTicks(raw, fallback, false);
        } catch (IllegalArgumentException ex) {
            diag.error(DiagnosticCategory.TYPE, span, path, ex.getMessage());
            return fallback;
        }
    }

    static long safeParseMillis(@Nullable Object raw, long fallback, SourceSpan span, String path, ConfigDiagnostics diag) {
        if (raw == null) return fallback;
        try {
            return UnitParser.parseMillis(raw, fallback);
        } catch (IllegalArgumentException ex) {
            diag.error(DiagnosticCategory.TYPE, span, path, ex.getMessage());
            return fallback;
        }
    }

    static Map<String, Object> toRawMap(ConfigNode.MapNode map) {
        Map<String, Object> out = new LinkedHashMap<>(map.entries().size() * 2);
        for (var e : map.entries().values()) out.put(e.key(), e.value().rawValue());
        return out;
    }

    static List<String> stringList(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        if (node instanceof ConfigNode.ScalarNode s) return List.of(s.value().toString().trim());
        if (node instanceof ConfigNode.ListNode l) {
            List<String> out = new ArrayList<>(l.elements().size());
            for (ConfigNode el : l.elements()) {
                if (el instanceof ConfigNode.ScalarNode s) out.add(s.value().toString().trim());
            }
            return out;
        }
        return List.of();
    }

    static @Nullable String str(ConfigNode.MapNode map, String key, @Nullable String fallback) {
        String s = rawScalarStr(map.child(key));
        return s != null ? s : fallback;
    }

    static @Nullable String rawScalarStr(@Nullable ConfigNode node) {
        return node instanceof ConfigNode.ScalarNode s ? s.value().toString() : null;
    }

    static @Nullable Object rawScalar(@Nullable ConfigNode node) {
        return node instanceof ConfigNode.ScalarNode s ? s.value() : null;
    }

    static int intVal(ConfigNode.MapNode map, String key, int fallback) {
        Integer v = nullableInt(map.child(key));
        return v != null ? v : fallback;
    }

    static @Nullable Integer nullableInt(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.ScalarNode s)) return null;
        if (s.value() instanceof Number n) return n.intValue();
        try { return Integer.parseInt(s.value().toString().trim()); } catch (NumberFormatException ex) { return null; }
    }

    static double doubleVal(ConfigNode.MapNode map, String key, double fallback) {
        Double v = nullableDouble(map.child(key));
        return v != null ? v : fallback;
    }

    static @Nullable Double nullableDouble(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.ScalarNode s)) return null;
        if (s.value() instanceof Number n) return n.doubleValue();
        String raw = s.value().toString().trim();
        if (raw.endsWith("%")) {
            try { return Double.parseDouble(raw.substring(0, raw.length() - 1)) / 100.0; } catch (NumberFormatException ex) { return null; }
        }
        try { return Double.parseDouble(raw); } catch (NumberFormatException ex) { return null; }
    }

    static @Nullable Float nullableFloat(@Nullable ConfigNode node) {
        Double d = nullableDouble(node);
        return d != null ? d.floatValue() : null;
    }

    static boolean boolVal(ConfigNode.MapNode map, String key, boolean fallback) {
        ConfigNode n = map.child(key);
        if (!(n instanceof ConfigNode.ScalarNode s)) return fallback;
        if (s.value() instanceof Boolean b) return b;
        String raw = s.value().toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(raw) || "yes".equals(raw) || "on".equals(raw)) return true;
        if ("false".equals(raw) || "no".equals(raw) || "off".equals(raw)) return false;
        return fallback;
    }

    static SourceSpan spanOf(ConfigNode.MapNode map, String key) {
        ConfigNode.MapEntry e = map.entry(key);
        return e != null ? e.keySpan() : map.span();
    }
}

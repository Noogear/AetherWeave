package com.aether.weave.engine.compile.parser;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Shared pure {@link ConfigNode} scalar/collection/tag readers used across YAML parsers. */
public final class ConfigNodeReaders {

    private ConfigNodeReaders() {}

    public static List<String> parseWhenStrings(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        if (node instanceof ConfigNode.ScalarNode s && s.value() != null) {
            return List.of(s.value().toString().trim());
        }
        if (node instanceof ConfigNode.ListNode l) {
            return stringList(l);
        }
        if (node instanceof ConfigNode.MapNode m) {
            List<String> out = new ArrayList<>(m.entries().size());
            for (var e : m.entries().values()) {
                String v = rawScalarStr(e.value());
                if (v != null && !v.isBlank()) out.add(v);
            }
            return out;
        }
        return List.of();
    }

    public static Set<HierarchicalTag> parseTags(@Nullable ConfigNode node, ConfigDiagnostics diag, String path) {
        Set<HierarchicalTag> out = new LinkedHashSet<>();
        for (String raw : stringList(node)) {
            if (raw.isBlank()) continue;
            try {
                out.add(HierarchicalTag.of(raw));
            } catch (IllegalArgumentException ex) {
                diag.warn(DiagnosticCategory.SYNTAX, node != null ? node.span() : null, path, "Invalid tag '" + raw + "'");
            }
        }
        return out;
    }

    public static List<WeaveKey> parseKeyList(@Nullable ConfigNode node, String defaultNs) {
        List<WeaveKey> out = new ArrayList<>();
        for (String raw : stringList(node)) {
            WeaveKey k = WeaveKey.tryParse(raw, defaultNs);
            if (k != null) out.add(k);
        }
        return out;
    }

    public static String str(ConfigNode.MapNode map, String key, @Nullable String fallback) {
        String s = rawScalarStr(map.child(key));
        return (s != null && !s.isBlank()) ? s : fallback;
    }

    public static @Nullable String rawScalarStr(@Nullable ConfigNode node) {
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            return sc.value().toString().trim();
        }
        return null;
    }

    public static int intVal(ConfigNode.MapNode map, String key, int fallback) {
        Integer v = nullableInt(map.child(key));
        return v != null ? v : fallback;
    }

    public static @Nullable Integer nullableInt(@Nullable ConfigNode node) {
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            if (sc.value() instanceof Number n) return n.intValue();
            try { return (int) Math.round(Double.parseDouble(sc.value().toString().trim())); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    public static @Nullable Float nullableFloat(@Nullable ConfigNode node) {
        Double d = nullableDouble(node);
        return d != null ? d.floatValue() : null;
    }

    public static double doubleVal(ConfigNode.MapNode map, String key, double fallback) {
        Double d = nullableDouble(map.child(key));
        return d != null ? d : fallback;
    }

    public static @Nullable Double nullableDouble(@Nullable ConfigNode node) {
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            if (sc.value() instanceof Number n) return n.doubleValue();
            return tryParseDouble(sc.value().toString().trim());
        }
        return null;
    }

    public static boolean boolVal(ConfigNode.MapNode map, String key, boolean fallback) {
        ConfigNode n = map.child(key);
        if (n instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            if (sc.value() instanceof Boolean b) return b;
            String s = sc.value().toString().trim().toLowerCase(Locale.ROOT);
            if (s.equals("true") || s.equals("yes") || s.equals("on")) return true;
            if (s.equals("false") || s.equals("no") || s.equals("off")) return false;
        }
        return fallback;
    }

    public static List<String> stringList(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            return List.of(sc.value().toString().trim());
        }
        if (node instanceof ConfigNode.ListNode l) {
            List<String> out = new ArrayList<>(l.elements().size());
            for (ConfigNode elem : l.elements()) {
                String s = rawScalarStr(elem);
                if (s != null) out.add(s);
            }
            return out;
        }
        return List.of();
    }

    public static Map<String, Object> toRawMap(ConfigNode.MapNode map) {
        Map<String, Object> out = new LinkedHashMap<>(map.entries().size());
        for (var e : map.entries().values()) {
            out.put(e.key(), toRawValue(e.value()));
        }
        return out;
    }

    public static Object toRawValue(ConfigNode node) {
        return switch (node) {
            case ConfigNode.ScalarNode sc -> sc.value();
            case ConfigNode.ListNode l -> l.elements().stream().map(ConfigNodeReaders::toRawValue).toList();
            case ConfigNode.MapNode m -> toRawMap(m);
            default -> node.rawValue();
        };
    }

    public static Set<String> lowerSet(List<String> list) {
        if (list.isEmpty()) return Set.of();
        Set<String> out = new LinkedHashSet<>(list.size());
        for (String s : list) if (!s.isBlank()) out.add(s.trim().toLowerCase(Locale.ROOT));
        return out;
    }

    public static @Nullable Double tryParseDouble(@Nullable String s) {
        if (s == null || s.isBlank()) return null;
        try { return Double.parseDouble(s.trim()); }
        catch (NumberFormatException ignored) { return null; }
    }
}

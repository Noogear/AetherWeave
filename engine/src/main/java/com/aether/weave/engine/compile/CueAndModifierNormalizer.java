package com.aether.weave.engine.compile;

import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.text.CuePriority;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.ModifierSpec;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.weave.engine.compile.WeaveNormalizer.*;

/** Normalizes event {@code modifiers:} and semantic {@code vfx:}/{@code cues:} blocks. */
final class CueAndModifierNormalizer {

    private static final Pattern MODIFIER_OP = Pattern.compile("^([*+\\-=])\\s*(.+)$");

    private CueAndModifierNormalizer() {}

    static List<ModifierSpec> parseModifiers(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        List<ModifierSpec> out = new ArrayList<>();
        if (node instanceof ConfigNode.MapNode m) {
            parseModifierMap(m, out);
        } else if (node instanceof ConfigNode.ListNode list) {
            for (ConfigNode el : list.elements()) {
                if (el instanceof ConfigNode.MapNode em) {
                    parseModifierMap(em, out);
                }
            }
        }
        return out;
    }

    private static void parseModifierMap(ConfigNode.MapNode m, List<ModifierSpec> out) {
        for (var e : m.entries().values()) {
            if (e.value() instanceof ConfigNode.MapNode nm) {
                List<String> when = BehaviorNormalizer.parseWhen(nm.child("when"));
                for (var fe : nm.entries().values()) {
                    if ("when".equals(fe.key())) continue;
                    ModifierSpec ms = parseSingleModifier(e.key() + "." + fe.key(), fe.key(), fe.value(), when);
                    if (ms != null) out.add(ms);
                }
            } else {
                ModifierSpec ms = parseSingleModifier(e.key(), e.key(), e.value(), List.of());
                if (ms != null) out.add(ms);
            }
        }
    }

    private static @Nullable ModifierSpec parseSingleModifier(String id, String field, ConfigNode val, List<String> when) {
        String raw = rawScalarStr(val);
        if (raw == null) return null;
        String trimmed = raw.trim();
        if ("cancel".equalsIgnoreCase(field) || "prevent-death".equalsIgnoreCase(field)) {
            return new ModifierSpec(id, when, field, ModifierOp.SET, "true".equalsIgnoreCase(trimmed) ? "1" : "0");
        }
        Matcher op = MODIFIER_OP.matcher(trimmed);
        if (op.matches()) {
            return new ModifierSpec(id, when, field, ModifierOp.fromSymbol(op.group(1)), normalizeExprPreservingPapi(op.group(2), false));
        }
        return new ModifierSpec(id, when, field, ModifierOp.SET, normalizeExprPreservingPapi(trimmed, false));
    }

    static List<CueSpec> parseCues(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        List<CueSpec> out = new ArrayList<>();
        if (node instanceof ConfigNode.ListNode list) {
            for (ConfigNode el : list.elements()) parseCueElement(el, out);
        } else if (node instanceof ConfigNode.MapNode map) {
            parseCueElement(map, out);
        } else if (node instanceof ConfigNode.ScalarNode s) {
            out.add(new CueSpec(CueKind.REF, Map.of("ref", s.value().toString()), CuePriority.NORMAL));
        }
        return out;
    }

    private static void parseCueElement(ConfigNode el, List<CueSpec> out) {
        if (!(el instanceof ConfigNode.MapNode m) || m.isEmpty()) return;
        CuePriority priority = CuePriority.parse(str(m, "priority", null));
        if (m.child("ref") != null) {
            out.add(new CueSpec(CueKind.REF, Map.of("ref", str(m, "ref", "")), priority));
            return;
        }
        if (m.entries().size() == 1) {
            var e = m.entries().values().iterator().next();
            CueKind kind = CueKind.tryParse(UnitParser.normalizeVarName(e.key()));
            if (kind == null) return;
            if (kind == CueKind.SOUND && e.value() instanceof ConfigNode.ListNode chord) {
                for (ConfigNode tone : chord.elements()) {
                    if (tone instanceof ConfigNode.MapNode tm) {
                        CuePriority tonePrio = tm.child("priority") != null ? CuePriority.parse(str(tm, "priority", null)) : priority;
                        out.add(new CueSpec(CueKind.SOUND, toRawMap(tm), tonePrio));
                    } else if (tone instanceof ConfigNode.ScalarNode ts) {
                        out.add(new CueSpec(CueKind.SOUND, Map.of("value", ts.value().toString()), priority));
                    }
                }
                return;
            }
            if (e.value() instanceof ConfigNode.MapNode bm) {
                CuePriority bodyPrio = bm.child("priority") != null ? CuePriority.parse(str(bm, "priority", null)) : priority;
                out.add(new CueSpec(kind, toRawMap(bm), bodyPrio));
            } else {
                Object raw = e.value().rawValue();
                out.add(new CueSpec(kind, raw != null ? Map.of("value", raw) : Map.of(), priority));
            }
            return;
        }
        CueKind kind = CueKind.tryParse(UnitParser.normalizeVarName(str(m, "type", "particle")));
        if (kind != null) {
            out.add(new CueSpec(kind, toRawMap(m), priority));
        }
    }
}

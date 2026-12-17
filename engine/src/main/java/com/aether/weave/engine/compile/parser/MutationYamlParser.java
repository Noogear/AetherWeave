package com.aether.weave.engine.compile.parser;

import com.aether.config.node.ConfigNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.MutationNode.*;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/**
 * Open {@link FoldRegistry}-driven YAML parser for rule {@code do}, {@code modifiers}, {@code vfx},
 * and {@code module} blocks. Every executable action dispatches directly to {@link FoldRegistry#actions()}.
 */
public final class MutationYamlParser {

    private static final Map<String, ViewMutation.Field> VIEW_FIELDS = Map.of(
            "name", ViewMutation.Field.NAME,
            "icon", ViewMutation.Field.ICON,
            "glow", ViewMutation.Field.GLOW,
            "lore", ViewMutation.Field.SET_LORE,
            "set_lore", ViewMutation.Field.SET_LORE,
            "append_lore", ViewMutation.Field.APPEND_LORE,
            "add_lore", ViewMutation.Field.APPEND_LORE,
            "tag", ViewMutation.Field.ADD_TAG,
            "add_tag", ViewMutation.Field.ADD_TAG,
            "actionbar_hint", ViewMutation.Field.ACTIONBAR_HINT
    );

    private static final Map<String, AuraMutation.Kind> AURA_KINDS = Map.of(
            "attribute", AuraMutation.Kind.ATTRIBUTE,
            "attr", AuraMutation.Kind.ATTRIBUTE,
            "potion", AuraMutation.Kind.POTION,
            "tag", AuraMutation.Kind.TAG,
            "stat", AuraMutation.Kind.STAT
    );

    private static final Map<String, VarMutation.Op> VAR_OPS = Map.of(
            "set", VarMutation.Op.SET,
            "add", VarMutation.Op.ADD,
            "sub", VarMutation.Op.SUB,
            "mul", VarMutation.Op.MUL,
            "div", VarMutation.Op.DIV,
            "min", VarMutation.Op.MIN,
            "max", VarMutation.Op.MAX
    );

    private static final Map<String, PatchMutation.Kind> SCALAR_PATCHES = Map.ofEntries(
            Map.entry("damage_mult", PatchMutation.Kind.DAMAGE_MULT),
            Map.entry("damage_multiplier", PatchMutation.Kind.DAMAGE_MULT),
            Map.entry("cooldown_mult", PatchMutation.Kind.COOLDOWN_MULT),
            Map.entry("cooldown_multiplier", PatchMutation.Kind.COOLDOWN_MULT),
            Map.entry("cost_mult", PatchMutation.Kind.COST_MULT),
            Map.entry("cost_multiplier", PatchMutation.Kind.COST_MULT),
            Map.entry("radius_mult", PatchMutation.Kind.RADIUS_MULT),
            Map.entry("radius_multiplier", PatchMutation.Kind.RADIUS_MULT),
            Map.entry("duration_mult", PatchMutation.Kind.DURATION_MULT),
            Map.entry("duration_multiplier", PatchMutation.Kind.DURATION_MULT),
            Map.entry("charge_bonus", PatchMutation.Kind.CHARGE_BONUS),
            Map.entry("split_projectile", PatchMutation.Kind.SPLIT_PROJECTILE),
            Map.entry("split", PatchMutation.Kind.SPLIT_PROJECTILE),
            Map.entry("pierce", PatchMutation.Kind.PIERCE),
            Map.entry("chain_entities", PatchMutation.Kind.CHAIN_ENTITIES),
            Map.entry("chain", PatchMutation.Kind.CHAIN_ENTITIES)
    );

    private MutationYamlParser() {}

    public static List<MutationNode> parseAll(
            @Nullable ConfigNode doNode,
            @Nullable ConfigNode modNode,
            @Nullable ConfigNode vfxNode,
            @Nullable ConfigNode moduleNode,
            @Nullable ConfigNode configNode
    ) {
        return parseAll(doNode, modNode, vfxNode, moduleNode, configNode, BuiltinFoldRegistry.sharedDefaults());
    }

    public static List<MutationNode> parseAll(
            @Nullable ConfigNode doNode,
            @Nullable ConfigNode modNode,
            @Nullable ConfigNode vfxNode,
            @Nullable ConfigNode moduleNode,
            @Nullable ConfigNode configNode,
            FoldRegistry registry
    ) {
        List<MutationNode> out = new ArrayList<>();
        Function<@Nullable ConfigNode, TargetExpr> targetParser = n -> TargetExprParser.parse(n, registry);

        if (modNode instanceof ConfigNode.MapNode mm) {
            for (var e : mm.entries().values()) {
                String field = e.key().trim().toLowerCase(Locale.ROOT).replace('-', '_');
                String raw = rawScalarStr(e.value());
                if (raw == null) continue;
                ModifierOp op = ModifierOp.SET;
                String expr = raw.trim();
                if (expr.startsWith("* ")) { op = ModifierOp.MUL; expr = expr.substring(2).trim(); }
                else if (expr.startsWith("+ ")) { op = ModifierOp.ADD; expr = expr.substring(2).trim(); }
                else if (expr.startsWith("- ")) { op = ModifierOp.SUB; expr = expr.substring(2).trim(); }
                out.add(new EventModifier(field, op, expr));
            }
        }
        if (moduleNode != null) {
            String modStr = rawScalarStr(moduleNode);
            if (modStr != null && !modStr.isBlank()) {
                Map<String, Object> cfg = configNode instanceof ConfigNode.MapNode cm ? toRawMap(cm) : Map.of();
                out.add(new AtomicModule(WeaveKey.parse(modStr, WeaveKey.DEFAULT_NAMESPACE), cfg));
            }
        }
        if (doNode instanceof ConfigNode.ListNode list) {
            for (ConfigNode elem : list.elements()) {
                if (elem instanceof ConfigNode.MapNode entry) {
                    for (var kv : entry.entries().values()) {
                        MutationNode m = parseSingle(kv.key(), kv.value(), registry, targetParser);
                        if (m != null) out.add(m);
                    }
                } else if (elem instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
                    MutationNode m = parseSingle(sc.value().toString(), ConfigNode.ScalarNode.of(true), registry, targetParser);
                    if (m != null) out.add(m);
                }
            }
        } else if (doNode instanceof ConfigNode.MapNode map) {
            for (var kv : map.entries().values()) {
                MutationNode m = parseSingle(kv.key(), kv.value(), registry, targetParser);
                if (m != null) out.add(m);
            }
        }
        List<CueSpec> cues = ModuleSubSpecParser.parseCues(vfxNode);
        if (!cues.isEmpty()) out.add(new PlayCue(null, cues));
        return out;
    }

    private static @Nullable MutationNode parseSingle(
            String rawKey,
            ConfigNode val,
            FoldRegistry registry,
            Function<@Nullable ConfigNode, TargetExpr> targetParser
    ) {
        String key = rawKey.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        ConfigNode.MapNode m = val instanceof ConfigNode.MapNode mn ? mn : null;
        String scalar = rawScalarStr(val);

        if (key.startsWith("view.")) return parseView(key.substring(5), scalar);
        if (key.startsWith("aura.")) return parseAura(key.substring(5), m, scalar);
        if (key.startsWith("var.")) return parseVar(key.substring(4), m);
        if (key.startsWith("patch.")) return parsePatch(key.substring(6), val, m, scalar);

        FoldActionType<?> actionType = registry.action(key);
        if (actionType != null) {
            return actionType.parse(key, val, m, scalar, targetParser);
        }

        TargetExpr target = m != null && m.child("target") != null ? targetParser.apply(m.child("target")) : null;
        Map<String, Object> params = m != null ? toRawMap(m) : (scalar != null ? Map.of("value", scalar) : Map.of());
        return new AtomicEffect(key, target, params, AlgebraicLaw.ORDERED_BARRIER);
    }

    private static @Nullable MutationNode parseView(String field, @Nullable String scalar) {
        ViewMutation.Field f = VIEW_FIELDS.get(field);
        if (f == null) return null;
        String fallback = f == ViewMutation.Field.ICON ? "BOOK" : (f == ViewMutation.Field.GLOW ? "true" : "");
        return new ViewMutation(f, scalar != null ? scalar : fallback);
    }

    private static @Nullable MutationNode parseAura(String sub, @Nullable ConfigNode.MapNode m, @Nullable String scalar) {
        AuraMutation.Kind ak = AURA_KINDS.getOrDefault(sub, AuraMutation.Kind.STAT);
        if (m != null) {
            return new AuraMutation(ak, str(m, "key", str(m, "id", "")),
                    ModifierOp.fromSymbol(str(m, "op", "add")), str(m, "amount", str(m, "value", "0")));
        }
        return scalar != null ? new AuraMutation(ak, scalar, ModifierOp.ADD, "1") : null;
    }

    private static @Nullable MutationNode parseVar(String opStr, @Nullable ConfigNode.MapNode m) {
        if (m == null) return null;
        VarMutation.Op vop = VAR_OPS.getOrDefault(opStr, VarMutation.Op.SET);
        return new VarMutation(str(m, "name", str(m, "key", "x")), vop, str(m, "expr", str(m, "value", "0")));
    }

    private static @Nullable MutationNode parsePatch(String sub, ConfigNode val, @Nullable ConfigNode.MapNode m, @Nullable String scalar) {
        PatchMutation.Kind scalarKind = SCALAR_PATCHES.get(sub);
        if (scalarKind != null) {
            Double d = nullableDouble(val);
            return new PatchMutation(scalarKind, d != null ? d : 1.0, null, Map.of());
        }
        if ("homing".equals(sub)) return new PatchMutation(PatchMutation.Kind.HOMING, 1.0, null, Map.of());
        if ("expand_aoe".equals(sub)) return new PatchMutation(PatchMutation.Kind.EXPAND_AOE, 1.0, null, Map.of());
        if ("convert_damage_type".equals(sub) || "convert_element".equals(sub)) {
            return m != null
                    ? new PatchMutation(PatchMutation.Kind.CONVERT_DAMAGE_TYPE,
                            doubleVal(m, "ratio", 1.0), str(m, "element", str(m, "type", "fire")), Map.of())
                    : new PatchMutation(PatchMutation.Kind.CONVERT_DAMAGE_TYPE, 1.0, scalar, Map.of());
        }
        if ("echo_recast".equals(sub) || "echo".equals(sub)) {
            return new PatchMutation(PatchMutation.Kind.ECHO_RECAST,
                    m != null ? doubleVal(m, "power", 0.45) : 0.45,
                    m != null ? str(m, "delay", "6t") : "6t",
                    m != null ? toRawMap(m) : Map.of());
        }
        return null;
    }
}

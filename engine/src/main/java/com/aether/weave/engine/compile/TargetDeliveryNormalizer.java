package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.DeliverySpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.weave.engine.compile.WeaveNormalizer.*;

/** Normalizes {@code delivery:}, {@code target:} shorthands, and recursive {@code do:}/{@code effects:} ASTs. */
final class TargetDeliveryNormalizer {

    private static final Pattern IN_RADIUS = Pattern.compile("^(enemies|allies|entities|ground)\\s+in\\s+(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern FUNC_TARGET = Pattern.compile("^([a-z0-9_-]+)\\(([^)]*)\\)$", Pattern.CASE_INSENSITIVE);

    private TargetDeliveryNormalizer() {}

    static DeliverySpec parseDelivery(@Nullable ConfigNode node) {
        if (node == null) return DeliverySpec.INSTANT;
        if (node instanceof ConfigNode.ScalarNode s) {
            return new DeliverySpec(s.value().toString(), Map.of());
        }
        if (node instanceof ConfigNode.MapNode m) {
            return new DeliverySpec(str(m, "type", "instant"), toRawMap(m));
        }
        return DeliverySpec.INSTANT;
    }

    static @Nullable TargeterSpec parseTargeter(@Nullable ConfigNode node, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (node instanceof ConfigNode.ScalarNode s) {
            return parseTargeterShorthand(s.value().toString().trim());
        }
        if (node instanceof ConfigNode.MapNode m) {
            String type = str(m, "type", "self");
            String excludePassive = rawScalarStr(m.child("exclude-passive"));
            List<EffectNode> after = parseEffects(m.child("after"), diag);
            Map<String, Object> params = toRawMap(m);
            params.remove("after");
            return new TargeterSpec(type, params, excludePassive, after);
        }
        return null;
    }

    private static TargeterSpec parseTargeterShorthand(String raw) {
        Matcher ir = IN_RADIUS.matcher(raw);
        if (ir.matches()) {
            String kind = ir.group(1).toLowerCase(Locale.ROOT);
            String radius = normalizeExprPreservingPapi(ir.group(2).trim(), false);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("radius", radius);
            if ("ground".equals(kind)) {
                return new TargeterSpec("ground_sphere", p, null, List.of());
            }
            p.put("team", switch (kind) {
                case "enemies" -> "enemy";
                case "allies" -> "ally";
                default -> "any";
            });
            return new TargeterSpec("sphere", p, null, List.of());
        }
        Matcher fm = FUNC_TARGET.matcher(raw);
        if (fm.matches()) {
            String fn = UnitParser.normalizeVarName(fm.group(1));
            String[] args = fm.group(2).isBlank() ? new String[0] : fm.group(2).split("\\s*,\\s*");
            Map<String, Object> p = new LinkedHashMap<>();
            if ("cone".equals(fn) && args.length >= 2) {
                p.put("radius", normalizeExprPreservingPapi(args[0], false));
                p.put("angle", normalizeExprPreservingPapi(args[1], false));
            } else if ("chain".equals(fn) && args.length >= 2) {
                p.put("max-jumps", normalizeExprPreservingPapi(args[0], false));
                p.put("jump-radius", normalizeExprPreservingPapi(args[1], false));
            } else if ("box".equals(fn) && args.length >= 3) {
                p.put("width", normalizeExprPreservingPapi(args[0], false));
                p.put("height", normalizeExprPreservingPapi(args[1], false));
                p.put("depth", normalizeExprPreservingPapi(args[2], false));
            } else if (args.length >= 1) {
                p.put("value", normalizeExprPreservingPapi(args[0], false));
            }
            return new TargeterSpec(fn, p, null, List.of());
        }
        return new TargeterSpec(UnitParser.normalizeVarName(raw), Map.of(), null, List.of());
    }

    static List<EffectNode> parseEffects(@Nullable ConfigNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        List<EffectNode> out = new ArrayList<>();
        if (node instanceof ConfigNode.ListNode list) {
            int i = 0;
            for (ConfigNode el : list.elements()) {
                EffectNode parsed = parseEffectEntry("e" + (i++), el, diag);
                if (parsed != null) out.add(parsed);
            }
        } else if (node instanceof ConfigNode.MapNode map) {
            for (var e : map.entries().values()) {
                EffectNode parsed = parseEffectEntry(e.key(), e.value(), diag);
                if (parsed != null) out.add(parsed);
            }
        } else if (node instanceof ConfigNode.ScalarNode s) {
            out.add(new EffectNode("e0", "action", Map.of("value", s.value().toString()), null, List.of(), List.of(), List.of()));
        }
        return out;
    }

    private static @Nullable EffectNode parseEffectEntry(String id, ConfigNode node, ConfigDiagnostics diag) {
        if (node instanceof ConfigNode.ScalarNode s) {
            return new EffectNode(id, UnitParser.normalizeVarName(s.value().toString()), Map.of(), null, List.of(), List.of(), List.of());
        }
        if (!(node instanceof ConfigNode.MapNode map) || map.isEmpty()) return null;

        ConfigNode toNode = map.child("to");
        if (toNode == null && map.child("target") != null && map.child("type") == null
                && (map.child("run") != null || map.child("do") != null)) {
            toNode = map.child("target");
        }
        if (toNode != null) {
            TargeterSpec base = parseTargeter(toNode, diag);
            Map<String, Object> mergedParams = new LinkedHashMap<>(base != null ? base.params() : Map.of());
            for (String extra : List.of("max", "sort", "where", "has-tag", "lacks-tag", "team", "entity-types")) {
                ConfigNode en = map.child(extra);
                if (en != null) mergedParams.put(extra, en.rawValue());
            }
            String excl = rawScalarStr(map.child("exclude-passive"));
            if (excl == null && base != null) excl = base.excludePassive();
            List<EffectNode> after = parseEffects(map.child("after"), diag);
            if (after.isEmpty() && base != null) after = base.after();
            TargeterSpec override = new TargeterSpec(base != null ? base.type() : "self", mergedParams, excl, after);
            List<EffectNode> run = parseEffects(map.child("run") != null ? map.child("run") : map.child("do"), diag);
            List<CueSpec> cues = CueAndModifierNormalizer.parseCues(map.child("vfx"));
            return new EffectNode(id, "target_group", Map.of(), override, run, List.of(), cues);
        }

        if (map.entries().size() == 1 && map.child("vfx") != null) {
            return new EffectNode(id, "vfx", Map.of(), null, List.of(), List.of(), CueAndModifierNormalizer.parseCues(map.child("vfx")));
        }

        if (map.entries().size() == 1) {
            var single = map.entries().values().iterator().next();
            String type = UnitParser.normalizeVarName(single.key());
            ConfigNode body = single.value();
            if ("any_of".equals(type) && body instanceof ConfigNode.ListNode choices) {
                return new EffectNode(id, type, Map.of(), null, parseEffects(choices, diag), List.of(), List.of());
            }
            if ("if".equals(type) && body instanceof ConfigNode.MapNode im) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("when", BehaviorNormalizer.parseWhen(im.child("when")));
                return new EffectNode(id, "if", p, null,
                        parseEffects(im.child("then") != null ? im.child("then") : im.child("do"), diag),
                        parseEffects(im.child("else"), diag),
                        List.of());
            }
            if ("state".equals(type) && body instanceof ConfigNode.MapNode sm) {
                Map<String, Object> p = toRawMap(sm);
                p.remove("on-trigger");
                p.remove("do");
                p.remove("run");
                ConfigNode trigNode = sm.child("on-trigger") != null ? sm.child("on-trigger")
                        : (sm.child("do") != null ? sm.child("do") : sm.child("run"));
                return new EffectNode(id, "state", p, null, parseEffects(trigNode, diag), List.of(), List.of());
            }
            if (("delay".equals(type) || "repeat".equals(type)) && body instanceof ConfigNode.MapNode dm) {
                Map<String, Object> p = toRawMap(dm);
                p.remove("do");
                p.remove("run");
                ConfigNode childNode = dm.child("do") != null ? dm.child("do") : dm.child("run");
                return new EffectNode(id, type, p, null, parseEffects(childNode, diag), List.of(), List.of());
            }
            if (body instanceof ConfigNode.MapNode bm) {
                return new EffectNode(id, type, toRawMap(bm), null, List.of(), List.of(), List.of());
            }
            Object raw = body.rawValue();
            return new EffectNode(id, type, raw != null ? Map.of("value", raw) : Map.of(), null, List.of(), List.of(), List.of());
        }

        String type = UnitParser.normalizeVarName(str(map, "type", "action"));
        Map<String, Object> params = toRawMap(map);
        params.remove("type");
        return new EffectNode(id, type, params, null, List.of(), List.of(), List.of());
    }
}

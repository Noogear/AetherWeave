package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.WeaveSpecs.*;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.aether.weave.engine.compile.WeaveNormalizer.*;

/** Normalizes {@code on-<trigger>[#label]:} behavior blocks, conditions, anti-abuse, cooldowns, and costs. */
final class BehaviorNormalizer {

    private static final Pattern READY_TRIGGER = Pattern.compile(
            "^on-ready\\(\\s*([a-z0-9_-]+)\\s*->\\s*([a-z0-9_-]+)(?:\\s*,\\s*([^)]+))?\\s*\\)(?:#([a-z0-9_-]+))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> LIFECYCLE_SET = Set.copyOf(TriggerSpec.builtinLifecycleIds());
    private static final Set<String> INPUT_SET = Set.copyOf(TriggerSpec.builtinInputIds());

    private BehaviorNormalizer() {}

    static @Nullable BehaviorSpec parseBehavior(String rawKey, ConfigNode.MapNode bm, int skillPriority, String defaultSourceTag, ConfigDiagnostics diag) {
        TriggerSpec trigger = parseTriggerKey(rawKey, bm, diag);
        if (trigger == null) return null;

        String id = rawKey.substring(3).toLowerCase(Locale.ROOT).replace('-', '_');
        int minLevel = Math.max(1, intVal(bm, "min-level", 1));
        int maxLevel = intVal(bm, "max-level", 0);
        int priority = intVal(bm, "priority", skillPriority);
        int maxChainDepth = Math.max(0, intVal(bm, "max-chain-depth", 0));
        String sourceTag = str(bm, "source-tag", defaultSourceTag);

        ModuleBinding module = null;
        String rawMod = str(bm, "module", null);
        if (rawMod != null && !rawMod.isBlank()) {
            Map<String, Object> cfg = bm.child("config") instanceof ConfigNode.MapNode cm ? toRawMap(cm) : Map.of();
            module = new ModuleBinding(WeaveKey.parse(rawMod, WeaveKey.DEFAULT_NAMESPACE), cfg);
        }

        List<String> when = parseWhen(bm.child("when"));
        AntiAbuseSpec abuse = parseAntiAbuse(bm.child("anti-abuse"), AntiAbuseSpec.NONE, diag);
        CountSpec count = parseCount(bm);
        CooldownSpec cooldown = parseCooldown(bm.child("cd") != null ? bm.child("cd") : bm.child("cooldown"));
        CostSpec cost = parseCost(bm.child("cost"));
        List<ModifierSpec> modifiers = CueAndModifierNormalizer.parseModifiers(bm.child("modifiers"));
        DeliverySpec delivery = TargetDeliveryNormalizer.parseDelivery(bm.child("delivery"));
        TargeterSpec targeter = TargetDeliveryNormalizer.parseTargeter(bm.child("target"), diag);
        List<EffectNode> effects = TargetDeliveryNormalizer.parseEffects(bm.child("do") != null ? bm.child("do") : bm.child("effects"), diag);
        List<CueSpec> cues = CueAndModifierNormalizer.parseCues(bm.child("vfx") != null ? bm.child("vfx") : bm.child("cues"));

        List<EffectNode> onStart = extractLifecycleEffects(bm.child("on-start"), diag);
        List<EffectNode> onTick = extractLifecycleEffects(bm.child("on-tick"), diag);
        List<EffectNode> onStop = extractLifecycleEffects(bm.child("on-stop"), diag);
        List<EffectNode> onCancel = extractLifecycleEffects(bm.child("on-cancel"), diag);
        if (trigger instanceof TriggerSpec.Charge && effects.isEmpty() && bm.child("on-release") != null) {
            effects = extractLifecycleEffects(bm.child("on-release"), diag);
        }
        if (cost.isEmpty() && bm.child("on-tick") instanceof ConfigNode.MapNode tm && tm.child("cost") != null) {
            cost = parseCost(tm.child("cost"));
        }

        return new BehaviorSpec(
                id, minLevel, maxLevel, priority, maxChainDepth, sourceTag,
                boolVal(bm, "allow-self-reentry", false), module, trigger,
                when, abuse, count, cooldown, cost, modifiers, delivery, targeter,
                effects, cues, onStart, onTick, onStop, onCancel
        );
    }

    private static List<EffectNode> extractLifecycleEffects(@Nullable ConfigNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (node instanceof ConfigNode.MapNode m) {
            ConfigNode d = m.child("do") != null ? m.child("do") : m.child("effects");
            return TargetDeliveryNormalizer.parseEffects(d, diag);
        }
        return TargetDeliveryNormalizer.parseEffects(node, diag);
    }

    private static @Nullable TriggerSpec parseTriggerKey(String rawKey, ConfigNode.MapNode bm, ConfigDiagnostics diag) {
        Matcher ready = READY_TRIGGER.matcher(rawKey);
        if (ready.matches()) {
            String input = UnitParser.normalizeVarName(ready.group(1));
            String target = UnitParser.normalizeVarName(ready.group(2));
            long window = ready.group(3) != null ? safeParseTicks(ready.group(3), 80L, bm.span(), rawKey, diag) : 80L;
            return new TriggerSpec.ActiveInput(input, target, window, ready.group(4));
        }

        String rest = rawKey.substring(3);
        String label = null;
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            label = rest.substring(hash + 1).trim();
            rest = rest.substring(0, hash);
        }
        String norm = UnitParser.normalizeVarName(rest);
        if (norm.isEmpty()) {
            diag.error(DiagnosticCategory.SYNTAX, bm.span(), rawKey, "Empty trigger key '" + rawKey + "'");
            return null;
        }
        if ("passive".equals(norm)) return new TriggerSpec.PassiveState(label);
        if ("toggle".equals(norm)) {
            String gesture = UnitParser.normalizeVarName(str(bm, "gesture", "shift_swap_hand"));
            long interval = safeParseTicks(rawScalar(bm.child("interval")), 20L, bm.span(), rawKey + ".interval", diag);
            Map<String, String> reserve = new LinkedHashMap<>();
            if (bm.child("reserve") instanceof ConfigNode.MapNode rm) {
                for (var e : rm.entries().values()) {
                    String s = rawScalarStr(e.value());
                    if (s != null) reserve.put(UnitParser.normalizeVarName(e.key()), normalizeExprPreservingPapi(s, false));
                }
            }
            return new TriggerSpec.Toggle(gesture, Math.max(1L, interval), reserve, label);
        }
        if ("charge".equals(norm)) {
            String input = UnitParser.normalizeVarName(str(bm, "input", str(bm, "gesture", "right_click")));
            long maxTicks = safeParseTicks(rawScalar(bm.child("max-duration")), 60L, bm.span(), rawKey + ".max-duration", diag);
            long tickInterval = safeParseTicks(rawScalar(bm.child("interval")), 2L, bm.span(), rawKey + ".interval", diag);
            return new TriggerSpec.Charge(input, Math.max(1L, maxTicks), Math.max(1L, tickInterval), label);
        }
        if ("tick".equals(norm) || "periodic".equals(norm)) {
            long interval = safeParseTicks(rawScalar(bm.child("interval")), 20L, bm.span(), rawKey + ".interval", diag);
            return new TriggerSpec.Periodic(Math.max(1L, interval), label);
        }
        if (LIFECYCLE_SET.contains(norm)) return new TriggerSpec.Lifecycle(norm, label);
        if (INPUT_SET.contains(norm)) return new TriggerSpec.ActiveInput(norm, null, 0L, label);
        return new TriggerSpec.Reactive(norm, label);
    }

    static List<String> parseWhen(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        if (node instanceof ConfigNode.ScalarNode s) return List.of(s.value().toString().trim());
        if (node instanceof ConfigNode.ListNode l) return stringList(l);
        if (node instanceof ConfigNode.MapNode m) {
            List<String> out = new ArrayList<>();
            for (var e : m.entries().values()) {
                String v = rawScalarStr(e.value());
                if (v != null && !v.isBlank()) out.add(v.trim());
            }
            return out;
        }
        return List.of();
    }

    static AntiAbuseSpec parseAntiAbuse(@Nullable ConfigNode node, AntiAbuseSpec fallback, ConfigDiagnostics diag) {
        if (!(node instanceof ConfigNode.MapNode m)) return fallback;
        boolean ignorePlaced = boolVal(m, "ignore-placed", fallback.ignorePlaced());
        boolean ignoreInternal = boolVal(m, "ignore-internal-breaks", fallback.ignoreInternalBreaks());
        boolean ignoreSpawner = boolVal(m, "ignore-spawner", fallback.ignoreSpawner());
        ConfigNode targetCdNode = m.child("target-cd") != null ? m.child("target-cd") : m.child("target-cooldown");
        long targetCd = targetCdNode != null
                ? safeParseMillis(rawScalar(targetCdNode), fallback.targetCooldownMs(), m.span(), "anti-abuse.target-cd", diag)
                : fallback.targetCooldownMs();
        double maxXp = doubleVal(m, "max-xp-per-minute", fallback.maxXpPerMinute());
        PressureSpec pressure = fallback.pressure();
        if (m.child("pressure") instanceof ConfigNode.MapNode pm) {
            double threshold = doubleVal(pm, "threshold", 100.0);
            long resetMs = safeParseMillis(rawScalar(pm.child("reset-after")), 120_000L, pm.span(), "anti-abuse.pressure.reset-after", diag);
            double mult = doubleVal(pm, "multiplier", 0.25);
            pressure = new PressureSpec(threshold, resetMs, mult);
        }
        return new AntiAbuseSpec(ignorePlaced, ignoreInternal, ignoreSpawner, targetCd, maxXp, pressure);
    }

    static @Nullable CountSpec parseCount(ConfigNode.MapNode map) {
        if (map.child("count-every") == null && map.child("count") == null) return null;
        Double staticEvery = nullableDouble(map.child("count-every"));
        String everyFormula = staticEvery == null
                ? normalizeExprPreservingPapi(rawScalarStr(map.child("count-every")), false)
                : null;
        return new CountSpec(
                CountMode.parse(str(map, "count", "events")),
                staticEvery != null ? staticEvery : 1.0,
                everyFormula,
                boolVal(map, "carry-remainder", true)
        );
    }

    private static CooldownSpec parseCooldown(@Nullable ConfigNode node) {
        if (node == null) return CooldownSpec.NONE;
        if (node instanceof ConfigNode.ScalarNode s) {
            return new CooldownSpec(normalizeExprPreservingPapi(s.value().toString().trim(), true), null, null, true);
        }
        if (node instanceof ConfigNode.MapNode m) {
            String time = rawScalarStr(m.child("time") != null ? m.child("time") : m.child("duration"));
            String charges = rawScalarStr(m.child("charges"));
            return new CooldownSpec(
                    time != null ? normalizeExprPreservingPapi(time, true) : null,
                    charges != null ? normalizeExprPreservingPapi(charges, false) : null,
                    str(m, "group", null),
                    boolVal(m, "respect-privilege", true)
            );
        }
        return CooldownSpec.NONE;
    }

    private static CostSpec parseCost(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return CostSpec.NONE;
        Map<String, String> resources = new LinkedHashMap<>();
        String hp = null, food = null, exp = null, money = null;
        List<String> items = new ArrayList<>();
        boolean refund = boolVal(m, "refund-on-miss", false);
        String onFail = str(m, "on-fail", null);
        for (var e : m.entries().values()) {
            String k = e.key().toLowerCase(Locale.ROOT);
            switch (k) {
                case "refund-on-miss", "on-fail" -> {}
                case "health", "hp" -> hp = normalizeExprPreservingPapi(rawScalarStr(e.value()), false);
                case "food", "hunger" -> food = normalizeExprPreservingPapi(rawScalarStr(e.value()), false);
                case "exp", "xp" -> exp = normalizeExprPreservingPapi(rawScalarStr(e.value()), false);
                case "money", "currency" -> money = normalizeExprPreservingPapi(rawScalarStr(e.value()), false);
                case "item", "items" -> items.addAll(stringList(e.value()));
                default -> {
                    String f = rawScalarStr(e.value());
                    if (f != null) resources.put(UnitParser.normalizeVarName(k), normalizeExprPreservingPapi(f, false));
                }
            }
        }
        return new CostSpec(resources, hp, food, exp, money, items, refund, onFail);
    }
}

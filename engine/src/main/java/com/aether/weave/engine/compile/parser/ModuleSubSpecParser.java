package com.aether.weave.engine.compile.parser;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.text.CuePriority;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AnchorDecl;
import com.aether.weave.api.fold.GateSpec;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.model.WeaveSpecs.*;
import org.jetbrains.annotations.Nullable;

import java.util.*;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/** Parses module sub-specs: states, anchors, gates, skill graph, unlock gates, milestones, and cues. */
public final class ModuleSubSpecParser {

    private ModuleSubSpecParser() {}

    public static List<StateDecl> parseStates(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<StateDecl> out = new ArrayList<>(m.entries().size());
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode sm)) continue;
            StateDecl.UiSpec ui = null;
            if (sm.child("ui") instanceof ConfigNode.MapNode um) {
                List<StateDecl.UiOption> opts = new ArrayList<>();
                if (um.child("options") instanceof ConfigNode.ListNode ol) {
                    int idx = 0;
                    for (ConfigNode on : ol.elements()) {
                        if (on instanceof ConfigNode.MapNode om) {
                            opts.add(new StateDecl.UiOption(intVal(om, "value", idx), str(om, "id", "opt_" + idx),
                                    str(om, "label", "opt_" + idx), intVal(om, "min-level", 1)));
                        }
                        idx++;
                    }
                }
                StateDecl.UiSpec.Kind kind = StateDecl.UiSpec.Kind.valueOf(
                        str(um, "kind", str(um, "type", "TOGGLE")).trim().toUpperCase(Locale.ROOT));
                ui = new StateDecl.UiSpec(kind, str(um, "label", e.key()), str(um, "description", null),
                        opts, doubleVal(um, "step", 1.0), str(um, "visible-when", null));
            }
            StateDecl.BlockTrackSpec bts = null;
            if (sm.child("block-track") instanceof ConfigNode.MapNode bm) {
                bts = new StateDecl.BlockTrackSpec(
                        stringList(bm.child("external-blocks")), stringList(bm.child("vanilla-blocks")),
                        boolVal(bm, "allow-manual-mark", false), boolVal(bm, "protect-piston", true),
                        boolVal(bm, "protect-explosion", true));
            }
            out.add(new StateDecl(
                    e.key(),
                    StateDecl.Scope.parse(str(sm, "scope", "PLAYER")),
                    StateDecl.ValueKind.parse(str(sm, "kind", str(sm, "type", "INT"))),
                    doubleVal(sm, "default", 0.0),
                    doubleVal(sm, "min", 0.0),
                    doubleVal(sm, "max", 100.0),
                    UnitParser.parseTicks(rawScalarStr(sm.child("decay")), 0L, false),
                    boolVal(sm, "persistent", false),
                    ui, bts));
        }
        return out;
    }

    public static List<AnchorDecl> parseAnchors(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<AnchorDecl> out = new ArrayList<>(m.entries().size());
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode am)) continue;
            Map<String, Object> visParams = am.child("visual-params") instanceof ConfigNode.MapNode vm ? toRawMap(vm) : Map.of();
            out.add(new AnchorDecl(
                    e.key(),
                    intVal(am, "max", 1),
                    str(am, "ttl", "6s"),
                    AnchorDecl.VisualKind.parse(str(am, "visual", "NONE")),
                    visParams));
        }
        return out;
    }

    public static GateSpec parseGate(ConfigNode.MapNode rm, ConfigDiagnostics diag) {
        CooldownSpec cd = parseCooldown(rm.child("cd") != null ? rm.child("cd") : rm.child("cooldown"));
        CostSpec cost = parseCost(rm.child("cost"));
        AntiAbuseSpec abuse = parseAntiAbuse(rm.child("anti-abuse"), AntiAbuseSpec.NONE, diag);
        CountSpec count = parseCount(rm);
        DeliverySpec delivery = parseDelivery(rm.child("delivery"));
        return new GateSpec(cd, cost, abuse, count, delivery);
    }

    private static CooldownSpec parseCooldown(@Nullable ConfigNode node) {
        if (node == null) return CooldownSpec.NONE;
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            return new CooldownSpec(sc.value().toString().trim(), null, null, true);
        }
        if (node instanceof ConfigNode.MapNode m) {
            return new CooldownSpec(
                    rawScalarStr(m.child("time") != null ? m.child("time") : m.child("duration")),
                    rawScalarStr(m.child("charges")),
                    str(m, "group", null),
                    boolVal(m, "respect-privilege", true));
        }
        return CooldownSpec.NONE;
    }

    private static CostSpec parseCost(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return CostSpec.NONE;
        Map<String, String> res = new LinkedHashMap<>();
        String hp = null, food = null, exp = null, money = null;
        for (var e : m.entries().values()) {
            String k = e.key().trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (k.equals("items") || k.equals("refund_on_miss") || k.equals("on_fail")) continue;
            String v = rawScalarStr(e.value());
            if (v == null) continue;
            switch (k) {
                case "health", "hp" -> hp = v;
                case "food" -> food = v;
                case "exp", "xp" -> exp = v;
                case "money" -> money = v;
                default -> res.put(k, v);
            }
        }
        return new CostSpec(res, hp, food, exp, money, stringList(m.child("items")),
                boolVal(m, "refund-on-miss", false), str(m, "on-fail", null));
    }

    public static AntiAbuseSpec parseAntiAbuse(@Nullable ConfigNode node, AntiAbuseSpec fallback, ConfigDiagnostics diag) {
        if (!(node instanceof ConfigNode.MapNode m)) return fallback;
        PressureSpec pressure = fallback.pressure();
        if (m.child("pressure") instanceof ConfigNode.MapNode pm) {
            pressure = new PressureSpec(
                    doubleVal(pm, "threshold", 10.0),
                    UnitParser.parseMillis(rawScalarStr(pm.child("reset-after")), 10_000L),
                    doubleVal(pm, "multiplier", 0.5));
        }
        return new AntiAbuseSpec(
                boolVal(m, "ignore-placed", fallback.ignorePlaced()),
                boolVal(m, "ignore-internal-breaks", fallback.ignoreInternalBreaks()),
                boolVal(m, "ignore-spawner", fallback.ignoreSpawner()),
                UnitParser.parseMillis(rawScalarStr(m.child("target-cooldown")), fallback.targetCooldownMs()),
                doubleVal(m, "max-xp-per-minute", fallback.maxXpPerMinute()),
                pressure);
    }

    public static @Nullable CountSpec parseCount(ConfigNode.MapNode rm) {
        ConfigNode ce = rm.child("count-every");
        if (ce == null) return null;
        if (ce instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            String raw = sc.value().toString().trim();
            Double d = tryParseDouble(raw);
            return d != null ? new CountSpec(CountMode.EVENTS, d, null, true) : new CountSpec(CountMode.EVENTS, 1.0, raw, true);
        }
        if (ce instanceof ConfigNode.MapNode cm) {
            String rawEvery = rawScalarStr(cm.child("every"));
            Double d = tryParseDouble(rawEvery);
            return new CountSpec(
                    CountMode.parse(str(cm, "mode", "events")),
                    d != null ? d : 1.0,
                    d == null ? rawEvery : null,
                    boolVal(cm, "carry-remainder", true));
        }
        return null;
    }

    private static DeliverySpec parseDelivery(@Nullable ConfigNode node) {
        if (node == null) return DeliverySpec.INSTANT;
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            return new DeliverySpec(sc.value().toString(), Map.of());
        }
        if (node instanceof ConfigNode.MapNode m) {
            return new DeliverySpec(str(m, "type", "instant"), toRawMap(m));
        }
        return DeliverySpec.INSTANT;
    }

    public static GraphNodeSpec parseGraph(ConfigNode.MapNode root, String defaultNs) {
        List<WeaveKey> parents = parseKeyList(root.child("parents"), defaultNs);
        List<WeaveKey> conflicts = parseKeyList(root.child("conflicts"), defaultNs);
        String conflictGroup = str(root, "conflict-group", null);
        int maxInGroup = Math.max(1, intVal(root, "max-in-group", 1));
        Float x = nullableFloat(root.child("x"));
        Float y = nullableFloat(root.child("y"));
        AdvancementMeta adv = AdvancementMeta.DEFAULT;
        if (root.child("advancement") instanceof ConfigNode.MapNode am) {
            adv = new AdvancementMeta(
                    AdvancementFrame.parse(str(am, "frame", null), AdvancementFrame.AUTO),
                    boolVal(am, "hidden", false),
                    boolVal(am, "toast", boolVal(am, "show-toast", true)),
                    str(am, "background", null),
                    str(am, "tab", null));
        }
        return new GraphNodeSpec(parents, conflicts, conflictGroup, maxInGroup, x, y, adv);
    }

    public static UnlockGateSpec parseUnlockGate(ConfigNode.MapNode root, String defaultNs) {
        Map<WeaveKey, Integer> reqDiscs = new LinkedHashMap<>();
        List<WeaveKey> reqSkills = new ArrayList<>();
        List<String> reqPerms = new ArrayList<>();
        List<String> reqAdvs = new ArrayList<>();
        if (root.child("require") instanceof ConfigNode.MapNode rm) {
            if (rm.child("disciplines") instanceof ConfigNode.MapNode dm) {
                for (var e : dm.entries().values()) {
                    Integer lv = nullableInt(e.value());
                    if (lv != null && lv > 0) reqDiscs.put(WeaveKey.parse(e.key(), WeaveKey.DEFAULT_NAMESPACE), lv);
                }
            }
            reqSkills.addAll(parseKeyList(rm.child("skills"), defaultNs));
            reqPerms.addAll(stringList(rm.child("permissions")));
            reqAdvs.addAll(stringList(rm.child("advancements")));
        }
        String ptCost = str(root, "point-cost", "1");
        String moneyCost = rawScalarStr(root.child("money-cost"));
        List<String> itemCosts = stringList(root.child("item-costs"));
        double refund = doubleVal(root, "refund-ratio", -1.0);
        return new UnlockGateSpec(reqDiscs, reqSkills, reqPerms, reqAdvs, ptCost, moneyCost, itemCosts, refund);
    }

    public static List<MilestoneSpec> parseMilestones(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode m)) return List.of();
        List<MilestoneSpec> out = new ArrayList<>(m.entries().size());
        for (var e : m.entries().values()) {
            if (!(e.value() instanceof ConfigNode.MapNode mm)) continue;
            MilestoneSpec.Kind kind = "EVENT".equalsIgnoreCase(str(mm, "type", "COUNTER"))
                    ? MilestoneSpec.Kind.EVENT : MilestoneSpec.Kind.COUNTER;
            out.add(new MilestoneSpec(
                    e.key(), kind, str(mm, "counter", e.key()), doubleVal(mm, "target", 1.0),
                    AdvancementFrame.parse(str(mm, "frame", null), AdvancementFrame.GOAL),
                    str(mm, "parent", null), doubleVal(mm, "reward-xp", 0.0),
                    stringList(mm.child("reward-actions")), str(mm, "title", null), str(mm, "description", null)));
        }
        return out;
    }

    public static List<CueSpec> parseCues(@Nullable ConfigNode node) {
        if (node == null) return List.of();
        List<CueSpec> out = new ArrayList<>();
        if (node instanceof ConfigNode.ListNode list) {
            for (ConfigNode elem : list.elements()) parseSingleCue(elem, out);
        } else {
            parseSingleCue(node, out);
        }
        return out;
    }

    private static void parseSingleCue(ConfigNode node, List<CueSpec> out) {
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            out.add(new CueSpec(CueKind.REF, Map.of("ref", sc.value().toString().trim()), CuePriority.NORMAL));
        } else if (node instanceof ConfigNode.MapNode m) {
            for (var e : m.entries().values()) {
                CueKind kind = CueKind.tryParse(e.key());
                if (kind == null) continue;
                Map<String, Object> params = e.value() instanceof ConfigNode.MapNode pm
                        ? toRawMap(pm)
                        : (rawScalarStr(e.value()) != null ? Map.of("value", rawScalarStr(e.value())) : Map.of());
                out.add(new CueSpec(kind, params, CuePriority.NORMAL));
            }
        }
    }
}

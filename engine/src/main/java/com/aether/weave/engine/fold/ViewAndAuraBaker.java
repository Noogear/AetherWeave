package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.engine.fold.FoldIr.*;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import com.aether.weave.engine.fold.FoldViewModels.*;
import com.aether.weave.engine.fold.pass.PredicateAlgebraPass;
import com.aether.weave.engine.fold.pass.PredicateLoweringPass;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pass 2 + ViewBaker: folds {@code on: always} rules into static/dynamic module views,
 * coalesced static stat/attribute deltas, and reactive event-driven aura entries.
 */
public final class ViewAndAuraBaker {

    private ViewAndAuraBaker() {}

    public static Map<WeaveKey, CompiledModuleView> bake(
            Map<WeaveKey, FoldModule> modules,
            List<RuleInstance> alwaysRules,
            ProfileFacts profile,
            BitmaskRegistry bitmasks,
            FoldCompileSupport support,
            List<StaticStatDelta> staticStatsOut,
            List<StaticAttributeDelta> staticAttrsOut,
            List<ReactiveAuraEntry> reactiveAurasOut,
            Telemetry stats
    ) {
        Map<WeaveKey, List<RuleInstance>> byMod = new LinkedHashMap<>();
        for (RuleInstance ri : alwaysRules) {
            byMod.computeIfAbsent(ri.moduleId(), _ -> new ArrayList<>()).add(ri);
        }

        Map<WeaveKey, CompiledModuleView> views = new LinkedHashMap<>(modules.size());
        int auraBit = 0;

        for (var e : modules.entrySet()) {
            WeaveKey modId = e.getKey();
            FoldModule mod = e.getValue();
            String name = mod.baseDisplay().name();
            String icon = mod.baseDisplay().icon();
            boolean glow = mod.baseDisplay().glow();
            List<String> lore = new ArrayList<>(mod.baseDisplay().effectiveLore(true));
            List<String> locked = new ArrayList<>();
            Set<String> tags = new LinkedHashSet<>();
            for (var ht : mod.baseTags()) tags.add(ht.value());
            List<DynamicViewPatch> dynamicPatches = new ArrayList<>();

            List<RuleInstance> modAlways = new ArrayList<>(byMod.getOrDefault(modId, List.of()));
            modAlways.sort(Comparator.comparingInt(r -> r.rule().priority()));
            Map<String, MathNode> alwaysVars = new LinkedHashMap<>();

            for (RuleInstance ri : modAlways) {
                List<List<PredicateNode>> branches = PredicateAlgebraPass.normalizeToDisjointConjunctions(ri.rule().predicates());
                boolean anyAlive = false;

                for (List<PredicateNode> conj : branches) {
                    boolean dead = false;
                    List<PredicateNode> dynPreds = new ArrayList<>();
                    for (PredicateNode p : conj) {
                        Boolean st = PredicateLoweringPass.evalStaticPredicate(p, ri, profile, support.foldRegistry());
                        if (st != null) {
                            stats.staticPredicatesFolded++;
                            if (!st) { dead = true; break; }
                        } else {
                            dynPreds.add(p);
                        }
                    }
                    if (dead) continue;
                    anyAlive = true;

                    if (dynPreds.isEmpty()) {
                        for (MutationNode m : ri.rule().mutations()) {
                            switch (m) {
                                case MutationNode.VarMutation vm -> alwaysVars.put(
                                        vm.varName(),
                                        FoldFormulaBinder.bindNumber(vm.expr(), 0.0, ri.t1Constants(), alwaysVars, support));
                                case MutationNode.ViewMutation vm -> {
                                    String val = interpolateViewText(vm.value(), ri.t1Constants(), alwaysVars);
                                    switch (vm.field()) {
                                        case NAME -> name = val;
                                        case ICON -> icon = val;
                                        case GLOW -> glow = Boolean.parseBoolean(val);
                                        case SET_LORE -> { lore.clear(); if (!val.isBlank()) lore.add(val); }
                                        case APPEND_LORE -> { if (!val.isBlank()) lore.add(val); }
                                        case ADD_TAG -> { if (!val.isBlank()) tags.add(val.toLowerCase(Locale.ROOT)); }
                                        case ACTIONBAR_HINT -> {}
                                    }
                                }
                                case MutationNode.AuraMutation am -> {
                                    MathNode amtNode = FoldFormulaBinder.bindNumber(am.amountExpr(), 0.0, ri.t1Constants(), alwaysVars, support);
                                    double amt = amtNode instanceof MathNode.LiteralNode(double v) ? v : 0.0;
                                    if (am.kind() == MutationNode.AuraMutation.Kind.STAT) {
                                        int stSlot = support.statSlot(am.key());
                                        if (stSlot >= 0) staticStatsOut.add(new StaticStatDelta(stSlot, am.op(), amt));
                                    } else if (am.kind() == MutationNode.AuraMutation.Kind.ATTRIBUTE) {
                                        staticAttrsOut.add(new StaticAttributeDelta(am.key(), am.op(), amt));
                                    } else if (am.kind() == MutationNode.AuraMutation.Kind.TAG) {
                                        tags.add(am.key());
                                    }
                                }
                                default -> {}
                            }
                        }
                    } else {
                        List<CompiledPred> loweredGuards = lowerSimpleGuards(dynPreds, ri, bitmasks, support);
                        if (loweredGuards == null) continue;
                        int dirtyMask = computeDirtyChannelMask(loweredGuards);
                        for (MutationNode m : ri.rule().mutations()) {
                            if (m instanceof MutationNode.ViewMutation vm) {
                                dynamicPatches.add(new DynamicViewPatch(
                                        loweredGuards, vm.field(), interpolateViewText(vm.value(), ri.t1Constants(), alwaysVars)));
                            } else if (m instanceof MutationNode.AuraMutation am) {
                                MathNode amtNode = FoldFormulaBinder.bindNumber(am.amountExpr(), 0.0, ri.t1Constants(), alwaysVars, support);
                                double amt = amtNode instanceof MathNode.LiteralNode(double v) ? v : 0.0;
                                int stSlot = am.kind() == MutationNode.AuraMutation.Kind.STAT ? support.statSlot(am.key()) : -1;
                                reactiveAurasOut.add(new ReactiveAuraEntry(
                                        auraBit++, dirtyMask, loweredGuards, am.kind(), stSlot, am.key(), am.op(), amt));
                            }
                        }
                    }
                }
                if (!anyAlive) {
                    stats.deadRulesPruned++;
                    if (ri.rule().lockedPreviewLore() != null) locked.add(ri.rule().lockedPreviewLore());
                }
            }

            List<String> bakedLore = new ArrayList<>(lore.size());
            Map<String, Double> baseT1 = buildT1Constants(mod, profile.skillLevels().getOrDefault(modId, 1), 1, profile);
            for (String line : lore) bakedLore.add(interpolateViewText(line, baseT1, alwaysVars));
            views.put(modId, new CompiledModuleView(
                    modId, interpolateViewText(name, baseT1, alwaysVars),
                    icon, glow, bakedLore, locked, List.copyOf(tags), dynamicPatches));
        }

        coalesceStaticStats(staticStatsOut);
        return Collections.unmodifiableMap(views);
    }

    public static List<CompiledPred> extractCommonTrackableGuards(DagNode dag) {
        List<CompiledPred> guards = new ArrayList<>();
        DagNode cur = dag;
        while (cur instanceof DagNode.Branch br && br.onFalse() instanceof DagNode.Noop) {
            if (isTrackableGuard(br.test())) {
                guards.add(br.test());
                cur = br.onTrue();
            } else {
                break;
            }
        }
        return guards;
    }

    public static int computeDirtyChannelMask(List<CompiledPred> guards) {
        int mask = 0;
        for (CompiledPred p : guards) {
            if (p instanceof CompiledPred.BitmaskCheck) mask |= ReactiveAuraEntry.CHANNEL_BITMASK;
            else if (p instanceof CompiledPred.MetricCmp) mask |= ReactiveAuraEntry.CHANNEL_HP;
            else if (p instanceof CompiledPred.StateCmp) mask |= ReactiveAuraEntry.CHANNEL_STATE;
            else if (p instanceof CompiledPred.AnchorCheck) mask |= ReactiveAuraEntry.CHANNEL_ANCHOR;
        }
        return mask;
    }

    public static Map<String, Double> buildT1Constants(FoldModule mod, int activeLevel, int discLevel, ProfileFacts profile) {
        Map<String, Double> map = new HashMap<>(8);
        map.put("level", (double) activeLevel);
        map.put("skill_level", (double) activeLevel);
        map.put("max_level", (double) mod.maxLevel());
        map.put("discipline_level", (double) discLevel);
        map.put("master_level", (double) profile.masterLevel());
        map.put("prestige", (double) profile.prestige());
        return map;
    }

    public static String interpolateViewText(String text, Map<String, Double> t1, Map<String, MathNode> vars) {
        if (text == null || text.indexOf('{') < 0) return text != null ? text : "";
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            int open = text.indexOf('{', i);
            if (open < 0) { out.append(text, i, text.length()); break; }
            int close = text.indexOf('}', open + 1);
            if (close < 0) { out.append(text, i, text.length()); break; }
            out.append(text, i, open);
            String key = text.substring(open + 1, close).trim().toLowerCase(Locale.ROOT).replace('-', '_');
            MathNode vn = vars.get(key);
            if (vn instanceof MathNode.LiteralNode(double v)) out.append(formatCompactNumber(v));
            else if (t1.containsKey(key)) out.append(formatCompactNumber(t1.get(key)));
            else out.append(text, open, close + 1);
            i = close + 1;
        }
        return out.toString();
    }

    private static void coalesceStaticStats(List<StaticStatDelta> list) {
        if (list.size() <= 1) return;
        Map<String, StaticStatDelta> merged = new LinkedHashMap<>();
        for (StaticStatDelta d : list) {
            String key = d.statSlot() + ":" + d.op().ordinal();
            StaticStatDelta prev = merged.get(key);
            if (prev == null) merged.put(key, d);
            else if (d.op() == ModifierOp.ADD || d.op() == ModifierOp.SUB)
                merged.put(key, new StaticStatDelta(d.statSlot(), d.op(), prev.amount() + d.amount()));
            else if (d.op() == ModifierOp.MUL)
                merged.put(key, new StaticStatDelta(d.statSlot(), d.op(), prev.amount() * d.amount()));
            else merged.put(key, d);
        }
        list.clear();
        list.addAll(merged.values());
    }

    private static @Nullable List<CompiledPred> lowerSimpleGuards(
            List<PredicateNode> preds, RuleInstance ri, BitmaskRegistry bitmasks, FoldCompileSupport support
    ) {
        Map<Integer, long[]> words = new LinkedHashMap<>();
        List<CompiledPred> out = new ArrayList<>();
        for (PredicateNode p : preds) {
            if (p instanceof PredicateNode.BitmaskFact bf) {
                int bit = bitmasks.bitIndexOf(bf);
                if (bit < 0) return null;
                words.computeIfAbsent(BitmaskRegistry.wordOf(bit), _ -> new long[2])[0] |= BitmaskRegistry.maskOf(bit);
            } else if (p instanceof PredicateNode.Not(PredicateNode.BitmaskFact bf)) {
                int bit = bitmasks.bitIndexOf(bf);
                if (bit >= 0) words.computeIfAbsent(BitmaskRegistry.wordOf(bit), _ -> new long[2])[1] |= BitmaskRegistry.maskOf(bit);
            } else if (p instanceof PredicateNode.MetricCompare mc) {
                FoldMetric metric = support.foldRegistry().metric(mc.metricKey());
                if (metric != null) {
                    MathNode rhs = FoldFormulaBinder.bindNumber(mc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support);
                    out.add(new CompiledPred.MetricCmp(metric, mc.op(), rhs));
                }
            } else if (p instanceof PredicateNode.StateCompare sc) {
                int slot = support.stateSlot(sc.scope(), sc.stateKey());
                if (slot >= 0) {
                    MathNode rhs = FoldFormulaBinder.bindNumber(sc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support);
                    out.add(new CompiledPred.StateCmp(sc.scope(), slot, support.isStateDouble(sc.scope(), sc.stateKey()), sc.op(), rhs));
                }
            } else if (p instanceof PredicateNode.AnchorExists ae) {
                int slot = support.anchorSlot(ae.anchorKey());
                if (slot >= 0) out.add(new CompiledPred.AnchorCheck(slot));
            }
        }
        for (var e : words.entrySet()) {
            long req = e.getValue()[0], forb = e.getValue()[1];
            if ((req & forb) != 0L) return null;
            out.add(0, new CompiledPred.BitmaskCheck(e.getKey(), req, forb));
        }
        return out;
    }

    private static boolean isTrackableGuard(CompiledPred p) {
        if (p instanceof CompiledPred.BitmaskCheck
                || p instanceof CompiledPred.AnchorCheck
                || p instanceof CompiledPred.StateCmp) {
            return true;
        }
        if (p instanceof CompiledPred.MetricCmp mc) {
            return mc.metric().eventTrackable();
        }
        return false;
    }

    private static String formatCompactNumber(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-6) return Long.toString(Math.round(v));
        return Double.toString(Math.round(v * 100.0) / 100.0);
    }
}

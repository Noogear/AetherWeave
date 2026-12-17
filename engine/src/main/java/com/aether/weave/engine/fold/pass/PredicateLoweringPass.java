package com.aether.weave.engine.fold.pass;

import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.PredicateNode;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldProfilePred;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.BitmaskRegistry;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldFormulaBinder;
import com.aether.weave.engine.fold.FoldIr.CompiledPred;
import com.aether.weave.engine.fold.FoldIr.RuleInstance;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pass 3 (T0/T1 staged partial evaluation via open {@link FoldProfilePred}) and
 * Pass 5 (T2 bitmask word packing &amp; dynamic predicate lowering via open {@link FoldMetric}/{@link FoldEntityCheck}).
 */
public final class PredicateLoweringPass {

    private PredicateLoweringPass() {}

    public static @Nullable Boolean evalStaticPredicate(PredicateNode pred, RuleInstance ri, ProfileFacts profile) {
        return evalStaticPredicate(pred, ri, profile, BuiltinFoldRegistry.sharedDefaults());
    }

    public static @Nullable Boolean evalStaticPredicate(
            PredicateNode pred, RuleInstance ri, ProfileFacts profile, FoldRegistry registry
    ) {
        return switch (pred) {
            case PredicateNode.ConstBool(boolean v) -> v;
            case PredicateNode.Not(PredicateNode inner) -> {
                Boolean sub = evalStaticPredicate(inner, ri, profile, registry);
                yield sub == null ? null : !sub;
            }
            case PredicateNode.ProfileCompare pc -> {
                FoldProfilePred def = registry.profileMetric(pc.metric());
                double lhs = def != null
                        ? def.evalMetric(new RuleProfileInput(ri, profile))
                        : ri.t1Constants().getOrDefault(pc.metric(), 0.0);
                yield pc.op().evaluate(lhs, pc.value());
            }
            case PredicateNode.ProfileFlag pf -> {
                FoldProfilePred def = registry.profileFlag(pf.kind());
                yield def != null && def.evalFlag(new RuleProfileInput(ri, profile), pf.arg());
            }
            case PredicateNode.BitmaskFact bf when "in_world".equals(bf.kind()) && profile.worldName() != null ->
                    profile.worldName().equalsIgnoreCase(bf.arg());
            default -> null;
        };
    }

    public static @Nullable List<CompiledPred> lowerPredicates(
            List<PredicateNode> preds,
            RuleInstance ri,
            BitmaskRegistry bitmasks,
            FoldCompileSupport support,
            int[] chanceSeq,
            Telemetry stats
    ) {
        Map<Integer, long[]> wordMasks = new LinkedHashMap<>();
        int t2Count = 0;
        List<CompiledPred> out = new ArrayList<>(preds.size());

        for (PredicateNode p : preds) {
            if (p instanceof PredicateNode.BitmaskFact bf) {
                int bit = bitmasks.bitIndexOf(bf);
                if (bit < 0) return null;
                int w = BitmaskRegistry.wordOf(bit);
                long m = BitmaskRegistry.maskOf(bit);
                long[] pair = wordMasks.computeIfAbsent(w, _ -> new long[2]);
                pair[0] |= m;
                t2Count++;
                for (int sibling : bitmasks.mutuallyExclusiveWith(bit)) {
                    int sw = BitmaskRegistry.wordOf(sibling);
                    long[] sp = wordMasks.get(sw);
                    if (sp != null && (sp[0] & BitmaskRegistry.maskOf(sibling)) != 0L) {
                        return null;
                    }
                }
                continue;
            }
            if (p instanceof PredicateNode.Not(PredicateNode.BitmaskFact bf)) {
                int bit = bitmasks.bitIndexOf(bf);
                if (bit < 0) continue;
                int w = BitmaskRegistry.wordOf(bit);
                long m = BitmaskRegistry.maskOf(bit);
                wordMasks.computeIfAbsent(w, _ -> new long[2])[1] |= m;
                t2Count++;
                continue;
            }

            CompiledPred lowered = lowerSingleDynamicPred(p, ri, support, chanceSeq);
            if (lowered == null) return null;
            out.add(lowered);
        }

        int packedChecks = 0;
        for (var e : wordMasks.entrySet()) {
            long req = e.getValue()[0];
            long forb = e.getValue()[1];
            if ((req & forb) != 0L) return null;
            if (req != 0L || forb != 0L) {
                out.add(0, new CompiledPred.BitmaskCheck(e.getKey(), req, forb));
                packedChecks++;
            }
        }
        if (t2Count > 0) {
            stats.bitmaskPredicatesCompressed += Math.max(0, t2Count - packedChecks) + (packedChecks > 0 ? t2Count : 0);
        }
        return out;
    }

    private static @Nullable CompiledPred lowerSingleDynamicPred(
            PredicateNode p,
            RuleInstance ri,
            FoldCompileSupport support,
            int[] chanceSeq
    ) {
        FoldRegistry registry = support.foldRegistry();
        return switch (p) {
            case PredicateNode.AnchorExists ae -> {
                int slot = support.anchorSlot(ae.anchorKey());
                yield slot >= 0 ? new CompiledPred.AnchorCheck(slot) : null;
            }
            case PredicateNode.StateCompare sc -> {
                int slot = support.stateSlot(sc.scope(), sc.stateKey());
                if (slot < 0) yield null;
                boolean isDbl = support.isStateDouble(sc.scope(), sc.stateKey());
                MathNode rhs = FoldFormulaBinder.bindNumber(sc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support);
                yield new CompiledPred.StateCmp(sc.scope(), slot, isDbl, sc.op(), rhs);
            }
            case PredicateNode.MetricCompare mc -> {
                MathNode rhs = FoldFormulaBinder.bindNumber(mc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support);
                if (mc.metricKey().startsWith("dist(") && mc.metricKey().endsWith(")")) {
                    String inner = mc.metricKey().substring(5, mc.metricKey().length() - 1);
                    int comma = inner.indexOf(',');
                    if (comma > 0) {
                        var oA = TargetExpr.Origin.parse(inner.substring(0, comma));
                        var oB = TargetExpr.Origin.parse(inner.substring(comma + 1));
                        yield new CompiledPred.DistCmp(
                                MutationLoweringPass.originKind(oA), MutationLoweringPass.originAnchorSlot(oA, support),
                                MutationLoweringPass.originKind(oB), MutationLoweringPass.originAnchorSlot(oB, support),
                                mc.op(), rhs);
                    }
                }
                FoldMetric metric = registry.metric(mc.metricKey());
                if (metric == null) yield null;
                yield new CompiledPred.MetricCmp(metric, mc.op(), rhs);
            }
            case PredicateNode.EntityCheck ec -> {
                FoldEntityCheck check = registry.entityCheck(ec.kind());
                if (check == null) {
                    Object compiled = support.compileCustomCondition(ec.kind(), ec.arg(), ri.t1Constants());
                    yield new CompiledPred.CustomPred(ec.canonicalKey(), compiled);
                }
                Object arg = check.argCompiler().compile(ec.arg(), support);
                yield new CompiledPred.EntityPred(check, arg, ec.canonicalKey());
            }
            case PredicateNode.Chance ch -> {
                MathNode prob = FoldFormulaBinder.bindNumber(ch.probExpr(), 1.0, ri.t1Constants(), Map.of(), support);
                if (prob instanceof MathNode.LiteralNode(double v)) {
                    if (v <= 0.0) yield null;
                    if (v >= 1.0) yield new CompiledPred.BitmaskCheck(0, 0L, 0L);
                }
                yield new CompiledPred.ChancePred(prob, chanceSeq[0]++);
            }
            case PredicateNode.PapiCheck pc -> {
                int slot = support.papiSlot(pc.placeholder());
                if (slot < 0) yield null;
                Double num = tryParseDouble(pc.expected());
                yield new CompiledPred.PapiCmp(slot, pc.op(), pc.expected(), num);
            }
            case PredicateNode.CustomCond cc -> {
                FoldEntityCheck check = registry.entityCheck(cc.conditionId());
                if (check != null) {
                    Object arg = check.argCompiler().compile(cc.argument(), support);
                    yield new CompiledPred.EntityPred(check, arg, cc.canonicalKey());
                }
                Object handle = support.compileCustomCondition(cc.conditionId(), cc.argument(), ri.t1Constants());
                yield new CompiledPred.CustomPred(cc.canonicalKey(), handle);
            }
            case PredicateNode.Not(PredicateNode inner) -> {
                Object handle = support.compileCustomCondition("not:" + inner.canonicalKey(), "", ri.t1Constants());
                yield new CompiledPred.CustomPred("!" + inner.canonicalKey(), handle);
            }
            default -> null;
        };
    }

    private record RuleProfileInput(RuleInstance ri, ProfileFacts profile) implements FoldProfilePred.ProfileInput {
        @Override public int activeLevel() { return ri.activeLevel(); }
        @Override public int maxLevel() { return ri.maxLevel(); }
        @Override public int disciplineLevel() { return ri.disciplineLevel(); }
        @Override public int masterLevel() { return ri.masterLevel(); }
        @Override public int prestige() { return ri.prestige(); }
        @Override public double t1Constant(String key) { return ri.t1Constants().getOrDefault(key, 0.0); }
        @Override public int skillLevel(WeaveKey key) { return profile.skillLevels().getOrDefault(key, 0); }
        @Override public boolean hasPermission(String permission) { return profile.permissions().contains(permission); }
        @Override public boolean hasActiveTag(String tagLower) { return profile.activeTags().contains(tagLower); }
        @Override public boolean hasUnlockedRune(WeaveKey key) { return profile.unlockedRunes().contains(key); }
        @Override public boolean prefFlag(String keyLower) { return Boolean.TRUE.equals(profile.prefFlags().get(keyLower)); }
    }

    private static @Nullable Double tryParseDouble(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Double.parseDouble(s.trim()); }
        catch (NumberFormatException ex) { return null; }
    }
}

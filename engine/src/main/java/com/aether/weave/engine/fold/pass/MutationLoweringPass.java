package com.aether.weave.engine.fold.pass;

import com.aether.math.MathFunction;
import com.aether.math.MathNode;
import com.aether.math.MathSimplifier;
import com.aether.math.Operator;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.*;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldFormulaBinder;
import com.aether.weave.engine.fold.FoldIr.*;
import com.aether.weave.engine.fold.FoldOptimizer.PreparedRule;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pass 4 (branch-local algebraic variable coalescing) + Pass 7a (generic open {@link FoldActionType}
 * lowering, first-class {@link FoldDeliveryType} wrapping, and spatial query CSE).
 */
public final class MutationLoweringPass {

    private MutationLoweringPass() {}

    public static DagNode emitLeafBasicBlock(
            List<PreparedRule> rules,
            FoldCompileSupport support,
            int[] gateSeq,
            Telemetry stats
    ) {
        FoldRegistry registry = support.foldRegistry();
        Map<String, MathNode> coalescedVars = new LinkedHashMap<>();
        for (PreparedRule r : rules) {
            for (MutationNode m : r.mutations()) {
                if (m instanceof MutationNode.VarMutation vm) {
                    MathNode rhs = FoldFormulaBinder.bindNumber(vm.expr(), 0.0, r.source().t1Constants(), coalescedVars, support);
                    MathNode prev = coalescedVars.getOrDefault(vm.varName(), new MathNode.LiteralNode(0.0));
                    MathNode next = switch (vm.op()) {
                        case SET -> rhs;
                        case ADD -> FoldFormulaBinder.combineAdd(prev, rhs);
                        case SUB -> MathSimplifier.canonicalize(new MathNode.BinaryNode(prev, rhs, Operator.SUBTRACT), true);
                        case MUL -> FoldFormulaBinder.combineMul(prev, rhs);
                        case DIV -> MathSimplifier.canonicalize(new MathNode.BinaryNode(prev, rhs, Operator.DIVIDE), true);
                        case MIN -> MathSimplifier.canonicalize(new MathNode.FunctionNode(MathFunction.MIN, List.of(prev, rhs)), true);
                        case MAX -> MathSimplifier.canonicalize(new MathNode.FunctionNode(MathFunction.MAX, List.of(prev, rhs)), true);
                    };
                    coalescedVars.put(vm.varName(), next);
                }
            }
        }

        List<LoweredOp> rawOps = new ArrayList<>();
        Map<String, Integer> activeQueries = new LinkedHashMap<>();
        int[] nextBufSlot = {0};

        for (PreparedRule r : rules) {
            boolean gated = r.gate().hasResourceOrCooldownGate();
            FoldDeliveryType delivery = resolveNonInstantDelivery(r.gate(), registry);
            boolean isolateScope = gated || delivery != null;
            List<LoweredOp> targetList = isolateScope ? new ArrayList<>() : rawOps;
            Map<String, Integer> queryScope = isolateScope ? new LinkedHashMap<>() : activeQueries;
            int[] localBufSeq = delivery != null ? new int[]{0} : nextBufSlot;

            boolean hasAnchorSpawn = false;
            for (MutationNode m : r.mutations()) {
                if (m instanceof MutationNode.AnchorOp an && an.action() == MutationNode.AnchorOp.Action.SPAWN) {
                    hasAnchorSpawn = true;
                }
                if (m instanceof FoldAction fa) {
                    lowerAction(fa, r.source(), coalescedVars, support, registry, queryScope, localBufSeq, targetList, stats);
                }
            }

            if (delivery != null && !targetList.isEmpty()) {
                List<LoweredOp> bodyOps = BlockFusionAndLicmPass.fuseAndOptimizeBlock(targetList, registry, stats);
                if (BlockFusionAndLicmPass.countDamageSitesInOps(bodyOps) > 1) {
                    bodyOps = BlockFusionAndLicmPass.markStagedAndAppendFlush(bodyOps);
                }
                if (!bodyOps.isEmpty()) {
                    Object compiledDelivery = delivery.compiler().compile(r.gate().delivery(), r.source().t1Constants(), support);
                    LoweredOp deliverOp = new LoweredOp.DeliverOp(delivery, compiledDelivery, hasAnchorSpawn, bodyOps);
                    if (gated) {
                        targetList = List.of(deliverOp);
                    } else {
                        rawOps.add(deliverOp);
                        activeQueries.clear();
                        continue;
                    }
                } else {
                    targetList = List.of();
                }
            }

            if (gated && !targetList.isEmpty()) {
                MathNode cdMs = FoldFormulaBinder.bindDurationMillis(
                        r.gate().cooldown().durationFormula(), 0.0, r.source().t1Constants(), coalescedVars, support);
                MathNode maxCharges = FoldFormulaBinder.bindNumber(
                        r.gate().cooldown().chargesFormula(), 1.0, r.source().t1Constants(), coalescedVars, support);
                Object gateHandle = support.compileGateHandle(r.source().moduleId(), r.source().rule().id(), r.gate(), r.source().t1Constants());
                List<LoweredOp> fusedGateBody = delivery != null
                        ? targetList
                        : BlockFusionAndLicmPass.fuseAndOptimizeBlock(targetList, registry, stats);
                if (!fusedGateBody.isEmpty()) {
                    rawOps.add(new LoweredOp.GuardGate(gateSeq[0]++, cdMs, maxCharges, gateHandle, fusedGateBody));
                }
                activeQueries.clear();
            }
        }

        List<LoweredOp> optimized = BlockFusionAndLicmPass.fuseAndOptimizeBlock(rawOps, registry, stats);
        return optimized.isEmpty() ? DagNode.Noop.INSTANCE : new DagNode.Block(optimized);
    }

    private static @Nullable FoldDeliveryType resolveNonInstantDelivery(GateSpec gate, FoldRegistry registry) {
        if (gate == null || gate.delivery() == null) return null;
        String type = gate.delivery().type();
        if (type == null || type.isBlank() || "instant".equalsIgnoreCase(type)) return null;
        FoldDeliveryType dt = registry.delivery(type);
        return (dt != null && !dt.isInstant()) ? dt : null;
    }

    public static void lowerAction(
            FoldAction action,
            RuleInstance ri,
            Map<String, MathNode> vars,
            FoldCompileSupport support,
            FoldRegistry registry,
            Map<String, Integer> activeQueries,
            int[] nextBufSlot,
            List<LoweredOp> out,
            Telemetry stats
    ) {
        FoldActionType<FoldAction> type = registry.action(action.actionTypeId());
        if (type == null) return;
        Map<String, Double> t1 = ri.t1Constants();

        FoldActionType.ActionLowerContext lowerCtx = new FoldActionType.ActionLowerContext() {
            @Override public WeaveKey moduleId() { return ri.moduleId(); }
            @Override public int moduleSlot() { return ri.moduleSlot(); }
            @Override public Map<String, Double> t1Constants() { return t1; }
            @Override public FoldCompileContext compileContext() { return support; }
            @Override public FoldRegistry registry() { return registry; }
            @Override public MathNode bindNumber(@Nullable String expr, double fallback) {
                return FoldFormulaBinder.bindNumber(expr, fallback, t1, vars, support);
            }
            @Override public MathNode bindDurationTicks(@Nullable String expr, double fallbackTicks) {
                return FoldFormulaBinder.bindDurationTicks(expr, fallbackTicks, t1, vars, support);
            }
            @Override public MathNode bindDurationMillis(@Nullable String expr, double fallbackMillis) {
                return FoldFormulaBinder.bindDurationMillis(expr, fallbackMillis, t1, vars, support);
            }
            @Override public int resolveTargetBuf(TargetExpr target) {
                return MutationLoweringPass.resolveTargetBuf(target, t1, vars, support, registry, activeQueries, nextBufSlot, out, stats);
            }
            @Override public void invalidateActiveQueries() { activeQueries.clear(); }
            @Override public void markDeadStoreEliminated() { stats.deadStoresEliminated++; }
            @Override public int originKind(TargetExpr.Origin origin) { return MutationLoweringPass.originKind(origin); }
            @Override public int originAnchorSlot(TargetExpr.Origin origin) { return MutationLoweringPass.originAnchorSlot(origin, support); }
        };

        FoldActionType.LoweredActionSpec spec = type.lower(action, lowerCtx);
        if (spec != null) {
            out.add(new LoweredOp.LoweredAction(spec));
            if (spec.barrier() || spec.movesPosition()) {
                activeQueries.clear();
            }
        }
    }

    public static int resolveTargetBuf(
            TargetExpr target,
            Map<String, Double> t1,
            Map<String, MathNode> vars,
            FoldCompileSupport support,
            FoldRegistry registry,
            Map<String, Integer> activeQueries,
            int[] nextBufSlot,
            List<LoweredOp> out,
            Telemetry stats
    ) {
        LoweredOp.QueryOp built = buildQueryOp(-1, target, t1, vars, support, registry);
        Integer existing = activeQueries.get(built.canonicalQueryKey());
        if (existing != null) {
            stats.spatialQueriesDeduplicated++;
            return existing;
        }
        int slot = nextBufSlot[0]++;
        LoweredOp.QueryOp bound = new LoweredOp.QueryOp(
                slot, built.kind(), built.canonicalQueryKey(),
                built.originAKind(), built.originASlot(), built.originBKind(), built.originBSlot(),
                built.paramA(), built.paramB(), built.teamOrdinal(), built.excludePassive(),
                built.maxOrBounces(), built.sortOrdinal(), built.customTargeter(),
                built.selectorPopulator(), built.condyPopulatorIdx());
        out.add(bound);
        activeQueries.put(built.canonicalQueryKey(), slot);
        return slot;
    }

    public static LoweredOp.QueryOp buildQueryOp(
            int bufSlot,
            TargetExpr target,
            Map<String, Double> t1,
            Map<String, MathNode> vars,
            FoldCompileSupport support,
            FoldRegistry registry
    ) {
        return switch (target) {
            case TargetExpr.Self _ -> new LoweredOp.QueryOp(
                    bufSlot, LoweredOp.QueryOp.QueryKind.SELF, "self", 0, -1, 0, -1, null, null, 0, false, null, 0, null);
            case TargetExpr.Victim _ -> new LoweredOp.QueryOp(
                    bufSlot, LoweredOp.QueryOp.QueryKind.VICTIM, "victim", 0, -1, 0, -1, null, null, 0, false, null, 0, null);
            case TargetExpr.EventBlock _ -> new LoweredOp.QueryOp(
                    bufSlot, LoweredOp.QueryOp.QueryKind.EVENT_BLOCK, "event_block", 0, -1, 0, -1, null, null, 0, false, null, 0, null);
            case TargetExpr.AnchorPoint ap -> {
                int slot = support.anchorSlot(ap.anchorKey());
                yield new LoweredOp.QueryOp(
                        bufSlot, LoweredOp.QueryOp.QueryKind.ANCHOR_POINT, "anchor:" + slot, 0, slot, 0, -1, null, null, 0, false, null, 0, null);
            }
            case TargetExpr.Sphere sp -> {
                int oK = originKind(sp.origin()), oS = originAnchorSlot(sp.origin(), support);
                MathNode r = FoldFormulaBinder.bindNumber(sp.radiusExpr(), 5.0, t1, vars, support);
                MathNode m = FoldFormulaBinder.bindNumber(sp.maxExpr(), 16.0, t1, vars, support);
                String key = "sphere|" + oK + ":" + oS + "|" + r + "|" + sp.team().ordinal() + "|" + sp.excludePassive() + "|" + m + "|" + sp.sort().ordinal();
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.SPHERE, key, oK, oS, 0, -1,
                        r, null, sp.team().ordinal(), sp.excludePassive(), m, sp.sort().ordinal(), null);
            }
            case TargetExpr.Line ln -> {
                int aK = originKind(ln.from()), aS = originAnchorSlot(ln.from(), support);
                int bK = ln.to() != null ? originKind(ln.to()) : -1;
                int bS = ln.to() != null ? originAnchorSlot(ln.to(), support) : -1;
                MathNode len = FoldFormulaBinder.bindNumber(ln.lengthExpr(), 12.0, t1, vars, support);
                MathNode wid = FoldFormulaBinder.bindNumber(ln.widthExpr(), 2.0, t1, vars, support);
                MathNode m = FoldFormulaBinder.bindNumber(ln.maxExpr(), 16.0, t1, vars, support);
                String key = "line|" + aK + ":" + aS + "|" + bK + ":" + bS + "|" + len + "|" + wid + "|" + ln.team().ordinal() + "|" + ln.excludePassive() + "|" + m;
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.LINE, key, aK, aS, bK, bS,
                        len, wid, ln.team().ordinal(), ln.excludePassive(), m, 0, null);
            }
            case TargetExpr.Cone cn -> {
                int oK = originKind(cn.origin()), oS = originAnchorSlot(cn.origin(), support);
                MathNode rng = FoldFormulaBinder.bindNumber(cn.rangeExpr(), 6.0, t1, vars, support);
                MathNode ang = FoldFormulaBinder.bindNumber(cn.angleExpr(), 60.0, t1, vars, support);
                MathNode m = FoldFormulaBinder.bindNumber(cn.maxExpr(), 16.0, t1, vars, support);
                String key = "cone|" + oK + ":" + oS + "|" + rng + "|" + ang + "|" + cn.team().ordinal() + "|" + cn.excludePassive() + "|" + m;
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.CONE, key, oK, oS, 0, -1,
                        rng, ang, cn.team().ordinal(), cn.excludePassive(), m, 0, null);
            }
            case TargetExpr.Chain ch -> {
                int oK = originKind(ch.start()), oS = originAnchorSlot(ch.start(), support);
                MathNode b = FoldFormulaBinder.bindNumber(ch.bouncesExpr(), 3.0, t1, vars, support);
                MathNode r = FoldFormulaBinder.bindNumber(ch.rangeExpr(), 6.0, t1, vars, support);
                String key = "chain|" + oK + ":" + oS + "|" + b + "|" + r + "|" + ch.team().ordinal() + "|" + ch.excludePassive();
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.CHAIN, key, oK, oS, 0, -1,
                        r, null, ch.team().ordinal(), ch.excludePassive(), b, 0, null);
            }
            case TargetExpr.Raycast rc -> {
                MathNode r = FoldFormulaBinder.bindNumber(rc.rangeExpr(), 16.0, t1, vars, support);
                String key = "ray|" + r + "|" + rc.stopOnBlock() + "|" + rc.team().ordinal() + "|" + rc.excludePassive();
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.RAYCAST, key, 0, -1, rc.stopOnBlock() ? 1 : 0, -1,
                        r, null, rc.team().ordinal(), rc.excludePassive(), null, 0, null);
            }
            case TargetExpr.Custom c -> {
                FoldTargetSelector sel = registry.targetSelector(c.type());
                if (sel != null && sel.isPopulatorBacked()) {
                    Object compiledSpec = sel.compiler() != null ? sel.compiler().compile(c, t1, support) : null;
                    yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.SELECTOR, c.queryKey(),
                            0, -1, 0, -1, null, null, 0, false, null, 0, compiledSpec, sel.populator(), -1);
                }
                Object handle = support.compileCustomTargeter(c, t1);
                yield new LoweredOp.QueryOp(bufSlot, LoweredOp.QueryOp.QueryKind.CUSTOM, c.queryKey(),
                        0, -1, 0, -1, null, null, 0, false, null, 0, handle);
            }
        };
    }

    public static int originKind(TargetExpr.Origin origin) {
        return switch (origin) {
            case TargetExpr.Origin.Self _ -> FoldRuntimeContext.ORIGIN_SELF;
            case TargetExpr.Origin.Victim _ -> FoldRuntimeContext.ORIGIN_VICTIM;
            case TargetExpr.Origin.EventLoc _ -> FoldRuntimeContext.ORIGIN_EVENT;
            case TargetExpr.Origin.NamedAnchor _ -> FoldRuntimeContext.ORIGIN_ANCHOR;
        };
    }

    public static int originAnchorSlot(TargetExpr.Origin origin, FoldCompileSupport support) {
        return origin instanceof TargetExpr.Origin.NamedAnchor(String key) ? support.anchorSlot(key) : -1;
    }
}

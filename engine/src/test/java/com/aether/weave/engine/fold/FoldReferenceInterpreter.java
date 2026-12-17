package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.*;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.engine.fold.FoldIr.LoweredOp;
import com.aether.weave.engine.fold.FoldIr.RuleInstance;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.pass.MutationLoweringPass;

import java.util.*;

/**
 * Unoptimized naive reference interpreter executing raw {@link FoldRule} cards directly through
 * the open {@link FoldRegistry} ({@link FoldActionType}, {@link FoldMetric}, {@link FoldEntityCheck},
 * {@link FoldEventModifier}, {@link FoldTargetSelector}, {@link FoldDeliveryType}) so every built-in
 * and custom extension matches the 10-pass Hidden Class compiler with 100% parity.
 */
public final class FoldReferenceInterpreter {

    private FoldReferenceInterpreter() {}

    /** Test fixture helper compiling standalone modules without a full {@code PlayerWeaveView}. */
    public static CompiledPlayerBrain compileStandalone(
            List<FoldModule> modules, ProfileFacts profile, AetherFoldCompiler.SlotLookup slots, FoldCompileSupport support
    ) {
        List<AetherFoldCompiler.ActiveModuleInput> inputs = new ArrayList<>(modules.size());
        int idx = 0;
        for (FoldModule m : modules) {
            inputs.add(new AetherFoldCompiler.ActiveModuleInput(
                    m, idx++, Math.max(1, profile.skillLevels().getOrDefault(m.id(), 1)), 1, false, List.of()));
        }
        return AetherFoldCompiler.compileBrain(1L, 1L, null, inputs, List.of(), profile, slots, support);
    }

    /** Test fixture factory for a bounded player integer state slot. */
    public static StateDecl playerInt(String key, int defaultValue, int min, int max, boolean persistent) {
        return new StateDecl(key, StateDecl.Scope.PLAYER, StateDecl.ValueKind.INT, defaultValue, min, max, 0L, persistent, null, null);
    }

    public static void executeRaw(
            List<RuleInstance> rawRules,
            ProfileFacts profile,
            BitmaskRegistry bitmasks,
            FoldCompileSupport support,
            FoldRuntimeContext ctx
    ) {
        FoldRegistry registry = support.foldRegistry();
        List<RuleInstance> ordered = new ArrayList<>(rawRules);
        ordered.sort(Comparator.comparingInt(r -> r.rule().priority()));
        Map<String, Double> liveVars = new LinkedHashMap<>();

        for (RuleInstance ri : ordered) {
            if (!evalAllPreds(ri.rule().predicates(), ri, profile, bitmasks, support, registry, ctx)) continue;

            if (ri.rule().gate().hasResourceOrCooldownGate()) {
                double cd = evalMath(FoldFormulaBinder.bindDurationMillis(
                        ri.rule().gate().cooldown().durationFormula(), 0.0, ri.t1Constants(), asLiteralMap(liveVars), support),
                        ctx, registry, -1, 0);
                int chg = (int) Math.round(evalMath(FoldFormulaBinder.bindNumber(
                        ri.rule().gate().cooldown().chargesFormula(), 1.0, ri.t1Constants(), asLiteralMap(liveVars), support),
                        ctx, registry, -1, 0));
                Object handle = support.compileGateHandle(ri.moduleId(), ri.rule().id(), ri.rule().gate(), ri.t1Constants());
                if (!ctx.tryGate(0, cd, chg, handle)) continue;
            }

            FoldDeliveryType delivery = resolveNonInstantDelivery(ri.rule().gate(), registry);
            if (delivery != null) {
                Object compiledDeliv = delivery.compiler().compile(ri.rule().gate().delivery(), ri.t1Constants(), support);
                boolean hasAnchor = ri.rule().mutations().stream()
                        .anyMatch(m -> m instanceof MutationNode.AnchorOp an && an.action() == MutationNode.AnchorOp.Action.SPAWN);
                CompiledTriggerHandler body = (subCtx, _, _) -> executeMutations(ri, liveVars, support, registry, subCtx);
                delivery.executor().deliver(ctx, compiledDeliv, hasAnchor, body,
                        CompiledTriggerHandler.EMPTY_DOUBLES, CompiledTriggerHandler.EMPTY_INTS);
            } else {
                executeMutations(ri, liveVars, support, registry, ctx);
            }
        }
    }

    private static void executeMutations(
            RuleInstance ri,
            Map<String, Double> liveVars,
            FoldCompileSupport support,
            FoldRegistry registry,
            FoldRuntimeContext ctx
    ) {
        int[] nextBuf = {0};
        Telemetry dummyStats = new Telemetry();
        for (MutationNode m : ri.rule().mutations()) {
            Map<String, MathNode> varMap = asLiteralMap(liveVars);
            if (m instanceof MutationNode.VarMutation vm) {
                double rhs = evalMath(FoldFormulaBinder.bindNumber(vm.expr(), 0.0, ri.t1Constants(), varMap, support),
                        ctx, registry, -1, 0);
                double prev = liveVars.getOrDefault(vm.varName(), 0.0);
                double next = switch (vm.op()) {
                    case SET -> rhs;
                    case ADD -> prev + rhs;
                    case SUB -> prev - rhs;
                    case MUL -> prev * rhs;
                    case DIV -> Math.abs(rhs) < 1e-12 ? 0.0 : prev / rhs;
                    case MIN -> Math.min(prev, rhs);
                    case MAX -> Math.max(prev, rhs);
                };
                liveVars.put(vm.varName(), next);
                continue;
            }
            if (m instanceof FoldAction fa) {
                List<LoweredOp> ops = new ArrayList<>(2);
                Map<String, Integer> localQueries = new LinkedHashMap<>();
                MutationLoweringPass.lowerAction(fa, ri, varMap, support, registry, localQueries, nextBuf, ops, dummyStats);
                executeLoweredOps(ops, ctx, registry);
            }
        }
    }

    private static void executeLoweredOps(List<LoweredOp> ops, FoldRuntimeContext ctx, FoldRegistry registry) {
        for (LoweredOp op : ops) {
            switch (op) {
                case LoweredOp.QueryOp q -> execQuery(q, ctx, registry);
                case LoweredOp.LoweredAction act -> execAction(act, ctx, registry);
                case LoweredOp.FlushStagedDamageOp _ -> ctx.flushStagedDamage();
                default -> {}
            }
        }
    }

    private static void execAction(LoweredOp.LoweredAction act, FoldRuntimeContext ctx, FoldRegistry registry) {
        int buf = act.bufSlot();
        if (act.inTargetLoop() && buf >= 0) {
            int count = ctx.targetCount(buf);
            for (int i = 0; i < count; i++) {
                ctx.bindCurrentTarget(buf, i);
                invokeActionOnce(act, ctx, registry, buf, i);
            }
        } else {
            invokeActionOnce(act, ctx, registry, buf, 0);
        }
    }

    private static void invokeActionOnce(
            LoweredOp.LoweredAction act, FoldRuntimeContext ctx, FoldRegistry registry, int buf, int idx
    ) {
        var spec = act.spec();
        MathNode[] dNodes = spec.dArgs();
        MathNode[] iNodes = spec.iArgs();
        double[] dVals = dNodes.length == 0 ? CompiledTriggerHandler.EMPTY_DOUBLES : new double[dNodes.length];
        for (int i = 0; i < dNodes.length; i++) dVals[i] = evalMath(dNodes[i], ctx, registry, buf, idx);
        int[] iVals = iNodes.length == 0 ? CompiledTriggerHandler.EMPTY_INTS : new int[iNodes.length];
        for (int i = 0; i < iNodes.length; i++) iVals[i] = (int) Math.round(evalMath(iNodes[i], ctx, registry, buf, idx));
        Object[] handles = spec.condyHandles();

        switch (spec.binding()) {
            case ExecBinding.Exec0(var fn) -> fn.execute(ctx, buf, idx);
            case ExecBinding.Exec1D(var fn) -> fn.execute(ctx, buf, idx, dVals[0]);
            case ExecBinding.Exec1I(var fn) -> fn.execute(ctx, buf, idx, iVals[0]);
            case ExecBinding.Exec1D1I(var fn) -> fn.execute(ctx, buf, idx, dVals[0], iVals[0]);
            case ExecBinding.Exec2D1I(var fn) -> fn.execute(ctx, buf, idx, dVals[0], dVals[1], iVals[0]);
            case ExecBinding.Exec1O2I(var fn) -> fn.execute(ctx, buf, idx, handles.length > 0 ? handles[0] : null, iVals[0], iVals[1]);
            case ExecBinding.Exec1O(var fn) -> fn.execute(ctx, buf, idx, handles.length > 0 ? handles[0] : null);
            case ExecBinding.Exec1O1D1I(var fn) -> fn.execute(ctx, buf, idx, handles.length > 0 ? handles[0] : null, dVals[0], iVals[0]);
            case ExecBinding.EventMod(var fn) -> fn.apply(ctx, iVals[0], dVals[0]);
            case ExecBinding.CustomEmit ce -> ce.interpreterFallback().execute(ctx, buf, idx, dVals, iVals, handles, spec.metadata());
        }
    }

    private static void execQuery(LoweredOp.QueryOp q, FoldRuntimeContext ctx, FoldRegistry registry) {
        switch (q.kind()) {
            case SELF -> ctx.querySelf(q.bufSlot());
            case VICTIM -> ctx.queryVictim(q.bufSlot());
            case EVENT_BLOCK -> ctx.queryEventBlock(q.bufSlot());
            case ANCHOR_POINT -> ctx.queryAnchorPoint(q.bufSlot(), q.originASlot());
            case SPHERE -> ctx.querySphere(q.bufSlot(), q.originAKind(), q.originASlot(),
                    evalMath(q.paramA(), ctx, registry, -1, 0), q.teamOrdinal(), q.excludePassive(),
                    (int) Math.round(evalMath(q.maxOrBounces(), ctx, registry, -1, 0)), q.sortOrdinal());
            case LINE -> ctx.queryLine(q.bufSlot(), q.originAKind(), q.originASlot(), q.originBKind(), q.originBSlot(),
                    evalMath(q.paramA(), ctx, registry, -1, 0), evalMath(q.paramB(), ctx, registry, -1, 0),
                    q.teamOrdinal(), q.excludePassive(), (int) Math.round(evalMath(q.maxOrBounces(), ctx, registry, -1, 0)));
            case CONE -> ctx.queryCone(q.bufSlot(), q.originAKind(), q.originASlot(),
                    evalMath(q.paramA(), ctx, registry, -1, 0), evalMath(q.paramB(), ctx, registry, -1, 0),
                    q.teamOrdinal(), q.excludePassive(), (int) Math.round(evalMath(q.maxOrBounces(), ctx, registry, -1, 0)));
            case CHAIN -> ctx.queryChain(q.bufSlot(), q.originAKind(), q.originASlot(),
                    (int) Math.round(evalMath(q.maxOrBounces(), ctx, registry, -1, 0)),
                    evalMath(q.paramA(), ctx, registry, -1, 0), q.teamOrdinal(), q.excludePassive());
            case RAYCAST -> ctx.queryRaycast(q.bufSlot(), evalMath(q.paramA(), ctx, registry, -1, 0),
                    q.originBKind() != 0, q.teamOrdinal(), q.excludePassive());
            case SELECTOR -> {
                if (q.selectorPopulator() instanceof FoldExec.TargetPopulator pop) {
                    pop.populate(ctx, q.bufSlot(), q.customTargeter());
                }
            }
            case CUSTOM -> ctx.queryCustom(q.bufSlot(), q.customTargeter());
        }
    }

    private static FoldDeliveryType resolveNonInstantDelivery(GateSpec gate, FoldRegistry registry) {
        if (gate == null || gate.delivery() == null) return null;
        String type = gate.delivery().type();
        if (type == null || type.isBlank() || "instant".equalsIgnoreCase(type)) return null;
        FoldDeliveryType dt = registry.delivery(type);
        return (dt != null && !dt.isInstant()) ? dt : null;
    }

    private static boolean evalAllPreds(
            List<PredicateNode> preds, RuleInstance ri, ProfileFacts profile,
            BitmaskRegistry bitmasks, FoldCompileSupport support, FoldRegistry registry, FoldRuntimeContext ctx
    ) {
        for (PredicateNode p : preds) {
            if (!evalPred(p, ri, profile, bitmasks, support, registry, ctx)) return false;
        }
        return true;
    }

    private static boolean evalPred(
            PredicateNode p, RuleInstance ri, ProfileFacts profile,
            BitmaskRegistry bitmasks, FoldCompileSupport support, FoldRegistry registry, FoldRuntimeContext ctx
    ) {
        Boolean st = FoldOptimizer.evalStaticPredicate(p, ri, profile, registry);
        if (st != null) return st;

        return switch (p) {
            case PredicateNode.Not(PredicateNode inner) -> !evalPred(inner, ri, profile, bitmasks, support, registry, ctx);
            case PredicateNode.And(List<PredicateNode> ch) -> {
                for (PredicateNode c : ch) if (!evalPred(c, ri, profile, bitmasks, support, registry, ctx)) yield false;
                yield true;
            }
            case PredicateNode.Or(List<PredicateNode> ch) -> {
                for (PredicateNode c : ch) if (evalPred(c, ri, profile, bitmasks, support, registry, ctx)) yield true;
                yield false;
            }
            case PredicateNode.BitmaskFact bf -> {
                int bit = bitmasks.bitIndexOf(bf);
                yield bit >= 0 && (ctx.bitmaskWord(BitmaskRegistry.wordOf(bit)) & BitmaskRegistry.maskOf(bit)) != 0L;
            }
            case PredicateNode.AnchorExists ae -> {
                int slot = support.anchorSlot(ae.anchorKey());
                yield slot >= 0 && ctx.anchorExists(slot);
            }
            case PredicateNode.StateCompare sc -> {
                int slot = support.stateSlot(sc.scope(), sc.stateKey());
                if (slot < 0) yield false;
                double lhs = sc.scope() == StateDecl.Scope.PLAYER
                        ? (support.isStateDouble(sc.scope(), sc.stateKey()) ? ctx.readPlayerDouble(slot) : ctx.readPlayerInt(slot))
                        : ctx.readFrameDouble(slot);
                double rhs = evalMath(FoldFormulaBinder.bindNumber(sc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support),
                        ctx, registry, -1, 0);
                yield sc.op().evaluate(lhs, rhs);
            }
            case PredicateNode.MetricCompare mc -> {
                FoldMetric metric = registry.metric(mc.metricKey());
                if (metric == null) yield false;
                double lhs = metric.reader().read(ctx);
                double rhs = evalMath(FoldFormulaBinder.bindNumber(mc.rhsExpr(), 0.0, ri.t1Constants(), Map.of(), support),
                        ctx, registry, -1, 0);
                yield mc.op().evaluate(lhs, rhs);
            }
            case PredicateNode.EntityCheck ec -> {
                FoldEntityCheck check = registry.entityCheck(ec.kind());
                yield check != null && check.checker().test(ctx, check.argCompiler().compile(ec.arg(), support));
            }
            case PredicateNode.Chance ch -> {
                double prob = evalMath(FoldFormulaBinder.bindNumber(ch.probExpr(), 1.0, ri.t1Constants(), Map.of(), support),
                        ctx, registry, -1, 0);
                yield prob >= 1.0 || (prob > 0.0 && ctx.rollChance(prob));
            }
            case PredicateNode.CustomCond cc -> {
                FoldEntityCheck check = registry.entityCheck(cc.conditionId());
                if (check != null) yield check.checker().test(ctx, check.argCompiler().compile(cc.argument(), support));
                yield ctx.checkCustomCond(support.compileCustomCondition(cc.conditionId(), cc.argument(), ri.t1Constants()));
            }
            default -> false;
        };
    }

    private static Map<String, MathNode> asLiteralMap(Map<String, Double> live) {
        Map<String, MathNode> m = new HashMap<>(live.size() * 2);
        for (var e : live.entrySet()) m.put(e.getKey(), new MathNode.LiteralNode(e.getValue()));
        return m;
    }

    static double evalMath(MathNode node, FoldRuntimeContext ctx, FoldRegistry registry, int bufSlot, int entityIdx) {
        return switch (node) {
            case MathNode.LiteralNode(double v) -> v;
            case MathNode.VariableNode v -> switch (v.name()) {
                case FoldFormulaBinder.VAR_METRIC -> {
                    FoldMetric m = registry.metricAtSlot(v.index());
                    yield m != null ? m.reader().read(ctx) : ctx.readMetric(v.index());
                }
                case FoldFormulaBinder.VAR_STAT -> ctx.readStat(v.index());
                case FoldFormulaBinder.VAR_TARGET_STAT -> ctx.readTargetStat(v.index());
                case FoldFormulaBinder.VAR_RESOURCE -> ctx.readResource(v.index());
                case FoldFormulaBinder.VAR_MAX_RESOURCE -> ctx.readMaxResource(v.index());
                case FoldFormulaBinder.VAR_PLAYER_DOUBLE -> ctx.readPlayerDouble(v.index());
                case FoldFormulaBinder.VAR_PLAYER_INT -> ctx.readPlayerInt(v.index());
                case FoldFormulaBinder.VAR_FRAME -> ctx.readFrameDouble(v.index());
                case FoldFormulaBinder.VAR_PAPI -> ctx.readPapiDouble(v.index());
                case FoldFormulaBinder.VAR_ENTITY_DOUBLE -> ctx.readEntityDouble(bufSlot, entityIdx, v.index());
                case FoldFormulaBinder.VAR_ENTITY_INT -> ctx.readEntityInt(bufSlot, entityIdx, v.index());
                default -> 0.0;
            };
            case MathNode.UnaryNode u -> u.isNegation()
                    ? -evalMath(u.operand(), ctx, registry, bufSlot, entityIdx)
                    : evalMath(u.operand(), ctx, registry, bufSlot, entityIdx);
            case MathNode.BinaryNode b -> {
                double l = evalMath(b.left(), ctx, registry, bufSlot, entityIdx);
                double r = evalMath(b.right(), ctx, registry, bufSlot, entityIdx);
                if (b.op() == com.aether.math.Operator.DIVIDE && Math.abs(r) < 1e-12) yield 0.0;
                yield b.op().apply(l, r);
            }
            case MathNode.FunctionNode f -> {
                double[] args = new double[f.arguments().size()];
                for (int i = 0; i < args.length; i++) args[i] = evalMath(f.arguments().get(i), ctx, registry, bufSlot, entityIdx);
                yield f.function().apply(args);
            }
            case MathNode.TernaryNode t -> evalMath(t.condition(), ctx, registry, bufSlot, entityIdx) != 0.0
                    ? evalMath(t.trueExpr(), ctx, registry, bufSlot, entityIdx)
                    : evalMath(t.falseExpr(), ctx, registry, bufSlot, entityIdx);
        };
    }
}

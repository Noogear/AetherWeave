package com.aether.weave.plugin.fold;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.fold.PredicateNode;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldExec.BitmaskEvaluator;
import com.aether.weave.api.fold.registry.FoldExec.EntityChecker;
import com.aether.weave.api.fold.registry.FoldExec.MetricReader;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.parser.PredicateExprParser;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Unified Fold {@link PredicateNode} compiler/evaluator bridging {@link FoldRegistry} predicates
 * into {@link CompiledCondition}s for {@code XpSourceRouter} and SPI {@code CompileContext} callers.
 */
public final class FoldConditionEvaluator {

    private FoldConditionEvaluator() {}

    public static CompiledCondition[] compileAll(List<String> rawExprs, PaperFoldCompileSupport support, Map<String, Double> t1) {
        if (rawExprs == null || rawExprs.isEmpty()) return new CompiledCondition[0];
        List<CompiledCondition> out = new ArrayList<>(rawExprs.size());
        for (String raw : rawExprs) {
            CompiledCondition cc = compileSingle(raw, support, t1);
            if (cc != CompiledCondition.ALWAYS_TRUE) out.add(cc);
        }
        return out.toArray(CompiledCondition[]::new);
    }

    public static CompiledCondition compileSingle(String raw, PaperFoldCompileSupport support, Map<String, Double> t1) {
        if (raw == null || raw.isBlank()) return CompiledCondition.ALWAYS_TRUE;
        FoldRegistry reg = support.foldRegistry();
        PredicateNode node = PredicateExprParser.parseExpr(raw, reg);
        if (node == null) return CompiledCondition.ALWAYS_TRUE;
        return compileNode(node, support, reg, t1);
    }

    private static CompiledCondition compileNode(PredicateNode node, PaperFoldCompileSupport support, FoldRegistry reg, Map<String, Double> t1) {
        return switch (node) {
            case PredicateNode.ConstBool cb -> cb.value() ? CompiledCondition.ALWAYS_TRUE : CompiledCondition.ALWAYS_FALSE;
            case PredicateNode.Not n -> {
                CompiledCondition inner = compileNode(n.inner(), support, reg, t1);
                if (inner == CompiledCondition.ALWAYS_TRUE) yield CompiledCondition.ALWAYS_FALSE;
                if (inner == CompiledCondition.ALWAYS_FALSE) yield CompiledCondition.ALWAYS_TRUE;
                yield (ctx, target) -> !inner.test(ctx, target);
            }
            case PredicateNode.And a -> {
                List<CompiledCondition> kids = a.children().stream().map(c -> compileNode(c, support, reg, t1)).toList();
                yield (ctx, target) -> {
                    for (CompiledCondition c : kids) if (!c.test(ctx, target)) return false;
                    return true;
                };
            }
            case PredicateNode.Or o -> {
                List<CompiledCondition> kids = o.children().stream().map(c -> compileNode(c, support, reg, t1)).toList();
                yield (ctx, target) -> {
                    for (CompiledCondition c : kids) if (c.test(ctx, target)) return true;
                    return false;
                };
            }
            case PredicateNode.BitmaskFact bf -> {
                FoldBitmaskFact fact = reg.bitmaskFact(bf.kind());
                if (fact == null) yield CompiledCondition.ALWAYS_TRUE;
                BitmaskEvaluator eval = fact.evaluatorCompiler().compile(bf.arg(), support);
                yield (ctx, _) -> ctx.actor() != null && eval.evaluate(ctx.actor(), null, null);
            }
            case PredicateNode.EntityCheck ec -> {
                FoldEntityCheck check = reg.entityCheck(ec.kind());
                if (check == null) yield CompiledCondition.ALWAYS_TRUE;
                Object compiledArg = check.argCompiler().compile(ec.arg(), support);
                EntityChecker checker = check.checker();
                yield (ctx, target) -> checker.test(new InvocationFoldView(ctx, target), compiledArg);
            }
            case PredicateNode.MetricCompare mc -> {
                FoldMetric metric = reg.metric(mc.metricKey());
                if (metric == null) yield CompiledCondition.ALWAYS_TRUE;
                MetricReader reader = metric.reader();
                CompileContext cctx = support.newCompileContext(null, "pred", t1, null);
                BoundNumber<VarScope> rhs = cctx.number(mc.rhsExpr(), 0.0);
                CompareOp op = mc.op();
                yield (ctx, target) -> compare(reader.read(new InvocationFoldView(ctx, target)), op, rhs.eval(ctx.vars()));
            }
            case PredicateNode.Chance ch -> {
                CompileContext cctx = support.newCompileContext(null, "chance", t1, null);
                BoundNumber<VarScope> prob = cctx.number(ch.probExpr(), 0.0);
                if (prob.isConstant()) {
                    double v = prob.constantValue();
                    if (v <= 0.0) yield CompiledCondition.ALWAYS_FALSE;
                    if (v >= 1.0) yield CompiledCondition.ALWAYS_TRUE;
                }
                yield (ctx, _) -> {
                    double p = prob.eval(ctx.vars());
                    return p >= 1.0 || (p > 0.0 && ThreadLocalRandom.current().nextDouble() < p);
                };
            }
            case PredicateNode.ProfileFlag pf -> {
                if ("perm".equals(pf.kind())) {
                    String perm = pf.arg();
                    yield (ctx, _) -> ctx.actor() != null && ctx.actor().hasPermission(perm);
                }
                if ("has_tag".equals(pf.kind())) {
                    Object tag = support.compileTagHandle(pf.arg());
                    FoldEntityCheck actorTag = reg.entityCheck("actor_tag");
                    if (actorTag != null) {
                        EntityChecker checker = actorTag.checker();
                        yield (ctx, target) -> checker.test(new InvocationFoldView(ctx, target), tag);
                    }
                }
                yield CompiledCondition.ALWAYS_TRUE;
            }
            case PredicateNode.CustomCond cc -> {
                String norm = cc.conditionId().trim().toLowerCase(Locale.ROOT).replace('-', '_');
                ConditionCompiler spi = support.strandRegistry.conditionCompiler(norm);
                if (spi != null) {
                    yield spi.compile(cc.argument(), support.newCompileContext(null, "cond:" + norm, t1, null));
                }
                yield CompiledCondition.ALWAYS_TRUE;
            }
            default -> CompiledCondition.ALWAYS_TRUE;
        };
    }

    private static boolean compare(double a, CompareOp op, double b) {
        return switch (op) {
            case EQ -> Math.abs(a - b) < 1e-6;
            case NEQ -> Math.abs(a - b) >= 1e-6;
            case GT -> a > b;
            case GTE -> a >= b;
            case LT -> a < b;
            case LTE -> a <= b;
        };
    }

    /** Lightweight zero-overhead read view wrapping an {@link InvocationContext} as a {@link PaperContextView}. */
    static final class InvocationFoldView implements PaperContextView {
        private final InvocationContext inv;
        private final @Nullable LivingEntity targetOverride;

        InvocationFoldView(InvocationContext inv, @Nullable LivingEntity targetOverride) {
            this.inv = inv;
            this.targetOverride = targetOverride;
        }

        @Override public Player actor() { return inv.actor(); }
        @Override public @Nullable LivingEntity currentTarget() { return targetOverride != null ? targetOverride : inv.primaryEntity(); }
        @Override public TriggerPayload payload() {
            if (inv instanceof RuntimeInvocation ri) return ri.payload();
            TriggerPayload p = new TriggerPayload(inv.actor(), inv.triggerKey(), inv.origin());
            p.primaryEntity = inv.primaryEntity();
            p.eventBlock = inv.eventBlock();
            p.rawEvent = inv.rawEvent();
            p.eventDamage = inv.eventDamage();
            p.fallDistance = inv.fallDistance();
            p.playerSpeed = inv.playerSpeed();
            p.expAmount = inv.expAmount();
            p.chargePct = inv.chargePct();
            return p;
        }
        @Override public @Nullable WeaveServices services() { return inv.services(); }
        @Override public int currentTargetIndex() { return 0; }
        @Override public int currentTargetCount() { return currentTarget() != null ? 1 : 0; }
        @Override public double sigArg(int index) { return 0.0; }
        @Override public double distanceToCurrentTarget() {
            LivingEntity t = currentTarget();
            Player a = actor();
            if (t == null || a == null || t.getWorld() != a.getWorld()) return 0.0;
            Location la = a.getLocation(), lb = t.getLocation();
            return (la != null && lb != null) ? la.distance(lb) : 0.0;
        }

        // Unused FoldRuntimeContext stubs for read-only predicate checks
        @Override public long bitmaskWord(int w) { return 0L; }
        @Override public int readPlayerInt(int s) { return 0; }
        @Override public double readPlayerDouble(int s) { return 0.0; }
        @Override public void writePlayerInt(int s, int v) {}
        @Override public void writePlayerDouble(int s, double v) {}
        @Override public int readEntityInt(int b, int i, int s) { return 0; }
        @Override public double readEntityDouble(int b, int i, int s) { return 0.0; }
        @Override public void writeEntityInt(int b, int i, int s, int v, int d) {}
        @Override public void writeEntityDouble(int b, int i, int s, double v, int d) {}
        @Override public double readFrameDouble(int s) { return 0.0; }
        @Override public void writeFrameDouble(int s, double v) {}
        @Override public boolean anchorExists(int s) { return false; }
        @Override public void spawnAnchor(int s, int ok, int os, int ttl, double r) {}
        @Override public void clearAnchor(int s) {}
        @Override public void swapWithAnchor(int s) {}
        @Override public void teleportToAnchor(int s) {}
        @Override public double readMetric(int id) { return 0.0; }
        @Override public double readResource(int s) { return inv.vars().resourceAt(s); }
        @Override public double readMaxResource(int s) { return inv.vars().maxResourceAt(s); }
        @Override public double readStat(int s) { return inv.vars().statAt(s); }
        @Override public double readTargetStat(int s) { return inv.vars().targetStatAt(s); }
        @Override public double distanceBetween(int a, int b, int c, int d) { return 0.0; }
        @Override public boolean checkEntity(int k, int a, @Nullable Object c) { return false; }
        @Override public boolean rollChance(double p) { return p >= 1.0 || ThreadLocalRandom.current().nextDouble() < p; }
        @Override public double readPapiDouble(int s) { return inv.vars().papiDouble(s); }
        @Override public @Nullable String readPapiString(int s) { return inv.vars().papiString(s); }
        @Override public boolean checkCustomCond(Object c) { return true; }
        @Override public boolean tryGate(int id, double cd, int chg, @Nullable Object h) { return true; }
        @Override public boolean checkBudget() { return true; }
        @Override public int querySelf(int b) { return 0; }
        @Override public int queryVictim(int b) { return 0; }
        @Override public int queryEventBlock(int b) { return 0; }
        @Override public int queryAnchorPoint(int b, int a) { return 0; }
        @Override public int querySphere(int b, int ok, int os, double r, int t, boolean ex, int m, int s) { return 0; }
        @Override public int queryLine(int b, int fk, int fs, int tk, int ts, double l, double w, int t, boolean ex, int m) { return 0; }
        @Override public int queryCone(int b, int ok, int os, double r, double a, int t, boolean ex, int m) { return 0; }
        @Override public int queryChain(int b, int sk, int ss, int bnc, double r, int t, boolean ex) { return 0; }
        @Override public int queryRaycast(int b, double r, boolean st, int t, boolean ex) { return 0; }
        @Override public int queryCustom(int b, Object c) { return 0; }
        @Override public int targetCount(int b) { return 0; }
        @Override public void bindCurrentTarget(int b, int idx) {}
        @Override public void dealDamageDirect(int b, int i, int p, int s, double r, double a, int m) {}
        @Override public void stageDamage(int b, int i, int p, int s, double r, double a, int m) {}
        @Override public void flushStagedDamage() {}
        @Override public void applyPotion(int b, int i, @Nullable Object p, int a, int d) {}
        @Override public void heal(int b, int i, double a) {}
        @Override public void shield(int b, int i, double a, int d) {}
        @Override public void ignite(int b, int i, int d) {}
        @Override public void velocity(int b, int i, int m, double p, double y) {}
        @Override public void cleanse(int b, int i, boolean d, boolean c) {}
        @Override public void entityTag(int b, int i, Object t, boolean r, int d) {}
        @Override public void applyEventModifier(int f, int o, double v) {}
        @Override public void playCue(int b, Object c) {}
        @Override public void invokeAtomicEffect(int b, Object c) {}
        @Override public void emitSignal(int s, double a0, double a1, double a2, double a3) {}
    }
}

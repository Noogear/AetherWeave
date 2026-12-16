package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Registers structural and control-flow effect compilers:
 * {@code target_group}, {@code vfx}, {@code if}, {@code delay}, {@code repeat}, {@code state}, {@code any_of}, {@code trigger_skill}.
 */
public final class ControlFlowEffects {

    private ControlFlowEffects() {}

    public static void registerAll(StrandRegistry reg) {
        reg.effect("target_group").describe("Re-targets nested child effects with optional after block")
                .bind((node, cctx) -> {
            if (node.targetOverride() == null) return CompiledEffect.NOOP;
            CompiledTargeter subTargeter = cctx.targeter(node.targetOverride());
            CompiledEffect[] children = cctx.effects(node.children());
            CompiledEffect[] after = cctx.effects(node.targetOverride().after());
            CompiledCueBatch cues = cctx.cues(node.inlineCues());
            return (ctx, _) -> {
                TargetSet sub = subTargeter.resolve(ctx, ctx.origin());
                int hits = BehaviorPlanCompiler.executeAll(children, ctx, sub);
                if (hits > 0 && after.length > 0) {
                    ctx.setTargetCount(Math.max(sub.entityCount(), sub.blockCount()));
                    BehaviorPlanCompiler.executeAll(after, ctx, sub);
                }
                if (hits > 0 && !cues.isEmpty()) {
                    var loc = sub.resolvedLocation();
                    ctx.services().playCues(cues, loc != null ? loc : ctx.actor().getLocation(), ctx.actor(), null, ctx);
                }
                return hits;
            };
        });

        reg.effect("vfx").describe("Plays inline cues at the active target location")
                .params(ParamKey.cue("value")).shorthand("value")
                .bind((node, cctx) -> {
            CompiledCueBatch cues = cctx.cues(node.inlineCues());
            if (cues.isEmpty()) return CompiledEffect.NOOP;
            return new CoreEffect.Cue(cues);
        });

        reg.effect("if").describe("Conditional effect branch")
                .params(ParamKey.raw("when", ParamType.CONDITION_EXPR))
                .bind((node, cctx) -> {
            List<String> rawWhen = node.params().get("when") instanceof List<?> list
                    ? list.stream().map(Object::toString).toList() : List.of();
            CompiledCondition[] conds = cctx.conditions(rawWhen);
            CompiledEffect[] thenFx = cctx.effects(node.children());
            CompiledEffect[] elseFx = cctx.effects(node.elseChildren());
            if (thenFx.length == 0 && elseFx.length == 0) return CompiledEffect.NOOP;
            if (conds.length == 0) {
                return inlineEffects(thenFx);
            }
            if (conds.length == 1 && conds[0] == CompiledCondition.ALWAYS_FALSE) {
                return inlineEffects(elseFx);
            }
            return new CoreEffect.Branch(conds, thenFx, elseFx);
        });

        var delayTicks = ParamKey.ticks("ticks", 20L).alias("time");
        reg.effect("delay").describe("Defers child effects on the actor entity thread")
                .params(delayTicks)
                .bind((node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            BoundNumber<VarScope> bTicks = delayTicks.read(node.params(), cctx);
            return (ctx, targets) -> {
                long ticks = bTicks.evalTicks(ctx.vars(), 1L);
                Player actor = ctx.actor();
                InvocationContext frozen = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                TargetSet frozenTargets = targets.snapshot();
                ctx.services().scheduleEntityLater(actor, ticks, () -> {
                    if (actor.isOnline()) BehaviorPlanCompiler.executeAll(children, frozen, frozenTargets);
                });
                return 1;
            };
        });

        var repeatTimes = ParamKey.formula("times", 3.0);
        var repeatInterval = ParamKey.ticks("interval", 10L);
        reg.effect("repeat").describe("Repeats child effects on the actor entity thread")
                .params(repeatTimes, repeatInterval)
                .bind((node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            BoundNumber<VarScope> bTimes = repeatTimes.read(node.params(), cctx);
            BoundNumber<VarScope> bInterval = repeatInterval.read(node.params(), cctx);
            return (ctx, targets) -> {
                int times = bTimes.evalInt(ctx.vars(), 1, 20);
                long interval = bInterval.evalTicks(ctx.vars(), 1L);
                Player actor = ctx.actor();
                String trigKey = ctx.triggerKey();
                var primary = ctx.primaryEntity();
                var origin = ctx.origin() != null ? ctx.origin().clone() : null;
                InvocationContext frozen = ctx.fork(trigKey, primary, origin, true);
                TargetSet frozenTargets = targets.snapshot();
                var svc = ctx.services();
                for (int r = 0; r < times; r++) {
                    long delay = Math.max(1L, r * interval);
                    svc.scheduleEntityLater(actor, delay, () -> {
                        if (actor.isOnline()) {
                            BehaviorPlanCompiler.executeAll(children, frozen.fork(trigKey, primary, origin, false), frozenTargets.snapshot());
                        }
                    });
                }
                return 1;
            };
        });

        var stateSet = ParamKey.formula("set", 0.0);
        var stateMax = ParamKey.formula("max", Double.POSITIVE_INFINITY);
        var stateTriggerAt = ParamKey.formula("trigger-at", 0.0);
        reg.effect("state").describe("Mutates per-player or per-target counter state and triggers threshold branch")
                .params(stateSet, stateMax, stateTriggerAt, ParamKey.raw("key", ParamType.STRING), ParamKey.raw("per-target", ParamType.BOOLEAN), ParamKey.raw("persist", ParamType.BOOLEAN).advanced(), ParamKey.raw("clear", ParamType.BOOLEAN), ParamKey.raw("add", ParamType.FORMULA), ParamKey.raw("duration", ParamType.DURATION), ParamKey.raw("clear-on-trigger", ParamType.BOOLEAN).advanced(), ParamKey.raw("consume-trigger-value", ParamType.BOOLEAN).advanced())
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            String prefix = cctx.skillId() != null ? cctx.skillId() + ":" : "global:";
            String key = prefix + p.getOrDefault("key", "default");
            boolean perTarget = Boolean.parseBoolean(String.valueOf(p.getOrDefault("per-target", false)));
            boolean persist = Boolean.parseBoolean(String.valueOf(p.getOrDefault("persist", false)));
            boolean clear = Boolean.parseBoolean(String.valueOf(p.getOrDefault("clear", false)));
            if (clear) {
                return (ctx, _) -> {
                    UUID tid = (perTarget && ctx.primaryEntity() != null) ? ctx.primaryEntity().getUniqueId() : null;
                    ctx.services().clearState(ctx.actor().getUniqueId(), key, tid);
                    return 1;
                };
            }
            boolean hasSet = p.containsKey("set");
            BoundNumber<VarScope> bSet = hasSet ? stateSet.read(node.params(), cctx) : null;
            BoundNumber<VarScope> bAdd = cctx.number(p.get("add"), hasSet ? 0.0 : 1.0);
            BoundNumber<VarScope> bMax = p.containsKey("max") ? stateMax.read(node.params(), cctx) : BoundNumber.constant(Double.POSITIVE_INFINITY);
            Object rawDur = p.containsKey("duration") ? p.get("duration") : p.get("timeout");
            BoundNumber<VarScope> bDur = rawDur != null ? cctx.durationTicks(rawDur, 0L) : BoundNumber.zero();
            BoundNumber<VarScope> bTriggerAt = stateTriggerAt.read(node.params(), cctx);
            boolean clearOn = Boolean.parseBoolean(String.valueOf(p.getOrDefault("clear-on-trigger",
                    p.getOrDefault("reset-on-trigger", false))));
            boolean consumeVal = Boolean.parseBoolean(String.valueOf(p.getOrDefault("consume-trigger-value", false)));
            CompiledEffect[] children = cctx.effects(node.children());
            return (ctx, targets) -> {
                UUID tid = (perTarget && ctx.primaryEntity() != null) ? ctx.primaryEntity().getUniqueId() : null;
                Double setVal = bSet != null ? bSet.eval(ctx.vars()) : null;
                var out = ctx.services().mutateState(
                        ctx.actor().getUniqueId(), key, tid, persist, setVal,
                        bAdd.eval(ctx.vars()), bMax.eval(ctx.vars()), bDur.evalTicks(ctx.vars(), 0L),
                        bTriggerAt.eval(ctx.vars()), clearOn, consumeVal
                );
                ctx.setStateValues(out.current(), out.triggerCount(), out.remainder());
                if (out.triggered() && children.length > 0) {
                    return Math.max(1, BehaviorPlanCompiler.executeAll(children, ctx, targets));
                }
                return 1;
            };
        });

        reg.effect("any_of").describe("Executes one child effect chosen uniformly at random")
                .bind((node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            if (children.length == 1) return children[0];
            return (ctx, targets) -> CoreEffect.dispatch(children[ThreadLocalRandom.current().nextInt(children.length)], ctx, targets);
        });

        var skillKey = ParamKey.skill("skill").alias("value").required();
        reg.effect("trigger_skill").describe("Invokes another active learned skill honoring max-chain-depth")
                .params(skillKey).shorthand("skill")
                .bind((node, cctx) -> {
            BoundValue<WeaveKey> targetSkill = skillKey.read(node.params(), cctx);
            if (targetSkill.isConstant() && targetSkill.constantValue() == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                WeaveKey key = targetSkill.resolve(ctx);
                return key != null ? ctx.services().triggerSkill(ctx.actor(), key, ctx) : 0;
            };
        });
    }

    private static CompiledEffect inlineEffects(CompiledEffect[] effects) {
        if (effects.length == 0) return CompiledEffect.NOOP;
        if (effects.length == 1) return effects[0];
        return (ctx, targets) -> BehaviorPlanCompiler.executeAll(effects, ctx, targets);
    }

}

package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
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
        bind(reg, "target_group", "Re-targets nested child effects with optional after block", (node, cctx) -> {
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
                    ctx.services().playCues(cues, sub.location != null ? sub.location : ctx.actor().getLocation(), ctx.actor(), null, ctx);
                }
                return hits;
            };
        });

        bind(reg, "vfx", "Plays inline cues at the active target location", (node, cctx) -> {
            CompiledCueBatch cues = cctx.cues(node.inlineCues());
            if (cues.isEmpty()) return CompiledEffect.NOOP;
            return (ctx, targets) -> {
                ctx.services().playCues(cues, targets.location != null ? targets.location : ctx.actor().getLocation(), ctx.actor(), null, ctx);
                return 0;
            };
        });

        bind(reg, "if", "Conditional effect branch", (node, cctx) -> {
            List<String> rawWhen = node.params().get("when") instanceof List<?> list
                    ? list.stream().map(Object::toString).toList() : List.of();
            CompiledCondition[] conds = cctx.conditions(rawWhen);
            CompiledEffect[] thenFx = cctx.effects(node.children());
            CompiledEffect[] elseFx = cctx.effects(node.elseChildren());
            return (ctx, targets) -> {
                var target = targets.singleEntity != null ? targets.singleEntity : ctx.primaryEntity();
                CompiledEffect[] branch = BehaviorPlanCompiler.testAll(conds, ctx, target) ? thenFx : elseFx;
                return BehaviorPlanCompiler.executeAll(branch, ctx, targets);
            };
        });

        bind(reg, "delay", "Defers child effects on the actor entity thread", (node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            BoundNumber bTicks = cctx.durationTicks(node.params().getOrDefault("ticks", node.params().get("time")), 20L);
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

        bind(reg, "repeat", "Repeats child effects on the actor entity thread", (node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            Map<String, Object> p = node.params();
            BoundNumber bTimes = cctx.number(p.get("times"), 3.0);
            BoundNumber bInterval = cctx.durationTicks(p.get("interval"), 10L);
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

        bind(reg, "state", "Mutates per-player or per-target counter state and triggers threshold branch", (node, cctx) -> {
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
            BoundNumber bSet = hasSet ? cctx.number(p.get("set"), 0.0) : null;
            BoundNumber bAdd = cctx.number(p.get("add"), hasSet ? 0.0 : 1.0);
            BoundNumber bMax = p.containsKey("max") ? cctx.number(p.get("max"), Double.POSITIVE_INFINITY) : BoundNumber.constant(Double.POSITIVE_INFINITY);
            Object rawDur = p.containsKey("duration") ? p.get("duration") : p.get("timeout");
            BoundNumber bDur = rawDur != null ? cctx.durationTicks(rawDur, 0L) : BoundNumber.ZERO;
            BoundNumber bTriggerAt = cctx.number(p.get("trigger-at"), 0.0);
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

        bind(reg, "any_of", "Executes one child effect chosen uniformly at random", (node, cctx) -> {
            CompiledEffect[] children = cctx.effects(node.children());
            if (children.length == 0) return CompiledEffect.NOOP;
            if (children.length == 1) return children[0];
            return (ctx, targets) -> children[ThreadLocalRandom.current().nextInt(children.length)].execute(ctx, targets);
        });

        bind(reg, "trigger_skill", "Invokes another active learned skill honoring max-chain-depth", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            if (pr.raw("skill", "value") == null) return CompiledEffect.NOOP;
            String defaultNs = cctx.skillId() != null ? cctx.skillId().namespace() : WeaveKey.DEFAULT_NAMESPACE;
            BoundValue<WeaveKey> targetSkill = pr.value("skill", "value", null, s -> WeaveKey.tryParse(s, defaultNs));
            if (targetSkill.isConstant() && targetSkill.constantValue() == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                WeaveKey key = targetSkill.resolve(ctx);
                return key != null ? ctx.services().triggerSkill(ctx.actor(), key, ctx) : 0;
            };
        });
    }

    private static void bind(StrandRegistry reg, String id, String desc, EffectCompiler compiler) {
        reg.registerEffect(PrimitiveMetadata.simple(Category.EFFECT, id, desc, true), compiler);
    }
}

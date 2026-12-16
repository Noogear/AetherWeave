package com.aether.weave.engine.runtime;

import com.aether.math.bound.BoundNumber;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.spi.BoundValues.*;
import com.aether.weave.api.spi.StrandRuntime.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.LivingEntity;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

/** Closed dispatch only for the hot built-ins. External effects retain the open SPI. */
public sealed interface CoreEffect extends CompiledEffect {
    boolean IS_FOLIA = detectFolia();

    private static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false, CoreEffect.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException paper) {
            return false;
        }
    }

    static int dispatch(CompiledEffect effect, InvocationContext ctx, TargetSet targets) {
        if (!(effect instanceof CoreEffect op)) return effect.execute(ctx, targets);
        return switch (op) {
            case Damage e -> e.execute(ctx, targets);
            case Heal e -> e.execute(ctx, targets);
            case Shield e -> e.execute(ctx, targets);
            case Impulse e -> e.execute(ctx, targets);
            case Tag e -> e.execute(ctx, targets);
            case Potion e -> e.execute(ctx, targets);
            case Stat e -> e.execute(ctx, targets);
            case Velocity e -> e.execute(ctx, targets);
            case Branch e -> e.execute(ctx, targets);
            case Cue e -> e.execute(ctx, targets);
            case DamageMod e -> e.execute(ctx, targets);
            case Cancel e -> e.execute(ctx, targets);
        };
    }

    record Damage(BoundNumber<VarScope> amount, int primarySlot, @Nullable BoundValue<Integer> dynamic,
                  int secondarySlot, @Nullable BoundValue<Integer> dynamicSecondary,
                  BoundNumber<VarScope> ratio, String skill) implements CoreEffect {
        public static Damage bind(BoundNumber<VarScope> amount, int fallback, BoundValue<Integer> element,
                                  @Nullable BoundValue<Integer> secondary, BoundNumber<VarScope> ratio, String skill) {
            int slot = element.isConstant() && element.constantValue() != null ? element.constantValue() : fallback;
            int secSlot = -1;
            BoundValue<Integer> dynSec = null;
            if (secondary != null) {
                if (secondary.isConstant()) {
                    secSlot = secondary.constantValue() != null ? secondary.constantValue() : -1;
                } else {
                    dynSec = secondary;
                }
            }
            return new Damage(amount, slot, element.isConstant() ? null : element, secSlot, dynSec, ratio, skill);
        }

        private static int resolve(BoundValue<Integer> value, InvocationContext ctx, int fallback) {
            Integer slot = value.resolve(ctx);
            return slot == null ? fallback : slot;
        }

        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            double hit = Math.max(0, amount.eval(ctx.vars()));
            if (hit <= 0) return 0;
            int first = dynamic == null ? primarySlot : resolve(dynamic, ctx, primarySlot);
            int second = dynamicSecondary == null ? secondarySlot : resolve(dynamicSecondary, ctx, -1);
            return visit(this, ctx, targets, hit, second < 0 ? 0 : ratio.eval(ctx.vars()), first, second, null, null);
        }
    }

    record Heal(BoundNumber<VarScope> amount) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            double value = amount.eval(ctx.vars());
            return value <= 0 ? 0 : visit(this, ctx, targets, value, 0, 0, 0, null, null);
        }
    }

    @FunctionalInterface
    interface ShieldGrant {
        void apply(WeaveServices services, LivingEntity entity, double amount, double cap, long ticks);
    }

    record Shield(BoundNumber<VarScope> amount, BoundNumber<VarScope> max, @Nullable BoundNumber<VarScope> duration, ShieldGrant grant) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            double value = Math.max(0, amount.eval(ctx.vars()));
            long ticks = duration == null ? 0 : duration.evalTicks(ctx.vars(), 20L);
            return visit(this, ctx, targets, value, Math.max(value, max.eval(ctx.vars())), ticks, 0, null, null);
        }
    }

    record Impulse(BoundNumber<VarScope> strength, boolean pull) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            double power = strength.eval(ctx.vars());
            Location tmp = ctx.scratchLocationA();
            Location origin = tmp != null ? ctx.actor().getLocation(tmp) : null;
            if (origin == null) origin = ctx.actor().getLocation();
            return visit(this, ctx, targets, pull ? -power : power, 0, 0, 0, origin, null);
        }
    }

    record Tag(CompiledTag tag, boolean remove, BoundNumber<VarScope> duration, String source) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            long ticks = remove ? 0 : duration.evalTicks(ctx.vars(), 0);
            return visit(this, ctx, targets, 0, 0, ticks, 0, null, null);
        }
    }

    record Potion(BoundValue<PotionEffectType> type, BoundNumber<VarScope> amplifier, BoundNumber<VarScope> duration,
                  BoundNumber<VarScope> multiplier, @Nullable PotionEffect frozen) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            PotionEffect effect = frozen;
            if (effect == null) {
                var resolved = type.resolve(ctx);
                if (resolved == null) return 0;
                int ticks = Math.max(10, (int) Math.round(duration.evalTicks(ctx.vars(), 10L) * multiplier.eval(ctx.vars())));
                effect = new PotionEffect(resolved, ticks, Math.max(0, (int) Math.round(amplifier.eval(ctx.vars()))));
            }
            return visit(this, ctx, targets, 0, 0, 0, 0, null, effect);
        }
    }

    // Pass evaluated operands directly. Only remote regions need a continuation and independent frame.
    private static int visit(CoreEffect op, InvocationContext ctx, TargetSet targets, double value,
                             double scale, long ticksOrElement, int secondary, Location origin, PotionEffect potion) {
        int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
        int hits = 0;
        for (int i = 0; i < size; i++) {
            LivingEntity target = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
            if (IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(target)) {
                var fork = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                Location frozenOrigin = origin != null ? origin.clone() : null;
                ctx.services().scheduleEntity(target, () ->
                        apply(op, fork, target, value, scale, ticksOrElement, secondary, frozenOrigin, potion));
                hits++;
            } else if (apply(op, ctx, target, value, scale, ticksOrElement, secondary, origin, potion)) hits++;
        }
        return hits;
    }

    private static boolean apply(CoreEffect op, InvocationContext ctx, LivingEntity target, double value,
                                 double scale, long ticksOrElement, int secondary, Location origin, PotionEffect potion) {
        if (!target.isValid() || target.isDead()) return false;
        var services = ctx.services();
        var actor = ctx.actor();
        switch (op) {
            case Damage d -> {
                if (!target.getUniqueId().equals(actor.getUniqueId()) && !services.canDamageEntity(actor, target)) return false;
                services.dealSkillDamage(ctx, actor, target, value, (int) ticksOrElement, secondary, scale, d.skill, ctx.sourceTag());
            }
            case Heal _ -> {
                var attr = target.getAttribute(Attribute.MAX_HEALTH);
                target.setHealth(Math.min(attr == null ? 20 : attr.getValue(), target.getHealth() + value));
            }
            case Shield s -> s.grant.apply(services, target, value, scale, ticksOrElement);
            case Impulse _ -> {
                if (!services.canKnockbackEntity(actor, target)) return false;
                Location tmpB = ctx.scratchLocationB();
                Location tLoc = tmpB != null ? target.getLocation(tmpB) : null;
                if (tLoc == null) tLoc = target.getLocation();
                double dx = tLoc.getX() - origin.getX();
                double dy = tLoc.getY() - origin.getY();
                double dz = tLoc.getZ() - origin.getZ();
                double lenSq = dx * dx + dy * dy + dz * dz;
                if (lenSq < 0.001) {
                    double yawRad = Math.toRadians(origin.getYaw());
                    double pitchRad = Math.toRadians(origin.getPitch());
                    double cosP = Math.cos(pitchRad);
                    dx = -cosP * Math.sin(yawRad);
                    dy = -Math.sin(pitchRad);
                    dz = cosP * Math.cos(yawRad);
                    lenSq = dx * dx + dy * dy + dz * dz;
                }
                double inv = lenSq > 0.0 ? value / Math.sqrt(lenSq) : 0.0;
                double vx = dx * inv;
                double vy = Math.max(dy * inv, 0.2);
                double vz = dz * inv;
                Vector vel = target.getVelocity();
                target.setVelocity(vel.setX(vel.getX() + vx).setY(vel.getY() + vy).setZ(vel.getZ() + vz));
            }
            case Tag t -> {
                if (t.remove) services.removeEntityTag(target, t.tag);
                else services.applyEntityTag(target, t.tag, ticksOrElement, t.source);
            }
            case Potion _ -> {
                if (potion.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL
                        && !target.getUniqueId().equals(actor.getUniqueId()) && !services.canDamageEntity(actor, target)) return false;
                target.addPotionEffect(potion);
            }
            default -> throw new IllegalStateException("Not an entity operation");
        }
        return true;
    }

    record Stat(int slot, String source, StatOperation op, BoundNumber<VarScope> amount, BoundNumber<VarScope> duration) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            long ticks = duration.evalTicks(ctx.vars(), 1L);
            double value = amount.eval(ctx.vars());
            if (ticks <= 0 || Math.abs(value) <= 1e-9) return 0;
            ctx.services().applyTimedStat(ctx.actor(), source, slot, op, value, ticks);
            return 1;
        }
    }

    record Velocity(BoundNumber<VarScope> forward, BoundNumber<VarScope> vertical) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            var actor = ctx.actor();
            double cosPitch = Math.cos(Math.toRadians(actor.getPitch()));
            double vx = 0.0;
            double vz = 0.0;
            if (cosPitch * cosPitch > 0.001) {
                double yawRad = Math.toRadians(actor.getYaw());
                double fwd = forward.eval(ctx.vars());
                vx = -Math.sin(yawRad) * fwd;
                vz = Math.cos(yawRad) * fwd;
            }
            actor.setVelocity(new Vector(vx, vertical.eval(ctx.vars()), vz));
            return 1;
        }
    }

    record Branch(CompiledCondition[] conditions, CompiledEffect[] yes, CompiledEffect[] no) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            var target = targets.singleEntity != null ? targets.singleEntity : ctx.primaryEntity();
            var branch = BehaviorPlanCompiler.testAll(conditions, ctx, target) ? yes : no;
            return BehaviorPlanCompiler.executeAll(branch, ctx, targets);
        }
    }

    record Cue(CompiledCueBatch cues) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            Location loc = targets.resolvedLocation();
            ctx.services().playCues(cues, loc != null ? loc : ctx.actor().getLocation(), ctx.actor(), null, ctx);
            return 0;
        }
    }

    record DamageMod(BoundNumber<VarScope> factor) implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            ctx.setEventDamage(Math.max(0, ctx.eventDamage() * factor.eval(ctx.vars())));
            return 1;
        }
    }

    record Cancel() implements CoreEffect {
        @Override public int execute(InvocationContext ctx, TargetSet targets) {
            ctx.setCancelled(true);
            return 1;
        }
    }
}

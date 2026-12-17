package com.aether.weave.plugin.mechanic.action.combat;

import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.plugin.fold.FoldRuntime;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.entity.*;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;

/** Registers non-Fold atomic impulse, strike, crowd-control, and projectile effects into {@link StrandRegistry}. */
public final class CombatForceAtomicActions {

    private enum DeflectMode {
        SLOW(0.18) {
            @Override void apply(Projectile proj, Player actor, double mult) { proj.setVelocity(proj.getVelocity().multiply(mult)); }
        },
        REFLECT(-1.15) {
            @Override void apply(Projectile proj, Player actor, double mult) {
                proj.setVelocity(proj.getVelocity().multiply(mult));
                proj.setShooter(actor);
            }
        },
        DESTROY(0.0) {
            @Override void apply(Projectile proj, Player actor, double mult) { proj.remove(); }
        };

        final double defaultSpeedMultiplier;
        DeflectMode(double m) { this.defaultSpeedMultiplier = m; }
        abstract void apply(Projectile proj, Player actor, double mult);
    }

    private CombatForceAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
        var kbStrength = ParamKey.formula("strength", 0.5).alias("value");
        reg.effect("knockback").describe("Push target entities away from actor")
                .params(kbStrength).shorthand("strength")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bStrength = kbStrength.read(node.params(), cctx);
                    return (ctx, targets) -> {
                        double power = bStrength.eval(ctx.vars());
                        if (Math.abs(power) < 1e-6) return 0;
                        Player actor = ctx.actor();
                        Location origin = actor.getLocation();
                        return ctx.services().forEachEntity(targets, le -> {
                            if (le.getUniqueId().equals(actor.getUniqueId()) || !ctx.services().canKnockbackEntity(actor, le)) return false;
                            Vector diff = le.getLocation().toVector().subtract(origin.toVector()).setY(0);
                            if (diff.lengthSquared() > 1e-6) diff.normalize();
                            else diff = origin.getDirection().setY(0).normalize();
                            le.setVelocity(diff.multiply(power).setY(0.25));
                            return true;
                        });
                    };
                });

        reg.effect("lightning").describe("Strike visual lightning on targets")
                .bind((_, _) -> (ctx, targets) -> forEachDamageableRegionSafe(
                        ctx, targets, le -> le.getWorld().strikeLightningEffect(le.getLocation())));

        reg.effect("evoker_fangs").describe("Summon owned evoker fangs beneath targets")
                .bind((_, _) -> (ctx, targets) -> forEachDamageableRegionSafe(ctx, targets, le -> {
                    EvokerFangs fangs = le.getWorld().spawn(le.getLocation(), EvokerFangs.class);
                    fangs.setOwner(ctx.actor());
                }));

        var sonicAmt = ParamKey.formula("amount", 8.0).alias("value", "damage");
        reg.effect("sonic_boom").describe("Emit sonic boom particle and deal typed damage")
                .params(sonicAmt, ParamKey.ref("element", RefKinds.WEAVE_DAMAGE_TYPE)).shorthand("amount")
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    BoundNumber<VarScope> bAmt = sonicAmt.read(node.params(), cctx);
                    int trueSlot = cctx.damageTypeSlot("true");
                    int fallbackElem = trueSlot >= 0 ? trueSlot : cctx.defaultDamageTypeSlot();
                    BoundValue<Integer> elemVal = pr.damageType("element", fallbackElem);
                    int fixedElem = elemVal.isConstant() && elemVal.constantValue() != null ? elemVal.constantValue() : fallbackElem;
                    BoundValue<Integer> dynamicElem = elemVal.isConstant() ? null : elemVal;
                    String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
                    return (ctx, targets) -> {
                        double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                        int elem = dynamicElem != null ? Optional.ofNullable(dynamicElem.resolve(ctx)).orElse(fallbackElem) : fixedElem;
                        int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
                        int hits = 0;
                        Player actor = ctx.actor();
                        var services = ctx.services();
                        String sTag = ctx.sourceTag();
                        for (int i = 0; i < size; i++) {
                            LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                            if (FoldRuntime.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                                var fork = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                                services.scheduleEntity(le, () -> {
                                    if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                                        le.getWorld().spawnParticle(Particle.SONIC_BOOM, le.getEyeLocation(), 1);
                                        services.dealSkillDamage(fork, actor, le, amt, elem, -1, 0.0, skillKey, sTag);
                                    }
                                });
                                hits++;
                            } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                                le.getWorld().spawnParticle(Particle.SONIC_BOOM, le.getEyeLocation(), 1);
                                services.dealSkillDamage(ctx, actor, le, amt, elem, -1, 0.0, skillKey, sTag);
                                hits++;
                            }
                        }
                        return hits;
                    };
                });

        var deflectRad = ParamKey.formula("radius", 4.5).alias("value");
        var deflectMode = ParamKey.enumOf("mode", DeflectMode.class, DeflectMode.SLOW);
        reg.effect("deflect_projectiles").describe("Slow, reflect, or destroy nearby hostile projectiles")
                .params(deflectRad, deflectMode, ParamKey.raw("speed-multiplier", ParamType.FORMULA)).shorthand("radius")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bRad = deflectRad.read(node.params(), cctx);
                    DeflectMode mode = deflectMode.read(node.params(), cctx);
                    BoundNumber<VarScope> bMult = cctx.number(node.params().get("speed-multiplier"), mode.defaultSpeedMultiplier);
                    return (ctx, _) -> {
                        Location center = ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
                        if (center.getWorld() == null) return 0;
                        double r = bRad.evalClamped(ctx.vars(), 1.0, 12.0), mult = bMult.eval(ctx.vars());
                        int hits = 0;
                        for (Entity e : center.getWorld().getNearbyEntities(center, r, r, r)) {
                            if (!(e instanceof Projectile proj) || ctx.actor().equals(proj.getShooter()) || !Bukkit.isOwnedByCurrentRegion(proj)) continue;
                            mode.apply(proj, ctx.actor(), mult);
                            hits++;
                        }
                        return hits;
                    };
                });

        var disarmDur = ParamKey.ticks("duration", 80L);
        reg.effect("disarm").describe("Force player target off held slot or weaken non-player mob")
                .params(disarmDur)
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bDur = disarmDur.read(node.params(), cctx);
                    return (ctx, targets) -> {
                        int dur = (int) bDur.evalTicks(ctx.vars(), 20L);
                        return ctx.services().forEachEntity(targets, le -> {
                            if (le.getUniqueId().equals(ctx.actor().getUniqueId()) || !ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                            if (le instanceof Player tp) {
                                var inv = tp.getInventory();
                                int cur = inv.getHeldItemSlot();
                                var held = inv.getItem(cur);
                                if (held == null || held.getType().isAir()) return false;
                                for (int s = 0; s < 9; s++) {
                                    var slotItem = inv.getItem(s);
                                    if (s != cur && (slotItem == null || slotItem.getType().isAir())) { inv.setHeldItemSlot(s); return true; }
                                }
                                inv.setHeldItemSlot((cur + 1) % 9);
                                return true;
                            }
                            le.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, dur, 1, false, true, true));
                            return true;
                        });
                    };
                });

        var projSpeed = ParamKey.formula("speed", 1.3, 0.1, 6.0);
        var projCharged = ParamKey.bool("charged", false);
        var projYield = ParamKey.formula("yield", 0.0).advanced();
        var projGravity = ParamKey.bool("gravity", true).advanced();
        reg.effect("launch_projectile").describe("Launch any native Paper Projectile entity resolved via RegistryKey.ENTITY_TYPE")
                .params(projSpeed, projCharged, projYield, projGravity, ParamKey.raw("projectile", ParamType.ENTITY_SPEC).required()).shorthand("projectile")
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    Object rawType = pr.raw("projectile", "value");
                    BoundValue<Class<? extends Projectile>> projVal = cctx.value(rawType != null ? rawType : "arrow", null, CombatForceAtomicActions::resolveProjectileClass);
                    if (projVal.isConstant() && projVal.constantValue() == null) return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bSpeed = projSpeed.read(node.params(), cctx), bYield = projYield.read(node.params(), cctx);
                    boolean charged = projCharged.read(node.params(), cctx), hasYield = pr.has("yield"), hasGravity = pr.has("gravity"), gravity = projGravity.read(node.params(), cctx);
                    return (ctx, _) -> {
                        Class<? extends Projectile> projClass = projVal.resolve(ctx);
                        if (projClass == null) return 0;
                        Vector vel = ctx.actor().getEyeLocation().getDirection().normalize().multiply(bSpeed.eval(ctx.vars()));
                        Projectile launched = ctx.actor().launchProjectile(projClass, vel);
                        if (launched instanceof WitherSkull skull) skull.setCharged(charged);
                        if (launched instanceof Explosive explosive && hasYield) {
                            float yield = (float) Math.max(0.0, bYield.eval(ctx.vars()));
                            explosive.setYield(yield);
                            if (yield <= 0.0f) explosive.setIsIncendiary(false);
                        }
                        if (hasGravity) launched.setGravity(gravity);
                        return 1;
                    };
                });

        var pinDmg = ParamKey.formula("damage", 6.0);
        var pinDur = ParamKey.ticks("duration", 50L);
        var pinPush = ParamKey.formula("push", 0.9, 0.1, 3.0).alias("force");
        var pinElem = ParamKey.damageType("element");
        reg.effect("pin_to_wall").describe("Drive target backward; slam & root if obstructed behind")
                .params(pinDmg, pinDur, pinPush, pinElem)
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bDmg = pinDmg.read(node.params(), cctx), bRoot = pinDur.read(node.params(), cctx), bPush = pinPush.read(node.params(), cctx);
                    int defElem = cctx.defaultDamageTypeSlot();
                    BoundValue<Integer> elemVal = pinElem.read(node.params(), cctx);
                    int fixedElem = elemVal.isConstant() && elemVal.constantValue() != null ? elemVal.constantValue() : defElem;
                    BoundValue<Integer> dynamicElem = elemVal.isConstant() ? null : elemVal;
                    String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
                    return (ctx, targets) -> {
                        double dmg = bDmg.eval(ctx.vars()), push = bPush.eval(ctx.vars());
                        int root = (int) bRoot.evalTicks(ctx.vars(), 20L);
                        int finalElem = dynamicElem != null ? Optional.ofNullable(dynamicElem.resolve(ctx)).orElse(defElem) : fixedElem;
                        Location actorLoc = ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
                        Vector dir = actorLoc.getDirection().setY(0.1).normalize();
                        Player actor = ctx.actor();
                        var services = ctx.services();
                        String sTag = ctx.sourceTag();
                        int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
                        int hits = 0;
                        for (int i = 0; i < size; i++) {
                            LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                            if (FoldRuntime.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                                var fork = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                                Vector dirCopy = dir.clone();
                                services.scheduleEntity(le, () -> applyPinStep(fork, services, actor, le, dirCopy, dmg, root, push, finalElem, skillKey, sTag));
                                hits++;
                            } else if (applyPinStep(ctx, services, actor, le, dir, dmg, root, push, finalElem, skillKey, sTag)) {
                                hits++;
                            }
                        }
                        return hits;
                    };
                });

        var boostMax = ParamKey.formula("max-cost", 10.0, 0.0, 10_000.0);
        var boostBonus = ParamKey.formula("bonus-per-unit", 0.03, 0.0, 10.0);
        var boostPause = ParamKey.millis("pause-regen", 0L).advanced();
        var resourceKey = ParamKey.resource("resource", "mana");
        reg.effect("boost_projectile_by_resource").describe("Spend resource scaled by bow force to boost arrow damage")
                .params(boostMax, boostBonus, boostPause, resourceKey)
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    int resSlot = resourceKey.read(node.params(), cctx);
                    if (resSlot < 0) return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bMax = boostMax.read(node.params(), cctx), bBonus = boostBonus.read(node.params(), cctx);
                    BoundNumber<VarScope> bPause = pr.has("pause-regen") ? boostPause.read(node.params(), cctx) : BoundNumber.zero();
                    return (ctx, _) -> {
                        if (!(ctx.rawEvent() instanceof EntityShootBowEvent bowEvent) || !(bowEvent.getProjectile() instanceof AbstractArrow arrow)) return 0;
                        double maxCost = bMax.eval(ctx.vars()) * Math.max(0.0, Math.min(1.0, ctx.chargePct()));
                        double bonusPerUnit = bBonus.eval(ctx.vars());
                        if (maxCost <= 0.0 || bonusPerUnit <= 0.0) return 0;
                        double spent = ctx.services().consumeResource(ctx.actor().getUniqueId(), resSlot, maxCost, bPause.evalMillis(ctx.vars(), 0L));
                        if (spent <= 0.0) return 0;
                        arrow.setDamage(arrow.getDamage() * (1.0 + spent * bonusPerUnit));
                        return 1;
                    };
                });

        reg.effect("cancel_knockback").describe("Suppress incoming knockback for a brief timing window")
                .params(ParamKey.raw("duration", ParamType.DURATION))
                .bind((node, cctx) -> {
                    Object rawDur = node.params().get("duration");
                    BoundNumber<VarScope> bMs = rawDur != null ? cctx.durationMillis(rawDur, 100L) : BoundNumber.constant(100L);
                    return (ctx, _) -> { ctx.services().grantKnockbackImmunity(ctx.actor().getUniqueId(), bMs.evalMillis(ctx.vars(), 50L)); return 1; };
                });
    }

    private static boolean applyPinStep(
            InvocationContext ctx, WeaveServices services, Player actor, LivingEntity le,
            Vector dir, double dmg, int root, double push, int finalElem, String skillKey, @Nullable String sTag
    ) {
        if (!le.isValid() || le.isDead()) return false;
        Location behind = le.getLocation().add(dir.getX() * 1.4, dir.getY() * 1.4, dir.getZ() * 1.4);
        if (behind.getBlock().getType().isSolid() || behind.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
            boolean canDmg = services.canDamageEntity(actor, le);
            if (!canDmg && !services.canKnockbackEntity(actor, le)) return false;
            le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, root, 6, false, true, true));
            if (dmg > 0.0 && canDmg) services.dealSkillDamage(ctx, actor, le, dmg, finalElem, -1, 0.0, skillKey, sTag);
            return true;
        }
        if (services.canKnockbackEntity(actor, le)) {
            le.setVelocity(dir.clone().multiply(push));
            return true;
        }
        return false;
    }

    private static int forEachDamageableRegionSafe(InvocationContext ctx, TargetSet targets, Consumer<LivingEntity> action) {
        int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
        int hits = 0;
        Player actor = ctx.actor();
        var services = ctx.services();
        for (int i = 0; i < size; i++) {
            LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
            if (FoldRuntime.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                services.scheduleEntity(le, () -> { if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) action.accept(le); });
                hits++;
            } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                action.accept(le);
                hits++;
            }
        }
        return hits;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Class<? extends Projectile> resolveProjectileClass(String raw) {
        if (Bukkit.getServer() == null || raw.isBlank()) return null;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        NamespacedKey key = lower.contains(":") ? NamespacedKey.fromString(lower) : NamespacedKey.minecraft(lower);
        EntityType entityType = key != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE).get(key) : null;
        Class<? extends Entity> entClass = entityType != null ? entityType.getEntityClass() : null;
        return (entClass != null && Projectile.class.isAssignableFrom(entClass)) ? (Class<? extends Projectile>) entClass : null;
    }
}

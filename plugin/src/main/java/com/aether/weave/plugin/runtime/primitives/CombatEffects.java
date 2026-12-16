package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.plugin.runtime.RuntimeInvocation;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.EvokerFangs;
import org.bukkit.entity.Explosive;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.WitherSkull;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registers all built-in combat effect compilers into {@link StrandRegistry}.
 * Tracks active timed shields per instance in a bounded, auto-expiring Caffeine cache.
 */
public final class CombatEffects implements AutoCloseable {

    private record ShieldGrant(long token, double granted) {}

    private final Cache<UUID, ShieldGrant> activeShields = Caffeine.newBuilder()
            .maximumSize(4096)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();
    private final AtomicLong shieldSeq = new AtomicLong(0L);

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private enum DeflectMode {
        SLOW(0.18) {
            @Override void apply(Projectile proj, Player actor, double mult) {
                proj.setVelocity(proj.getVelocity().multiply(mult));
            }
        },
        REFLECT(-1.15) {
            @Override void apply(Projectile proj, Player actor, double mult) {
                proj.setVelocity(proj.getVelocity().multiply(mult));
                proj.setShooter(actor);
            }
        },
        DESTROY(0.0) {
            @Override void apply(Projectile proj, Player actor, double mult) {
                proj.remove();
            }
        };

        final double defaultSpeedMultiplier;

        DeflectMode(double defaultSpeedMultiplier) {
            this.defaultSpeedMultiplier = defaultSpeedMultiplier;
        }

        abstract void apply(Projectile proj, Player actor, double mult);

        static DeflectMode parse(String raw) {
            return switch (raw.toLowerCase(Locale.ROOT)) {
                case "reflect", "reverse" -> REFLECT;
                case "remove", "destroy" -> DESTROY;
                default -> SLOW;
            };
        }
    }

    public CombatEffects() {}

    public static void registerAll(StrandRegistry reg) {
        new CombatEffects().register(reg);
    }

    public static CombatEffects createAndRegister(StrandRegistry reg) {
        CombatEffects instance = new CombatEffects();
        instance.register(reg);
        return instance;
    }

    public void clearActiveShields() {
        activeShields.invalidateAll();
    }

    @Override
    public void close() {
        clearActiveShields();
    }

    public void register(StrandRegistry reg) {
        var damageAmount = ParamKey.formula("amount", 0.0).alias("value").required();
        var damageConvertRatio = ParamKey.formula("convert_ratio", 0.0).advanced();
        var damageElement = ParamKey.damageType("element");
        reg.effect("damage").describe("Deal typed damage through DamagePipeline")
                .params(damageAmount, damageConvertRatio, damageElement, ParamKey.ref("convert_element", RefKinds.WEAVE_DAMAGE_TYPE).advanced()).shorthand("amount")
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber<VarScope> bAmt = damageAmount.read(node.params(), cctx);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemVal = damageElement.read(node.params(), cctx);
            boolean hasConv = pr.has("convert_element");
            BoundValue<Integer> convVal = hasConv ? cctx.damageType(pr.raw("convert_element"), -1) : null;
            BoundNumber<VarScope> bConv = hasConv ? damageConvertRatio.read(node.params(), cctx) : BoundNumber.zero();
            String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return CoreEffect.Damage.bind(bAmt, defElem, elemVal, convVal, bConv, skillKey);

        });

        var damageModFactor = ParamKey.formula("factor", 1.0).alias("value");
        reg.effect("damage_mod").describe("Multiply event damage")
                .params(damageModFactor).shorthand("factor")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> factor = damageModFactor.read(node.params(), cctx);
            return new CoreEffect.DamageMod(factor);
        });
        reg.effect("cancel").describe("Cancel the current event")
                .bind((_, _) -> new CoreEffect.Cancel());

        var healAmount = ParamKey.formula("amount", 0.0).alias("value");
        reg.effect("heal").describe("Restore health on target entities")
                .params(healAmount).shorthand("amount")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bAmt = healAmount.read(node.params(), cctx);
            return new CoreEffect.Heal(bAmt);
        });

        var lifestealRatio = ParamKey.formula("ratio", 0.1).alias("value");
        reg.effect("lifesteal").describe("Heal actor by a fraction of event damage")
                .params(lifestealRatio).shorthand("ratio")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bRatio = lifestealRatio.read(node.params(), cctx);
            return (ctx, _) -> {
                double heal = Math.max(0.0, ctx.eventDamage() * bRatio.eval(ctx.vars()));
                if (heal <= 0.0) return 0;
                Player actor = ctx.actor();
                actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + heal));
                return 1;
            };
        });

        var shieldAmount = ParamKey.formula("amount", 4.0).alias("value");
        var shieldMax = ParamKey.formula("max", 40.0);
        var shieldDuration = ParamKey.ticks("duration", 100L);
        reg.effect("shield").describe("Grant absorption barrier to targets (with optional expiration duration)")
                .params(shieldAmount, shieldMax, shieldDuration).shorthand("amount")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber<VarScope> bAmt = shieldAmount.read(node.params(), cctx);
            BoundNumber<VarScope> bCap = shieldMax.read(node.params(), cctx);
            BoundNumber<VarScope> bDur = p.containsKey("duration") ? shieldDuration.read(node.params(), cctx) : null;
            return new CoreEffect.Shield(bAmt, bCap, bDur, this::grantShield);
        });

        var knockbackStrength = ParamKey.formula("strength", 0.5).alias("value");
        reg.effect("knockback").describe("Push target entities away from actor")
                .params(knockbackStrength).shorthand("strength")
                .bind((node, cctx) -> new CoreEffect.Impulse(knockbackStrength.read(node.params(), cctx), false));
        var pullStrength = ParamKey.formula("strength", 0.5).alias("value");
        reg.effect("pull").describe("Pull target entities toward actor")
                .params(pullStrength).shorthand("strength")
                .bind((node, cctx) -> new CoreEffect.Impulse(pullStrength.read(node.params(), cctx), true));

        var igniteDuration = ParamKey.ticks("duration", 60L).alias("value");
        var igniteDurationMultiplier = ParamKey.formula("duration_multiplier", 1.0, 0.1, 10.0).advanced();
        reg.effect("ignite").describe("Set target entities on fire")
                .params(igniteDuration, igniteDurationMultiplier).shorthand("duration")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bTicks = igniteDuration.read(node.params(), cctx);
            BoundNumber<VarScope> bMult = igniteDurationMultiplier.read(node.params(), cctx);
            return (ctx, targets) -> {
                int ticks = Math.max(1, (int) Math.round(bTicks.evalTicks(ctx.vars(), 20L) * bMult.eval(ctx.vars())));
                int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
                int hits = 0;
                Player actor = ctx.actor();
                var services = ctx.services();
                for (int i = 0; i < size; i++) {
                    LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                    if (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                        services.scheduleEntity(le, () -> {
                            if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                                le.setFireTicks(Math.max(le.getFireTicks(), ticks));
                            }
                        });
                        hits++;
                    } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                        le.setFireTicks(Math.max(le.getFireTicks(), ticks));
                        hits++;
                    }
                }
                return hits;
            };
        });

        reg.effect("lightning").describe("Strike visual lightning on targets")
                .bind((_, _) -> (ctx, targets) -> {
            int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
            int hits = 0;
            Player actor = ctx.actor();
            var services = ctx.services();
            for (int i = 0; i < size; i++) {
                LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                if (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                    services.scheduleEntity(le, () -> {
                        if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                            le.getWorld().strikeLightningEffect(le.getLocation());
                        }
                    });
                    hits++;
                } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                    le.getWorld().strikeLightningEffect(le.getLocation());
                    hits++;
                }
            }
            return hits;
        });

        reg.effect("evoker_fangs").describe("Summon owned evoker fangs beneath targets")
                .bind((_, _) -> (ctx, targets) -> {
            int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
            int hits = 0;
            Player actor = ctx.actor();
            var services = ctx.services();
            for (int i = 0; i < size; i++) {
                LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                if (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                    services.scheduleEntity(le, () -> {
                        if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                            EvokerFangs fangs = le.getWorld().spawn(le.getLocation(), EvokerFangs.class);
                            fangs.setOwner(actor);
                        }
                    });
                    hits++;
                } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                    EvokerFangs fangs = le.getWorld().spawn(le.getLocation(), EvokerFangs.class);
                    fangs.setOwner(actor);
                    hits++;
                }
            }
            return hits;
        });

        var sonicBoomAmount = ParamKey.formula("amount", 8.0).alias("value", "damage");
        reg.effect("sonic_boom").describe("Emit sonic boom particle and deal typed damage")
                .params(sonicBoomAmount, ParamKey.ref("element", RefKinds.WEAVE_DAMAGE_TYPE)).shorthand("amount")
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber<VarScope> bAmt = sonicBoomAmount.read(node.params(), cctx);
            int trueSlot = cctx.damageTypeSlot("true");
            int fallbackElem = trueSlot >= 0 ? trueSlot : cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemVal = pr.damageType("element", fallbackElem);
            int fixedElem = elemVal.isConstant() && elemVal.constantValue() != null ? elemVal.constantValue() : fallbackElem;
            BoundValue<Integer> dynamicElem = elemVal.isConstant() ? null : elemVal;
            String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return (ctx, targets) -> {
                double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                int elem = fixedElem;
                if (dynamicElem != null) {
                    Integer pSlot = dynamicElem.resolve(ctx);
                    elem = pSlot != null ? pSlot : fallbackElem;
                }
                int finalElem = elem;
                int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
                int hits = 0;
                Player actor = ctx.actor();
                var services = ctx.services();
                String sTag = ctx.sourceTag();
                for (int i = 0; i < size; i++) {
                    LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                    if (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                        var fork = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                        services.scheduleEntity(le, () -> {
                            if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                                le.getWorld().spawnParticle(Particle.SONIC_BOOM, le.getEyeLocation(), 1);
                                services.dealSkillDamage(fork, actor, le, amt, finalElem, -1, 0.0, skillKey, sTag);
                            }
                        });
                        hits++;
                    } else if (le.isValid() && !le.isDead() && services.canDamageEntity(actor, le)) {
                        le.getWorld().spawnParticle(Particle.SONIC_BOOM, le.getEyeLocation(), 1);
                        services.dealSkillDamage(ctx, actor, le, amt, finalElem, -1, 0.0, skillKey, sTag);
                        hits++;
                    }
                }
                return hits;
            };
        });

        reg.effect("swap_health").describe("Swap remaining health percentages between actor and primary target")
                .bind((_, _) -> (ctx, targets) -> {
            LivingEntity target = targets.singleEntity != null ? targets.singleEntity : ctx.primaryEntity();
            if (target == null || !target.isValid() || target.isDead() || target instanceof Boss) return 0;
            if (!Bukkit.isOwnedByCurrentRegion(target) || !ctx.services().canDamageEntity(ctx.actor(), target)) return 0;
            double aMax = RuntimeInvocation.maxHp(ctx.actor());
            double tMax = RuntimeInvocation.maxHp(target);
            double aPct = ctx.actor().getHealth() / aMax;
            double tPct = target.getHealth() / tMax;
            ctx.actor().setHealth(Math.max(1.0, Math.min(aMax, tPct * aMax)));
            target.setHealth(Math.max(1.0, Math.min(tMax, aPct * tMax)));
            return 1;
        });

        var deflectProjectilesRadius = ParamKey.formula("radius", 4.5).alias("value");
        var deflectProjectilesMode = ParamKey.enumOf("mode", DeflectMode.class, DeflectMode.SLOW);
        reg.effect("deflect_projectiles").describe("Slow, reflect, or destroy nearby hostile projectiles")
                .params(deflectProjectilesRadius, deflectProjectilesMode, ParamKey.raw("speed-multiplier", ParamType.FORMULA)).shorthand("radius")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber<VarScope> bRad = deflectProjectilesRadius.read(node.params(), cctx);
            DeflectMode mode = deflectProjectilesMode.read(node.params(), cctx);
            BoundNumber<VarScope> bMult = cctx.number(p.get("speed-multiplier"), mode.defaultSpeedMultiplier);
            return (ctx, _) -> {
                Location center = ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
                if (center.getWorld() == null) return 0;
                double r = bRad.evalClamped(ctx.vars(), 1.0, 12.0);
                double mult = bMult.eval(ctx.vars());
                int hits = 0;
                for (Entity e : center.getWorld().getNearbyEntities(center, r, r, r)) {
                    if (!(e instanceof Projectile proj)) continue;
                    if (ctx.actor().equals(proj.getShooter()) || !Bukkit.isOwnedByCurrentRegion(proj)) continue;
                    mode.apply(proj, ctx.actor(), mult);
                    hits++;
                }
                return hits;
            };
        });

        var disarmDuration = ParamKey.ticks("duration", 80L);
        reg.effect("disarm").describe("Force player target off held slot or weaken non-player mob")
                .params(disarmDuration)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bDur = disarmDuration.read(node.params(), cctx);
            return (ctx, targets) -> {
                int dur = (int) bDur.evalTicks(ctx.vars(), 20L);
                return ctx.services().forEachEntity(targets, le -> {
                    if (le.getUniqueId().equals(ctx.actor().getUniqueId())) return false;
                    if (!ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                    if (le instanceof Player tp) {
                        var inv = tp.getInventory();
                        int cur = inv.getHeldItemSlot();
                        var held = inv.getItem(cur);
                        if (held == null || held.getType().isAir()) return false;
                        for (int s = 0; s < 9; s++) {
                            var slotItem = inv.getItem(s);
                            if (s != cur && (slotItem == null || slotItem.getType().isAir())) {
                                inv.setHeldItemSlot(s);
                                return true;
                            }
                        }
                        inv.setHeldItemSlot((cur + 1) % 9);
                        return true;
                    }
                    le.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, dur, 1, false, true, true));
                    return true;
                });
            };
        });

        var redirectAllyDamageRatio = ParamKey.formula("ratio", 0.4).alias("value");
        var redirectAllyDamageMitigate = ParamKey.formula("mitigate", 0.25);
        reg.effect("redirect_ally_damage").describe("Intercept a share of incoming ally damage onto actor")
                .params(redirectAllyDamageRatio, redirectAllyDamageMitigate).shorthand("ratio")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bRatio = redirectAllyDamageRatio.read(node.params(), cctx);
            BoundNumber<VarScope> bMit = redirectAllyDamageMitigate.read(node.params(), cctx);
            return (ctx, _) -> {
                if (ctx.eventDamage() <= 0.0) return 0;
                double ratio = bRatio.evalClamped(ctx.vars(), 0.05, 0.9);
                double mit = bMit.evalClamped(ctx.vars(), 0.0, 0.8);
                double taken = ctx.eventDamage() * ratio;
                ctx.setEventDamage(Math.max(0.0, ctx.eventDamage() - taken));
                double selfDmg = taken * (1.0 - mit);
                Player actor = ctx.actor();
                if (selfDmg > 0.1 && actor.getHealth() > selfDmg + 1.0) {
                    actor.setHealth(Math.max(1.0, actor.getHealth() - selfDmg));
                }
                return 1;
            };
        });

        var launchProjectileSpeed = ParamKey.formula("speed", 1.3, 0.1, 6.0);
        var launchProjectileCharged = ParamKey.bool("charged", false);
        var launchProjectileYield = ParamKey.formula("yield", 0.0).advanced();
        var launchProjectileGravity = ParamKey.bool("gravity", true).advanced();
        reg.effect("launch_projectile").describe("Launch any native Paper Projectile entity resolved via RegistryKey.ENTITY_TYPE")
                .params(launchProjectileSpeed, launchProjectileCharged, launchProjectileYield, launchProjectileGravity, ParamKey.raw("projectile", ParamType.ENTITY_SPEC).required()).shorthand("projectile")
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            Object rawType = pr.raw("projectile", "value");
            BoundValue<Class<? extends Projectile>> projVal = cctx.value(rawType != null ? rawType : "arrow", null, CombatEffects::resolveProjectileClass);
            if (projVal.isConstant() && projVal.constantValue() == null) {
                return CompiledEffect.NOOP;
            }
            BoundNumber<VarScope> bSpeed = launchProjectileSpeed.read(node.params(), cctx);
            boolean charged = launchProjectileCharged.read(node.params(), cctx);
            boolean hasYield = pr.has("yield");
            BoundNumber<VarScope> bYield = launchProjectileYield.read(node.params(), cctx);
            boolean hasGravity = pr.has("gravity");
            boolean gravity = launchProjectileGravity.read(node.params(), cctx);
            return (ctx, _) -> {
                Class<? extends Projectile> projClass = projVal.resolve(ctx);
                if (projClass == null) return 0;
                double speed = bSpeed.eval(ctx.vars());
                Vector vel = ctx.actor().getEyeLocation().getDirection().normalize().multiply(speed);
                Projectile launched = ctx.actor().launchProjectile(projClass, vel);
                if (launched instanceof WitherSkull skull) {
                    skull.setCharged(charged);
                }
                if (launched instanceof Explosive explosive && hasYield) {
                    float yield = (float) Math.max(0.0, bYield.eval(ctx.vars()));
                    explosive.setYield(yield);
                    if (yield <= 0.0f) explosive.setIsIncendiary(false);
                }
                if (hasGravity) {
                    launched.setGravity(gravity);
                }
                return 1;
            };

        });

        var pinToWallDamage = ParamKey.formula("damage", 6.0);
        var pinToWallDuration = ParamKey.ticks("duration", 50L);
        var pinToWallPush = ParamKey.formula("push", 0.9, 0.1, 3.0);
        var pinToWallElement = ParamKey.damageType("element");
        reg.effect("pin_to_wall").describe("Drive target backward; slam & root if obstructed behind")
                .params(pinToWallDamage, pinToWallDuration, pinToWallPush, pinToWallElement)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bDmg = pinToWallDamage.read(node.params(), cctx);
            BoundNumber<VarScope> bRoot = pinToWallDuration.read(node.params(), cctx);
            BoundNumber<VarScope> bPush = pinToWallPush.read(node.params(), cctx);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemVal = pinToWallElement.read(node.params(), cctx);
            int fixedElem = elemVal.isConstant() && elemVal.constantValue() != null ? elemVal.constantValue() : defElem;
            BoundValue<Integer> dynamicElem = elemVal.isConstant() ? null : elemVal;
            String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return (ctx, targets) -> {
                double dmg = bDmg.eval(ctx.vars());
                int root = (int) bRoot.evalTicks(ctx.vars(), 20L);
                double push = bPush.eval(ctx.vars());
                int elem = fixedElem;
                if (dynamicElem != null) {
                    Integer pSlot = dynamicElem.resolve(ctx);
                    elem = pSlot != null ? pSlot : defElem;
                }
                int finalElem = elem;
                Location actorLoc = ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
                Vector dir = actorLoc.getDirection().setY(0.1).normalize();
                Player actor = ctx.actor();
                var services = ctx.services();
                String sTag = ctx.sourceTag();
                int size = targets.singleEntity != null ? 1 : targets.entities == null ? 0 : targets.entities.size();
                int hits = 0;
                for (int i = 0; i < size; i++) {
                    LivingEntity le = targets.singleEntity != null ? targets.singleEntity : targets.entities.get(i);
                    if (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(le)) {
                        var fork = ctx.fork(ctx.triggerKey(), ctx.primaryEntity(), ctx.origin(), true);
                        Vector dirCopy = dir.clone();
                        services.scheduleEntity(le, () -> {
                            if (!le.isValid() || le.isDead()) return;
                            Location behind = le.getLocation().add(dirCopy.getX() * 1.4, dirCopy.getY() * 1.4, dirCopy.getZ() * 1.4);
                            if (behind.getBlock().getType().isSolid() || behind.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                                boolean canDmg = services.canDamageEntity(actor, le);
                                if (!canDmg && !services.canKnockbackEntity(actor, le)) return;
                                le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, root, 6, false, true, true));
                                if (dmg > 0.0 && canDmg) {
                                    services.dealSkillDamage(fork, actor, le, dmg, finalElem, -1, 0.0, skillKey, sTag);
                                }
                            } else if (services.canKnockbackEntity(actor, le)) {
                                le.setVelocity(dirCopy.clone().multiply(push));
                            }
                        });
                        hits++;
                    } else if (le.isValid() && !le.isDead()) {
                        Location behind = le.getLocation().add(dir.getX() * 1.4, dir.getY() * 1.4, dir.getZ() * 1.4);
                        if (behind.getBlock().getType().isSolid() || behind.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                            boolean canDmg = services.canDamageEntity(actor, le);
                            if (!canDmg && !services.canKnockbackEntity(actor, le)) continue;
                            le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, root, 6, false, true, true));
                            if (dmg > 0.0 && canDmg) {
                                services.dealSkillDamage(ctx, actor, le, dmg, finalElem, -1, 0.0, skillKey, sTag);
                            }
                            hits++;
                        } else if (services.canKnockbackEntity(actor, le)) {
                            le.setVelocity(dir.clone().multiply(push));
                            hits++;
                        }
                    }
                }
                return hits;
            };
        });

        var absorbWithResourceRatio = ParamKey.formula("ratio", 2.0, 0.05, 100.0);
        var absorbWithResourcePauseRegen = ParamKey.millis("pause-regen", 0L).advanced();
        var absorbWithResourceClearTag = ParamKey.string("clear-tag", "").advanced();
        var absorbWithResourceStopToggleIfEmpty = ParamKey.bool("stop-toggle-if-empty", false).advanced();
        var resourceKey = ParamKey.resource("resource", "mana");
        reg.effect("absorb_with_resource").describe("Absorb incoming event damage using a dense resource slot")
                .params(absorbWithResourceRatio, absorbWithResourcePauseRegen, absorbWithResourceClearTag, absorbWithResourceStopToggleIfEmpty, resourceKey)
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int resSlot = resourceKey.read(node.params(), cctx);
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber<VarScope> bRatio = absorbWithResourceRatio.read(node.params(), cctx);
            BoundNumber<VarScope> bPauseMs = pr.has("pause-regen") ? absorbWithResourcePauseRegen.read(node.params(), cctx) : BoundNumber.zero();
            CompiledTag clearTag = pr.has("clear-tag") ? pr.tag(absorbWithResourceClearTag.read(node.params(), cctx)) : null;
            boolean stopToggleIfEmpty = absorbWithResourceStopToggleIfEmpty.read(node.params(), cctx);
            WeaveKey skillId = cctx.skillId();
            return (ctx, _) -> {
                double dmg = ctx.eventDamage();
                if (dmg <= 0.0) return 0;
                double ratio = bRatio.eval(ctx.vars());
                if (ratio <= 0.0) return 0;
                double maxCost = dmg * ratio;
                long pauseMs = bPauseMs.evalMillis(ctx.vars(), 0L);
                Player actor = ctx.actor();
                double spent = ctx.services().consumeResource(actor.getUniqueId(), resSlot, maxCost, pauseMs);
                if (spent <= 0.0) {
                    if (clearTag != null) ctx.services().removeEntityTag(actor, clearTag);
                    if (stopToggleIfEmpty && skillId != null) ctx.services().stopSkillToggles(actor, skillId, null);
                    return 0;
                }
                double absorbedFraction = Math.min(1.0, spent / maxCost);
                ctx.setEventDamage(Math.max(0.0, dmg * (1.0 - absorbedFraction)));
                if (ctx.services().resourceBalance(actor.getUniqueId(), resSlot) <= 1e-6) {
                    if (clearTag != null) ctx.services().removeEntityTag(actor, clearTag);
                    if (stopToggleIfEmpty && skillId != null) ctx.services().stopSkillToggles(actor, skillId, null);
                }
                return 1;
            };
        });

        var boostProjectileByResourceMaxCost = ParamKey.formula("max-cost", 10.0, 0.0, 10_000.0);
        var boostProjectileByResourceBonusPerUnit = ParamKey.formula("bonus-per-unit", 0.03, 0.0, 10.0);
        var boostProjectileByResourcePauseRegen = ParamKey.millis("pause-regen", 0L).advanced();
        reg.effect("boost_projectile_by_resource").describe("Spend resource scaled by bow force to boost arrow damage")
                .params(boostProjectileByResourceMaxCost, boostProjectileByResourceBonusPerUnit, boostProjectileByResourcePauseRegen, resourceKey)
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int resSlot = resourceKey.read(node.params(), cctx);
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber<VarScope> bMaxCost = boostProjectileByResourceMaxCost.read(node.params(), cctx);
            BoundNumber<VarScope> bBonusPerUnit = boostProjectileByResourceBonusPerUnit.read(node.params(), cctx);
            BoundNumber<VarScope> bPauseMs = pr.has("pause-regen") ? boostProjectileByResourcePauseRegen.read(node.params(), cctx) : BoundNumber.zero();
            return (ctx, _) -> {
                if (!(ctx.rawEvent() instanceof EntityShootBowEvent bowEvent)) return 0;
                if (!(bowEvent.getProjectile() instanceof AbstractArrow arrow)) return 0;
                double charge = Math.max(0.0, Math.min(1.0, ctx.chargePct()));
                double maxCost = bMaxCost.eval(ctx.vars()) * charge;
                double bonusPerUnit = bBonusPerUnit.eval(ctx.vars());
                if (maxCost <= 0.0 || bonusPerUnit <= 0.0) return 0;
                long pauseMs = bPauseMs.evalMillis(ctx.vars(), 0L);
                double spent = ctx.services().consumeResource(ctx.actor().getUniqueId(), resSlot, maxCost, pauseMs);
                if (spent <= 0.0) return 0;
                arrow.setDamage(arrow.getDamage() * (1.0 + spent * bonusPerUnit));
                return 1;
            };
        });

        var damageArmorAmount = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("damage_armor").describe("Apply extra durability damage to equipped armor pieces via Paper native API")
                .params(damageArmorAmount).shorthand("amount")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bAmt = damageArmorAmount.read(node.params(), cctx);
            return (ctx, targets) -> {
                int amt = bAmt.evalInt(ctx.vars(), 1, 1000);
                Player actor = ctx.actor();
                return ctx.services().forEachEntity(targets, le -> {
                    if (!ctx.services().canDamageEntity(actor, le)) return false;
                    var eq = le.getEquipment();
                    if (eq == null) return false;
                    boolean hit = false;
                    for (EquipmentSlot slot : ARMOR_SLOTS) {
                        ItemStack piece = eq.getItem(slot);
                        if (piece == null || piece.getType().isAir()) continue;
                        if (!(piece.getItemMeta() instanceof Damageable)) continue;
                        le.damageItemStack(slot, amt);
                        hit = true;
                    }
                    return hit;
                });
            };
        });

        reg.effect("cancel_knockback").describe("Suppress incoming knockback for a brief timing window")
                .params(ParamKey.raw("duration", ParamType.DURATION))
                .bind((node, cctx) -> {
            Object rawDur = node.params().get("duration");
            BoundNumber<VarScope> bMs = rawDur != null ? cctx.durationMillis(rawDur, 100L) : BoundNumber.constant(100L);
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 50L);
                ctx.services().grantKnockbackImmunity(ctx.actor().getUniqueId(), ms);
                return 1;
            };
        });
    }

    private void grantShield(com.aether.weave.api.spi.StrandRuntime.WeaveServices services,
                             org.bukkit.entity.LivingEntity le, double amt, double cap, long durTicks) {
        double before = le.getAbsorptionAmount();
        double next = Math.min(cap, Math.max(before, amt));
        double added = Math.max(0.0, next - before);
        le.setAbsorptionAmount(next);
        if (durTicks > 0L && next > 0.0) {
            UUID eid = le.getUniqueId();
            long tok = shieldSeq.incrementAndGet();
            var shieldMap = activeShields.asMap();
            ShieldGrant prev = shieldMap.get(eid);
            double tracked = Math.min(next, (prev != null ? prev.granted() : 0.0) + added);
            if (tracked <= 0.0) tracked = Math.min(next, amt);
            ShieldGrant grant = new ShieldGrant(tok, tracked);
            shieldMap.put(eid, grant);
            services.scheduleEntityLater(le, durTicks, () -> {
                if (!shieldMap.remove(eid, grant)) return;
                if (!le.isValid() || le.isDead()) return;
                double cur = le.getAbsorptionAmount();
                if (cur > 0.0) {
                    le.setAbsorptionAmount(Math.max(0.0, cur - grant.granted()));
                }
            }, () -> shieldMap.remove(eid, grant));
        }
    }


    @SuppressWarnings("unchecked")
    private static @org.jetbrains.annotations.Nullable Class<? extends Projectile> resolveProjectileClass(String raw) {
        if (Bukkit.getServer() == null || raw.isBlank()) return null;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        NamespacedKey key = lower.contains(":") ? NamespacedKey.fromString(lower) : NamespacedKey.minecraft(lower);
        EntityType entityType = key != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE).get(key) : null;
        Class<? extends Entity> entClass = entityType != null ? entityType.getEntityClass() : null;
        return (entClass != null && Projectile.class.isAssignableFrom(entClass)) ? (Class<? extends Projectile>) entClass : null;
    }

}

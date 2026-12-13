package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.ParamSchema;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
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
        reg.registerEffect(new PrimitiveMetadata("damage", Category.EFFECT, "Deal typed damage through DamagePipeline",
                Map.of("amount", ParamSchema.of("string", "Damage formula", true),
                        "element", ParamSchema.of("string", "Damage type ID from stats.yml", false),
                        "source-tag", ParamSchema.of("string", "Re-entrancy source tag", false)), true),
                (node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    BoundNumber bAmt = pr.num("amount", "value", 0.0);
                    int defElem = cctx.defaultDamageTypeSlot();
                    BoundValue<Integer> elemVal = pr.damageType("element", defElem);
                    boolean hasConv = pr.has("convert_element");
                    BoundValue<Integer> convVal = hasConv ? cctx.damageType(pr.raw("convert_element"), -1) : null;
                    BoundNumber bConv = hasConv ? pr.num("convert_ratio", 0.0) : BoundNumber.ZERO;
                    String explicitTag = pr.has("source-tag") ? pr.str("source-tag", "") : null;
                    String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
                    return (ctx, targets) -> {
                        double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                        if (amt <= 0.0) return 0;
                        Integer pSlot = elemVal.resolve(ctx);
                        int primary = pSlot != null ? pSlot : defElem;
                        Integer sSlot = convVal != null ? convVal.resolve(ctx) : null;
                        int secondary = sSlot != null ? sSlot : -1;
                        double convRatio = secondary >= 0 ? bConv.eval(ctx.vars()) : 0.0;
                        String sTag = explicitTag != null ? explicitTag : ctx.sourceTag();
                        return ctx.services().forEachEntity(targets, le -> {
                            boolean isSelf = le.getUniqueId().equals(ctx.actor().getUniqueId());
                            if (!isSelf && !ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                            ctx.services().dealSkillDamage(ctx.actor(), le, amt, primary, secondary, convRatio, skillKey, sTag);
                            return true;
                        });
                    };
                });

        bind(reg, "heal", "Restore health on target entities", (node, cctx) -> {
            BoundNumber bAmt = cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 0.0);
            return (ctx, targets) -> {
                double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                if (amt <= 0.0) return 0;
                return ctx.services().forEachEntity(targets, le -> {
                    double max = RuntimeInvocation.maxHp(le);
                    le.setHealth(Math.min(max, le.getHealth() + amt));
                    return true;
                });
            };
        });

        bind(reg, "lifesteal", "Heal actor by a fraction of event damage", (node, cctx) -> {
            BoundNumber bRatio = cctx.number(node.params().getOrDefault("ratio", node.params().get("value")), 0.1);
            return (ctx, _) -> {
                double heal = Math.max(0.0, ctx.eventDamage() * bRatio.eval(ctx.vars()));
                if (heal <= 0.0) return 0;
                Player actor = ctx.actor();
                actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + heal));
                return 1;
            };
        });

        bind(reg, "shield", "Grant absorption barrier to targets (with optional expiration duration)", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bAmt = cctx.number(p.getOrDefault("amount", p.get("value")), 4.0);
            BoundNumber bCap = cctx.number(p.get("max"), 40.0);
            BoundNumber bDur = p.containsKey("duration") ? cctx.durationTicks(p.get("duration"), 100L) : null;
            return (ctx, targets) -> {
                double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                double cap = Math.max(amt, bCap.eval(ctx.vars()));
                long durTicks = bDur != null ? bDur.evalTicks(ctx.vars(), 20L) : 0L;
                return ctx.services().forEachEntity(targets, le -> {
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
                        ctx.services().scheduleEntityLater(le, durTicks, () -> {
                            if (!shieldMap.remove(eid, grant)) return;
                            if (!le.isValid() || le.isDead()) return;
                            double cur = le.getAbsorptionAmount();
                            if (cur > 0.0) {
                                le.setAbsorptionAmount(Math.max(0.0, cur - grant.granted()));
                            }
                        }, () -> shieldMap.remove(eid, grant));
                    }
                    return true;
                });
            };
        });

        bind(reg, "knockback", "Push target entities away from actor", (node, cctx) -> compileImpulse(node.params(), cctx, false));
        bind(reg, "pull", "Pull target entities toward actor", (node, cctx) -> compileImpulse(node.params(), cctx, true));

        bind(reg, "ignite", "Set target entities on fire", (node, cctx) -> {
            BoundNumber bTicks = cctx.durationTicks(node.params().getOrDefault("duration", node.params().get("value")), 60L);
            BoundNumber bMult = cctx.number(node.params().get("duration_multiplier"), 1.0).clamped(0.1, 10.0);
            return (ctx, targets) -> {
                int ticks = Math.max(1, (int) Math.round(bTicks.evalTicks(ctx.vars(), 20L) * bMult.eval(ctx.vars())));
                return ctx.services().forEachEntity(targets, le -> {
                    if (!ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                    le.setFireTicks(Math.max(le.getFireTicks(), ticks));
                    return true;
                });
            };
        });

        bind(reg, "lightning", "Strike visual lightning on targets", (_, _) -> (ctx, targets) ->
                ctx.services().forEachEntity(targets, le -> {
                    if (!ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                    le.getWorld().strikeLightningEffect(le.getLocation());
                    return true;
                }));

        bind(reg, "evoker_fangs", "Summon owned evoker fangs beneath targets", (_, _) -> (ctx, targets) ->
                ctx.services().forEachEntity(targets, le -> {
                    if (!ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                    EvokerFangs fangs = le.getWorld().spawn(le.getLocation(), EvokerFangs.class);
                    fangs.setOwner(ctx.actor());
                    return true;
                }));

        bind(reg, "sonic_boom", "Emit sonic boom particle and deal typed damage", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bAmt = pr.num("amount", "value", 8.0);
            int trueSlot = cctx.damageTypeSlot("true");
            int fallbackElem = trueSlot >= 0 ? trueSlot : cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemVal = pr.damageType("element", fallbackElem);
            String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return (ctx, targets) -> {
                double amt = Math.max(0.0, bAmt.eval(ctx.vars()));
                Integer pSlot = elemVal.resolve(ctx);
                int elem = pSlot != null ? pSlot : fallbackElem;
                return ctx.services().forEachEntity(targets, le -> {
                    if (!ctx.services().canDamageEntity(ctx.actor(), le)) return false;
                    le.getWorld().spawnParticle(Particle.SONIC_BOOM, le.getEyeLocation(), 1);
                    ctx.services().dealSkillDamage(ctx.actor(), le, amt, elem, -1, 0.0, skillKey, ctx.sourceTag());
                    return true;
                });
            };
        });

        bind(reg, "swap_health", "Swap remaining health percentages between actor and primary target", (_, _) -> (ctx, targets) -> {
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

        bind(reg, "deflect_projectiles", "Slow, reflect, or destroy nearby hostile projectiles", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bRad = cctx.number(p.getOrDefault("radius", p.get("value")), 4.5);
            DeflectMode mode = DeflectMode.parse(String.valueOf(p.getOrDefault("mode", "slow")));
            BoundNumber bMult = cctx.number(p.get("speed-multiplier"), mode.defaultSpeedMultiplier);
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

        bind(reg, "disarm", "Force player target off held slot or weaken non-player mob", (node, cctx) -> {
            BoundNumber bDur = cctx.durationTicks(node.params().get("duration"), 80L);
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

        bind(reg, "redirect_ally_damage", "Intercept a share of incoming ally damage onto actor", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bRatio = cctx.number(p.getOrDefault("ratio", p.get("value")), 0.4);
            BoundNumber bMit = cctx.number(p.get("mitigate"), 0.25);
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

        reg.registerEffect(new PrimitiveMetadata("launch_projectile", Category.EFFECT,
                "Launch any native Paper Projectile entity resolved via RegistryKey.ENTITY_TYPE",
                Map.of("projectile", ParamSchema.of("string", "Vanilla entity type key (e.g. wither_skull, fireball, wind_charge)", true),
                        "speed", ParamSchema.of("string", "Velocity scalar", false),
                        "charged", ParamSchema.of("boolean", "Charged state for wither_skull", false),
                        "yield", ParamSchema.of("string", "Explosion yield for explosive projectiles", false),
                        "gravity", ParamSchema.of("boolean", "Toggle projectile gravity", false)), true),
                (node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    Object rawType = pr.raw("projectile", "value");
                    BoundValue<Class<? extends Projectile>> projVal = cctx.value(rawType != null ? rawType : "arrow", null, CombatEffects::resolveProjectileClass);
                    if (projVal.isConstant() && projVal.constantValue() == null) {
                        return CompiledEffect.NOOP;
                    }
                    BoundNumber bSpeed = pr.num("speed", 1.3).clamped(0.1, 6.0);
                    boolean charged = pr.bool("charged", false);
                    boolean hasYield = pr.has("yield");
                    BoundNumber bYield = pr.num("yield", 0.0);
                    boolean hasGravity = pr.has("gravity");
                    boolean gravity = pr.bool("gravity", true);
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

        bind(reg, "pin_to_wall", "Drive target backward; slam & root if obstructed behind", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bDmg = pr.num("damage", 6.0);
            BoundNumber bRoot = pr.ticks("duration", 50L);
            BoundNumber bPush = pr.num("push", 0.9).clamped(0.1, 3.0);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemVal = pr.damageType("element", defElem);
            String skillKey = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return (ctx, targets) -> {
                double dmg = bDmg.eval(ctx.vars());
                int root = (int) bRoot.evalTicks(ctx.vars(), 20L);
                double push = bPush.eval(ctx.vars());
                Integer pSlot = elemVal.resolve(ctx);
                int elem = pSlot != null ? pSlot : defElem;
                Location actorLoc = ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
                Vector dir = actorLoc.getDirection().setY(0.1).normalize();
                Player actor = ctx.actor();
                String sTag = ctx.sourceTag();
                return ctx.services().forEachEntity(targets, le -> {
                    Location behind = le.getLocation().add(dir.getX() * 1.4, dir.getY() * 1.4, dir.getZ() * 1.4);
                    if (behind.getBlock().getType().isSolid() || behind.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                        boolean canDmg = ctx.services().canDamageEntity(actor, le);
                        if (!canDmg && !ctx.services().canKnockbackEntity(actor, le)) return false;
                        le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, root, 6, false, true, true));
                        if (dmg > 0.0 && canDmg) {
                            ctx.services().dealSkillDamage(actor, le, dmg, elem, -1, 0.0, skillKey, sTag);
                        }
                        return true;
                    }
                    if (ctx.services().canKnockbackEntity(actor, le)) {
                        le.setVelocity(dir.clone().multiply(push));
                        return true;
                    }
                    return false;
                });
            };
        });

        bind(reg, "absorb_with_resource", "Absorb incoming event damage using a dense resource slot", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int resSlot = cctx.resourceSlot(pr.str("resource", "mana"));
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber bRatio = pr.num("ratio", 2.0).clamped(0.05, 100.0);
            BoundNumber bPauseMs = pr.has("pause-regen") ? pr.millis("pause-regen", 0L) : BoundNumber.ZERO;
            CompiledTag clearTag = pr.has("clear-tag") ? pr.tag(pr.str("clear-tag", "")) : null;
            boolean stopToggleIfEmpty = pr.bool("stop-toggle-if-empty", false);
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

        bind(reg, "boost_projectile_by_resource", "Spend resource scaled by bow force to boost arrow damage", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int resSlot = cctx.resourceSlot(pr.str("resource", "mana"));
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber bMaxCost = pr.num("max-cost", 10.0).clamped(0.0, 10_000.0);
            BoundNumber bBonusPerUnit = pr.num("bonus-per-unit", 0.03).clamped(0.0, 10.0);
            BoundNumber bPauseMs = pr.has("pause-regen") ? pr.millis("pause-regen", 0L) : BoundNumber.ZERO;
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

        bind(reg, "damage_armor", "Apply extra durability damage to equipped armor pieces via Paper native API", (node, cctx) -> {
            BoundNumber bAmt = cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 1.0);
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

        bind(reg, "cancel_knockback", "Suppress incoming knockback for a brief timing window", (node, cctx) -> {
            Object rawDur = node.params().get("duration");
            BoundNumber bMs = rawDur != null ? cctx.durationMillis(rawDur, 100L) : BoundNumber.constant(100L);
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 50L);
                ctx.services().grantKnockbackImmunity(ctx.actor().getUniqueId(), ms);
                return 1;
            };
        });
    }

    private static CompiledEffect compileImpulse(Map<String, Object> p, com.aether.weave.api.spi.StrandRuntime.CompileContext cctx, boolean pull) {
        BoundNumber bStrength = cctx.number(p.getOrDefault("strength", p.get("value")), 0.5);
        return (ctx, targets) -> {
            double strength = bStrength.eval(ctx.vars());
            double sign = pull ? -strength : strength;
            Location actorLoc = ctx.actor().getLocation();
            Vector originVec = actorLoc.toVector();
            Vector fallbackDir = actorLoc.getDirection();
            Player actor = ctx.actor();
            return ctx.services().forEachEntity(targets, le -> {
                if (!ctx.services().canKnockbackEntity(actor, le)) return false;
                Vector diff = le.getLocation().toVector().subtract(originVec);
                if (diff.lengthSquared() < 0.001) diff = fallbackDir.clone();
                diff.normalize().multiply(sign);
                diff.setY(Math.max(diff.getY(), 0.2));
                le.setVelocity(le.getVelocity().add(diff));
                return true;
            });
        };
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

    private static void bind(StrandRegistry reg, String id, String desc, EffectCompiler compiler) {
        reg.registerEffect(PrimitiveMetadata.simple(Category.EFFECT, id, desc, true), compiler);
    }
}

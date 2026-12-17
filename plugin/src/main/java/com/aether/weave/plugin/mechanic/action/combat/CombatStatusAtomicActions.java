package com.aether.weave.plugin.mechanic.action.combat;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import org.bukkit.Bukkit;
import org.bukkit.entity.Boss;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;

/** Registers non-Fold atomic combat status/resource effects into {@link StrandRegistry}. */
public final class CombatStatusAtomicActions {

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private CombatStatusAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
        var damageModFactor = ParamKey.formula("factor", 1.0).alias("value");
        reg.effect("damage_mod").describe("Multiply event damage")
                .params(damageModFactor).shorthand("factor")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> factor = damageModFactor.read(node.params(), cctx);
                    return (ctx, _) -> {
                        ctx.setEventDamage(Math.max(0.0, ctx.eventDamage() * factor.eval(ctx.vars())));
                        return 1;
                    };
                });

        reg.effect("cancel").describe("Cancel the current event")
                .bind((_, _) -> (ctx, _) -> {
                    ctx.setCancelled(true);
                    return 1;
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

        reg.effect("swap_health").describe("Swap remaining health percentages between actor and primary target")
                .bind((_, _) -> (ctx, targets) -> {
                    LivingEntity target = targets.singleEntity != null ? targets.singleEntity : ctx.primaryEntity();
                    if (target == null || !target.isValid() || target.isDead() || target instanceof Boss) return 0;
                    if (!Bukkit.isOwnedByCurrentRegion(target) || !ctx.services().canDamageEntity(ctx.actor(), target)) return 0;
                    double aMax = RuntimeInvocation.maxHp(ctx.actor()), tMax = RuntimeInvocation.maxHp(target);
                    double aPct = ctx.actor().getHealth() / aMax, tPct = target.getHealth() / tMax;
                    ctx.actor().setHealth(Math.max(1.0, Math.min(aMax, tPct * aMax)));
                    target.setHealth(Math.max(1.0, Math.min(tMax, aPct * tMax)));
                    return 1;
                });

        var redirectRatio = ParamKey.formula("ratio", 0.4).alias("value");
        var redirectMitigate = ParamKey.formula("mitigate", 0.25);
        reg.effect("redirect_ally_damage").describe("Intercept a share of incoming ally damage onto actor")
                .params(redirectRatio, redirectMitigate).shorthand("ratio")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bRatio = redirectRatio.read(node.params(), cctx);
                    BoundNumber<VarScope> bMit = redirectMitigate.read(node.params(), cctx);
                    return (ctx, _) -> {
                        if (ctx.eventDamage() <= 0.0) return 0;
                        double taken = ctx.eventDamage() * bRatio.evalClamped(ctx.vars(), 0.05, 0.9);
                        ctx.setEventDamage(Math.max(0.0, ctx.eventDamage() - taken));
                        double selfDmg = taken * (1.0 - bMit.evalClamped(ctx.vars(), 0.0, 0.8));
                        Player actor = ctx.actor();
                        if (selfDmg > 0.1 && actor.getHealth() > selfDmg + 1.0) {
                            actor.setHealth(Math.max(1.0, actor.getHealth() - selfDmg));
                        }
                        return 1;
                    };
                });

        var absorbRatio = ParamKey.formula("ratio", 2.0, 0.05, 100.0);
        var absorbCostPerDmg = ParamKey.formula("cost-per-damage", 0.0, 0.0, 100.0).advanced();
        var absorbPause = ParamKey.millis("pause-regen", 0L).advanced();
        var absorbClearTag = ParamKey.string("clear-tag", "").advanced();
        var absorbStopToggle = ParamKey.bool("stop-toggle-if-empty", false).advanced();
        var resourceKey = ParamKey.resource("resource", "mana");
        reg.effect("absorb_with_resource").describe("Absorb incoming event damage using a dense resource slot")
                .params(absorbRatio, absorbCostPerDmg, absorbPause, absorbClearTag, absorbStopToggle, resourceKey)
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    int resSlot = resourceKey.read(node.params(), cctx);
                    if (resSlot < 0) return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bRatio = absorbRatio.read(node.params(), cctx);
                    boolean hasCostPerDmg = pr.has("cost-per-damage");
                    BoundNumber<VarScope> bCostPerDmg = hasCostPerDmg ? absorbCostPerDmg.read(node.params(), cctx) : BoundNumber.zero();
                    BoundNumber<VarScope> bPauseMs = pr.has("pause-regen") ? absorbPause.read(node.params(), cctx) : BoundNumber.zero();
                    CompiledTag clearTag = pr.has("clear-tag") ? pr.tag(absorbClearTag.read(node.params(), cctx)) : null;
                    boolean stopToggleIfEmpty = absorbStopToggle.read(node.params(), cctx);
                    WeaveKey skillId = cctx.skillId();
                    return (ctx, _) -> {
                        double dmg = ctx.eventDamage(), ratio = bRatio.eval(ctx.vars());
                        if (dmg <= 0.0 || ratio <= 0.0) return 0;
                        Player actor = ctx.actor();
                        long pauseMs = bPauseMs.evalMillis(ctx.vars(), 0L);
                        double maxCost;
                        double maxAbsorbFraction;
                        if (hasCostPerDmg) {
                            double cpd = bCostPerDmg.eval(ctx.vars());
                            if (cpd <= 0.0) return 0;
                            maxAbsorbFraction = Math.min(1.0, ratio);
                            maxCost = dmg * maxAbsorbFraction * cpd;
                        } else {
                            maxAbsorbFraction = 1.0;
                            maxCost = dmg * ratio;
                        }
                        double spent = ctx.services().consumeResource(actor.getUniqueId(), resSlot, maxCost, pauseMs);
                        if (spent <= 0.0) {
                            if (clearTag != null) ctx.services().removeEntityTag(actor, clearTag);
                            if (stopToggleIfEmpty && skillId != null) ctx.services().stopSkillToggles(actor, skillId, null);
                            return 0;
                        }
                        double absorbedFraction = maxAbsorbFraction * Math.min(1.0, spent / maxCost);
                        ctx.setEventDamage(Math.max(0.0, dmg * (1.0 - absorbedFraction)));
                        if (ctx.services().resourceBalance(actor.getUniqueId(), resSlot) <= 1e-6) {
                            if (clearTag != null) ctx.services().removeEntityTag(actor, clearTag);
                            if (stopToggleIfEmpty && skillId != null) ctx.services().stopSkillToggles(actor, skillId, null);
                        }
                        return 1;
                    };
                });

        var damageArmorAmt = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("damage_armor").describe("Apply extra durability damage to equipped armor pieces via Paper native API")
                .params(damageArmorAmt).shorthand("amount")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bAmt = damageArmorAmt.read(node.params(), cctx);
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
                                if (piece == null || piece.getType().isAir() || !(piece.getItemMeta() instanceof Damageable)) continue;
                                le.damageItemStack(slot, amt);
                                hit = true;
                            }
                            return hit;
                        });
                    };
                });
    }
}

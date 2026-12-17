package com.aether.weave.plugin.mechanic.action.utility;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.LingeringPotionSplashEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Registers non-Fold atomic potion/splash/cloud/tag-spread effects into {@link StrandRegistry}
 * (Fold-native {@code tag}, {@code potion}, {@code cleanse_debuffs}, {@code cleanse_curses} live in {@code FoldRegistry}).
 */
public final class PotionAndTagAtomicActions {

    private PotionAndTagAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
        var extendPotionsMultiplier = ParamKey.formula("multiplier", 1.25).alias("value");
        reg.effect("extend_potions").describe("Scale duration of active finite potion effects")
                .params(extendPotionsMultiplier).shorthand("multiplier")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bMult = extendPotionsMultiplier.read(node.params(), cctx);
                    return (ctx, targets) -> {
                        double mult = bMult.eval(ctx.vars());
                        return ctx.services().forEachEntity(targets, le -> {
                            int changed = 0;
                            for (PotionEffect e : le.getActivePotionEffects()) {
                                if (e.getDuration() > 0 && e.getDuration() < 20 * 600) {
                                    le.addPotionEffect(new PotionEffect(e.getType(), (int) (e.getDuration() * mult),
                                            e.getAmplifier(), e.isAmbient(), e.hasParticles(), e.hasIcon()));
                                    changed++;
                                }
                            }
                            return changed > 0;
                        });
                    };
                });

        var spreadTagTag = ParamKey.string("tag", "state.plague").alias("value");
        var spreadTagRadius = ParamKey.formula("radius", 5.0, 1.0, 12.0);
        var spreadTagMax = ParamKey.formula("max", 8.0, 1.0, 24.0);
        var spreadTagDuration = ParamKey.ticks("duration", 100L);
        reg.effect("spread_tag").describe("Propagate a hierarchical tag to nearby enemy entities")
                .params(spreadTagTag, spreadTagRadius, spreadTagMax, spreadTagDuration).shorthand("tag")
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    CompiledTag compiled = pr.tag(spreadTagTag.read(node.params(), cctx));
                    BoundNumber<VarScope> bRad = spreadTagRadius.read(node.params(), cctx);
                    BoundNumber<VarScope> bMax = spreadTagMax.read(node.params(), cctx);
                    BoundNumber<VarScope> bDur = spreadTagDuration.read(node.params(), cctx);
                    return (ctx, _) -> {
                        Location center = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                                : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                        List<LivingEntity> near = ctx.services().queryEntitiesInSphere(
                                ctx.actor(), center, bRad.eval(ctx.vars()), TeamFilter.ENEMY, true,
                                (int) Math.round(bMax.eval(ctx.vars())), TargetSort.NEAREST);
                        long dur = bDur.evalTicks(ctx.vars(), 20L);
                        int spread = 0;
                        for (LivingEntity le : near) {
                            if (le.equals(ctx.primaryEntity())) continue;
                            ctx.services().applyEntityTag(le, compiled, dur, "weave");
                            spread++;
                        }
                        return spread;
                    };
                });

        var scaleCloudDurationMult = ParamKey.formula("duration-mult", 1.0, 0.1, 5.0).alias("value");
        var scaleCloudOnUseMult = ParamKey.formula("on-use-mult", 1.0, 0.0, 5.0);
        reg.effect("scale_cloud_duration").describe("Scale lingering AreaEffectCloud duration and per-use decay")
                .params(scaleCloudDurationMult, scaleCloudOnUseMult).shorthand("duration-mult")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bDurMult = scaleCloudDurationMult.read(node.params(), cctx);
                    BoundNumber<VarScope> bOnUseMult = scaleCloudOnUseMult.read(node.params(), cctx);
                    return (ctx, _) -> {
                        if (!(ctx.rawEvent() instanceof LingeringPotionSplashEvent lpse)) return 0;
                        AreaEffectCloud cloud = lpse.getAreaEffectCloud();
                        double durMult = bDurMult.eval(ctx.vars()), onUseMult = bOnUseMult.eval(ctx.vars());
                        Runnable mutate = () -> {
                            if (!cloud.isValid()) return;
                            if (Math.abs(durMult - 1.0) > 1e-4) {
                                cloud.setDuration(Math.max(20, Math.min(20 * 300, (int) Math.round(cloud.getDuration() * durMult))));
                            }
                            if (Math.abs(onUseMult - 1.0) > 1e-4) {
                                cloud.setDurationOnUse((int) Math.round(cloud.getDurationOnUse() * onUseMult));
                            }
                        };
                        if (Bukkit.isOwnedByCurrentRegion(cloud)) mutate.run();
                        else ctx.services().scheduleEntity(cloud, mutate);
                        return 1;
                    };
                });

        var perAlly = ParamKey.formula("per-ally", 0.10, 0.0, 2.0);
        var maxBonus = ParamKey.formula("max-bonus", 0.60, 0.0, 5.0);
        reg.effect("extend_splash_by_allies").describe("Extend newly applied beneficial splash potion effects per affected ally")
                .params(perAlly, maxBonus)
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bPerAlly = perAlly.read(node.params(), cctx);
                    BoundNumber<VarScope> bMaxBonus = maxBonus.read(node.params(), cctx);
                    return (ctx, _) -> {
                        if (!(ctx.rawEvent() instanceof PotionSplashEvent pse)) return 0;
                        Player actor = ctx.actor();
                        int allyCount = 0;
                        List<LivingEntity> recipients = null;
                        for (LivingEntity le : pse.getAffectedEntities()) {
                            if (pse.getIntensity(le) <= 0.0) continue;
                            boolean isSelf = le.getUniqueId().equals(actor.getUniqueId());
                            if (isSelf || ctx.services().isAllyEntity(actor, le)) {
                                if (!isSelf) allyCount++;
                                if (recipients == null) recipients = new ArrayList<>(4);
                                recipients.add(le);
                            }
                        }
                        if (allyCount <= 0 || recipients == null || recipients.isEmpty()) return 0;
                        double bonus = Math.min(bMaxBonus.eval(ctx.vars()), allyCount * bPerAlly.eval(ctx.vars()));
                        if (bonus <= 1e-4) return 0;
                        double mult = 1.0 + bonus;
                        int scheduled = 0;
                        for (LivingEntity recipient : recipients) {
                            if (!Bukkit.isOwnedByCurrentRegion(recipient)) continue;
                            Map<PotionEffectType, Integer> before = new HashMap<>();
                            for (PotionEffect pe : recipient.getActivePotionEffects()) {
                                if (pe.getType().getEffectCategory() == PotionEffectType.Category.BENEFICIAL) {
                                    before.put(pe.getType(), pe.getDuration());
                                }
                            }
                            ctx.services().scheduleEntityLater(recipient, 1L, () -> {
                                if (!recipient.isValid() || recipient.isDead()) return;
                                for (PotionEffect pe : List.copyOf(recipient.getActivePotionEffects())) {
                                    if (pe.getDuration() <= 0 || pe.isInfinite()) continue;
                                    if (pe.getType().getEffectCategory() != PotionEffectType.Category.BENEFICIAL) continue;
                                    if (pe.getDuration() > before.getOrDefault(pe.getType(), 0)) {
                                        recipient.addPotionEffect(pe.withDuration(Math.max(1, (int) Math.round(pe.getDuration() * mult))));
                                    }
                                }
                            });
                            scheduled++;
                        }
                        return scheduled;
                    };
                });
    }
}

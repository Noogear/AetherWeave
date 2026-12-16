package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.text.CuePriority;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.WeaveCapabilities.FxPointBudget;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CoreEffect;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Registers all built-in delivery carrier compilers ({@code instant}, {@code projectile}, {@code zone}, {@code beam}).
 */
public final class BuiltinDeliveries {

    private BuiltinDeliveries() {}

    public static void registerAll(StrandRegistry reg) {
        reg.delivery("instant").describe("Immediate target resolution")
                .bind((_, _) -> (ctx, targeter, effects, after) -> {
            TargetSet bundle = targeter.resolve(ctx, ctx.origin());
            int hits = BehaviorPlanCompiler.executeAll(effects, ctx, bundle);
            if (after.length > 0 && hits > 0) {
                ctx.setTargetCount(Math.max(bundle.entityCount(), bundle.blockCount()));
                BehaviorPlanCompiler.executeAll(after, ctx, bundle);
            }
            return hits;

        });

        var projectileSpeed = ParamKey.formula("speed", 1.5, 0.4, 4.0);
        var projectileRange = ParamKey.formula("range", 24.0, 2.0, 64.0);
        var projectileCount = ParamKey.formula("count", 1.0, 1.0, 9.0);
        var projectileSpreadAngle = ParamKey.formula("spread-angle", 10.0);
        var projectilePierce = ParamKey.formula("pierce", 0.0, 0.0, Double.POSITIVE_INFINITY);
        var projectileHoming = ParamKey.bool("homing", false);
        var projectileAugmentChainBounces = ParamKey.formula("augment_chain_bounces", 0.0, 0.0, 12.0).advanced();
        var projectileAugmentChainRadius = ParamKey.formula("augment_chain_radius", 5.0, 1.0, 24.0).advanced();
        var projectileExpandAoe = ParamKey.bool("expand_aoe", false).advanced();
        var projectileExpandAoeRadius = ParamKey.formula("expand_aoe_radius", 3.0, 1.0, 12.0).advanced();
        var projectileParticle = ParamKey.particle("particle", Particle.SNOWFLAKE);
        reg.delivery("projectile").describe("Region-stepped virtual projectile")
                .params(projectileSpeed, projectileRange, projectileCount, projectileSpreadAngle, projectilePierce, projectileHoming, projectileAugmentChainBounces, projectileAugmentChainRadius, projectileExpandAoe, projectileExpandAoeRadius, projectileParticle)
                .bind((spec, cctx) -> {
            BoundNumber<VarScope> bSpeed = projectileSpeed.read(spec.params(), cctx);
            BoundNumber<VarScope> bRange = projectileRange.read(spec.params(), cctx);
            BoundNumber<VarScope> bCount = projectileCount.read(spec.params(), cctx);
            BoundNumber<VarScope> bSpread = projectileSpreadAngle.read(spec.params(), cctx);
            BoundNumber<VarScope> bPierce = projectilePierce.read(spec.params(), cctx);
            boolean homing = projectileHoming.read(spec.params(), cctx);
            BoundNumber<VarScope> bChain = projectileAugmentChainBounces.read(spec.params(), cctx);
            BoundNumber<VarScope> bChainRad = projectileAugmentChainRadius.read(spec.params(), cctx);
            boolean expandAoe = projectileExpandAoe.read(spec.params(), cctx);
            BoundNumber<VarScope> bAoeRad = projectileExpandAoeRadius.read(spec.params(), cctx);
            BoundValue<Particle> trailVal = projectileParticle.read(spec.params(), cctx);
            FxPointBudget boundBudget = cctx.capability(FxPointBudget.class);
            return (ctx, _, effects, _) -> {
                double speed = bSpeed.eval(ctx.vars());
                double range = bRange.eval(ctx.vars());
                int count = (int) Math.round(bCount.eval(ctx.vars()));
                double spreadDeg = bSpread.eval(ctx.vars());
                int pierce = (int) Math.round(bPierce.eval(ctx.vars()));
                int chainBounces = (int) Math.round(bChain.eval(ctx.vars()));
                double chainRadius = bChainRad.eval(ctx.vars());
                double aoeRadius = expandAoe ? bAoeRad.eval(ctx.vars()) : 0.0;
                Particle trail = trailVal.resolve(ctx);
                if (trail == null) trail = Particle.CRIT;
                FxPointBudget fx = boundBudget != null ? boundBudget : ctx.services().capabilityOrNull(FxPointBudget.class);
                Location eye = ctx.actor().getEyeLocation();
                Vector baseDir = eye.getDirection().normalize();
                InvocationContext snapshotCtx = ctx.fork("projectile_hit", null, eye, true);
                for (int i = 0; i < count; i++) {
                    double offsetDeg = count == 1 ? 0.0 : (i - (count - 1) * 0.5) * spreadDeg;
                    Vector dir = rotateY(baseDir.clone(), Math.toRadians(offsetDeg));
                    stepProjectile(snapshotCtx, fx, eye.clone().add(dir.getX() * 0.8, dir.getY() * 0.8, dir.getZ() * 0.8),
                            dir, speed, range, 0.0, pierce, homing, chainBounces, chainRadius, aoeRadius, trail, new HashSet<>(), effects);
                }
                return 1;
            };

        });

        var zoneRadius = ParamKey.formula("radius", 4.0, 1.0, 16.0);
        var zoneDuration = ParamKey.ticks("duration", 80L);
        var zonePeriod = ParamKey.ticks("period", 20L);
        var zoneTeam = ParamKey.enumOf("team", TeamFilter.class, TeamFilter.ENEMY);
        var zoneParticle = ParamKey.particle("particle", Particle.END_ROD);
        reg.delivery("zone").describe("Region-scheduled persistent area zone")
                .params(zoneRadius, zoneDuration, zonePeriod, zoneTeam, zoneParticle)
                .bind((spec, cctx) -> {
            BoundNumber<VarScope> bRadius = zoneRadius.read(spec.params(), cctx);
            BoundNumber<VarScope> bDuration = zoneDuration.read(spec.params(), cctx);
            BoundNumber<VarScope> bPeriod = zonePeriod.read(spec.params(), cctx);
            int hardMax = cctx.hardMaxEntities();
            BoundValue<Particle> ringVal = zoneParticle.read(spec.params(), cctx);
            TeamFilter team = zoneTeam.read(spec.params(), cctx);
            FxPointBudget boundBudget = cctx.capability(FxPointBudget.class);
            return (ctx, _, effects, _) -> {
                Location center = (ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation() : ctx.actor().getLocation()).clone();
                double radius = bRadius.eval(ctx.vars());
                long duration = bDuration.evalTicks(ctx.vars(), 10L);
                long period = bPeriod.evalTicks(ctx.vars(), 5L);
                int pulses = Math.max(1, (int) (duration / period));
                Particle ring = ringVal.resolve(ctx);
                if (ring == null) ring = Particle.CRIT;
                final Particle finalRing = ring;
                FxPointBudget fx = boundBudget != null ? boundBudget : ctx.services().capabilityOrNull(FxPointBudget.class);
                InvocationContext frozen = ctx.fork("zone_tick", null, center, true);
                Player actor = ctx.actor();
                for (int i = 0; i < pulses; i++) {
                    long delay = Math.max(1L, i * period);
                    ctx.services().scheduleLocationLater(center, delay, () -> {
                        if (center.getWorld() == null || !actor.isOnline()) return;
                        int pts = fx != null ? fx.allocate(CuePriority.LOW, 14, System.currentTimeMillis() / 50L) : 14;
                        if (pts > 0 && finalRing.getDataType() == Void.class) {
                            for (int k = 0; k < pts; k++) {
                                double a = (Math.PI * 2.0 * k) / pts;
                                center.getWorld().spawnParticle(finalRing, center.getX() + Math.cos(a) * radius,
                                        center.getY() + 0.15, center.getZ() + Math.sin(a) * radius, 1, 0, 0, 0, 0);
                            }
                        }
                        List<LivingEntity> ents = frozen.services().queryEntitiesInSphere(actor, center, radius, team, false, hardMax, TargetSort.NEAREST);
                        if (!ents.isEmpty()) {
                            TargetSet tb = new TargetSet();
                            tb.entities = ents;
                            tb.location = center;
                            BehaviorPlanCompiler.executeAll(effects, frozen.fork("zone_tick", null, center, false), tb);
                        }
                    });
                }
                return 1;
            };

        });

        var beamRange = ParamKey.formula("range", 18.0);
        var beamAugmentChainBounces = ParamKey.formula("augment_chain_bounces", 0.0, 0.0, 12.0).advanced();
        var beamAugmentChainRadius = ParamKey.formula("augment_chain_radius", 5.0, 1.0, 24.0).advanced();
        var beamExpandAoe = ParamKey.bool("expand_aoe", false).advanced();
        var beamExpandAoeRadius = ParamKey.formula("expand_aoe_radius", 3.0, 1.0, 12.0).advanced();
        reg.delivery("beam").describe("Instant piercing raycast beam")
                .params(beamRange, beamAugmentChainBounces, beamAugmentChainRadius, beamExpandAoe, beamExpandAoeRadius, ParamKey.raw("particle", ParamType.PARTICLE))
                .bind((spec, cctx) -> {
            ParamReader pr = cctx.params(spec.params());
            double maxRay = Math.max(2.0, cctx.raycastMaxDistance());
            BoundNumber<VarScope> bRange = beamRange.read(spec.params(), cctx).clamped(2.0, maxRay);
            BoundNumber<VarScope> bChain = beamAugmentChainBounces.read(spec.params(), cctx);
            BoundNumber<VarScope> bChainRad = beamAugmentChainRadius.read(spec.params(), cctx);
            boolean expandAoe = beamExpandAoe.read(spec.params(), cctx);
            BoundNumber<VarScope> bAoeRad = beamExpandAoeRadius.read(spec.params(), cctx);
            Object rawPts = bRange.isConstant() ? (int) (bRange.constantValue() * 2.0) : "(" + spec.params().get("range") + ") * 2";
            CompiledCueBatch beamCue = cctx.cues(List.of(new CueSpec(CueKind.PARTICLE, Map.of(
                    "shape", "line", "type", pr.str("particle", "END_ROD"), "points", rawPts), CuePriority.NORMAL)));
            return (ctx, _, effects, after) -> {
                double range = bRange.eval(ctx.vars());
                Location start = ctx.actor().getEyeLocation();
                Vector dir = start.getDirection().normalize();
                double stepX = dir.getX() * 0.6;
                double stepY = dir.getY() * 0.6;
                double stepZ = dir.getZ() * 0.6;
                Set<UUID> seen = new HashSet<>();
                List<LivingEntity> hits = new ArrayList<>();
                Location cursor = start.clone();
                for (double d = 0.6; d <= range; d += 0.6) {
                    cursor.add(stepX, stepY, stepZ);
                    if (!cursor.isChunkLoaded() || (CoreEffect.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(cursor))) break;
                    if (cursor.getBlock().getType().isSolid()) break;
                    for (Entity e : cursor.getWorld().getNearbyEntities(cursor, 0.7, 0.7, 0.7)) {
                        if (e instanceof LivingEntity le && !le.getUniqueId().equals(ctx.actor().getUniqueId())
                                && seen.add(le.getUniqueId()) && ctx.services().canDamageEntity(ctx.actor(), le)) {
                            hits.add(le);
                        }
                    }
                }
                Location end = cursor;
                ctx.services().playCues(beamCue, start, ctx.actor(), end, ctx);
                if (hits.isEmpty()) return 0;
                if (expandAoe) {
                    double aoeR = bAoeRad.eval(ctx.vars());
                    for (LivingEntity seed : List.copyOf(hits)) {
                        for (LivingEntity near : ctx.services().queryEntitiesInSphere(ctx.actor(), seed.getLocation(), aoeR, TeamFilter.ENEMY, false, 8, TargetSort.NEAREST)) {
                            if (seen.add(near.getUniqueId())) hits.add(near);
                        }
                    }
                }
                int chainBounces = (int) Math.round(bChain.eval(ctx.vars()));
                if (chainBounces > 0) {
                    double chainR = bChainRad.eval(ctx.vars());
                    LivingEntity last = hits.getLast();
                    for (int b = 0; b < chainBounces; b++) {
                        LivingEntity next = ctx.services().findNearestEnemy(ctx.actor(), last.getLocation(), chainR, seen);
                        if (next == null) break;
                        seen.add(next.getUniqueId());
                        hits.add(next);
                        last = next;
                    }
                }
                TargetSet tb = new TargetSet();
                tb.entities = hits;
                tb.location = end;
                int count = BehaviorPlanCompiler.executeAll(effects, ctx, tb);
                if (after.length > 0 && count > 0) {
                    ctx.setTargetCount(hits.size());
                    BehaviorPlanCompiler.executeAll(after, ctx, tb);
                }
                return count;
            };

        });
    }

    private static void stepProjectile(
            InvocationContext baseCtx,
            @org.jetbrains.annotations.Nullable FxPointBudget fx,
            Location pos,
            Vector dir,
            double speed,
            double maxRange,
            double traveled,
            int pierceLeft,
            boolean homing,
            int chainBounces,
            double chainRadius,
            double aoeRadius,
            Particle trail,
            Set<UUID> hitIds,
            CompiledEffect[] onHit
    ) {
        Player actor = baseCtx.actor();
        if (traveled >= maxRange || pos.getWorld() == null || !actor.isOnline()) return;
        baseCtx.services().runHereOrAtLocation(pos, () -> {
            if (pos.getBlock().getType().isSolid()) return;
            int pts = fx != null ? fx.allocate(CuePriority.NORMAL, 1, baseCtx.currentTick()) : 1;
            if (pts > 0 && trail.getDataType() == Void.class) {
                pos.getWorld().spawnParticle(trail, pos, 1, 0, 0, 0, 0);
            }
            Vector nextDir = dir;
            if (homing) {
                LivingEntity nearest = baseCtx.services().findNearestEnemy(actor, pos, 6.0, hitIds);
                if (nearest != null) {
                    Vector toTarget = nearest.getEyeLocation().toVector().subtract(pos.toVector()).normalize();
                    nextDir = dir.clone().multiply(0.85).add(toTarget.multiply(0.15)).normalize();
                }
            }
            int remaining = pierceLeft;
            for (Entity e : pos.getWorld().getNearbyEntities(pos, 0.75, 0.75, 0.75)) {
                if (!(e instanceof LivingEntity le) || le.getUniqueId().equals(actor.getUniqueId())) continue;
                if (!hitIds.add(le.getUniqueId())) continue;
                if (!baseCtx.services().canDamageEntity(actor, le)) continue;
                TargetSet tb;
                if (aoeRadius > 0.0 || chainBounces > 0) {
                    List<LivingEntity> list = new ArrayList<>();
                    Set<UUID> impactSeen = new HashSet<>();
                    list.add(le);
                    impactSeen.add(le.getUniqueId());
                    if (aoeRadius > 0.0) {
                        for (LivingEntity near : baseCtx.services().queryEntitiesInSphere(actor, le.getLocation(), aoeRadius, TeamFilter.ENEMY, false, 8, TargetSort.NEAREST)) {
                            if (impactSeen.add(near.getUniqueId())) list.add(near);
                        }
                    }
                    if (chainBounces > 0) {
                        LivingEntity cursor = le;
                        for (int b = 0; b < chainBounces; b++) {
                            LivingEntity next = baseCtx.services().findNearestEnemy(actor, cursor.getLocation(), chainRadius, impactSeen);
                            if (next == null) break;
                            impactSeen.add(next.getUniqueId());
                            list.add(next);
                            cursor = next;
                        }
                    }
                    tb = new TargetSet();
                    tb.entities = list;
                    tb.location = le.getLocation();
                } else {
                    tb = TargetSet.ofEntity(le);
                }
                InvocationContext hitCtx = baseCtx.fork("projectile_hit", le, le.getLocation(), false);
                BehaviorPlanCompiler.executeAll(onHit, hitCtx, tb);
                if (remaining <= 0) return;
                remaining--;
            }
            Location next = pos.clone().add(nextDir.clone().multiply(speed));
            int finalPierce = remaining;
            Vector finalDir = nextDir;
            baseCtx.services().scheduleLocationLater(next, 1L, () -> stepProjectile(
                    baseCtx, fx, next, finalDir, speed, maxRange, traveled + speed, finalPierce, homing, chainBounces, chainRadius, aoeRadius, trail, hitIds, onHit));
        });
    }

    private static Vector rotateY(Vector v, double rad) {
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        return new Vector(v.getX() * cos - v.getZ() * sin, v.getY(), v.getX() * sin + v.getZ() * cos);
    }
}

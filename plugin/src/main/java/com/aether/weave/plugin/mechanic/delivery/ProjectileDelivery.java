package com.aether.weave.plugin.mechanic.delivery;

import com.aether.math.bound.BoundNumber;
import com.aether.text.CuePriority;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldDeliveryType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.WeaveSpecs.DeliverySpec;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.api.spi.WeaveCapabilities.FxPointBudget;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.PaperFoldRuntimeContext;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;

import static com.aether.weave.plugin.mechanic.delivery.DeliveryParamHelper.*;

/**
 * Paper Folia-safe region-stepped virtual projectile delivery supporting Loom
 * {@code split_bonus}, {@code pierce_bonus}, {@code homing}, {@code expand_aoe}, and {@code chain} patches.
 */
public final class ProjectileDelivery {

    public record Compiled(
            BoundNumber<VarScope> speed,
            BoundNumber<VarScope> range,
            BoundNumber<VarScope> count,
            int splitBonus,
            BoundNumber<VarScope> spreadDeg,
            BoundNumber<VarScope> pierce,
            int pierceBonus,
            boolean homing,
            BoundNumber<VarScope> chainBounces,
            BoundNumber<VarScope> chainRadius,
            boolean expandAoe,
            BoundNumber<VarScope> aoeRadius,
            Particle trail,
            @Nullable FxPointBudget boundBudget
    ) {}

    private ProjectileDelivery() {}

    public static void register(FoldRegistry reg) {
        reg.registerDelivery(new FoldDeliveryType(
                "projectile", List.of(), "Region-stepped virtual projectile",
                ProjectileDelivery::compile,
                ProjectileDelivery::deliver
        ), "aetherweave:paper", FoldRegistry.PRIORITY_PAPER);
    }

    private static Compiled compile(DeliverySpec spec, Map<String, Double> t1, FoldCompileContext ctx) {
        PaperFoldCompileSupport sup = asSupport(ctx);
        Map<String, Object> p = spec.params();
        FxPointBudget budget = (sup != null && sup.services() != null)
                ? sup.services().capabilityOrNull(FxPointBudget.class) : null;
        return new Compiled(
                bindNum(sup, t1, p.get("speed"), 1.5),
                bindNum(sup, t1, p.get("range"), 24.0),
                bindNum(sup, t1, p.get("count"), 1.0),
                intParam(p, "split_bonus", 0),
                bindNum(sup, t1, first(p, "spread-angle", "spread_angle"), 10.0),
                bindNum(sup, t1, p.get("pierce"), 0.0),
                intParam(p, "pierce_bonus", 0),
                boolParam(p, "homing", false),
                bindNum(sup, t1, p.get("augment_chain_bounces"), 0.0),
                bindNum(sup, t1, p.get("augment_chain_radius"), 5.0),
                boolParam(p, "expand_aoe", false),
                bindNum(sup, t1, p.get("expand_aoe_radius"), 3.0),
                particleParam(p, Particle.SNOWFLAKE),
                budget
        );
    }

    private static void deliver(
            FoldRuntimeContext rctx,
            @Nullable Object compiledObj,
            boolean hasAnchorSpawn,
            CompiledTriggerHandler body,
            double[] dConsts,
            int[] iConsts
    ) {
        if (!(rctx instanceof PaperFoldRuntimeContext ctx) || !(compiledObj instanceof Compiled c)) {
            body.execute(rctx, dConsts, iConsts);
            return;
        }
        double speed = evalDouble(ctx, c.speed(), 0.4, 4.0);
        double maxRange = evalDouble(ctx, c.range(), 2.0, 64.0);
        int count = Math.max(1, Math.min(9, (int) Math.round(evalDouble(ctx, c.count(), 1.0, 9.0)) + c.splitBonus()));
        double spreadDeg = evalDouble(ctx, c.spreadDeg(), 0.0, 180.0);
        int pierce = Math.max(0, (int) Math.round(evalDouble(ctx, c.pierce(), 0.0, 64.0)) + c.pierceBonus());
        int chainBounces = Math.max(0, (int) Math.round(evalDouble(ctx, c.chainBounces(), 0.0, 12.0)));
        double chainRadius = evalDouble(ctx, c.chainRadius(), 1.0, 24.0);
        double aoeRadius = c.expandAoe() ? evalDouble(ctx, c.aoeRadius(), 1.0, 12.0) : 0.0;

        Player actor = ctx.actor();
        PlayerSession session = ctx.session();
        WeaveRegistrySnapshot snap = ctx.snapshot();
        FoldRuntime runtime = ctx.runtime();
        WeaveServices services = ctx.services();
        FxPointBudget fx = c.boundBudget() != null ? c.boundBudget() : services.capabilityOrNull(FxPointBudget.class);
        Location eye = actor.getEyeLocation();
        Vector baseDir = eye.getDirection().normalize();
        ctx.recordAction();

        for (int i = 0; i < count; i++) {
            double offsetDeg = count == 1 ? 0.0 : (i - (count - 1) * 0.5) * spreadDeg;
            Vector dir = rotateY(baseDir.clone(), Math.toRadians(offsetDeg));
            Location start = eye.clone().add(dir.getX() * 0.8, dir.getY() * 0.8, dir.getZ() * 0.8);
            stepProjectile(runtime, services, actor, session, snap, fx, start, dir,
                    speed, maxRange, 0.0, pierce, c.homing(), chainBounces, chainRadius, aoeRadius,
                    c.trail(), new HashSet<>(), body, dConsts, iConsts);
        }
    }

    private static void stepProjectile(
            FoldRuntime runtime,
            WeaveServices services,
            Player actor,
            PlayerSession session,
            WeaveRegistrySnapshot snap,
            @Nullable FxPointBudget fx,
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
            CompiledTriggerHandler body,
            double[] dConsts,
            int[] iConsts
    ) {
        if (traveled >= maxRange || pos.getWorld() == null || !actor.isOnline()) return;
        services.runHereOrAtLocation(pos, () -> {
            if (pos.getBlock().getType().isSolid()) return;
            int pts = fx != null ? fx.allocate(CuePriority.NORMAL, 1, session.currentTick()) : 1;
            if (pts > 0 && trail != null && trail.getDataType() == Void.class) {
                pos.getWorld().spawnParticle(trail, pos, 1, 0, 0, 0, 0);
            }
            Vector nextDir = dir;
            if (homing) {
                LivingEntity nearest = services.findNearestEnemy(actor, pos, 6.0, hitIds);
                if (nearest != null) {
                    Vector toTarget = nearest.getEyeLocation().toVector().subtract(pos.toVector()).normalize();
                    nextDir = dir.clone().multiply(0.85).add(toTarget.multiply(0.15)).normalize();
                }
            }
            int remaining = pierceLeft;
            for (Entity e : pos.getWorld().getNearbyEntities(pos, 0.75, 0.75, 0.75)) {
                if (!(e instanceof LivingEntity le) || le.getUniqueId().equals(actor.getUniqueId())) continue;
                if (!hitIds.add(le.getUniqueId()) || !services.canDamageEntity(actor, le)) continue;

                List<LivingEntity> impactTargets = collectImpactTargets(services, actor, le, aoeRadius, chainBounces, chainRadius);
                Location hitLoc = le.getLocation();
                TriggerPayload hitPayload = new TriggerPayload(actor, "projectile_hit", hitLoc);
                hitPayload.primaryEntity = le;
                runtime.executeDeliveryBody(actor, session, snap, hitPayload, impactTargets, hitLoc, body, dConsts, iConsts);
                if (remaining <= 0) return;
                remaining--;
            }
            Location next = pos.clone().add(nextDir.clone().multiply(speed));
            int finalPierce = remaining;
            Vector finalDir = nextDir;
            services.scheduleLocationLater(next, 1L, () -> stepProjectile(
                    runtime, services, actor, session, snap, fx, next, finalDir,
                    speed, maxRange, traveled + speed, finalPierce, homing, chainBounces, chainRadius, aoeRadius,
                    trail, hitIds, body, dConsts, iConsts));
        });
    }

    private static List<LivingEntity> collectImpactTargets(
            WeaveServices services, Player actor, LivingEntity primary,
            double aoeRadius, int chainBounces, double chainRadius
    ) {
        if (aoeRadius <= 0.0 && chainBounces <= 0) return List.of(primary);
        List<LivingEntity> list = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        list.add(primary);
        seen.add(primary.getUniqueId());
        if (aoeRadius > 0.0) {
            for (LivingEntity near : services.queryEntitiesInSphere(actor, primary.getLocation(), aoeRadius, TeamFilter.ENEMY, false, 8, TargetSort.NEAREST)) {
                if (seen.add(near.getUniqueId())) list.add(near);
            }
        }
        if (chainBounces > 0) {
            LivingEntity cursor = primary;
            for (int b = 0; b < chainBounces; b++) {
                LivingEntity next = services.findNearestEnemy(actor, cursor.getLocation(), chainRadius, seen);
                if (next == null) break;
                seen.add(next.getUniqueId());
                list.add(next);
                cursor = next;
            }
        }
        return list;
    }

    private static Vector rotateY(Vector v, double rad) {
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        return new Vector(v.getX() * cos - v.getZ() * sin, v.getY(), v.getX() * sin + v.getZ() * cos);
    }
}

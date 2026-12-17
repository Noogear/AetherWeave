package com.aether.weave.plugin.mechanic.delivery;

import com.aether.math.bound.BoundNumber;
import com.aether.text.CuePriority;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldDeliveryType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.DeliverySpec;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.PaperFoldRuntimeContext;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;

import static com.aether.weave.plugin.mechanic.delivery.DeliveryParamHelper.*;

/**
 * Paper instant piercing ray-march beam delivery supporting {@code range}, {@code pierce} + Loom
 * {@code pierce_bonus}, {@code expand_aoe}, {@code augment_chain_bounces}, and line particle cues.
 */
public final class BeamDelivery {

    public record Compiled(
            BoundNumber<VarScope> range,
            double maxRange,
            BoundNumber<VarScope> pierce,
            int pierceBonus,
            BoundNumber<VarScope> chainBounces,
            BoundNumber<VarScope> chainRadius,
            boolean expandAoe,
            BoundNumber<VarScope> aoeRadius,
            CompiledCueBatch beamCue
    ) {}

    private BeamDelivery() {}

    public static void register(FoldRegistry reg) {
        reg.registerDelivery(new FoldDeliveryType(
                "beam", List.of(), "Instant piercing raycast beam",
                BeamDelivery::compile,
                BeamDelivery::deliver
        ), "aetherweave:paper", FoldRegistry.PRIORITY_PAPER);
    }

    private static Compiled compile(DeliverySpec spec, Map<String, Double> t1, FoldCompileContext ctx) {
        PaperFoldCompileSupport sup = asSupport(ctx);
        Map<String, Object> p = spec.params();
        double maxRay = sup != null ? Math.max(2.0, sup.rules().raycastMaxDistance()) : 32.0;
        BoundNumber<VarScope> bRange = bindNum(sup, t1, p.get("range"), 18.0).clamped(2.0, maxRay);
        Object rawPts = bRange.isConstant() ? (int) (bRange.constantValue() * 2.0) : "(" + p.getOrDefault("range", "18") + ") * 2";
        String particleStr = p.get("particle") != null ? p.get("particle").toString().trim() : "END_ROD";
        CompiledCueBatch cue = CompiledCueBatch.EMPTY;
        if (sup != null) {
            Object compiledCue = sup.compileCueBatch(List.of(new CueSpec(
                    CueKind.PARTICLE,
                    Map.of("shape", "line", "type", particleStr, "points", rawPts),
                    CuePriority.NORMAL
            )), t1);
            if (compiledCue instanceof CompiledCueBatch cb) cue = cb;
        }
        return new Compiled(
                bRange, maxRay,
                bindNum(sup, t1, p.get("pierce"), 0.0),
                intParam(p, "pierce_bonus", 0),
                bindNum(sup, t1, p.get("augment_chain_bounces"), 0.0),
                bindNum(sup, t1, p.get("augment_chain_radius"), 5.0),
                boolParam(p, "expand_aoe", false),
                bindNum(sup, t1, p.get("expand_aoe_radius"), 3.0),
                cue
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
        Player actor = ctx.actor();
        WeaveServices services = ctx.services();
        double range = evalDouble(ctx, c.range(), 2.0, c.maxRange());
        int rawPierce = (int) Math.round(evalDouble(ctx, c.pierce(), 0.0, 64.0));
        int hitCap = rawPierce > 0 ? Math.max(1, rawPierce + c.pierceBonus()) : Integer.MAX_VALUE;

        Location start = actor.getEyeLocation();
        Vector dir = start.getDirection().normalize();
        double stepX = dir.getX() * 0.6;
        double stepY = dir.getY() * 0.6;
        double stepZ = dir.getZ() * 0.6;
        Set<UUID> seen = new HashSet<>();
        List<LivingEntity> hits = new ArrayList<>();
        Location cursor = start.clone();
        for (double d = 0.6; d <= range && hits.size() < hitCap; d += 0.6) {
            cursor.add(stepX, stepY, stepZ);
            if (!cursor.isChunkLoaded() || (FoldRuntime.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(cursor))) break;
            if (cursor.getBlock().getType().isSolid()) break;
            for (Entity e : cursor.getWorld().getNearbyEntities(cursor, 0.7, 0.7, 0.7)) {
                if (e instanceof LivingEntity le && !le.getUniqueId().equals(actor.getUniqueId())
                        && seen.add(le.getUniqueId()) && services.canDamageEntity(actor, le)) {
                    hits.add(le);
                    if (hits.size() >= hitCap) break;
                }
            }
        }
        Location end = cursor;
        if (!c.beamCue().isEmpty()) {
            RuntimeInvocation inv = ctx.acquireInvocation();
            try { services.playCues(c.beamCue(), start, actor, end, inv); }
            finally { inv.release(); }
        }
        if (hits.isEmpty()) return;

        if (c.expandAoe()) {
            double aoeR = evalDouble(ctx, c.aoeRadius(), 1.0, 12.0);
            for (LivingEntity seed : List.copyOf(hits)) {
                for (LivingEntity near : services.queryEntitiesInSphere(actor, seed.getLocation(), aoeR, TeamFilter.ENEMY, false, 8, TargetSort.NEAREST)) {
                    if (seen.add(near.getUniqueId())) hits.add(near);
                }
            }
        }
        int chainBounces = Math.max(0, (int) Math.round(evalDouble(ctx, c.chainBounces(), 0.0, 12.0)));
        if (chainBounces > 0) {
            double chainR = evalDouble(ctx, c.chainRadius(), 1.0, 24.0);
            LivingEntity last = hits.getLast();
            for (int b = 0; b < chainBounces; b++) {
                LivingEntity next = services.findNearestEnemy(actor, last.getLocation(), chainR, seen);
                if (next == null) break;
                seen.add(next.getUniqueId());
                hits.add(next);
                last = next;
            }
        }
        ctx.runWithDeliveredTargets(hits, end, body, dConsts, iConsts);
    }
}

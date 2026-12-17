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
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

import static com.aether.weave.plugin.mechanic.delivery.DeliveryParamHelper.*;

/**
 * Paper Folia-safe persistent area zone delivery. Renders particle rings on every pulse tick and
 * respects {@code hasAnchorSpawn} so anchor-backed zones ({@code arcane_zone}, {@code time_stasis},
 * {@code rain_blessing}) execute tick 0 cleanly without duplicating subsequent anchor ticks, while
 * standalone pure {@code delivery: zone} rules execute on every pulse tick.
 */
public final class ZoneDelivery {

    public record Compiled(
            BoundNumber<VarScope> radius,
            BoundNumber<VarScope> durationTicks,
            BoundNumber<VarScope> periodTicks,
            TeamFilter team,
            Particle ring,
            int hardMax,
            @Nullable FxPointBudget boundBudget
    ) {}

    private ZoneDelivery() {}

    public static void register(FoldRegistry reg) {
        reg.registerDelivery(new FoldDeliveryType(
                "zone", List.of(), "Region-scheduled persistent area zone",
                ZoneDelivery::compile,
                ZoneDelivery::deliver
        ), "aetherweave:paper", FoldRegistry.PRIORITY_PAPER);
    }

    private static Compiled compile(DeliverySpec spec, Map<String, Double> t1, FoldCompileContext ctx) {
        PaperFoldCompileSupport sup = asSupport(ctx);
        Map<String, Object> p = spec.params();
        FxPointBudget budget = (sup != null && sup.services() != null)
                ? sup.services().capabilityOrNull(FxPointBudget.class) : null;
        int hardMax = sup != null ? sup.rules().hardMaxEntities() : 32;
        return new Compiled(
                bindNum(sup, t1, p.get("radius"), 4.0),
                bindTicks(sup, t1, p.get("duration"), 80L),
                bindTicks(sup, t1, p.get("period"), 20L),
                teamParam(p, TeamFilter.ENEMY),
                particleParam(p, Particle.END_ROD),
                hardMax,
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
        Player actor = ctx.actor();
        PlayerSession session = ctx.session();
        WeaveRegistrySnapshot snap = ctx.snapshot();
        FoldRuntime runtime = ctx.runtime();
        WeaveServices services = ctx.services();
        Location center = (ctx.payload().primaryEntity != null
                ? ctx.payload().primaryEntity.getLocation()
                : actor.getLocation()).clone();
        double radius = evalDouble(ctx, c.radius(), 1.0, 16.0);
        long duration = evalTicks(ctx, c.durationTicks(), 10L);
        long period = evalTicks(ctx, c.periodTicks(), 5L);
        int pulses = Math.max(1, (int) (duration / period));
        FxPointBudget fx = c.boundBudget() != null ? c.boundBudget() : services.capabilityOrNull(FxPointBudget.class);
        Particle ring = c.ring();

        // Tick 0: render ring + execute initial body
        spawnRing(center, radius, ring, fx);
        if (hasAnchorSpawn) {
            body.execute(ctx, dConsts, iConsts);
        } else {
            List<LivingEntity> ents = services.queryEntitiesInSphere(actor, center, radius, c.team(), false, c.hardMax(), TargetSort.NEAREST);
            if (!ents.isEmpty()) {
                ctx.runWithDeliveredTargets(ents, center, body, dConsts, iConsts);
            }
        }
        ctx.recordAction();

        // Subsequent periodic ticks
        for (int i = 1; i < pulses; i++) {
            long delay = Math.max(1L, i * period);
            services.scheduleLocationLater(center, delay, () -> {
                if (center.getWorld() == null || !actor.isOnline()) return;
                spawnRing(center, radius, ring, fx);
                if (hasAnchorSpawn) return;
                List<LivingEntity> ents = services.queryEntitiesInSphere(actor, center, radius, c.team(), false, c.hardMax(), TargetSort.NEAREST);
                if (!ents.isEmpty()) {
                    TriggerPayload tickPayload = new TriggerPayload(actor, "zone_tick", center);
                    runtime.executeDeliveryBody(actor, session, snap, tickPayload, ents, center, body, dConsts, iConsts);
                }
            });
        }
    }

    private static void spawnRing(Location center, double radius, @Nullable Particle ring, @Nullable FxPointBudget fx) {
        if (center.getWorld() == null || ring == null || ring.getDataType() != Void.class) return;
        int pts = fx != null ? fx.allocate(CuePriority.LOW, 14, System.currentTimeMillis() / 50L) : 14;
        if (pts <= 0) return;
        for (int k = 0; k < pts; k++) {
            double a = (Math.PI * 2.0 * k) / pts;
            center.getWorld().spawnParticle(ring,
                    center.getX() + Math.cos(a) * radius,
                    center.getY() + 0.15,
                    center.getZ() + Math.sin(a) * radius,
                    1, 0, 0, 0, 0);
        }
    }
}

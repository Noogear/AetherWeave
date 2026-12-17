package com.aether.weave.plugin.fold;

import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Stateless spatial target geometry resolvers (sphere/line/cone/chain/raycast) for {@link PaperFoldRuntimeContext}. */
public final class FoldSpatialExecutor {

    private FoldSpatialExecutor() {}

    public static @Nullable Location resolveOrigin(
            int originKind, int anchorSlot, Player actor, TriggerPayload payload, AnchorRuntime anchors
    ) {
        return switch (originKind) {
            case FoldRuntimeContext.ORIGIN_VICTIM -> payload.primaryEntity != null ? payload.primaryEntity.getLocation() : actor.getLocation();
            case FoldRuntimeContext.ORIGIN_EVENT -> payload.origin != null ? payload.origin
                    : (payload.eventBlock != null ? payload.eventBlock.getLocation().add(0.5, 0.5, 0.5) : actor.getLocation());
            case FoldRuntimeContext.ORIGIN_ANCHOR -> anchors != null ? anchors.locationOf(actor.getUniqueId(), anchorSlot) : null;
            default -> actor.getLocation();
        };
    }

    public static List<LivingEntity> querySphere(
            WeaveServices services, Player actor, Location center, double radius,
            int teamOrdinal, boolean excludePassive, int max, int sortOrdinal,
            int maxBuf, WeaveRegistrySnapshot snap
    ) {
        TeamFilter tf = TeamFilter.values()[Math.max(0, Math.min(TeamFilter.values().length - 1, teamOrdinal))];
        TargetSort ts = TargetSort.values()[Math.max(0, Math.min(TargetSort.values().length - 1, sortOrdinal))];
        int cap = Math.min(maxBuf, Math.max(1, max > 0 ? max : snap.runtimeRules().hardMaxEntities()));
        return services.queryEntitiesInSphere(actor, center, radius, tf, excludePassive, cap, ts);
    }

    public static List<LivingEntity> queryLine(
            WeaveServices services, Player actor, Location from, @Nullable Location to,
            double length, double width, int teamOrdinal, boolean excludePassive, int max, int maxBuf
    ) {
        Vector dir;
        double totalLen;
        if (to != null && to.getWorld() == from.getWorld() && to.distanceSquared(from) > 0.01) {
            dir = to.toVector().subtract(from.toVector());
            totalLen = dir.length();
            dir.multiply(1.0 / totalLen);
        } else {
            dir = actor.getEyeLocation().getDirection().normalize();
            totalLen = Math.max(1.0, length);
        }
        double halfW = Math.max(0.5, width * 0.5);
        TeamFilter tf = TeamFilter.values()[Math.max(0, Math.min(TeamFilter.values().length - 1, teamOrdinal))];
        int cap = Math.min(maxBuf, Math.max(1, max > 0 ? max : 16));
        Location mid = from.clone().add(dir.clone().multiply(totalLen * 0.5));
        double scanR = totalLen * 0.5 + halfW + 1.0;
        List<LivingEntity> cands = services.queryEntitiesInSphere(actor, mid, scanR, tf, excludePassive, maxBuf, TargetSort.NEAREST);
        List<LivingEntity> matched = new ArrayList<>(Math.min(cap, cands.size()));
        for (LivingEntity le : cands) {
            Vector rel = le.getLocation().toVector().subtract(from.toVector());
            double proj = rel.dot(dir);
            if (proj < -halfW || proj > totalLen + halfW) continue;
            Vector perp = rel.subtract(dir.clone().multiply(proj));
            if (perp.lengthSquared() <= halfW * halfW) {
                matched.add(le);
                if (matched.size() >= cap) break;
            }
        }
        return matched;
    }

    public static List<LivingEntity> queryCone(
            WeaveServices services, Player actor, Location origin,
            double range, double angleDeg, int teamOrdinal, boolean excludePassive, int max, int maxBuf
    ) {
        Vector look = actor.getEyeLocation().getDirection().setY(0).normalize();
        double cosHalf = Math.cos(Math.toRadians(Math.max(5.0, angleDeg) * 0.5));
        TeamFilter tf = TeamFilter.values()[Math.max(0, Math.min(TeamFilter.values().length - 1, teamOrdinal))];
        int cap = Math.min(maxBuf, Math.max(1, max > 0 ? max : 16));
        List<LivingEntity> cands = services.queryEntitiesInSphere(actor, origin, range, tf, excludePassive, maxBuf, TargetSort.NEAREST);
        List<LivingEntity> matched = new ArrayList<>(Math.min(cap, cands.size()));
        for (LivingEntity le : cands) {
            Vector rel = le.getLocation().toVector().subtract(origin.toVector()).setY(0);
            if (rel.lengthSquared() < 1e-6 || rel.normalize().dot(look) >= cosHalf) {
                matched.add(le);
                if (matched.size() >= cap) break;
            }
        }
        return matched;
    }

    public static List<LivingEntity> queryChain(
            WeaveServices services, Player actor, @Nullable LivingEntity startEntity, Location startLoc,
            int bounces, double range, boolean excludePassive, int maxBuf
    ) {
        List<LivingEntity> chain = new ArrayList<>(Math.min(maxBuf, bounces + 1));
        Set<UUID> seen = new HashSet<>();
        if (startEntity != null) {
            chain.add(startEntity);
            seen.add(startEntity.getUniqueId());
        }
        Location cursor = startLoc;
        for (int b = 0; b < Math.min(bounces, maxBuf - 1); b++) {
            LivingEntity next = services.findNearestEnemy(actor, cursor, range, seen);
            if (next == null) break;
            if (excludePassive && services.isPassiveEntity(next)) { seen.add(next.getUniqueId()); continue; }
            chain.add(next);
            seen.add(next.getUniqueId());
            cursor = next.getLocation();
        }
        return chain;
    }

    public static @Nullable LivingEntity queryRaycast(
            WeaveServices services, Player actor, double range, boolean excludePassive, WeaveRegistrySnapshot snap
    ) {
        Location eye = actor.getEyeLocation();
        double clamped = Math.min(Math.max(1.0, range), snap.runtimeRules().raycastMaxDistance());
        var res = eye.getWorld().rayTraceEntities(eye, eye.getDirection(), clamped, 0.5,
                e -> e instanceof LivingEntity le && !le.getUniqueId().equals(actor.getUniqueId())
                        && (!excludePassive || !services.isPassiveEntity(le)));
        return (res != null && res.getHitEntity() instanceof LivingEntity hit) ? hit : null;
    }
}

package com.aether.weave.plugin.combat;

import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.combat.TeamRelation;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Zero-allocation-friendly sphere and nearest-enemy spatial queries filtered by team protection rules. */
public final class SpatialQueryService {

    private record DistEntity(LivingEntity entity, double distSq) {}

    private static final class SpatialScratch {
        final Location tmpLoc = new Location(null, 0, 0, 0);
        final double[] nearest = new double[32];
    }

    private static final ThreadLocal<SpatialScratch> SCRATCH = ThreadLocal.withInitial(SpatialScratch::new);

    private final CombatProtectionProbe combatProtection;

    public SpatialQueryService(CombatProtectionProbe combatProtection) {
        this.combatProtection = combatProtection;
    }

    public List<LivingEntity> queryEntitiesInSphere(
            Player actor, Location center, double radius,
            TeamFilter team, boolean excludePassive, int max, TargetSort sort
    ) {
        if (center == null || center.getWorld() == null || max <= 0) return List.of();
        double rSq = radius * radius;
        boolean sortByDist = sort == TargetSort.NEAREST;
        SpatialScratch scratch = SCRATCH.get();
        double[] nearest = sortByDist && max <= 32 ? scratch.nearest : null;
        List<DistEntity> ranked = sortByDist && nearest == null ? new ArrayList<>() : null;
        List<LivingEntity> out = ranked == null ? new ArrayList<>() : null;
        Location tmp = scratch.tmpLoc;
        try {
            for (Entity e : center.getWorld().getNearbyEntities(center, radius, radius, radius)) {
                if (!(e instanceof LivingEntity le) || le.isDead()) continue;
                Location loc = le.getLocation(tmp);
                if (loc == null) loc = le.getLocation();
                double dSq = loc.distanceSquared(center);
                if (dSq > rSq) continue;
                TeamRelation rel = combatProtection.relation(actor, le);
                boolean keep = switch (team) {
                    case ALLY -> rel == TeamRelation.ALLY || rel == TeamRelation.SELF;
                    case ANY -> rel != TeamRelation.SELF;
                    case SELF -> rel == TeamRelation.SELF;
                    case ENEMY -> rel == TeamRelation.ENEMY || (rel == TeamRelation.NEUTRAL && !excludePassive);
                };
                if (!keep) continue;
                if (excludePassive && combatProtection.isPassiveEntity(le)) continue;
                if (nearest != null) {
                    int size = out.size();
                    if (size == max && dSq >= nearest[max - 1]) continue;
                    int i = Math.min(size, max - 1);
                    if (size < max) out.add(le);
                    while (i > 0 && nearest[i - 1] > dSq) {
                        nearest[i] = nearest[i - 1];
                        out.set(i, out.get(i - 1));
                        i--;
                    }
                    nearest[i] = dSq;
                    out.set(i, le);
                } else if (ranked != null) ranked.add(new DistEntity(le, dSq));
                else out.add(le);
            }
        } finally {
            tmp.setWorld(null);
        }
        if (ranked != null) {
            ranked.sort(Comparator.comparingDouble(DistEntity::distSq));
            int limit = Math.min(max, ranked.size());
            List<LivingEntity> result = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) result.add(ranked.get(i).entity());
            return result;
        }
        switch (sort) {
            case LOWEST_HP -> out.sort(Comparator.comparingDouble(LivingEntity::getHealth));
            case HIGHEST_HP -> out.sort(Comparator.comparingDouble(LivingEntity::getHealth).reversed());
            case RANDOM -> Collections.shuffle(out);
            case NEAREST -> {}
        }
        return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
    }

    public @Nullable LivingEntity findNearestEnemy(Player actor, Location from, double radius, Set<UUID> excluded) {
        if (from == null || from.getWorld() == null) return null;
        LivingEntity best = null;
        double bestDist = radius * radius;
        Location tmp = SCRATCH.get().tmpLoc;
        try {
            for (Entity e : from.getWorld().getNearbyEntities(from, radius, radius, radius)) {
                if (!(e instanceof LivingEntity le) || le.isDead() || le.getUniqueId().equals(actor.getUniqueId())) continue;
                if (excluded.contains(le.getUniqueId())) continue;
                if (combatProtection.relation(actor, le) != TeamRelation.ENEMY) continue;
                Location loc = le.getLocation(tmp);
                if (loc == null) loc = le.getLocation();
                double d = loc.distanceSquared(from);
                if (d < bestDist) {
                    bestDist = d;
                    best = le;
                }
            }
        } finally {
            tmp.setWorld(null);
        }
        return best;
    }
}

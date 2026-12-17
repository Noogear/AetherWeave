package com.aether.weave.content.modules;

import com.aether.action.meta.ParamSpec;
import com.aether.action.meta.RefKinds;
import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.api.spi.WeaveCapabilities.CorpsePoolCapability;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Necromancy &amp; melee-control Tier 3 mechanic modules ({@code corpse_explosion}, {@code bone_lance}, {@code grapple_throw}). */
public final class NecroMovementModules {

    private NecroMovementModules() {}

    public static void registerAll(StrandRegistry registry) {
        registry.registerModule(new CorpseExplosionModule());
        registry.registerModule(new BoneLanceModule());
        registry.registerModule(new GrappleThrowModule());
    }

    private static final class CorpseExplosionModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "corpse_explosion");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_SEARCH_RADIUS = ParamKey.formula("search-radius", ctx -> 10.0 + ctx.activeLevel() * 2.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_BLAST_RADIUS = ParamKey.formula("blast-radius", ctx -> 3.5 + ctx.activeLevel() * 0.4);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_MAX_CORPSES = ParamKey.formula("max-corpses", ctx -> 2.0 + ctx.activeLevel());
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 8.0 + ctx.activeLevel() * 3.0);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.of(
                ParamSpec.ref("element", false, RefKinds.WEAVE_DAMAGE_TYPE),
                (raw, ctx) -> {
                    int slot = ctx.damageTypeSlot("void");
                    return ctx.damageType(raw, slot < 0 ? ctx.defaultDamageTypeSlot() : slot);
                });

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Detonates nearby spatial corpse markers", null,
                    PARAM_SEARCH_RADIUS, PARAM_BLAST_RADIUS, PARAM_MAX_CORPSES, PARAM_DAMAGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> searchRNum = PARAM_SEARCH_RADIUS.read(config, cctx);
            BoundNumber<VarScope> blastRNum = PARAM_BLAST_RADIUS.read(config, cctx);
            BoundNumber<VarScope> maxCorpsesNum = PARAM_MAX_CORPSES.read(config, cctx).clamped(1.0, Double.POSITIVE_INFINITY);
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx);
            int voidSlot = cctx.damageTypeSlot("void");
            int fallbackElem = voidSlot >= 0 ? voidSlot : cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
            CorpsePoolCapability boundCorpses = cctx.capability(CorpsePoolCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                CorpsePoolCapability pool = boundCorpses != null ? boundCorpses : svc.capabilityOrNull(CorpsePoolCapability.class);
                if (pool == null) return 0;
                List<Location> consumed = pool.consumeNear(p.getLocation(), searchRNum.eval(ctx.vars()), (int) Math.round(maxCorpsesNum.eval(ctx.vars())));
                if (consumed.isEmpty()) return 0;
                double blastR = blastRNum.eval(ctx.vars());
                double dmg = dmgNum.eval(ctx.vars());
                Integer resolvedElem = elemSlot.resolve(ctx);
                int elem = resolvedElem != null ? resolvedElem : fallbackElem;
                int totalHits = 0;
                for (Location cLoc : consumed) {
                    if (cLoc.getWorld() == null || !cLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(cLoc)) continue;
                    cLoc.getWorld().spawnParticle(Particle.EXPLOSION, cLoc.getX(), cLoc.getY() + 0.5, cLoc.getZ(), 2, 0.3, 0.3, 0.3, 0.0);
                    cLoc.getWorld().spawnParticle(Particle.CRIMSON_SPORE, cLoc.getX(), cLoc.getY() + 0.6, cLoc.getZ(), 18, 0.8, 0.5, 0.8, 0.05);
                    cLoc.getWorld().playSound(cLoc, Sound.ENTITY_GENERIC_EXPLODE, 0.8f, 1.3f);
                    for (Entity e : cLoc.getWorld().getNearbyEntities(cLoc, blastR, blastR, blastR)) {
                        if (e instanceof LivingEntity le && !le.getUniqueId().equals(p.getUniqueId()) && svc.canDamageEntity(p, le)) {
                            svc.dealSkillDamage(ctx, p, le, dmg, elem, -1, 0.0, sourceSkill, ctx.sourceTag());
                            totalHits++;
                        }
                    }
                }
                return Math.max(consumed.size(), totalHits);
            };
        }
    }

    private static final class BoneLanceModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "bone_lance");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_COUNT = ParamKey.formula("count", ctx -> 2.0 + ctx.activeLevel());
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 6.0 + ctx.activeLevel() * 2.2);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.damageType("element");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Consumes corpses to fire homing bone lances", null,
                    PARAM_COUNT, PARAM_DAMAGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> countNum = PARAM_COUNT.read(config, cctx).clamped(1.0, Double.POSITIVE_INFINITY);
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
            CorpsePoolCapability boundCorpses = cctx.capability(CorpsePoolCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                CorpsePoolCapability pool = boundCorpses != null ? boundCorpses : svc.capabilityOrNull(CorpsePoolCapability.class);
                if (pool == null) return 0;
                List<Location> corpses = pool.consumeNear(p.getLocation(), 12.0, (int) Math.round(countNum.eval(ctx.vars())));
                if (corpses.isEmpty()) return 0;
                double dmg = dmgNum.eval(ctx.vars());
                Integer resolvedElem = elemSlot.resolve(ctx);
                int elem = resolvedElem != null ? resolvedElem : defElem;
                int fired = 0;
                for (Location src : corpses) {
                    if (src.getWorld() == null || !src.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(src)) continue;
                    LivingEntity target = findNearestHostile(svc, p, src, 16.0);
                    if (target == null) continue;
                    Vector step = target.getEyeLocation().toVector().subtract(src.toVector());
                    int pts = Math.max(4, Math.min(16, (int) (step.length() * 1.5)));
                    Vector inc = step.multiply(1.0 / pts);
                    Location cur = src.clone().add(0, 0.8, 0);
                    for (int i = 0; i <= pts; i++) {
                        cur.getWorld().spawnParticle(Particle.WHITE_ASH, cur, 3, 0.08, 0.08, 0.08, 0.0);
                        cur.add(inc);
                    }
                    svc.dealSkillDamage(ctx, p, target, dmg, elem, -1, 0.0, sourceSkill, ctx.sourceTag());
                    src.getWorld().playSound(src, Sound.ENTITY_SKELETON_SHOOT, 0.8f, 1.4f);
                    fired++;
                }
                return Math.max(fired, corpses.size());
            };
        }

        private static @Nullable LivingEntity findNearestHostile(WeaveServices svc, Player owner, Location from, double r) {
            LivingEntity best = null;
            double bestSq = r * r;
            for (Entity e : from.getWorld().getNearbyEntities(from, r, r, r)) {
                if (!(e instanceof LivingEntity le) || le.isDead() || le.getUniqueId().equals(owner.getUniqueId())) continue;
                if (!svc.canDamageEntity(owner, le)) continue;
                double d = le.getLocation().distanceSquared(from);
                if (d < bestSq) { bestSq = d; best = le; }
            }
            return best;
        }
    }

    private static final class GrappleThrowModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "grapple_throw");
        private final ConcurrentHashMap<UUID, UUID> heldTarget = new ConcurrentHashMap<>();
        private static final ParamKey<BoundNumber<VarScope>> PARAM_THROW_POWER = ParamKey.formula("throw-power", ctx -> 1.35 + ctx.activeLevel() * 0.2);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 6.0 + ctx.activeLevel() * 2.5);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.damageType("element");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Two-step unarmed grab and directional throw", null,
                    PARAM_THROW_POWER, PARAM_DAMAGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> powerNum = PARAM_THROW_POWER.read(config, cctx);
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                UUID existingId = heldTarget.remove(p.getUniqueId());
                if (existingId != null) {
                    Entity ent = Bukkit.getEntity(existingId);
                    if (ent instanceof LivingEntity le && le.isValid() && le.getWorld() == p.getWorld() && svc.canDamageEntity(p, le)) {
                        double power = powerNum.eval(ctx.vars());
                        double dmg = dmgNum.eval(ctx.vars());
                        Integer resolvedElem = elemSlot.resolve(ctx);
                        int elem = resolvedElem != null ? resolvedElem : defElem;
                        Vector launch = p.getEyeLocation().getDirection().normalize().multiply(power).setY(0.55);
                        if (Bukkit.isOwnedByCurrentRegion(le)) le.setVelocity(launch);
                        else svc.scheduleEntity(le, () -> { if (le.isValid()) le.setVelocity(launch); });
                        svc.dealSkillDamage(ctx, p, le, dmg, elem, -1, 0.0, sourceSkill, ctx.sourceTag());
                        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 0.9f, 0.9f);
                        svc.sendLocalizedActionBar(p, "grapple", "module.grapple-thrown", 1500L);
                        return 1;
                    }
                }
                RayTraceResult rt = p.getWorld().rayTraceEntities(p.getEyeLocation(), p.getEyeLocation().getDirection(), 4.2,
                        e -> e instanceof LivingEntity && !e.getUniqueId().equals(p.getUniqueId()));
                if (rt == null || !(rt.getHitEntity() instanceof LivingEntity target)) return 0;
                if (!svc.canDamageEntity(p, target)) return 0;
                heldTarget.put(p.getUniqueId(), target.getUniqueId());
                svc.sendLocalizedActionBar(p, "grapple", "module.grapple-grabbed", 2500L);
                holdLoop(svc, p, target, 0, 14);
                return 0;
            };
        }

        private void holdLoop(WeaveServices svc, Player p, LivingEntity target, int tick, int maxTicks) {
            if (tick >= maxTicks || !p.isOnline() || !target.isValid() || target.isDead()
                    || target.getWorld() != p.getWorld() || !svc.canDamageEntity(p, target)
                    || !target.getUniqueId().equals(heldTarget.get(p.getUniqueId()))) {
                heldTarget.remove(p.getUniqueId(), target.getUniqueId());
                return;
            }
            Location anchor = p.getEyeLocation().add(p.getEyeLocation().getDirection().normalize().multiply(2.0));
            if (Bukkit.isOwnedByCurrentRegion(target)) {
                target.setVelocity(anchor.toVector().subtract(target.getLocation().toVector()).multiply(0.55));
            } else {
                svc.scheduleEntity(target, () -> {
                    if (!target.isValid() || target.getWorld() != anchor.getWorld()) return;
                    target.setVelocity(anchor.toVector().subtract(target.getLocation().toVector()).multiply(0.55));
                });
            }
            svc.scheduleEntityLater(p, 3L, () -> holdLoop(svc, p, target, tick + 1, maxTicks));
        }

        @Override public void onDisable(UUID playerId) { heldTarget.remove(playerId); }
    }
}

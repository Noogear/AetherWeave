package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
import com.aether.weave.engine.runtime.CoreEffect;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.LivingEntity;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Registers all built-in targeter compilers directly into {@link StrandRegistry},
 * pre-binding radii, entity/block caps, preference toggles, and {@code where:} block matchers at AOT time.
 */
public final class BuiltinTargeters {

    private static final BlockFace[] NEIGHBORS_6 = {
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private BuiltinTargeters() {}

    public static void registerAll(StrandRegistry reg) {
        reg.targeter("self").describe("Targets the skill actor")
                .bind((_, _) -> (ctx, _) -> {
            TargetSet tb = ctx.scratchTargets();
            tb.setEntityLazy(ctx.actor());
            return tb;
        });

        TargeterCompiler primaryCompiler = (spec, cctx) -> {
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            return (ctx, _) -> {
                TargetSet tb = ctx.scratchTargets();
                LivingEntity target = ctx.primaryEntity();
                if (target != null && (!excl || !ctx.services().isPassiveEntity(target))) {
                    tb.setEntityLazy(target);
                } else {
                    tb.clear();
                }
                return tb;
            };
        };
        reg.targeter("victim").describe("Primary hit victim")
                .bind(primaryCompiler);
        reg.targeter("attacker").describe("Primary attacking entity")
                .bind(primaryCompiler);
        reg.targeter("killer").describe("Primary killing entity")
                .bind(primaryCompiler);

        reg.targeter("hooked_entity").describe("Living entity currently hooked by actor's fish hook")
                .bind((spec, cctx) -> {
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            return (ctx, _) -> {
                TargetSet tb = ctx.scratchTargets();
                FishHook hook = ctx.actor().getFishHook();
                if (hook != null && hook.isValid() && hook.getHookedEntity() instanceof LivingEntity le
                        && !le.isDead() && (!excl || !ctx.services().isPassiveEntity(le))) {
                    tb.setEntityLazy(le);
                } else {
                    tb.clear();
                }
                return tb;
            };
        });

        reg.targeter("event_block").describe("Block from the triggering block event")
                .bind((_, _) -> (ctx, _) -> {
            TargetSet tb = ctx.scratchTargets();
            tb.clear();
            if (ctx.eventBlock() != null) {
                tb.blocks = List.of(ctx.eventBlock());
                tb.location = ctx.eventBlock().getLocation().add(0.5, 0.5, 0.5);
            }
            return tb;
        });

        var sphereRadius = ParamKey.formula("radius", 4.0, 0.5, 24.0);
        var sphereMax = ParamKey.formula("max", 12.0);
        var sphereHasTag = ParamKey.string("has-tag", "").advanced();
        var sphereLacksTag = ParamKey.string("lacks-tag", "").advanced();
        var sphereTeam = ParamKey.enumOf("team", TeamFilter.class, TeamFilter.ENEMY);
        var sphereSort = ParamKey.enumOf("sort", TargetSort.class, TargetSort.NEAREST);
        reg.targeter("sphere").describe("Entities within a spherical radius")
                .params(sphereRadius, sphereMax, sphereHasTag, sphereLacksTag, sphereTeam, sphereSort)
                .bind((spec, cctx) -> {
            ParamReader pr = cctx.params(spec.params());
            BoundNumber<VarScope> radius = sphereRadius.read(spec.params(), cctx);
            int hardMax = cctx.hardMaxEntities();
            BoundNumber<VarScope> max = sphereMax.read(spec.params(), cctx).clamped(1.0, hardMax);
            TeamFilter team = sphereTeam.read(spec.params(), cctx);
            TargetSort sort = sphereSort.read(spec.params(), cctx);
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            CompiledTag hasTag = pr.has("has-tag") ? pr.tag(sphereHasTag.read(spec.params(), cctx)) : null;
            CompiledTag lacksTag = pr.has("lacks-tag") ? pr.tag(sphereLacksTag.read(spec.params(), cctx)) : null;
            return (ctx, originOverride) -> {
                Location origin = originOverride != null ? originOverride : ctx.actor().getLocation();
                double r = radius.eval(ctx.vars());
                int cap = (int) Math.round(max.eval(ctx.vars()));
                List<LivingEntity> list = ctx.services().queryEntitiesInSphere(ctx.actor(), origin, r, team, excl, cap, sort);
                if (hasTag != null || lacksTag != null) {
                    var services = ctx.services();
                    for (int i = list.size() - 1; i >= 0; i--) {
                        LivingEntity le = list.get(i);
                        if ((hasTag != null && !services.hasEntityTag(le, hasTag))
                                || (lacksTag != null && services.hasEntityTag(le, lacksTag))) {
                            list.remove(i);
                        }
                    }
                }
                TargetSet tb = ctx.scratchTargets();
                tb.clear();
                if (list.size() == 1) tb.singleEntity = list.getFirst();
                else if (!list.isEmpty()) tb.entities = list;
                tb.location = origin;
                return tb;
            };
        });

        var coneRadius = ParamKey.formula("radius", 5.0, 1.0, 20.0);
        var coneAngle = ParamKey.formula("angle", 70.0);
        var coneTeam = ParamKey.enumOf("team", TeamFilter.class, TeamFilter.ENEMY);
        reg.targeter("cone").describe("Enemies inside a horizontal forward cone")
                .params(coneRadius, coneAngle, coneTeam)
                .bind((spec, cctx) -> {
            BoundNumber<VarScope> radius = coneRadius.read(spec.params(), cctx);
            BoundNumber<VarScope> cosMinNum = coneAngle.read(spec.params(), cctx).map(a -> Math.cos(Math.toRadians(a * 0.5)));
            int hardMax = cctx.hardMaxEntities();
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            TeamFilter team = coneTeam.read(spec.params(), cctx);
            return (ctx, originOverride) -> {
                Location origin = originOverride != null ? originOverride : ctx.actor().getLocation();
                double r = radius.eval(ctx.vars());
                double cosMin = cosMinNum.eval(ctx.vars());
                double yawRad = Math.toRadians(ctx.actor().getYaw());
                double lookX = -Math.sin(yawRad);
                double lookZ = Math.cos(yawRad);
                double ox = origin.getX();
                double oz = origin.getZ();
                List<LivingEntity> list = ctx.services().queryEntitiesInSphere(ctx.actor(), origin, r, team, excl, hardMax, TargetSort.NEAREST);
                Location tmpB = ctx.scratchLocationB();
                for (int i = list.size() - 1; i >= 0; i--) {
                    LivingEntity le = list.get(i);
                    Location tLoc = tmpB != null ? le.getLocation(tmpB) : null;
                    if (tLoc == null) tLoc = le.getLocation();
                    double dx = tLoc.getX() - ox;
                    double dz = tLoc.getZ() - oz;
                    double lenSq = dx * dx + dz * dz;
                    if (lenSq > 0.01 && (lookX * dx + lookZ * dz) / Math.sqrt(lenSq) < cosMin) {
                        list.remove(i);
                    }
                }
                TargetSet tb = ctx.scratchTargets();
                tb.clear();
                tb.entities = list;
                tb.location = origin;
                return tb;
            };
        });

        var chainRange = ParamKey.formula("range", 12.0);
        var chainRadius = ParamKey.formula("jump-radius", 5.0, 0.5, 24);
        var chainJumps = ParamKey.formula("max-jumps", 3.0);
        var chainTeam = ParamKey.enumOf("team", TeamFilter.class, TeamFilter.ENEMY);
        reg.targeter("chain").describe("Jump between nearby distinct targets")
                .params(chainRange, chainRadius, chainJumps, chainTeam).bind((spec, cctx) -> {
            var range = chainRange.read(spec.params(), cctx).clamped(1, cctx.raycastMaxDistance());
            var radius = chainRadius.read(spec.params(), cctx);
            var jumps = chainJumps.read(spec.params(), cctx).clamped(0, cctx.hardMaxEntities() - 1);
            var team = chainTeam.read(spec.params(), cctx);
            return (ctx, from) -> {
                var actor = ctx.actor();
                var origin = from != null ? from : actor.getLocation();
                var result = new TargetSet();
                result.location = origin;
                int limit = 1 + (int) jumps.eval(ctx.vars());
                var found = new java.util.ArrayList<LivingEntity>(limit);
                result.entities = found;
                double distance = range.eval(ctx.vars());
                double jump = radius.eval(ctx.vars());
                for (int i = 0; i < limit; i++) {
                    LivingEntity next = null;
                    for (var candidate : ctx.services().queryEntitiesInSphere(actor, origin, distance, team,
                            false, i + 1, TargetSort.NEAREST)) {
                        if (!found.contains(candidate)) { next = candidate; break; }
                    }
                    if (next == null) break;
                    found.add(next);
                    origin = next.getLocation();
                    distance = jump;
                }
                return result;
            };
        });

        var raycastRange = ParamKey.formula("range", 12.0).alias("value");
        reg.targeter("raycast").describe("First living entity along actor line of sight")
                .params(raycastRange).shorthand("range")
                .bind((spec, cctx) -> {
            double maxRange = Math.max(1.0, cctx.raycastMaxDistance());
            BoundNumber<VarScope> range = raycastRange.read(spec.params(), cctx).clamped(1.0, maxRange);
            return (ctx, _) -> {
                double r = range.eval(ctx.vars());
                Location eye = ctx.actor().getEyeLocation();
                var hit = eye.getWorld().rayTraceEntities(eye, eye.getDirection(), r,
                        e -> e instanceof LivingEntity && !e.getUniqueId().equals(ctx.actor().getUniqueId()));
                TargetSet tb = ctx.scratchTargets();
                if (hit != null && hit.getHitEntity() instanceof LivingEntity le) {
                    tb.setEntityLazy(le);
                } else {
                    tb.clear();
                    tb.location = eye.add(eye.getDirection().multiply(r));
                }
                return tb;
            };
        });

        var groundSphereRadius = ParamKey.formula("radius", 3.0);
        reg.targeter("ground_sphere").describe("Surface air/matching blocks in a horizontal disc")
                .params(groundSphereRadius, ParamKey.raw("where", ParamType.BLOCK_SPEC))
                .bind((spec, cctx) -> {
            Map<String, Object> p = spec.params();
            BoundNumber<VarScope> radius = groundSphereRadius.read(spec.params(), cctx);
            int hardMax = cctx.hardMaxBlocks();
            Predicate<Material> whereMat = compileWhereBlock(p.get("where"), cctx);
            return (ctx, originOverride) -> {
                Location origin = originOverride != null ? originOverride : ctx.actor().getLocation();
                int r = radius.evalInt(ctx.vars(), 1, 8);
                int rSq = r * r;
                List<Block> blocks = new ArrayList<>();
                Block center = origin.getBlock();
                for (int dx = -r; dx <= r && blocks.size() < hardMax; dx++) {
                    for (int dz = -r; dz <= r && blocks.size() < hardMax; dz++) {
                        if (dx * dx + dz * dz > rSq) continue;
                        Block b = center.getRelative(dx, 0, dz);
                        if (!isRegionOwned(b)) continue;
                        boolean ok = whereMat != null ? whereMat.test(b.getType()) : b.getType().isAir();
                        if (ok && b.getRelative(BlockFace.DOWN).getType().isSolid()) {
                            blocks.add(b);
                        }
                    }
                }
                TargetSet tb = new TargetSet();
                tb.blocks = blocks;
                tb.location = origin;
                return tb;
            };
        });

        var veinMax = ParamKey.formula("max", 16.0).alias("value");
        reg.targeter("vein").describe("Connected same-material block BFS from event block")
                .params(veinMax).shorthand("max")
                .bind((spec, cctx) -> {
            BoundNumber<VarScope> max = veinMax.read(spec.params(), cctx);
            int hardMax = cctx.hardMaxBlocks();
            return (ctx, _) -> {
                TargetSet tb = new TargetSet();
                if (ctx.eventBlock() != null) {
                    tb.blocks = bfsVein(ctx.eventBlock(), max.evalInt(ctx.vars(), 1, hardMax));
                    tb.location = ctx.eventBlock().getLocation();
                }
                return tb;
            };
        });

        var boxRadius = ParamKey.formula("radius", 1.0);
        var boxWidth = ParamKey.formula("width", 3.0);
        var boxHeight = ParamKey.formula("height", 3.0);
        var boxDepth = ParamKey.formula("depth", 1.0);
        reg.targeter("box").describe("Cuboid region of breakable blocks centered on event block or origin")
                .params(boxRadius, boxWidth, boxHeight, boxDepth, ParamKey.raw("where", ParamType.BLOCK_SPEC))
                .bind((spec, cctx) -> {
            Map<String, Object> p = spec.params();
            BoundNumber<VarScope> radiusSide = p.containsKey("radius")
                    ? boxRadius.read(spec.params(), cctx).map(r -> Math.max(0.0, r) * 2.0 + 1.0)
                    : null;
            BoundNumber<VarScope> bw = p.containsKey("width") ? boxWidth.read(spec.params(), cctx)
                    : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
            BoundNumber<VarScope> bh = p.containsKey("height") ? boxHeight.read(spec.params(), cctx)
                    : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
            BoundNumber<VarScope> bd = p.containsKey("depth") ? boxDepth.read(spec.params(), cctx)
                    : (radiusSide != null ? radiusSide : BoundNumber.constant(1.0));
            int hardMax = cctx.hardMaxBlocks();
            Predicate<Material> whereMat = compileWhereBlock(p.get("where"), cctx);
            return (ctx, originOverride) -> {
                TargetSet tb = new TargetSet();
                Block center = ctx.eventBlock();
                if (center == null) {
                    Location anchor = originOverride != null ? originOverride
                            : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                    center = anchor != null ? anchor.getBlock() : null;
                }
                if (center != null) {
                    int w = bw.evalInt(ctx.vars(), 1, 7);
                    int h = bh.evalInt(ctx.vars(), 1, 7);
                    int d = bd.evalInt(ctx.vars(), 1, 7);
                    List<Block> blocks = new ArrayList<>();
                    for (int dx = -(w / 2); dx <= w / 2 && blocks.size() < hardMax; dx++) {
                        for (int dy = -(h / 2); dy <= h / 2 && blocks.size() < hardMax; dy++) {
                            for (int dz = -(d / 2); dz <= d / 2 && blocks.size() < hardMax; dz++) {
                                Block b = center.getRelative(dx, dy, dz);
                                if (!isRegionOwned(b)) continue;
                                Material m = b.getType();
                                if (!m.isAir() && m.getHardness() >= 0f && (whereMat == null || whereMat.test(m))) {
                                    blocks.add(b);
                                }
                            }
                        }
                    }
                    tb.blocks = blocks;
                    tb.location = center.getLocation();
                }
                return tb;
            };
        });

        reg.targeter("column_up").describe("Nearest matching block straight above actor")
                .params(ParamKey.formula("max-distance", 32), ParamKey.formula("headroom", 2), ParamKey.blockMatcher("match")).shorthand("max-distance")
                .bind((spec, cctx) -> compileColumn(spec, cctx, 1));
        reg.targeter("column_down").describe("Nearest matching block straight below actor")
                .params(ParamKey.formula("max-distance", 32), ParamKey.formula("headroom", 2), ParamKey.blockMatcher("match")).shorthand("max-distance")
                .bind((spec, cctx) -> compileColumn(spec, cctx, -1));
    }

    private static CompiledTargeter compileColumn(TargeterSpec spec, CompileContext cctx, int stepY) {
        Map<String, Object> p = spec.params();
        BoundNumber<VarScope> maxDist = cctx.number(p.getOrDefault("max-distance", p.get("value")), 32.0);
        BoundNumber<VarScope> headroom = cctx.number(p.get("headroom"), 2.0);
        String match = String.valueOf(p.getOrDefault("match", "")).trim();
        boolean isManaged = match.startsWith("managed:");
        Predicate<Material> matPred = isManaged ? null : cctx.blockMatcher(match);
        ManagedBlockCapability boundManaged = isManaged ? cctx.capability(ManagedBlockCapability.class) : null;
        return (ctx, _) -> {
            TargetSet tb = new TargetSet();
            int limit = maxDist.evalInt(ctx.vars(), 1, 256);
            int head = headroom.evalInt(ctx.vars(), 0, 8);
            Block base = ctx.actor().getLocation().subtract(0, 0.25, 0).getBlock();
            World w = base.getWorld();
            ManagedBlockCapability managed = isManaged ? (boundManaged != null ? boundManaged : ctx.services().capabilityOrNull(ManagedBlockCapability.class)) : null;
            for (int i = 2; i <= limit; i++) {
                int y = base.getY() + i * stepY;
                if (y < w.getMinHeight() || y >= w.getMaxHeight() - head) break;
                Block cand = w.getBlockAt(base.getX(), y, base.getZ());
                boolean matched = isManaged
                        ? (managed != null && managed.matches(cand, match))
                        : (matPred != null && matPred.test(cand.getType()));
                if (matched && hasHeadroom(cand, head)) {
                    tb.blocks = List.of(cand);
                    tb.location = cand.getLocation().add(0.5, 1.0, 0.5);
                    break;
                }
            }
            return tb;
        };
    }

    private static @Nullable Predicate<Material> compileWhereBlock(@Nullable Object raw, CompileContext cctx) {
        if (raw == null) return null;
        String s = raw.toString().trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("block:")) {
            return cctx.blockMatcher(s.substring(6).trim());
        }
        return null;
    }

    private static boolean resolveExcludePassive(@Nullable String raw, CompileContext cctx) {
        if (raw == null || raw.isBlank()) return false;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s)) return true;
        if (s.startsWith("pref:")) {
            return cctx.hasPreferenceBit(cctx.preferenceBit(s.substring(5).trim()));
        }
        return false;
    }

    private static List<Block> bfsVein(Block start, int maxBlocks) {
        Material target = start.getType();
        List<Block> out = new ArrayList<>(Math.min(maxBlocks, 16));
        Set<Long> seen = new HashSet<>();
        Deque<Block> q = new ArrayDeque<>();
        q.add(start);
        seen.add(packBlock(start));
        while (!q.isEmpty() && out.size() < maxBlocks) {
            Block cur = q.poll();
            out.add(cur);
            for (BlockFace f : NEIGHBORS_6) {
                Block nb = cur.getRelative(f);
                if (isRegionOwned(nb) && nb.getType() == target && seen.add(packBlock(nb))) {
                    q.add(nb);
                }
            }
        }
        return out;
    }

    private static boolean isRegionOwned(Block b) {
        if (Bukkit.getServer() == null) return true;
        if (!b.getWorld().isChunkLoaded(b.getX() >> 4, b.getZ() >> 4)) return false;
        return !CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(b);
    }

    private static long packBlock(Block b) {
        return (((long) (b.getX() & 0x3FFFFFF)) << 38) | (((long) (b.getZ() & 0x3FFFFFF)) << 12) | (b.getY() & 0xFFFL);
    }

    private static boolean hasHeadroom(Block floor, int headroom) {
        for (int i = 1; i <= headroom; i++) {
            if (floor.getRelative(0, i, 0).getType().isSolid()) return false;
        }
        return true;
    }

}

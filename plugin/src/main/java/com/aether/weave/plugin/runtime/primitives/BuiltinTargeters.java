package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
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
        bind(reg, "self", "Targets the skill actor", (_, _) -> (ctx, _) -> {
            TargetSet tb = ctx.scratchTargets();
            tb.setEntity(ctx.actor());
            return tb;
        });

        TargeterCompiler primaryCompiler = (spec, cctx) -> {
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            return (ctx, _) -> {
                TargetSet tb = ctx.scratchTargets();
                LivingEntity target = ctx.primaryEntity();
                if (target != null && (!excl || !ctx.services().isPassiveEntity(target))) {
                    tb.setEntity(target);
                } else {
                    tb.clear();
                }
                return tb;
            };
        };
        bind(reg, "victim", "Primary hit victim", primaryCompiler);
        bind(reg, "attacker", "Primary attacking entity", primaryCompiler);
        bind(reg, "killer", "Primary killing entity", primaryCompiler);

        bind(reg, "hooked_entity", "Living entity currently hooked by actor's fish hook", (spec, cctx) -> {
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            return (ctx, _) -> {
                TargetSet tb = ctx.scratchTargets();
                FishHook hook = ctx.actor().getFishHook();
                if (hook != null && hook.isValid() && hook.getHookedEntity() instanceof LivingEntity le
                        && !le.isDead() && (!excl || !ctx.services().isPassiveEntity(le))) {
                    tb.setEntity(le);
                } else {
                    tb.clear();
                }
                return tb;
            };
        });

        bind(reg, "event_block", "Block from the triggering block event", (_, _) -> (ctx, _) -> {
            TargetSet tb = new TargetSet();
            if (ctx.eventBlock() != null) {
                tb.blocks = List.of(ctx.eventBlock());
                tb.location = ctx.eventBlock().getLocation().add(0.5, 0.5, 0.5);
            }
            return tb;
        });

        bind(reg, "sphere", "Entities within a spherical radius", (spec, cctx) -> {
            ParamReader pr = cctx.params(spec.params());
            BoundNumber radius = pr.num("radius", 4.0).clamped(0.5, 24.0);
            int hardMax = cctx.hardMaxEntities();
            BoundNumber max = pr.num("max", 12.0).clamped(1.0, hardMax);
            TeamFilter team = TeamFilter.parse(pr.str("team", "enemy"));
            TargetSort sort = TargetSort.parse(pr.str("sort", "nearest"));
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            CompiledTag hasTag = pr.has("has-tag") ? pr.tag(pr.str("has-tag", "")) : null;
            CompiledTag lacksTag = pr.has("lacks-tag") ? pr.tag(pr.str("lacks-tag", "")) : null;
            return (ctx, originOverride) -> {
                Location origin = originOverride != null ? originOverride : ctx.actor().getLocation();
                double r = radius.eval(ctx.vars());
                int cap = (int) Math.round(max.eval(ctx.vars()));
                List<LivingEntity> list = ctx.services().queryEntitiesInSphere(ctx.actor(), origin, r, team, excl, cap, sort);
                if (hasTag != null) list.removeIf(le -> !ctx.services().hasEntityTag(le, hasTag));
                if (lacksTag != null) list.removeIf(le -> ctx.services().hasEntityTag(le, lacksTag));
                TargetSet tb = new TargetSet();
                if (list.size() == 1) tb.singleEntity = list.getFirst();
                else if (!list.isEmpty()) tb.entities = list;
                tb.location = origin;
                return tb;
            };
        });

        bind(reg, "cone", "Enemies inside a horizontal forward cone", (spec, cctx) -> {
            ParamReader pr = cctx.params(spec.params());
            BoundNumber radius = pr.num("radius", 5.0).clamped(1.0, 20.0);
            BoundNumber cosMinNum = pr.num("angle", 70.0).map(a -> Math.cos(Math.toRadians(a * 0.5)));
            int hardMax = cctx.hardMaxEntities();
            boolean excl = resolveExcludePassive(spec.excludePassive(), cctx);
            TeamFilter team = TeamFilter.parse(pr.str("team", "enemy"));
            return (ctx, originOverride) -> {
                Location origin = originOverride != null ? originOverride : ctx.actor().getLocation();
                double r = radius.eval(ctx.vars());
                double cosMin = cosMinNum.eval(ctx.vars());
                Vector look = ctx.actor().getLocation().getDirection().setY(0).normalize();
                List<LivingEntity> list = ctx.services().queryEntitiesInSphere(ctx.actor(), origin, r, team, excl, hardMax, TargetSort.NEAREST);
                list.removeIf(le -> {
                    Vector to = le.getLocation().toVector().subtract(origin.toVector()).setY(0);
                    return to.lengthSquared() > 0.01 && look.dot(to.normalize()) < cosMin;
                });
                TargetSet tb = new TargetSet();
                tb.entities = list;
                tb.location = origin;
                return tb;
            };
        });

        bind(reg, "raycast", "First living entity along actor line of sight", (spec, cctx) -> {
            ParamReader pr = cctx.params(spec.params());
            double maxRange = Math.max(1.0, cctx.raycastMaxDistance());
            BoundNumber range = pr.num("range", "value", 12.0).clamped(1.0, maxRange);
            return (ctx, _) -> {
                double r = range.eval(ctx.vars());
                Location eye = ctx.actor().getEyeLocation();
                var hit = eye.getWorld().rayTraceEntities(eye, eye.getDirection(), r,
                        e -> e instanceof LivingEntity && !e.getUniqueId().equals(ctx.actor().getUniqueId()));
                TargetSet tb = ctx.scratchTargets();
                if (hit != null && hit.getHitEntity() instanceof LivingEntity le) {
                    tb.setEntity(le);
                } else {
                    tb.clear();
                    tb.location = eye.add(eye.getDirection().multiply(r));
                }
                return tb;
            };
        });

        bind(reg, "ground_sphere", "Surface air/matching blocks in a horizontal disc", (spec, cctx) -> {
            Map<String, Object> p = spec.params();
            BoundNumber radius = cctx.number(p.get("radius"), 3.0);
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

        bind(reg, "vein", "Connected same-material block BFS from event block", (spec, cctx) -> {
            Map<String, Object> p = spec.params();
            BoundNumber max = cctx.number(p.getOrDefault("max", p.get("value")), 16.0);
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

        bind(reg, "box", "Cuboid region of breakable blocks centered on event block or origin", (spec, cctx) -> {
            Map<String, Object> p = spec.params();
            BoundNumber radiusSide = p.containsKey("radius")
                    ? cctx.number(p.get("radius"), 1.0).map(r -> Math.max(0.0, r) * 2.0 + 1.0)
                    : null;
            BoundNumber bw = p.containsKey("width") ? cctx.number(p.get("width"), 3.0)
                    : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
            BoundNumber bh = p.containsKey("height") ? cctx.number(p.get("height"), 3.0)
                    : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
            BoundNumber bd = p.containsKey("depth") ? cctx.number(p.get("depth"), 1.0)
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

        bind(reg, "column_up", "Nearest matching block straight above actor", (spec, cctx) -> compileColumn(spec, cctx, 1));
        bind(reg, "column_down", "Nearest matching block straight below actor", (spec, cctx) -> compileColumn(spec, cctx, -1));
    }

    private static CompiledTargeter compileColumn(TargeterSpec spec, CompileContext cctx, int stepY) {
        Map<String, Object> p = spec.params();
        BoundNumber maxDist = cctx.number(p.getOrDefault("max-distance", p.get("value")), 32.0);
        BoundNumber headroom = cctx.number(p.get("headroom"), 2.0);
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
        Location loc = b.getLocation();
        return loc.isChunkLoaded() && Bukkit.isOwnedByCurrentRegion(loc);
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

    private static void bind(StrandRegistry reg, String id, String desc, TargeterCompiler compiler) {
        reg.registerTargeter(PrimitiveMetadata.simple(Category.TARGETER, id, desc, true), compiler);
    }
}

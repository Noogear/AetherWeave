package com.aether.weave.plugin.mechanic.targeter;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldTargetSelector;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.PaperFoldRuntimeContext;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.toRawMap;

/**
 * Registers all Paper custom {@link FoldTargetSelector}s ({@code attacker}, {@code killer},
 * {@code hooked_entity}, {@code vein}, {@code box}, {@code column_up}, {@code column_down},
 * {@code ground_sphere}) directly into {@link FoldRegistry} at {@link FoldRegistry#PRIORITY_PAPER},
 * fixing custom targeter fallback-to-self and dropped block buffers.
 */
public final class PaperTargetSelectors {

    private static final String OWNER = "aetherweave:paper";
    private static final BlockFace[] NEIGHBORS_6 = {
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private record PrimarySpec(boolean excludePassive) {}
    private record VeinSpec(BoundNumber<VarScope> maxBlocks, int hardMax) {}
    private record BoxSpec(BoundNumber<VarScope> w, BoundNumber<VarScope> h, BoundNumber<VarScope> d,
                           int hardMax, @Nullable Predicate<Material> whereMat) {}
    private record ColumnSpec(int stepY, BoundNumber<VarScope> maxDist, BoundNumber<VarScope> headroom,
                              String match, boolean managed, @Nullable Predicate<Material> matPred,
                              @Nullable ManagedBlockCapability boundManaged) {}
    private record GroundSphereSpec(boolean entityMode, BoundNumber<VarScope> radius, BoundNumber<VarScope> max,
                                    TeamFilter team, boolean excludePassive, int hardMaxBlocks,
                                    @Nullable Predicate<Material> whereMat) {}

    private PaperTargetSelectors() {}

    public static void registerAll(FoldRegistry reg) {
        registerPrimary(reg, "attacker", "Primary attacking entity");
        registerPrimary(reg, "killer", "Primary killing entity");

        reg.registerTargetSelector(FoldTargetSelector.custom(
                "hooked_entity", List.of(), "Living entity currently hooked by actor's fish hook", true, false,
                (m, _, _, _) -> new TargetExpr.Custom("hooked_entity", m != null ? toRawMap(m) : Map.of(), false),
                (expr, _, _) -> new PrimarySpec(parseExcludePassive(expr.params())),
                (ctx, buf, spec) -> {
                    PaperFoldRuntimeContext p = (PaperFoldRuntimeContext) ctx;
                    boolean excl = spec instanceof PrimarySpec ps && ps.excludePassive();
                    FishHook hook = p.actor().getFishHook();
                    if (hook != null && hook.isValid() && hook.getHookedEntity() instanceof LivingEntity le
                            && !le.isDead() && (!excl || !p.services().isPassiveEntity(le))) {
                        return p.setSingleEntity(buf, le, le.getLocation());
                    }
                    return p.setEmptyTarget(buf, null);
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);

        reg.registerTargetSelector(FoldTargetSelector.custom(
                "vein", List.of(), "Connected same-material block BFS from event block", false, true,
                (m, sc, _, _) -> new TargetExpr.Custom("vein", m != null ? toRawMap(m) : (sc != null ? Map.of("max", sc) : Map.of()), false),
                (expr, t1, ctx) -> {
                    PaperFoldCompileSupport sup = asSupport(ctx);
                    Object rawMax = firstPresent(expr.params(), "max-blocks", "max_blocks", "max", "value");
                    BoundNumber<VarScope> maxNum = bindNum(sup, t1, rawMax, 16.0);
                    int hardMax = sup != null ? sup.rules().hardMaxBlocks() : 64;
                    return new VeinSpec(maxNum, hardMax);
                },
                (ctx, buf, spec) -> {
                    PaperFoldRuntimeContext p = (PaperFoldRuntimeContext) ctx;
                    Block start = p.payload().eventBlock;
                    if (start == null) return p.setEmptyTarget(buf, p.actor().getLocation());
                    VeinSpec vs = spec instanceof VeinSpec v ? v : new VeinSpec(BoundNumber.constant(16.0), 64);
                    int limit = evalInt(p, vs.maxBlocks(), 1, vs.hardMax());
                    List<Block> blocks = bfsVein(start, limit);
                    return p.setBlocks(buf, blocks, start.getLocation().add(0.5, 0.5, 0.5));
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);

        reg.registerTargetSelector(FoldTargetSelector.custom(
                "box", List.of(), "Cuboid region of breakable blocks centered on event block or origin", false, true,
                (m, _, _, _) -> new TargetExpr.Custom("box", m != null ? toRawMap(m) : Map.of(), false),
                (expr, t1, ctx) -> compileBox(expr.params(), t1, asSupport(ctx)),
                PaperTargetSelectors::populateBox
        ), OWNER, FoldRegistry.PRIORITY_PAPER);

        registerColumn(reg, "column_up", 1, "Nearest matching block straight above actor");
        registerColumn(reg, "column_down", -1, "Nearest matching block straight below actor");

        reg.registerTargetSelector(FoldTargetSelector.custom(
                "ground_sphere", List.of(), "Entities or surface blocks in a horizontal disc", true, true,
                (m, sc, _, _) -> new TargetExpr.Custom("ground_sphere", m != null ? toRawMap(m) : (sc != null ? Map.of("radius", sc) : Map.of()), true),
                (expr, t1, ctx) -> compileGroundSphere(expr.params(), t1, asSupport(ctx)),
                PaperTargetSelectors::populateGroundSphere
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static void registerPrimary(FoldRegistry reg, String id, String desc) {
        reg.registerTargetSelector(FoldTargetSelector.custom(
                id, List.of(), desc, true, false,
                (m, _, _, _) -> new TargetExpr.Custom(id, m != null ? toRawMap(m) : Map.of(), false),
                (expr, _, _) -> new PrimarySpec(parseExcludePassive(expr.params())),
                (ctx, buf, spec) -> {
                    PaperFoldRuntimeContext p = (PaperFoldRuntimeContext) ctx;
                    boolean excl = spec instanceof PrimarySpec ps && ps.excludePassive();
                    LivingEntity target = p.payload().primaryEntity;
                    if (target != null && (!excl || !p.services().isPassiveEntity(target))) {
                        return p.setSingleEntity(buf, target, target.getLocation());
                    }
                    return p.setEmptyTarget(buf, null);
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static void registerColumn(FoldRegistry reg, String id, int stepY, String desc) {
        reg.registerTargetSelector(FoldTargetSelector.custom(
                id, List.of(), desc, false, true,
                (m, sc, _, _) -> new TargetExpr.Custom(id, m != null ? toRawMap(m) : (sc != null ? Map.of("max-distance", sc) : Map.of()), false),
                (expr, t1, ctx) -> {
                    PaperFoldCompileSupport sup = asSupport(ctx);
                    Map<String, Object> params = expr.params();
                    BoundNumber<VarScope> maxDist = bindNum(sup, t1, firstPresent(params, "max-distance", "max_distance", "value"), 32.0);
                    BoundNumber<VarScope> headroom = bindNum(sup, t1, params.get("headroom"), 2.0);
                    String match = String.valueOf(params.getOrDefault("match", "")).trim();
                    boolean isManaged = match.startsWith("managed:");
                    Predicate<Material> matPred = (!isManaged && sup != null && !match.isEmpty()) ? sup.blockMatcher(match) : null;
                    ManagedBlockCapability bound = (isManaged && sup != null && sup.services() != null)
                            ? sup.services().capabilityOrNull(ManagedBlockCapability.class) : null;
                    return new ColumnSpec(stepY, maxDist, headroom, match, isManaged, matPred, bound);
                },
                (ctx, buf, spec) -> populateColumn((PaperFoldRuntimeContext) ctx, buf, (ColumnSpec) spec)
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static BoxSpec compileBox(Map<String, Object> p, Map<String, Double> t1, @Nullable PaperFoldCompileSupport sup) {
        BoundNumber<VarScope> radiusSide = p.containsKey("radius")
                ? bindNum(sup, t1, p.get("radius"), 1.0).map(r -> Math.max(0.0, r) * 2.0 + 1.0)
                : null;
        BoundNumber<VarScope> bw = p.containsKey("width") ? bindNum(sup, t1, p.get("width"), 3.0)
                : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
        BoundNumber<VarScope> bh = p.containsKey("height") ? bindNum(sup, t1, p.get("height"), 3.0)
                : (radiusSide != null ? radiusSide : BoundNumber.constant(3.0));
        BoundNumber<VarScope> bd = p.containsKey("depth") ? bindNum(sup, t1, p.get("depth"), 1.0)
                : (radiusSide != null ? radiusSide : BoundNumber.constant(1.0));
        int hardMax = sup != null ? sup.rules().hardMaxBlocks() : 64;
        return new BoxSpec(bw, bh, bd, hardMax, compileWhereBlock(p.get("where"), sup));
    }

    private static int populateBox(FoldRuntimeContext ctx, int buf, @Nullable Object specObj) {
        PaperFoldRuntimeContext p = (PaperFoldRuntimeContext) ctx;
        BoxSpec spec = specObj instanceof BoxSpec bs ? bs : new BoxSpec(BoundNumber.constant(3), BoundNumber.constant(3), BoundNumber.constant(1), 64, null);
        Block center = p.payload().eventBlock;
        if (center == null) {
            Location anchor = p.payload().origin != null ? p.payload().origin : p.actor().getLocation();
            center = anchor != null ? anchor.getBlock() : null;
        }
        if (center == null) return p.setEmptyTarget(buf, null);
        int w = evalInt(p, spec.w(), 1, 7);
        int h = evalInt(p, spec.h(), 1, 7);
        int d = evalInt(p, spec.d(), 1, 7);
        List<Block> blocks = new ArrayList<>();
        for (int dx = -(w / 2); dx <= w / 2 && blocks.size() < spec.hardMax(); dx++) {
            for (int dy = -(h / 2); dy <= h / 2 && blocks.size() < spec.hardMax(); dy++) {
                for (int dz = -(d / 2); dz <= d / 2 && blocks.size() < spec.hardMax(); dz++) {
                    Block b = center.getRelative(dx, dy, dz);
                    if (!isRegionOwned(b)) continue;
                    Material m = b.getType();
                    if (!m.isAir() && m.getHardness() >= 0f && (spec.whereMat() == null || spec.whereMat().test(m))) {
                        blocks.add(b);
                    }
                }
            }
        }
        return p.setBlocks(buf, blocks, center.getLocation().add(0.5, 0.5, 0.5));
    }

    private static int populateColumn(PaperFoldRuntimeContext p, int buf, ColumnSpec spec) {
        int limit = evalInt(p, spec.maxDist(), 1, 256);
        int head = evalInt(p, spec.headroom(), 0, 8);
        Block base = p.actor().getLocation().subtract(0, 0.25, 0).getBlock();
        World w = base.getWorld();
        ManagedBlockCapability managed = spec.managed()
                ? (spec.boundManaged() != null ? spec.boundManaged() : p.services().capabilityOrNull(ManagedBlockCapability.class))
                : null;
        for (int i = 2; i <= limit; i++) {
            int y = base.getY() + i * spec.stepY();
            if (y < w.getMinHeight() || y >= w.getMaxHeight() - head) break;
            Block cand = w.getBlockAt(base.getX(), y, base.getZ());
            boolean matched = spec.managed()
                    ? (managed != null && managed.matches(cand, spec.match()))
                    : (spec.matPred() != null && spec.matPred().test(cand.getType()));
            if (matched && hasHeadroom(cand, head)) {
                Location dest = cand.getLocation().add(0.5, 1.0, 0.5);
                return p.setBlocks(buf, List.of(cand), dest);
            }
        }
        return p.setEmptyTarget(buf, null);
    }

    private static GroundSphereSpec compileGroundSphere(Map<String, Object> p, Map<String, Double> t1, @Nullable PaperFoldCompileSupport sup) {
        boolean hasWhere = p.containsKey("where");
        boolean entityMode = !hasWhere && (p.containsKey("team") || p.containsKey("max"));
        BoundNumber<VarScope> rad = bindNum(sup, t1, firstPresent(p, "radius", "value"), 3.0);
        BoundNumber<VarScope> max = bindNum(sup, t1, p.get("max"), 10.0);
        TeamFilter team = parseTeam(p.get("team"));
        int hardMaxBlocks = sup != null ? sup.rules().hardMaxBlocks() : 64;
        return new GroundSphereSpec(entityMode, rad, max, team, parseExcludePassive(p), hardMaxBlocks, compileWhereBlock(p.get("where"), sup));
    }

    private static int populateGroundSphere(FoldRuntimeContext ctx, int buf, @Nullable Object specObj) {
        PaperFoldRuntimeContext p = (PaperFoldRuntimeContext) ctx;
        GroundSphereSpec spec = specObj instanceof GroundSphereSpec gs ? gs
                : new GroundSphereSpec(false, BoundNumber.constant(3.0), BoundNumber.constant(10.0), TeamFilter.ENEMY, false, 64, null);
        Location origin = p.payload().origin != null ? p.payload().origin : p.actor().getLocation();
        if (spec.entityMode()) {
            double r = evalDouble(p, spec.radius(), 0.5, 24.0);
            int cap = evalInt(p, spec.max(), 1, 32);
            List<LivingEntity> ents = p.services().queryEntitiesInSphere(
                    p.actor(), origin, r, spec.team(), spec.excludePassive(), cap, TargetSort.NEAREST);
            return p.setEntities(buf, ents, origin);
        }
        int r = evalInt(p, spec.radius(), 1, 8);
        int rSq = r * r;
        List<Block> blocks = new ArrayList<>();
        Block center = origin.getBlock();
        for (int dx = -r; dx <= r && blocks.size() < spec.hardMaxBlocks(); dx++) {
            for (int dz = -r; dz <= r && blocks.size() < spec.hardMaxBlocks(); dz++) {
                if (dx * dx + dz * dz > rSq) continue;
                Block b = center.getRelative(dx, 0, dz);
                if (!isRegionOwned(b)) continue;
                boolean ok = spec.whereMat() != null ? spec.whereMat().test(b.getType()) : b.getType().isAir();
                if (ok && b.getRelative(BlockFace.DOWN).getType().isSolid()) blocks.add(b);
            }
        }
        return p.setBlocks(buf, blocks, origin);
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
                if (isRegionOwned(nb) && nb.getType() == target && seen.add(packBlock(nb))) q.add(nb);
            }
        }
        return out;
    }

    private static @Nullable PaperFoldCompileSupport asSupport(@Nullable FoldCompileContext ctx) {
        return ctx instanceof PaperFoldCompileSupport s ? s : null;
    }

    private static BoundNumber<VarScope> bindNum(@Nullable PaperFoldCompileSupport sup, Map<String, Double> t1, @Nullable Object raw, double def) {
        if (sup != null) {
            CompileContext cctx = sup.newCompileContext(null, "target", t1, null);
            return cctx.number(raw, def);
        }
        if (raw instanceof Number n) return BoundNumber.constant(n.doubleValue());
        if (raw != null) {
            try { return BoundNumber.constant(Double.parseDouble(raw.toString().trim())); }
            catch (NumberFormatException ignored) {}
        }
        return BoundNumber.constant(def);
    }

    private static int evalInt(PaperFoldRuntimeContext p, BoundNumber<VarScope> num, int min, int max) {
        if (num.isConstant()) return Math.max(min, Math.min(max, (int) Math.round(num.constantValue())));
        RuntimeInvocation inv = p.acquireInvocation();
        try { return num.evalInt(inv, min, max); } finally { inv.release(); }
    }

    private static double evalDouble(PaperFoldRuntimeContext p, BoundNumber<VarScope> num, double min, double max) {
        if (num.isConstant()) return Math.max(min, Math.min(max, num.constantValue()));
        RuntimeInvocation inv = p.acquireInvocation();
        try { return num.evalClamped(inv, min, max); } finally { inv.release(); }
    }

    private static @Nullable Object firstPresent(Map<String, Object> map, String... keys) {
        for (String k : keys) if (map.containsKey(k)) return map.get(k);
        return null;
    }

    private static boolean parseExcludePassive(Map<String, Object> params) {
        Object raw = firstPresent(params, "exclude-passive", "exclude_passive");
        return raw != null && Boolean.parseBoolean(raw.toString().trim());
    }

    private static TeamFilter parseTeam(@Nullable Object raw) {
        if (raw == null) return TeamFilter.ENEMY;
        try { return TeamFilter.valueOf(raw.toString().trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ignored) { return TeamFilter.ENEMY; }
    }

    private static @Nullable Predicate<Material> compileWhereBlock(@Nullable Object raw, @Nullable PaperFoldCompileSupport sup) {
        if (raw == null || sup == null) return null;
        String s = raw.toString().trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("block:")) return sup.blockMatcher(s.substring(6).trim());
        return null;
    }

    private static boolean isRegionOwned(Block b) {
        if (Bukkit.getServer() == null) return true;
        if (!b.getWorld().isChunkLoaded(b.getX() >> 4, b.getZ() >> 4)) return false;
        return !FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(b);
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

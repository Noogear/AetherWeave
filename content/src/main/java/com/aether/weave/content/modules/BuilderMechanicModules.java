package com.aether.weave.content.modules;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.api.spi.WeaveCapabilities.PlacedBlockCapability;
import com.aether.weave.api.spi.WeaveCapabilities.TempBlockCapability;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Orientable;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Chest;
import org.bukkit.block.data.type.Slab;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Builder &amp; terrain Tier 3 mechanic modules ({@code surface_swap}, {@code block_rotator}, {@code void_cloud}). */
public final class BuilderMechanicModules {

    private BuilderMechanicModules() {}

    public static void registerAll(StrandRegistry registry) {
        registry.registerModule(new SurfaceSwapModule());
        registry.registerModule(new BlockRotatorModule());
        registry.registerModule(new VoidCloudModule());
    }

    private static final class SurfaceSwapModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "surface_swap");
        private static final Set<Material> FORBIDDEN = Set.of(
                Material.BEDROCK, Material.BARRIER, Material.COMMAND_BLOCK, Material.CHAIN_COMMAND_BLOCK,
                Material.REPEATING_COMMAND_BLOCK, Material.SPAWNER, Material.END_PORTAL_FRAME, Material.END_PORTAL,
                Material.NETHER_PORTAL, Material.REINFORCED_DEEPSLATE, Material.TRIAL_SPAWNER, Material.VAULT
        );

        private static final ParamKey<BoundNumber<VarScope>> PARAM_MAX_BLOCKS = ParamKey.formula("max-blocks", ctx -> 9.0 + ctx.activeLevel() * 6.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_REACH = ParamKey.formula("reach", ctx -> 7.0 + ctx.activeLevel() * 1.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Flood-fill planar surface block swapper", null,
                    PARAM_MAX_BLOCKS, PARAM_REACH);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> maxBlocksNum = PARAM_MAX_BLOCKS.read(config, cctx).clamped(1.0, 49.0);
            BoundNumber<VarScope> maxDistNum = PARAM_REACH.read(config, cctx).clamped(4.0, 14.0);
            PlacedBlockCapability boundPlaced = cctx.capability(PlacedBlockCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                RayTraceResult rt = p.rayTraceBlocks(maxDistNum.eval(ctx.vars()));
                if (rt == null || rt.getHitBlock() == null || rt.getHitBlockFace() == null) return 0;
                Block origin = rt.getHitBlock();
                Material origMat = origin.getType();
                if (!origMat.isSolid() || FORBIDDEN.contains(origMat) || origin.getState(false) instanceof TileState) return 0;

                Material replaceMat = pickBlockMaterial(p.getInventory().getItemInOffHand(), origMat);
                if (replaceMat == null) replaceMat = pickBlockMaterial(p.getInventory().getItemInMainHand(), origMat);
                if (replaceMat == null) { svc.sendLocalizedActionBar(p, "swap", "module.swap-no-block", 2200L); return 0; }
                if (replaceMat == origMat) { svc.sendLocalizedActionBar(p, "swap", "module.swap-same", 1800L); return 0; }

                int maxBlocks = (int) Math.round(maxBlocksNum.eval(ctx.vars()));
                BlockFace face = rt.getHitBlockFace();
                int[][] axes = planarAxes(face);
                boolean creative = p.getGameMode() == GameMode.CREATIVE;
                int available = creative ? maxBlocks : countPlainMaterial(p, replaceMat);
                if (available <= 0) { svc.sendLocalizedActionBar(p, "swap", "module.swap-no-block", 2200L); return 0; }
                int limit = Math.min(maxBlocks, available);

                List<Block> matched = new ArrayList<>(limit);
                Set<Long> visited = new HashSet<>();
                Deque<Block> queue = new ArrayDeque<>();
                queue.add(origin);
                visited.add(packPos(origin.getX(), origin.getY(), origin.getZ()));
                while (!queue.isEmpty() && matched.size() < limit) {
                    Block cur = queue.poll();
                    if (cur.getType() != origMat || cur.getState(false) instanceof TileState) continue;
                    if (!Bukkit.isOwnedByCurrentRegion(cur.getLocation())) continue;
                    if (!svc.canBreakBlock(p, cur) || !svc.canPlaceBlock(p, cur.getLocation())) continue;
                    Block front = cur.getRelative(face);
                    if (front.getType().isSolid() && front.getType().isOccluding()) continue;
                    matched.add(cur);
                    for (int[] d : axes) {
                        Block nb = cur.getRelative(d[0], d[1], d[2]);
                        long k = packPos(nb.getX(), nb.getY(), nb.getZ());
                        if (visited.add(k) && nb.getType() == origMat
                                && Math.abs(nb.getX() - origin.getX()) <= 6
                                && Math.abs(nb.getY() - origin.getY()) <= 6
                                && Math.abs(nb.getZ() - origin.getZ()) <= 6) {
                            queue.add(nb);
                        }
                    }
                }
                if (matched.isEmpty()) return 0;

                if (!creative && !consumePlainMaterial(p, replaceMat, matched.size())) return 0;
                PlacedBlockCapability placed = boundPlaced != null ? boundPlaced : svc.capabilityOrNull(PlacedBlockCapability.class);
                for (Block b : matched) {
                    b.setType(replaceMat, false);
                    if (placed != null) placed.markPlaced(b);
                }
                if (!creative) {
                    var leftover = p.getInventory().addItem(new ItemStack(origMat, matched.size()));
                    leftover.values().forEach(rem -> p.getWorld().dropItemNaturally(p.getLocation(), rem));
                }
                p.playSound(origin.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_PLACE, 0.8f, 1.25f);
                svc.sendLocalizedActionBar(p, "swap", "module.swap-done", 2200L, "count", matched.size());
                return matched.size();
            };
        }

        private static @Nullable Material pickBlockMaterial(@Nullable ItemStack stack, Material avoid) {
            if (stack == null || stack.getType().isAir()) return null;
            Material m = stack.getType();
            if (!m.isBlock() || !m.isSolid() || FORBIDDEN.contains(m) || m == avoid) return null;
            if (stack.hasItemMeta() && stack.getItemMeta().hasDisplayName()) return null;
            return m;
        }

        private static int[][] planarAxes(BlockFace face) {
            return switch (face) {
                case UP, DOWN -> new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}};
                case NORTH, SOUTH -> new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}};
                default -> new int[][]{{0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};
            };
        }

        private static long packPos(int x, int y, int z) {
            return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
        }

        private static int countPlainMaterial(Player p, Material mat) {
            int total = 0;
            for (ItemStack s : p.getInventory().getStorageContents()) {
                if (s != null && s.getType() == mat && (!s.hasItemMeta() || !s.getItemMeta().hasDisplayName())) total += s.getAmount();
            }
            ItemStack off = p.getInventory().getItemInOffHand();
            if (off.getType() == mat && (!off.hasItemMeta() || !off.getItemMeta().hasDisplayName())) total += off.getAmount();
            return total;
        }

        private static boolean consumePlainMaterial(Player p, Material mat, int amount) {
            if (countPlainMaterial(p, mat) < amount) return false;
            int rem = amount;
            ItemStack off = p.getInventory().getItemInOffHand();
            if (rem > 0 && off.getType() == mat && (!off.hasItemMeta() || !off.getItemMeta().hasDisplayName())) {
                int take = Math.min(rem, off.getAmount());
                off.setAmount(off.getAmount() - take);
                p.getInventory().setItemInOffHand(off.getAmount() > 0 ? off : null);
                rem -= take;
            }
            ItemStack[] contents = p.getInventory().getStorageContents();
            for (int i = 0; i < contents.length && rem > 0; i++) {
                ItemStack s = contents[i];
                if (s != null && s.getType() == mat && (!s.hasItemMeta() || !s.getItemMeta().hasDisplayName())) {
                    int take = Math.min(rem, s.getAmount());
                    s.setAmount(s.getAmount() - take);
                    if (s.getAmount() <= 0) contents[i] = null;
                    rem -= take;
                }
            }
            p.getInventory().setStorageContents(contents);
            return rem == 0;
        }
    }

    private static final class BlockRotatorModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "block_rotator");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_REACH = ParamKey.formula("reach", ctx -> 6.0 + ctx.activeLevel() * 1.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Rotates directional, orientable, and slab blocks", null, PARAM_REACH);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> reachNum = PARAM_REACH.read(config, cctx).clamped(4.0, 12.0);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                RayTraceResult rt = p.rayTraceBlocks(reachNum.eval(ctx.vars()));
                if (rt == null || rt.getHitBlock() == null) return 0;
                Block b = rt.getHitBlock();
                if (!svc.canPlaceBlock(p, b.getLocation())) return 0;
                BlockData data = b.getBlockData();
                if (data instanceof Chest || data instanceof Bed) return 0;

                boolean changed = false;
                if (data instanceof Slab slab) {
                    if (slab.getType() == Slab.Type.BOTTOM) { slab.setType(Slab.Type.TOP); changed = true; }
                    else if (slab.getType() == Slab.Type.TOP) { slab.setType(Slab.Type.BOTTOM); changed = true; }
                } else if (p.isSneaking() && data instanceof Bisected bis) {
                    bis.setHalf(bis.getHalf() == Bisected.Half.TOP ? Bisected.Half.BOTTOM : Bisected.Half.TOP);
                    changed = true;
                } else if (data instanceof Directional dir) {
                    List<BlockFace> faces = new ArrayList<>(dir.getFaces());
                    if (!faces.isEmpty()) { dir.setFacing(faces.get((faces.indexOf(dir.getFacing()) + 1) % faces.size())); changed = true; }
                } else if (data instanceof Orientable ori) {
                    List<Axis> axes = new ArrayList<>(ori.getAxes());
                    if (!axes.isEmpty()) { ori.setAxis(axes.get((axes.indexOf(ori.getAxis()) + 1) % axes.size())); changed = true; }
                }
                if (!changed) return 0;
                b.setBlockData(data, false);
                p.playSound(b.getLocation(), Sound.BLOCK_WOODEN_BUTTON_CLICK_ON, 0.7f, 1.35f);
                svc.sendLocalizedActionBar(p, "rotate", "module.rotate-done", 1400L);
                return 1;
            };
        }
    }

    private static final class VoidCloudModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "void_cloud");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_RADIUS = ParamKey.formula("radius", 1.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DURATION = ParamKey.formula("duration", ctx -> 100.0 + ctx.activeLevel() * 25.0);
        private static final ParamKey<String> PARAM_MATERIAL = ParamKey.string("material", "WHITE_STAINED_GLASS");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Spawns a temporary void-safety cloud platform beneath the player", null,
                    PARAM_RADIUS, PARAM_DURATION, PARAM_MATERIAL);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> radiusNum = PARAM_RADIUS.read(config, cctx).clamped(0.0, 2.0);
            BoundNumber<VarScope> durNum = PARAM_DURATION.read(config, cctx).clamped(40.0, 300.0);
            Material mat = Material.matchMaterial(PARAM_MATERIAL.read(config, cctx).toUpperCase(Locale.ROOT));
            Material cloudMat = (mat != null && mat.isBlock()) ? mat : Material.WHITE_STAINED_GLASS;
            TempBlockCapability boundTemp = cctx.capability(TempBlockCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                TempBlockCapability temp = boundTemp != null ? boundTemp : svc.capabilityOrNull(TempBlockCapability.class);
                if (temp == null) return 0;
                int r = (int) Math.round(radiusNum.eval(ctx.vars()));
                long dur = Math.round(durNum.eval(ctx.vars()));
                Location base = p.getLocation().getBlock().getLocation().add(0, -1, 0);
                int placed = 0;
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        Location target = base.clone().add(dx, 0, dz);
                        if (!target.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(target)) continue;
                        if (!target.getBlock().getType().isAir() || !svc.canPlaceBlock(p, target)) continue;
                        if (temp.place(p, target, cloudMat, dur, false)) placed++;
                    }
                }
                if (placed == 0) return 0;
                p.setFallDistance(0f);
                svc.grantFallImmunity(p.getUniqueId(), 3000L);
                Vector v = p.getVelocity();
                if (v.getY() < -0.1) p.setVelocity(new Vector(v.getX() * 0.7, 0.18, v.getZ() * 0.7));
                p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation(), 16, 1.0, 0.2, 1.0, 0.03);
                p.playSound(p.getLocation(), Sound.BLOCK_WOOL_PLACE, 0.9f, 1.4f);
                svc.sendLocalizedActionBar(p, "cloud", "module.void-cloud", 2000L);
                return placed;
            };
        }
    }
}

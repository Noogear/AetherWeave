package com.aether.weave.content.modules;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.api.spi.WeaveCapabilities.CorpsePoolCapability;
import com.aether.weave.api.spi.WeaveCapabilities.ItemEscrowCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PlacedBlockCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PrivateVisualCapability;
import com.aether.weave.api.spi.WeaveCapabilities.TempBlockCapability;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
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
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Advanced compile-once Tier 3 {@link MechanicModule} SPI kernels depending strictly on
 * {@code :api} + Paper API with compile-time capability and damage-type slot binding.
 */
public final class AdvancedMechanicModules {

    private AdvancedMechanicModules() {}

    public static void registerAll(StrandRegistry registry) {
        registry.registerModule(new SurfaceSwapModule());
        registry.registerModule(new BlockRotatorModule());
        registry.registerModule(new VoidCloudModule());
        registry.registerModule(new ThrowingAxeModule());
        registry.registerModule(new TrajectorySightModule());
        registry.registerModule(new CorpseExplosionModule());
        registry.registerModule(new BoneLanceModule());
        registry.registerModule(new GrappleThrowModule());
        registry.registerModule(new PearlReboundModule());
    }

    /** 8a. {@code weave:surface_swap} — low-frequency planar surface block replacer (Skyblock/Survival builder tool). */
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
                double reach = maxDistNum.eval(ctx.vars());
                RayTraceResult rt = p.rayTraceBlocks(reach);
                if (rt == null || rt.getHitBlock() == null || rt.getHitBlockFace() == null) return 0;
                Block origin = rt.getHitBlock();
                Material origMat = origin.getType();
                if (!origMat.isSolid() || FORBIDDEN.contains(origMat) || origin.getState(false) instanceof TileState) return 0;

                // Pick replacement block from offhand first, else mainhand
                ItemStack off = p.getInventory().getItemInOffHand();
                ItemStack main = p.getInventory().getItemInMainHand();
                Material replaceMat = pickBlockMaterial(off, origMat);
                if (replaceMat == null) replaceMat = pickBlockMaterial(main, origMat);
                if (replaceMat == null) {
                    svc.sendLocalizedActionBar(p, "swap", "module.swap-no-block", 2200L);
                    return 0;
                }
                if (replaceMat == origMat) {
                    svc.sendLocalizedActionBar(p, "swap", "module.swap-same", 1800L);
                    return 0;
                }

                int maxBlocks = (int) Math.round(maxBlocksNum.eval(ctx.vars()));
                BlockFace face = rt.getHitBlockFace();
                int[][] axes = planarAxes(face);
                boolean creative = p.getGameMode() == GameMode.CREATIVE;
                int available = creative ? maxBlocks : countPlainMaterial(p, replaceMat);
                if (available <= 0) {
                    svc.sendLocalizedActionBar(p, "swap", "module.swap-no-block", 2200L);
                    return 0;
                }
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
                    // Only swap exposed surface blocks on the clicked face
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
                    ItemStack refund = new ItemStack(origMat, matched.size());
                    var leftover = p.getInventory().addItem(refund);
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
                if (s != null && s.getType() == mat && (!s.hasItemMeta() || !s.getItemMeta().hasDisplayName())) {
                    total += s.getAmount();
                }
            }
            ItemStack off = p.getInventory().getItemInOffHand();
            if (off.getType() == mat && (!off.hasItemMeta() || !off.getItemMeta().hasDisplayName())) {
                total += off.getAmount();
            }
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

    /** 8b. {@code weave:block_rotator} — cleanly rotates stairs, logs, slabs, trapdoors, and directional blocks. */
    private static final class BlockRotatorModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "block_rotator");

        private static final ParamKey<BoundNumber<VarScope>> PARAM_REACH = ParamKey.formula("reach", ctx -> 6.0 + ctx.activeLevel() * 1.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Rotates directional, orientable, and slab blocks", null,
                    PARAM_REACH);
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
                    if (slab.getType() == Slab.Type.BOTTOM) {
                        slab.setType(Slab.Type.TOP);
                        changed = true;
                    } else if (slab.getType() == Slab.Type.TOP) {
                        slab.setType(Slab.Type.BOTTOM);
                        changed = true;
                    }
                } else if (p.isSneaking() && data instanceof Bisected bis) {
                    bis.setHalf(bis.getHalf() == Bisected.Half.TOP ? Bisected.Half.BOTTOM : Bisected.Half.TOP);
                    changed = true;
                } else if (data instanceof Directional dir) {
                    List<BlockFace> faces = new ArrayList<>(dir.getFaces());
                    if (!faces.isEmpty()) {
                        int idx = faces.indexOf(dir.getFacing());
                        dir.setFacing(faces.get((idx + 1) % faces.size()));
                        changed = true;
                    }
                } else if (data instanceof Orientable ori) {
                    List<Axis> axes = new ArrayList<>(ori.getAxes());
                    if (!axes.isEmpty()) {
                        int idx = axes.indexOf(ori.getAxis());
                        ori.setAxis(axes.get((idx + 1) % axes.size()));
                        changed = true;
                    }
                }
                if (!changed) return 0;
                b.setBlockData(data, false);
                p.playSound(b.getLocation(), Sound.BLOCK_WOODEN_BUTTON_CLICK_ON, 0.7f, 1.35f);
                svc.sendLocalizedActionBar(p, "rotate", "module.rotate-done", 1400L);
                return 1;
            };
        }
    }

    /** 8c. {@code weave:void_cloud} — places a temporary 3x3 cloud platform below the player &amp; cushions fall. */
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
            Material mat = Material.matchMaterial(PARAM_MATERIAL.read(config, cctx).toUpperCase(java.util.Locale.ROOT));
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
                        Block b = target.getBlock();
                        if (!b.getType().isAir()) continue;
                        if (!svc.canPlaceBlock(p, target)) continue;
                        if (temp.place(p, target, cloudMat, dur, false)) {
                            placed++;
                        }
                    }
                }
                if (placed == 0) return 0;
                p.setFallDistance(0f);
                svc.grantFallImmunity(p.getUniqueId(), 3000L);
                Vector v = p.getVelocity();
                if (v.getY() < -0.1) {
                    p.setVelocity(new Vector(v.getX() * 0.7, 0.18, v.getZ() * 0.7));
                }
                p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation(), 16, 1.0, 0.2, 1.0, 0.03);
                p.playSound(p.getLocation(), Sound.BLOCK_WOOL_PLACE, 0.9f, 1.4f);
                svc.sendLocalizedActionBar(p, "cloud", "module.void-cloud", 2000L);
                return placed;
            };
        }
    }

    /** 9. {@code weave:throwing_axe} — spinning ItemDisplay boomerang axe backed by transactional escrow. */
    private static final class ThrowingAxeModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "throwing_axe");

        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 7.0 + ctx.activeLevel() * 2.5);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_RANGE = ParamKey.formula("range", ctx -> 14.0 + ctx.activeLevel() * 2.0);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.damageType("element");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Boomerang throwing axe with item escrow", null,
                    PARAM_DAMAGE, PARAM_RANGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx);
            BoundNumber<VarScope> rangeNum = PARAM_RANGE.read(config, cctx).clamped(8.0, 28.0);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
            ItemEscrowCapability boundEscrow = cctx.capability(ItemEscrowCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                ItemStack hand = p.getInventory().getItemInMainHand();
                if (!Tag.ITEMS_AXES.isTagged(hand.getType())) return 0;
                String token = "throw_axe:" + UUID.randomUUID();
                ItemStack snapshot = hand.clone();
                boolean creative = p.getGameMode() == GameMode.CREATIVE;
                ItemEscrowCapability escrow = boundEscrow != null ? boundEscrow : svc.capabilityOrNull(ItemEscrowCapability.class);
                if (!creative) {
                    if (escrow == null || !escrow.escrow(p.getUniqueId(), token, snapshot)) return 0;
                    p.getInventory().setItemInMainHand(null);
                }
                double dmg = dmgNum.eval(ctx.vars());
                int maxSteps = (int) Math.round(rangeNum.eval(ctx.vars()));
                Integer resolvedElem = elemSlot.resolve(ctx);
                int elem = resolvedElem != null ? resolvedElem : defElem;
                Location origin = p.getEyeLocation().clone();
                Vector dir = origin.getDirection().normalize();
                ItemDisplay display = origin.getWorld().spawn(origin, ItemDisplay.class, d -> {
                    d.setPersistent(false);
                    d.setItemStack(snapshot.clone());
                    d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                });
                origin.getWorld().playSound(origin, Sound.ITEM_TRIDENT_THROW, 0.9f, 1.1f);
                Set<UUID> hit = ConcurrentHashMap.newKeySet();
                stepAxe(svc, escrow, p, display, origin, dir, 0, maxSteps, false, dmg, elem, token, creative, hit, sourceSkill, ctx.sourceTag());
                return 1;
            };
        }

        private void stepAxe(
                WeaveServices svc, @Nullable ItemEscrowCapability escrow, Player owner, ItemDisplay display,
                Location pos, Vector dir, int step, int maxSteps, boolean returning, double dmg, int elemSlot,
                String token, boolean creative, Set<UUID> hit, String sourceSkill, @Nullable String sourceTag
        ) {
            Runnable releaseEscrow = () -> {
                if (!creative && escrow != null) escrow.returnItem(owner.getUniqueId(), token);
            };
            if (!display.isValid() || !owner.isOnline() || owner.isDead()
                    || !Bukkit.isOwnedByCurrentRegion(owner) || display.getWorld() != owner.getWorld()) {
                if (display.isValid()) display.remove();
                releaseEscrow.run();
                return;
            }
            boolean nextRet = returning || step >= maxSteps;
            Location nextPos;
            if (nextRet) {
                Location target = owner.getEyeLocation();
                Vector toOwner = target.toVector().subtract(pos.toVector());
                if (toOwner.lengthSquared() <= 2.2 || step > maxSteps * 2 + 12) {
                    display.remove();
                    releaseEscrow.run();
                    owner.playSound(target, Sound.ENTITY_ITEM_PICKUP, 0.7f, 1.3f);
                    return;
                }
                nextPos = pos.clone().add(toOwner.normalize().multiply(1.25));
            } else {
                nextPos = pos.clone().add(dir.getX() * 1.05, dir.getY() * 1.05, dir.getZ() * 1.05);
                if (!nextPos.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(nextPos)) {
                    nextRet = true;
                } else if (nextPos.getBlock().getType().isSolid()) {
                    nextRet = true;
                    nextPos.getWorld().playSound(nextPos, Sound.BLOCK_WOOD_HIT, 0.8f, 0.9f);
                }
            }
            float angle = step * 0.95f;
            display.setTransformation(new Transformation(
                    new Vector3f(0, 0, 0), new AxisAngle4f(angle, 0, 0, 1),
                    new Vector3f(0.85f, 0.85f, 0.85f), new AxisAngle4f(0, 1, 0, 0)
            ));
            display.teleportAsync(nextPos);
            if (!nextRet && nextPos.isChunkLoaded() && Bukkit.isOwnedByCurrentRegion(nextPos)) {
                for (Entity e : nextPos.getWorld().getNearbyEntities(nextPos, 1.2, 1.2, 1.2)) {
                    if (e instanceof LivingEntity le && !le.getUniqueId().equals(owner.getUniqueId())
                            && hit.add(le.getUniqueId()) && svc.canDamageEntity(owner, le)) {
                        svc.dealSkillDamage(owner, le, dmg, elemSlot, -1, 0.0, sourceSkill, sourceTag);
                    }
                }
            }
            final boolean fr = nextRet;
            svc.scheduleEntityLater(display, 1L,
                    () -> stepAxe(svc, escrow, owner, display, nextPos, dir, step + 1, maxSteps, fr, dmg, elemSlot, token, creative, hit, sourceSkill, sourceTag),
                    releaseEscrow);
        }
    }

    /** 10. {@code weave:trajectory_sight} — single-viewer private arrow parabola simulation. */
    private static final class TrajectorySightModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "trajectory_sight");

        private static final ParamKey<BoundNumber<VarScope>> PARAM_STEPS = ParamKey.formula("steps", ctx -> 22.0 + ctx.activeLevel() * 3.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Private single-viewer bow parabola preview", null,
                    PARAM_STEPS);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> stepsNum = PARAM_STEPS.read(config, cctx).clamped(10.0, 36.0);
            PrivateVisualCapability boundVis = cctx.capability(PrivateVisualCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                Material hand = p.getInventory().getItemInMainHand().getType();
                if (hand != Material.BOW && hand != Material.CROSSBOW) return 0;
                PrivateVisualCapability vis = boundVis != null ? boundVis : ctx.services().capabilityOrNull(PrivateVisualCapability.class);
                if (vis == null) return 0;
                int steps = (int) Math.round(stepsNum.eval(ctx.vars()));
                double speed = hand == Material.CROSSBOW ? 3.15 : 3.0;
                Location pos = p.getEyeLocation().clone().add(0, -0.1, 0);
                Vector vel = pos.getDirection().normalize().multiply(speed);
                int drawn = 0;
                for (int i = 0; i < steps; i++) {
                    pos.add(vel);
                    vel.multiply(0.99);
                    vel.setY(vel.getY() - 0.05);
                    if (!pos.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(pos)) break;
                    if (pos.getBlock().getType().isSolid()) {
                        vis.spawnPrivateParticle(p, Particle.FLAME, pos, 2);
                        drawn++;
                        break;
                    }
                    if ((i & 1) == 0) {
                        vis.spawnPrivateParticle(p, Particle.END_ROD, pos, 1);
                        drawn++;
                    }
                }
                return drawn;
            };
        }
    }

    /** 11. {@code weave:corpse_explosion} — consumes nearby corpse markers to detonate tagged AoE blasts. */
    private static final class CorpseExplosionModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "corpse_explosion");

        private static final ParamKey<BoundNumber<VarScope>> PARAM_SEARCH_RADIUS = ParamKey.formula("search-radius", ctx -> 10.0 + ctx.activeLevel() * 2.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_BLAST_RADIUS = ParamKey.formula("blast-radius", ctx -> 3.5 + ctx.activeLevel() * 0.4);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_MAX_CORPSES = ParamKey.formula("max-corpses", ctx -> 2.0 + ctx.activeLevel());
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 8.0 + ctx.activeLevel() * 3.0);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.of(com.aether.action.meta.ParamSpec.ref("element", false, RefKinds.WEAVE_DAMAGE_TYPE),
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

    /** 12. {@code weave:bone_lance} — consumes corpse markers to fire homing bone-lance shards. */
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

    /** 13. {@code weave:grapple_throw} — 2-step entity grab &amp; directional seismic throw. */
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
                        if (Bukkit.isOwnedByCurrentRegion(le)) {
                            le.setVelocity(launch);
                        } else {
                            svc.scheduleEntity(le, () -> { if (le.isValid()) le.setVelocity(launch); });
                        }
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
                    || target.getWorld() != p.getWorld()
                    || !svc.canDamageEntity(p, target)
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

    /** 14. {@code weave:pearl_rebound} — reflects player ender pearls once off solid walls before teleporting. */
    private static final class PearlReboundModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "pearl_rebound");
        private static final NamespacedKey REBOUNDED_KEY = new NamespacedKey("aetherweave", "pearl_rebounded");

        private static final ParamKey<Boolean> PARAM_IGNORE_SNEAKING = ParamKey.bool("ignore-sneaking", true);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Bounces ender pearl off solid surfaces", null,
                    PARAM_IGNORE_SNEAKING);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            boolean ignoreSneaking = PARAM_IGNORE_SNEAKING.read(config, cctx);
            return (ctx, _) -> {
                Player p = ctx.actor();
                if (ignoreSneaking && p.isSneaking()) return 0;
                if (!(ctx.rawEvent() instanceof ProjectileHitEvent phe)) return 0;
                if (!(phe.getEntity() instanceof EnderPearl pearl) || phe.getHitBlockFace() == null) return 0;
                if (pearl.getPersistentDataContainer().has(REBOUNDED_KEY, PersistentDataType.BYTE)) return 0;
                BlockFace face = phe.getHitBlockFace();
                Vector n = new Vector(face.getModX(), face.getModY(), face.getModZ());
                Vector v = pearl.getVelocity();
                Vector refl = v.subtract(n.multiply(2.0 * v.dot(n))).multiply(0.85);
                Location spawnLoc = pearl.getLocation().add(face.getModX() * 0.25, face.getModY() * 0.25, face.getModZ() * 0.25);
                if (spawnLoc.getWorld() == null || !spawnLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(spawnLoc)) return 0;
                spawnLoc.getWorld().spawn(spawnLoc, EnderPearl.class, ep -> {
                    ep.setShooter(p);
                    ep.setVelocity(refl);
                    ep.getPersistentDataContainer().set(REBOUNDED_KEY, PersistentDataType.BYTE, (byte) 1);
                });
                pearl.remove();
                ctx.setCancelled(true);
                spawnLoc.getWorld().playSound(spawnLoc, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 1.5f);
                spawnLoc.getWorld().spawnParticle(Particle.PORTAL, spawnLoc, 10, 0.2, 0.2, 0.2, 0.1);
                return 1;
            };
        }
    }
}

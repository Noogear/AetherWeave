package com.aether.weave.content.modules;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.WeaveCapabilities.DecoyCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PlacedBlockCapability;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Pure compile-once Tier 3 {@link MechanicModule} SPI kernels depending strictly on
 * {@code :api} and Paper API with zero runtime formula parsing and full adaptive PlaceholderAPI support.
 */
public final class CoreMechanicModules {

    private CoreMechanicModules() {}

    public static void registerAll(StrandRegistry registry) {
        registry.registerModule(new ShadowDecoyModule());
        registry.registerModule(new ChalkFillModule());
        registry.registerModule(new RiftPortalModule());
        registry.registerModule(new GrappleHookModule());
        registry.registerModule(new RicochetProjectileModule());
        registry.registerModule(new EnchantRerollModule());
        registry.registerModule(new BlinkModule());
    }

    /** 1. {@code weave:shadow_decoy} — spawns taunting decoy &amp; supports re-press swap. */
    private static final class ShadowDecoyModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "shadow_decoy");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Taunting shadow decoy with optional swap", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            int level = cctx.activeLevel();
            BoundNumber allowSwap = pr.boolNumber("allow-swap", level >= 2);
            BoundNumber durationTicks = pr.num("duration", 80.0 + level * 30.0).clamped(20.0, Double.POSITIVE_INFINITY);
            BoundNumber tauntRadius = pr.num("taunt-radius", 6.0 + level * 1.5).clamped(0.0, Double.POSITIVE_INFINITY);
            String counter = pr.str("counter", "baits");
            WeaveKey skillId = cctx.skillId();
            DecoyCapability boundCap = cctx.capability(DecoyCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                DecoyCapability decoys = boundCap != null ? boundCap : ctx.services().capabilityOrNull(DecoyCapability.class);
                if (decoys == null) return 0;
                Location existing = decoys.locationOf(p.getUniqueId());
                if (existing != null && allowSwap.eval(ctx.vars()) != 0.0
                        && existing.getWorld() != null && existing.getWorld().equals(p.getWorld())
                        && existing.distanceSquared(p.getLocation()) <= 64.0 * 64.0) {
                    decoys.remove(p.getUniqueId());
                    p.teleportAsync(existing);
                    existing.getWorld().playSound(existing, Sound.ENTITY_ENDERMAN_TELEPORT, 0.7f, 1.4f);
                    ctx.services().sendLocalizedActionBar(p, "decoy", "module.decoy-swapped", 1800L);
                    return 1;
                }
                long duration = Math.round(durationTicks.eval(ctx.vars()));
                double radius = tauntRadius.eval(ctx.vars());
                if (decoys.spawn(p, p.getLocation(), duration, radius) == null) return 0;
                if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, counter, 1.0);
                ctx.services().sendLocalizedActionBar(p, "decoy", "module.decoy-spawned", 2000L);
                return 1;
            };
        }
    }

    /** 2. {@code weave:chalk_fill} — 2-point cuboid fill consuming inventory blocks. */
    private static final class ChalkFillModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "chalk_fill");
        private final ConcurrentHashMap<UUID, Location> anchors = new ConcurrentHashMap<>();

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Two-point selection inventory-backed block fill", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            int hardMax = cctx.hardMaxBlocks();
            long maxVolume = cctx.chalkMaxVolume();
            BoundNumber maxBlocksNum = pr.num("max-blocks", 16.0 + cctx.activeLevel() * 12.0).clamped(1.0, hardMax);
            WeaveKey skillId = cctx.skillId();
            PlacedBlockCapability boundPlaced = cctx.capability(PlacedBlockCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                RayTraceResult rt = p.rayTraceBlocks(8.0);
                if (rt == null || rt.getHitBlock() == null) return 0;
                Block target = rt.getHitBlockFace() != null ? rt.getHitBlock().getRelative(rt.getHitBlockFace()) : rt.getHitBlock();
                Location first = anchors.remove(p.getUniqueId());
                if (first == null || first.getWorld() != target.getWorld() || first.distanceSquared(target.getLocation()) > 1024.0) {
                    anchors.put(p.getUniqueId(), target.getLocation());
                    ctx.services().sendLocalizedActionBar(p, "chalk", "module.chalk-anchor", 3000L,
                            "x", target.getX(), "y", target.getY(), "z", target.getZ());
                    return 0;
                }
                ItemStack supply = p.getInventory().getItemInOffHand();
                if (supply.getType().isAir() || !supply.getType().isBlock()) {
                    supply = p.getInventory().getItemInMainHand();
                }
                if (supply.getType().isAir() || !supply.getType().isBlock()) {
                    ctx.services().sendLocalizedActionBar(p, "chalk", "module.chalk-no-block", 2500L);
                    return 0;
                }
                Material mat = supply.getType();
                int maxBlocks = (int) Math.round(maxBlocksNum.eval(ctx.vars()));
                int minX = Math.min(first.getBlockX(), target.getX()), maxX = Math.max(first.getBlockX(), target.getX());
                int minY = Math.min(first.getBlockY(), target.getY()), maxY = Math.max(first.getBlockY(), target.getY());
                int minZ = Math.min(first.getBlockZ(), target.getZ()), maxZ = Math.max(first.getBlockZ(), target.getZ());
                long volume = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
                if (volume > maxVolume) {
                    ctx.services().sendLocalizedActionBar(p, "chalk", "module.chalk-too-large", 2500L, "max", maxVolume);
                    return 0;
                }
                int maxScan = Math.max(maxBlocks * 8, 512);
                PlacedBlockCapability placedCap = boundPlaced != null ? boundPlaced : ctx.services().capabilityOrNull(PlacedBlockCapability.class);
                ItemStack unit = new ItemStack(mat, 1);
                int placed = 0;
                int scanned = 0;
                boolean creative = p.getGameMode() == GameMode.CREATIVE;
                Location probeLoc = new Location(target.getWorld(), 0, 0, 0);
                outer:
                for (int x = minX; x <= maxX && placed < maxBlocks; x++) {
                    for (int y = minY; y <= maxY && placed < maxBlocks; y++) {
                        for (int z = minZ; z <= maxZ && placed < maxBlocks; z++) {
                            if (++scanned > maxScan) break outer;
                            probeLoc.set(x, y, z);
                            if (!probeLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(probeLoc)) continue;
                            Block b = target.getWorld().getBlockAt(x, y, z);
                            if (!b.getType().isAir()) continue;
                            if (!ctx.services().canPlaceBlock(p, probeLoc)) continue;
                            if (!creative && !p.getInventory().containsAtLeast(unit, 1)) break outer;
                            if (!creative) p.getInventory().removeItem(unit);
                            b.setType(mat, true);
                            if (placedCap != null) placedCap.markPlaced(b);
                            placed++;
                        }
                    }
                }
                if (placed > 0) {
                    ctx.services().sendLocalizedActionBar(p, "chalk", "module.chalk-filled", 2000L, "count", placed);
                    if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, "blocks_filled", placed);
                }
                return placed;
            };
        }

        @Override public void onDisable(UUID playerId) { anchors.remove(playerId); }
    }

    /** 3. {@code weave:rift_portal} — paired short-range bidirectional rift anchor teleport. */
    private static final class RiftPortalModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "rift_portal");
        private record Anchor(Location loc, long expiresAtMs) {}
        private final ConcurrentHashMap<UUID, Anchor> anchors = new ConcurrentHashMap<>();

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Paired short-range rift portal tether", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            int level = cctx.activeLevel();
            BoundNumber maxDistNum = pr.num("max-distance", 24.0 + level * 12.0).clamped(8.0, Double.POSITIVE_INFINITY);
            BoundNumber durMsNum = pr.num("duration-seconds", 15.0 + level * 5.0).scaledBy(1000.0).clamped(3000.0, Double.POSITIVE_INFINITY);
            WeaveKey skillId = cctx.skillId();
            return (ctx, _) -> {
                Player p = ctx.actor();
                long now = System.currentTimeMillis();
                double maxDist = maxDistNum.eval(ctx.vars());
                long durMs = Math.round(durMsNum.eval(ctx.vars()));
                Anchor prev = anchors.get(p.getUniqueId());
                if (prev == null || now > prev.expiresAtMs() || prev.loc().getWorld() != p.getWorld()) {
                    Location here = p.getLocation().clone();
                    anchors.put(p.getUniqueId(), new Anchor(here, now + durMs));
                    here.getWorld().spawnParticle(Particle.PORTAL, here.clone().add(0, 1, 0), 24, 0.4, 0.8, 0.4, 0.1);
                    ctx.services().sendLocalizedActionBar(p, "rift", "module.rift-anchored", 2500L);
                    return 0;
                }
                if (prev.loc().distanceSquared(p.getLocation()) > maxDist * maxDist) {
                    ctx.services().sendLocalizedActionBar(p, "rift", "module.rift-too-far", 2500L, "max", (int) maxDist);
                    return 0;
                }
                Location returnPt = p.getLocation().clone();
                anchors.put(p.getUniqueId(), new Anchor(returnPt, prev.expiresAtMs()));
                p.teleportAsync(prev.loc());
                prev.loc().getWorld().playSound(prev.loc(), Sound.ENTITY_ENDERMAN_TELEPORT, 0.8f, 1.15f);
                if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, "jumps", 1.0);
                return 1;
            };
        }

        @Override public void onDisable(UUID playerId) { anchors.remove(playerId); }
    }

    /** 4. {@code weave:grapple_hook} — velocity tether pulling actor toward aimed surface. */
    private static final class GrappleHookModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "grapple_hook");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Physics grapple hook velocity pull", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            int level = cctx.activeLevel();
            BoundNumber rangeNum = pr.num("range", 14.0 + level * 4.0).clamped(6.0, 40.0);
            BoundNumber speedNum = pr.num("speed", 1.15 + level * 0.15).clamped(0.6, 2.4);
            return (ctx, _) -> {
                Player p = ctx.actor();
                RayTraceResult rt = p.rayTraceBlocks(rangeNum.eval(ctx.vars()));
                if (rt == null || rt.getHitPosition() == null) return 0;
                Vector pull = rt.getHitPosition().subtract(p.getLocation().toVector());
                if (pull.lengthSquared() < 1.0) return 0;
                pull.normalize().multiply(speedNum.eval(ctx.vars()));
                pull.setY(Math.max(pull.getY() + 0.25, 0.35));
                p.setVelocity(pull);
                p.getWorld().playSound(p.getLocation(), Sound.ENTITY_FISHING_BOBBER_RETRIEVE, 0.9f, 1.2f);
                return 1;
            };
        }
    }

    /** 5. {@code weave:ricochet_projectile} — wall-bouncing particle projectile. */
    private static final class RicochetProjectileModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "ricochet_projectile");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Wall-bouncing ricochet projectile", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            int level = cctx.activeLevel();
            BoundNumber bouncesNum = pr.num("bounces", 1.0 + level).clamped(1.0, 6.0);
            BoundNumber dmgNum = pr.num("damage", 6.0 + level * 2.5).clamped(1.0, Double.POSITIVE_INFINITY);
            BoundNumber rangeNum = pr.num("range", 24.0).clamped(6.0, cctx.raycastMaxDistance());
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = pr.damageType("element", defElem);
            return (ctx, _) -> {
                Player p = ctx.actor();
                int maxBounces = (int) Math.round(bouncesNum.eval(ctx.vars()));
                double dmg = dmgNum.eval(ctx.vars());
                double range = rangeNum.eval(ctx.vars());
                Integer resolvedElem = elemSlot.resolve(ctx);
                int element = resolvedElem != null ? resolvedElem : defElem;

                Location pos = p.getEyeLocation();
                Vector dir = pos.getDirection().normalize();
                int bounces = 0;
                int hits = 0;
                Set<UUID> hit = new HashSet<>();
                for (double d = 0.7; d <= range; d += 0.65) {
                    Location next = pos.clone().add(dir.getX() * 0.65, dir.getY() * 0.65, dir.getZ() * 0.65);
                    if (!next.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(next)) break;
                    Block b = next.getBlock();
                    if (b.getType().isSolid()) {
                        if (bounces >= maxBounces) break;
                        BlockFace face = b.getFace(pos.getBlock());
                        if (face != null) {
                            Vector n = face.getDirection();
                            dir = dir.subtract(n.multiply(2.0 * dir.dot(n))).normalize();
                        } else {
                            dir.multiply(-1.0);
                        }
                        bounces++;
                        next.getWorld().playSound(next, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.1f + bounces * 0.15f);
                        continue;
                    }
                    pos = next;
                    pos.getWorld().spawnParticle(Particle.CRIT, pos, 1, 0, 0, 0, 0);
                    for (Entity e : pos.getWorld().getNearbyEntities(pos, 0.75, 0.75, 0.75)) {
                        if (e instanceof LivingEntity le && !le.getUniqueId().equals(p.getUniqueId()) && hit.add(le.getUniqueId())) {
                            if (ctx.services().canDamageEntity(p, le)) {
                                ctx.services().dealSkillDamage(p, le, dmg * (1.0 + bounces * 0.15), element, "weave.ricochet");
                                hits++;
                            }
                        }
                    }
                }
                return hits;
            };
        }
    }

    /** 6. {@code weave:enchant_reroll} — refreshes the player's enchantment table seed. */
    private static final class EnchantRerollModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "enchant_reroll");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Refreshes player enchantment table offer seed", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            WeaveKey skillId = cctx.skillId();
            return (ctx, _) -> {
                Player p = ctx.actor();
                p.setEnchantmentSeed(ThreadLocalRandom.current().nextInt());
                p.getWorld().playSound(p.getLocation(), Sound.BLOCK_ENCHANTMENT_TABLE_USE, 0.8f, 1.35f);
                p.getWorld().spawnParticle(Particle.ENCHANT, p.getEyeLocation(), 18, 0.6, 0.5, 0.6, 0.4);
                ctx.services().sendLocalizedActionBar(p, "ench_reroll", "module.enchant-rerolled", 2200L);
                if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, "rerolls", 1.0);
                return 1;
            };
        }
    }

    /** 7. {@code weave:blink} — precision safe spatial blink with headroom scan. */
    private static final class BlinkModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "blink");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.simple(Category.MODULE, ID.asString(), "Precision safe spatial blink", false);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            ParamReader pr = cctx.params(config);
            double limit = Math.max(3.0, cctx.blinkMaxDistance());
            BoundNumber distNum = pr.num("distance", 8.0 + cctx.activeLevel() * 3.0).clamped(3.0, limit);
            boolean safeGround = pr.has("safe-ground")
                    ? pr.bool("safe-ground", true)
                    : !"air".equalsIgnoreCase(cctx.preferenceChoice("mode", "safe"));
            WeaveKey skillId = cctx.skillId();
            return (ctx, _) -> {
                Player p = ctx.actor();
                double maxDist = distNum.eval(ctx.vars());
                Location eye = p.getEyeLocation();
                Vector dir = eye.getDirection().normalize();
                Location best = null;
                Location probe = eye.clone();
                double stepX = dir.getX() * 0.5;
                double stepY = dir.getY() * 0.5;
                double stepZ = dir.getZ() * 0.5;
                probe.add(dir.getX() * 0.7, dir.getY() * 0.7, dir.getZ() * 0.7);
                for (double d = 1.2; d <= maxDist; d += 0.5) {
                    probe.add(stepX, stepY, stepZ);
                    if (!probe.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(probe)) break;
                    Block feet = probe.getBlock();
                    Block head = feet.getRelative(BlockFace.UP);
                    if (feet.getType().isSolid() || head.getType().isSolid()) {
                        break;
                    }
                    if (isHazardBlock(feet.getType()) || isHazardBlock(head.getType())) {
                        continue;
                    }
                    if (safeGround) {
                        Block landed = snapToSafeGround(feet, 2);
                        if (landed != null) {
                            best = landed.getLocation().add(0.5, 0.0, 0.5);
                            best.setYaw(eye.getYaw());
                            best.setPitch(eye.getPitch());
                        }
                    } else {
                        best = feet.getLocation().add(0.5, 0.0, 0.5);
                        best.setYaw(eye.getYaw());
                        best.setPitch(eye.getPitch());
                    }
                }
                if (best == null) return 0;
                p.getWorld().spawnParticle(Particle.REVERSE_PORTAL, p.getLocation().add(0, 1, 0), 14, 0.3, 0.6, 0.3, 0.05);
                p.teleportAsync(best);
                best.getWorld().playSound(best, Sound.ENTITY_ENDERMAN_TELEPORT, 0.7f, 1.3f);
                if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, "blinks", 1.0);
                return 1;
            };
        }

        private static @org.jetbrains.annotations.Nullable Block snapToSafeGround(Block feet, int maxDrop) {
            int minY = feet.getWorld().getMinHeight();
            Block cur = feet;
            for (int drop = 0; drop <= maxDrop; drop++) {
                if (cur.getY() <= minY) return null;
                Block below = cur.getRelative(BlockFace.DOWN);
                Material bm = below.getType();
                if (bm.isSolid()) {
                    if (isHazardBlock(bm)) return null;
                    Block head = cur.getRelative(BlockFace.UP);
                    if (!cur.getType().isSolid() && !head.getType().isSolid()
                            && !isHazardBlock(cur.getType()) && !isHazardBlock(head.getType())) {
                        return cur;
                    }
                    return null;
                }
                if (isHazardBlock(bm)) return null;
                cur = below;
            }
            return null;
        }

        private static boolean isHazardBlock(Material mat) {
            return switch (mat) {
                case LAVA, FIRE, SOUL_FIRE, CAMPFIRE, SOUL_CAMPFIRE, MAGMA_BLOCK, CACTUS, SWEET_BERRY_BUSH, WITHER_ROSE, POWDER_SNOW -> true;
                default -> false;
            };
        }
    }
}

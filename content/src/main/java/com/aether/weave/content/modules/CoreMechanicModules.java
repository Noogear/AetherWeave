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

        private static final ParamKey<BoundNumber<VarScope>> PARAM_ALLOW_SWAP = ParamKey.formula("allow-swap", ctx -> ctx.activeLevel() >= 2 ? 1.0 : 0.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DURATION = ParamKey.formula("duration", ctx -> 80.0 + ctx.activeLevel() * 30.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_TAUNT_RADIUS = ParamKey.formula("taunt-radius", ctx -> 6.0 + ctx.activeLevel() * 1.5);
        private static final ParamKey<String> PARAM_COUNTER = ParamKey.string("counter", "baits");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Taunting shadow decoy with optional swap", null,
                    PARAM_ALLOW_SWAP, PARAM_DURATION, PARAM_TAUNT_RADIUS, PARAM_COUNTER);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> allowSwap = PARAM_ALLOW_SWAP.read(config, cctx);
            BoundNumber<VarScope> durationTicks = PARAM_DURATION.read(config, cctx).clamped(20.0, Double.POSITIVE_INFINITY);
            BoundNumber<VarScope> tauntRadius = PARAM_TAUNT_RADIUS.read(config, cctx).clamped(0.0, Double.POSITIVE_INFINITY);
            String counter = PARAM_COUNTER.read(config, cctx);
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

        private static final ParamKey<BoundNumber<VarScope>> PARAM_MAX_BLOCKS = ParamKey.formula("max-blocks", ctx -> 16.0 + ctx.activeLevel() * 12.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Two-point selection inventory-backed block fill", null,
                    PARAM_MAX_BLOCKS);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            int hardMax = cctx.hardMaxBlocks();
            long maxVolume = cctx.chalkMaxVolume();
            BoundNumber<VarScope> maxBlocksNum = PARAM_MAX_BLOCKS.read(config, cctx).clamped(1.0, hardMax);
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

        private static final ParamKey<BoundNumber<VarScope>> PARAM_MAX_DISTANCE = ParamKey.formula("max-distance", ctx -> 24.0 + ctx.activeLevel() * 12.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DURATION_SECONDS = ParamKey.formula("duration-seconds", ctx -> 15.0 + ctx.activeLevel() * 5.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Paired short-range rift portal tether", null,
                    PARAM_MAX_DISTANCE, PARAM_DURATION_SECONDS);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> maxDistNum = PARAM_MAX_DISTANCE.read(config, cctx).clamped(8.0, Double.POSITIVE_INFINITY);
            BoundNumber<VarScope> durMsNum = PARAM_DURATION_SECONDS.read(config, cctx).scaledBy(1000.0).clamped(3000.0, Double.POSITIVE_INFINITY);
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

        private static final ParamKey<BoundNumber<VarScope>> PARAM_RANGE = ParamKey.formula("range", ctx -> 14.0 + ctx.activeLevel() * 4.0);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_SPEED = ParamKey.formula("speed", ctx -> 1.15 + ctx.activeLevel() * 0.15);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Physics grapple hook velocity pull", null,
                    PARAM_RANGE, PARAM_SPEED);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> rangeNum = PARAM_RANGE.read(config, cctx).clamped(6.0, 40.0);
            BoundNumber<VarScope> speedNum = PARAM_SPEED.read(config, cctx).clamped(0.6, 2.4);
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

        private static final ParamKey<BoundNumber<VarScope>> PARAM_BOUNCES = ParamKey.formula("bounces", ctx -> 1.0 + ctx.activeLevel());
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 6.0 + ctx.activeLevel() * 2.5);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_RANGE = ParamKey.formula("range", 24.0);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.damageType("element");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Wall-bouncing ricochet projectile", null,
                    PARAM_BOUNCES, PARAM_DAMAGE, PARAM_RANGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> bouncesNum = PARAM_BOUNCES.read(config, cctx).clamped(1.0, 6.0);
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx).clamped(1.0, Double.POSITIVE_INFINITY);
            BoundNumber<VarScope> rangeNum = PARAM_RANGE.read(config, cctx).clamped(6.0, cctx.raycastMaxDistance());
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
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
                                ctx.services().dealSkillDamage(ctx, p, le, dmg * (1.0 + bounces * 0.15), element, -1, 0.0, sourceSkill, ctx.sourceTag());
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

        private static final ParamKey<String> PARAM_COUNTER = ParamKey.string("counter", "rerolls");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Refreshes player enchantment table offer seed", null,
                    PARAM_COUNTER);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            WeaveKey skillId = cctx.skillId();
            String counter = PARAM_COUNTER.read(config, cctx);
            return (ctx, _) -> {
                Player p = ctx.actor();
                p.setEnchantmentSeed(ThreadLocalRandom.current().nextInt());
                p.getWorld().playSound(p.getLocation(), Sound.BLOCK_ENCHANTMENT_TABLE_USE, 0.8f, 1.35f);
                p.getWorld().spawnParticle(Particle.ENCHANT, p.getEyeLocation(), 18, 0.6, 0.5, 0.6, 0.4);
                ctx.services().sendLocalizedActionBar(p, "ench_reroll", "module.enchant-rerolled", 2200L);
                if (skillId != null) ctx.services().incrementCounter(p.getUniqueId(), skillId, counter, 1.0);
                return 1;
            };
        }
    }

    /** 7. {@code weave:blink} — precision safe spatial blink with headroom scan. */
    private static final class BlinkModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "blink");

        private static final ParamKey<BoundNumber<VarScope>> PARAM_DISTANCE = ParamKey.formula("distance", ctx -> 8.0 + ctx.activeLevel() * 3.0);
        private static final ParamKey<Boolean> PARAM_SAFE_GROUND = ParamKey.bool("safe-ground", true);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Precision safe spatial blink", null,
                    PARAM_DISTANCE, PARAM_SAFE_GROUND);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            double limit = Math.max(3.0, cctx.blinkMaxDistance());
            BoundNumber<VarScope> distNum = PARAM_DISTANCE.read(config, cctx).clamped(3.0, limit);
            boolean safeGround = config.containsKey("safe-ground")
                    ? PARAM_SAFE_GROUND.read(config, cctx)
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

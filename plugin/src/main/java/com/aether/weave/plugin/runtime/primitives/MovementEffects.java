package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.WeaveCapabilities.HistoryRewindCapability;
import com.aether.weave.plugin.runtime.RuntimeInvocation;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;


/**
 * Registers all built-in locomotion, teleportation, and spatial rewind effect compilers.
 */
public final class MovementEffects {

    private MovementEffects() {}

    public static void registerAll(StrandRegistry reg) {
        var velocityForward = ParamKey.formula("forward", 0.0);
        var velocityY = ParamKey.formula("y", 0.0);
        reg.effect("velocity").describe("Set actor horizontal forward and vertical y velocity")
                .params(velocityForward, velocityY)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bFwd = velocityForward.read(node.params(), cctx);
            BoundNumber<VarScope> bY = velocityY.read(node.params(), cctx);
            return new CoreEffect.Velocity(bFwd, bY);

        });

        var bounceVelocityFactor = ParamKey.formula("factor", 0.32).alias("value");
        var bounceVelocityMaxY = ParamKey.formula("max-y", 1.45);
        reg.effect("bounce_velocity").describe("Rebound actor upward proportional to sqrt(fall_distance)")
                .params(bounceVelocityFactor, bounceVelocityMaxY).shorthand("factor")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bFactor = bounceVelocityFactor.read(node.params(), cctx);
            BoundNumber<VarScope> bMaxY = bounceVelocityMaxY.read(node.params(), cctx);
            return (ctx, _) -> {
                double factor = bFactor.eval(ctx.vars());
                double maxY = bMaxY.eval(ctx.vars());
                double vy = Math.min(maxY, Math.max(0.45, Math.sqrt(Math.max(1.0, ctx.fallDistance())) * factor));
                Vector cur = ctx.actor().getVelocity();
                ctx.actor().setVelocity(new Vector(cur.getX() * 1.1, vy, cur.getZ() * 1.1));
                ctx.setCancelled(true);
                return 1;
            };
        });

        var negateFallDuration = ParamKey.millis("duration", 4000L).alias("value");
        reg.effect("negate_fall").describe("Grant temporary fall-damage immunity")
                .params(negateFallDuration).shorthand("duration")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bMs = negateFallDuration.read(node.params(), cctx);
            return (ctx, _) -> {
                ctx.services().grantFallImmunity(ctx.actor().getUniqueId(), bMs.evalMillis(ctx.vars(), 0L));
                ctx.actor().setFallDistance(0f);
                return 1;
            };
        });

        reg.effect("allow_flight").describe("Toggle survival/adventure flight permission safely")
                .params(ParamKey.raw("value", ParamType.BOOLEAN)).shorthand("value")
                .bind((node, _) -> {
            boolean allow = Boolean.parseBoolean(String.valueOf(node.params().getOrDefault("value", true)));
            return (ctx, _) -> {
                Player actor = ctx.actor();
                if (actor.getGameMode() == GameMode.SURVIVAL || actor.getGameMode() == GameMode.ADVENTURE) {
                    actor.setAllowFlight(allow);
                    if (!allow) actor.setFlying(false);
                }
                return 1;
            };
        });

        var blinkDistance = ParamKey.formula("distance", 8.0).alias("value");
        var blinkSafeGround = ParamKey.bool("safe-ground", true);
        reg.effect("blink").describe("Short-range headroom and safe-ground checked forward teleport")
                .params(blinkDistance, blinkSafeGround).shorthand("distance")
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            double maxDist = Math.max(2.0, cctx.blinkMaxDistance());
            BoundNumber<VarScope> bDist = blinkDistance.read(node.params(), cctx).clamped(2.0, maxDist);
            boolean safeGround = pr.has("safe-ground")
                    ? blinkSafeGround.read(node.params(), cctx)
                    : !"air".equalsIgnoreCase(cctx.preferenceChoice("mode", "safe"));
            return (ctx, _) -> {
                Location dest = findSafeBlink(ctx.actor(), bDist.eval(ctx.vars()), safeGround);
                if (dest == null) return 0;
                ctx.actor().teleportAsync(dest);
                return 1;
            };
        });

        var swapLocationsSafeGround = ParamKey.bool("safe-ground", true);
        reg.effect("swap_locations").describe("Swap world locations with the primary entity (safe-ground guarded)")
                .params(swapLocationsSafeGround)
                .bind((node, cctx) -> {
            boolean safeGround = swapLocationsSafeGround.read(node.params(), cctx);
            return (ctx, targets) -> {
                LivingEntity target = targets.singleEntity != null ? targets.singleEntity : ctx.primaryEntity();
                if (target == null || target.getUniqueId().equals(ctx.actor().getUniqueId())) return 0;
                if (Bukkit.getServer() != null && !Bukkit.isOwnedByCurrentRegion(target)) return 0;
                if (!ctx.services().canKnockbackEntity(ctx.actor(), target)) return 0;
                Location aLoc = ctx.actor().getLocation().clone();
                Location tLoc = target.getLocation().clone();
                if (safeGround && (!hasSafeFooting(aLoc) || !hasSafeFooting(tLoc))) return 0;
                ctx.actor().teleportAsync(tLoc);
                target.teleportAsync(aLoc);
                return 1;
            };
        });

        reg.effect("teleport_top").describe("Teleport actor to target bundle location keeping view angles")
                .bind((_, _) -> (ctx, targets) -> {
            Location base = targets.resolvedLocation();
            if (base == null) return 0;
            Location dest = base.clone();
            dest.setYaw(ctx.actor().getYaw());
            dest.setPitch(ctx.actor().getPitch());
            ctx.actor().teleportAsync(dest);
            return 1;
        });

        var historyRewindSeconds = ParamKey.millis("seconds", 4000L).alias("value");
        reg.effect("history_rewind").describe("Rewind actor position, health, and food from rewind ring buffer")
                .params(historyRewindSeconds).shorthand("seconds")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bMs = historyRewindSeconds.read(node.params(), cctx);
            HistoryRewindCapability boundBuf = cctx.capability(HistoryRewindCapability.class);
            return (ctx, _) -> {
                HistoryRewindCapability buf = boundBuf != null ? boundBuf : ctx.services().capabilityOrNull(HistoryRewindCapability.class);
                if (buf == null) return 0;
                var hist = buf.findAgo(ctx.actor().getUniqueId(), bMs.evalMillis(ctx.vars(), 50L));
                if (hist == null) return 0;
                Player actor = ctx.actor();
                if (hist.location() == null || hist.location().getWorld() != actor.getWorld()) return 0;
                actor.teleportAsync(hist.location());
                actor.setHealth(Math.max(1.0, Math.min(RuntimeInvocation.maxHp(actor), hist.health())));
                actor.setFoodLevel(hist.foodLevel());
                return 1;
            };
        });
    }

    private static @Nullable Location findSafeBlink(Player player, double maxDist, boolean safeGround) {
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        Location lastSafe = null;
        for (double d = 1.0; d <= maxDist; d += 0.6) {
            Location probe = eye.clone().add(dir.clone().multiply(d));
            if (Bukkit.getServer() != null && (!probe.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(probe))) break;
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
                    lastSafe = landed.getLocation().add(0.5, 0.0, 0.5);
                    lastSafe.setYaw(eye.getYaw());
                    lastSafe.setPitch(eye.getPitch());
                }
            } else {
                lastSafe = feet.getLocation().add(0.5, 0.0, 0.5);
                lastSafe.setYaw(eye.getYaw());
                lastSafe.setPitch(eye.getPitch());
            }
        }
        return lastSafe;
    }

    public static boolean hasSafeFooting(Location loc) {
        if (loc == null || loc.getWorld() == null) return false;
        if (Bukkit.getServer() != null && (!loc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(loc))) return false;
        Block feet = loc.getBlock();
        return snapToSafeGround(feet, 2) != null;
    }

    private static @Nullable Block snapToSafeGround(Block feet, int maxDrop) {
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

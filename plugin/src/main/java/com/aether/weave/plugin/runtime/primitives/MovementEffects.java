package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.ParamSchema;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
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

import java.util.Map;

/**
 * Registers all built-in locomotion, teleportation, and spatial rewind effect compilers.
 */
public final class MovementEffects {

    private MovementEffects() {}

    public static void registerAll(StrandRegistry reg) {
        reg.registerEffect(new PrimitiveMetadata("velocity", Category.EFFECT, "Set actor horizontal forward and vertical y velocity",
                Map.of("forward", ParamSchema.of("string", "Forward velocity along horizontal look axis", false),
                        "y", ParamSchema.of("string", "Vertical velocity component", false)), false),
                (node, cctx) -> {
                    Map<String, Object> p = node.params();
                    BoundNumber bFwd = cctx.number(p.get("forward"), 0.0);
                    BoundNumber bY = cctx.number(p.get("y"), 0.0);
                    return (ctx, _) -> {
                        double fwd = bFwd.eval(ctx.vars());
                        double y = bY.eval(ctx.vars());
                        Vector v = ctx.actor().getLocation().getDirection().setY(0);
                        if (v.lengthSquared() > 0.001) v.normalize().multiply(fwd);
                        v.setY(y);
                        ctx.actor().setVelocity(v);
                        return 1;
                    };
                });

        bind(reg, "bounce_velocity", "Rebound actor upward proportional to sqrt(fall_distance)", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bFactor = cctx.number(p.getOrDefault("factor", p.get("value")), 0.32);
            BoundNumber bMaxY = cctx.number(p.get("max-y"), 1.45);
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

        bind(reg, "negate_fall", "Grant temporary fall-damage immunity", (node, cctx) -> {
            BoundNumber bMs = cctx.durationMillis(node.params().getOrDefault("duration", node.params().get("value")), 4000L);
            return (ctx, _) -> {
                ctx.services().grantFallImmunity(ctx.actor().getUniqueId(), bMs.evalMillis(ctx.vars(), 0L));
                ctx.actor().setFallDistance(0f);
                return 1;
            };
        });

        bind(reg, "allow_flight", "Toggle survival/adventure flight permission safely", (node, _) -> {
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

        bind(reg, "blink", "Short-range headroom and safe-ground checked forward teleport", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            double maxDist = Math.max(2.0, cctx.blinkMaxDistance());
            BoundNumber bDist = pr.num("distance", "value", 8.0).clamped(2.0, maxDist);
            boolean safeGround = pr.has("safe-ground")
                    ? pr.bool("safe-ground", true)
                    : !"air".equalsIgnoreCase(cctx.preferenceChoice("mode", "safe"));
            return (ctx, _) -> {
                Location dest = findSafeBlink(ctx.actor(), bDist.eval(ctx.vars()), safeGround);
                if (dest == null) return 0;
                ctx.actor().teleportAsync(dest);
                return 1;
            };
        });

        bind(reg, "swap_locations", "Swap world locations with the primary entity (safe-ground guarded)", (node, cctx) -> {
            boolean safeGround = cctx.params(node.params()).bool("safe-ground", true);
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

        bind(reg, "teleport_top", "Teleport actor to target bundle location keeping view angles", (_, _) -> (ctx, targets) -> {
            if (targets.location == null) return 0;
            Location dest = targets.location.clone();
            Location cur = ctx.actor().getLocation();
            dest.setYaw(cur.getYaw());
            dest.setPitch(cur.getPitch());
            ctx.actor().teleportAsync(dest);
            return 1;
        });

        bind(reg, "history_rewind", "Rewind actor position, health, and food from rewind ring buffer", (node, cctx) -> {
            BoundNumber bMs = cctx.params(node.params()).millis("seconds", "value", 4000L);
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

    private static void bind(StrandRegistry reg, String id, String desc, EffectCompiler compiler) {
        reg.registerEffect(PrimitiveMetadata.simple(Category.EFFECT, id, desc, true), compiler);
    }
}

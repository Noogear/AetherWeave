package com.aether.weave.api.spi;

import com.aether.weave.api.model.CuePriority;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Typed optional sandbox capabilities retrieved via {@link StrandRuntime.WeaveServices#capability(Class)}.
 * Keeps the core runtime contract lean while letting built-in primitives, {@code :content} modules,
 * and third-party addons access host world-sandbox facilities cleanly.
 */
public final class WeaveCapabilities {
    private WeaveCapabilities() {}

    public interface DecoyCapability {
        @Nullable Object spawn(Player owner, Location loc, long durationTicks, double tauntRadius);
        void remove(UUID ownerId);
        @Nullable Location locationOf(UUID ownerId);
    }

    public interface TempBlockCapability {
        boolean place(@Nullable Player actor, Location loc, Material material, long durationTicks, boolean applyPhysics);
    }

    public interface ManagedBlockCapability {
        boolean matches(Block block, String spec);
        boolean mark(Block block, String id);
        boolean unmark(Block block);
    }

    public interface PlacedBlockCapability {
        void markPlaced(Block block);
        void runAsInternalBreak(Runnable task);
        default boolean isPlaced(Block block) { return false; }
    }

    public record RewindSnapshot(Location location, double health, int foodLevel) {}

    public interface HistoryRewindCapability {
        @Nullable RewindSnapshot findAgo(UUID playerId, long millisAgo);
    }

    public interface PrivateVisualCapability {
        void highlightBlock(Player viewer, Location blockLoc, long durationTicks);
        int highlightBlocks(Player viewer, List<Location> blockLocs, long durationTicks);
        void highlightEntity(Player viewer, Entity target, long durationTicks);
        void spawnPrivateParticle(Player viewer, Particle particle, Location loc, int count);
    }

    public interface BlockLinkCapability {
        void link(Block source, Block target);
        List<Location> linked(Block source);
        void unlink(Block block);
    }

    public interface CorpsePoolCapability {
        void record(Location loc, double maxHealth, long ttlMs);
        List<Location> consumeNear(Location center, double radius, int maxCount);
    }

    public interface BloodGlobeCapability {
        void spawn(Location loc, double healAmount, long durationTicks);

        default void spawn(@Nullable UUID ownerId, Location loc, double healAmount, long durationTicks) {
            spawn(loc, healAmount, durationTicks);
        }
    }

    public interface SnareTrapCapability {
        void place(UUID ownerId, Location loc, double radius, double damage, long rootTicks, long ttlMs);
    }

    public interface ItemEscrowCapability {
        boolean escrow(UUID ownerId, String token, ItemStack item);
        void returnItem(UUID ownerId, String token);
    }

    public interface FxPointBudget {
        int allocate(CuePriority priority, int requested, long tickStamp);
    }
}

package com.aether.weave.plugin.sandbox;

import com.aether.packet.EntityIdAllocator;
import com.aether.packet.PacketDispatcher;
import com.aether.runtime.scheduler.AetherScheduler;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-viewer private packet visual service built on {@code AetherLib:aether-packet}
 * ({@link PacketDispatcher#writeAtomicBundle} + {@link EntityIdAllocator}).
 *
 * <p>Provides:
 * <ul>
 *   <li>True per-player private glowing block outlines via invisible glowing virtual {@code SHULKER} packets
 *       (zero server entities spawned, invisible to all other players — powers {@code ore_radar} &amp; {@code seismic_ping});</li>
 *   <li>Single-viewer private glowing entity outline via metadata bit {@code 0x40};</li>
 *   <li>Single-viewer private particle points (powers {@code archery:trajectory_sight} &amp; {@code hunter:blood_trail}).</li>
 * </ul>
 */
public final class PrivateVisualService implements AutoCloseable {

    private static final byte FLAG_SWIMMING = 0x10;
    private static final byte FLAG_INVISIBLE = 0x20;
    private static final byte FLAG_GLOWING = 0x40;
    private static final byte FLAG_GLIDING = (byte) 0x80;
    private static final List<EntityData<?>> SHULKER_META = List.of(
            new EntityData<>(0, EntityDataTypes.BYTE, (byte) (FLAG_INVISIBLE | FLAG_GLOWING)),
            new EntityData<>(5, EntityDataTypes.BOOLEAN, true) // NoGravity
    );

    private volatile int maxPerViewer;
    private final AetherScheduler scheduler;
    private final PacketDispatcher dispatcher;
    private final EntityIdAllocator idAllocator = new EntityIdAllocator();
    private final ConcurrentHashMap<UUID, Set<Integer>> activeVirtualIds = new ConcurrentHashMap<>();

    public PrivateVisualService(Plugin plugin, AetherScheduler scheduler) {
        this(plugin, scheduler, 64);
    }

    public PrivateVisualService(Plugin plugin, AetherScheduler scheduler, int maxPerViewer) {
        this.scheduler = scheduler;
        this.maxPerViewer = Math.max(1, maxPerViewer);
        this.dispatcher = PacketDispatcher.sharedOrLocal(plugin);
    }

    public void setMaxPerViewer(int maxPerViewer) {
        this.maxPerViewer = Math.max(1, maxPerViewer);
    }

    /** Sends an invisible glowing virtual shulker packet centered on {@code blockLoc} solely to {@code viewer}. */
    public void highlightBlock(Player viewer, Location blockLoc, long durationTicks) {
        if (viewer == null || !viewer.isOnline() || blockLoc == null || PacketEvents.getAPI() == null) return;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(viewer);
        if (user == null) return;
        Set<Integer> tracked = activeVirtualIds.computeIfAbsent(viewer.getUniqueId(), _ -> ConcurrentHashMap.newKeySet());
        if (tracked.size() >= maxPerViewer) return;

        int entityId = idAllocator.nextEntityId();
        tracked.add(entityId);
        double x = blockLoc.getBlockX() + 0.5;
        double y = blockLoc.getBlockY();
        double z = blockLoc.getBlockZ() + 0.5;

        var spawn = new WrapperPlayServerSpawnEntity(
                entityId, Optional.of(UUID.randomUUID()), EntityTypes.SHULKER,
                new Vector3d(x, y, z), 0f, 0f, 0f, 0, Optional.empty()
        );
        var metaPkt = new WrapperPlayServerEntityMetadata(entityId, SHULKER_META);
        dispatcher.writeAtomicBundle(user, List.of(spawn, metaPkt));

        long ticks = Math.max(10L, durationTicks);
        UUID viewerId = viewer.getUniqueId();
        scheduler.runForEntityLater(viewer, () -> destroyVirtual(viewerId, entityId),
                () -> untrack(viewerId, entityId), ticks);
    }

    /** Sends a batch of private block highlights inside one atomic {@code Bundle} packet frame. */
    public int highlightBlocks(Player viewer, List<Location> blocks, long durationTicks) {
        if (viewer == null || !viewer.isOnline() || blocks.isEmpty() || PacketEvents.getAPI() == null) return 0;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(viewer);
        if (user == null) return 0;
        Set<Integer> tracked = activeVirtualIds.computeIfAbsent(viewer.getUniqueId(), _ -> ConcurrentHashMap.newKeySet());

        List<PacketWrapper<?>> packets = new ArrayList<>(blocks.size() * 2);
        List<Integer> spawned = new ArrayList<>();
        for (Location blockLoc : blocks) {
            if (tracked.size() >= maxPerViewer) break;
            int id = idAllocator.nextEntityId();
            tracked.add(id);
            spawned.add(id);
            packets.add(new WrapperPlayServerSpawnEntity(
                    id, Optional.of(UUID.randomUUID()), EntityTypes.SHULKER,
                    new Vector3d(blockLoc.getBlockX() + 0.5, blockLoc.getBlockY(), blockLoc.getBlockZ() + 0.5),
                    0f, 0f, 0f, 0, Optional.empty()
            ));
            packets.add(new WrapperPlayServerEntityMetadata(id, SHULKER_META));
        }
        if (spawned.isEmpty()) return 0;
        dispatcher.writeAtomicBundle(user, packets);

        int[] ids = toIntArray(spawned);
        UUID viewerId = viewer.getUniqueId();
        scheduler.runForEntityLater(viewer, () -> destroyVirtualBatch(viewerId, ids),
                () -> untrackBatch(viewerId, ids), Math.max(10L, durationTicks));
        return spawned.size();
    }

    /** Sends a private entity-glowing metadata packet solely to {@code viewer}, reverting after {@code durationTicks}. */
    public void highlightEntity(Player viewer, Entity target, long durationTicks) {
        if (viewer == null || target == null || !viewer.isOnline()) return;
        if (PacketEvents.getAPI() == null) {
            spawnPrivateParticle(viewer, Particle.END_ROD, target.getLocation().add(0, 1.2, 0), 4);
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        long ticks = Math.max(10L, durationTicks);
        scheduler.runHereOrForEntity(target, () -> {
            if (!target.isValid() || PacketEvents.getAPI() == null) return;
            Player liveViewer = Bukkit.getPlayer(viewerId);
            if (liveViewer == null || !liveViewer.isOnline()) return;
            User user = PacketEvents.getAPI().getPlayerManager().getUser(liveViewer);
            if (user == null) return;
            byte base = computeBaseFlags(target);
            int targetId = target.getEntityId();
            var enable = new WrapperPlayServerEntityMetadata(targetId,
                    List.of(new EntityData<>(0, EntityDataTypes.BYTE, (byte) (base | FLAG_GLOWING))));
            dispatcher.writeOrSend(user, enable);
            scheduler.runForEntityLater(target, () -> {
                if (!target.isValid() || PacketEvents.getAPI() == null) return;
                Player revertViewer = Bukkit.getPlayer(viewerId);
                if (revertViewer == null || !revertViewer.isOnline()) return;
                User live = PacketEvents.getAPI().getPlayerManager().getUser(revertViewer);
                if (live == null) return;
                dispatcher.writeOrSend(live, new WrapperPlayServerEntityMetadata(targetId,
                        List.of(new EntityData<>(0, EntityDataTypes.BYTE, computeBaseFlags(target)))));
            }, null, ticks);
        }, null);
    }

    /** Spawns a particle visible strictly to {@code viewer}. */
    public void spawnPrivateParticle(Player viewer, Particle particle, Location loc, int count) {
        if (viewer == null || !viewer.isOnline() || particle == null || loc == null) return;
        viewer.spawnParticle(particle, loc, Math.max(1, count), 0.0, 0.0, 0.0, 0.0);
    }

    public void forgetPlayer(UUID viewerId) {
        Set<Integer> tracked = activeVirtualIds.remove(viewerId);
        if (tracked == null || tracked.isEmpty() || PacketEvents.getAPI() == null) return;
        Player p = Bukkit.getPlayer(viewerId);
        if (p == null || !p.isOnline()) return;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(p);
        if (user == null) return;
        int[] ids = toIntArray(tracked);
        dispatcher.writeOrSend(user, new WrapperPlayServerDestroyEntities(ids));
    }

    private void untrack(UUID viewerId, int entityId) {
        activeVirtualIds.computeIfPresent(viewerId, (_, set) -> {
            set.remove(entityId);
            return set.isEmpty() ? null : set;
        });
    }

    private void untrackBatch(UUID viewerId, int[] ids) {
        activeVirtualIds.computeIfPresent(viewerId, (_, set) -> {
            for (int id : ids) set.remove(id);
            return set.isEmpty() ? null : set;
        });
    }

    private void destroyVirtual(UUID viewerId, int entityId) {
        untrack(viewerId, entityId);
        Player p = Bukkit.getPlayer(viewerId);
        if (p == null || !p.isOnline() || PacketEvents.getAPI() == null) return;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(p);
        if (user != null) dispatcher.writeOrSend(user, new WrapperPlayServerDestroyEntities(entityId));
    }

    private void destroyVirtualBatch(UUID viewerId, int[] ids) {
        untrackBatch(viewerId, ids);
        Player p = Bukkit.getPlayer(viewerId);
        if (p == null || !p.isOnline() || PacketEvents.getAPI() == null) return;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(p);
        if (user != null) dispatcher.writeOrSend(user, new WrapperPlayServerDestroyEntities(ids));
    }

    private static int[] toIntArray(Collection<Integer> values) {
        int[] out = new int[values.size()];
        int i = 0;
        for (int v : values) {
            if (i >= out.length) break;
            out[i++] = v;
        }
        return i == out.length ? out : java.util.Arrays.copyOf(out, i);
    }

    private static byte computeBaseFlags(Entity e) {
        byte flags = 0;
        if (e.getFireTicks() > 0) flags |= 0x01;
        if (e instanceof Player p) {
            if (p.isSneaking()) flags |= 0x02;
            if (p.isSprinting()) flags |= 0x08;
        }
        if (e instanceof LivingEntity le) {
            if (le.isSwimming()) flags |= FLAG_SWIMMING;
            if (le.isGliding()) flags |= FLAG_GLIDING;
        }
        if (e.isInvisible()) flags |= FLAG_INVISIBLE;
        if (e.isGlowing()) flags |= FLAG_GLOWING;
        return flags;
    }

    @Override
    public void close() {
        for (UUID id : activeVirtualIds.keySet().toArray(UUID[]::new)) {
            forgetPlayer(id);
        }
    }
}

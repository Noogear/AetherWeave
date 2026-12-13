package com.aether.weave.plugin.sandbox;

import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.runtime.scheduler.AetherScheduler;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Location-tracked transactional temporary-block manager preventing block duping,
 * piston pushing, explosions, chunk-unload leaks, and Folia multi-region shutdown orphans
 * via an atomic JSON recovery journal replayed immediately on startup and {@link ChunkLoadEvent}.
 */
public final class TempBlockService implements Listener, AutoCloseable {

    public static final int DEFAULT_MAX_ACTIVE = 4096;
    private static final Gson GSON = new Gson();
    private static final Type JOURNAL_LIST_TYPE = new TypeToken<List<JournalEntry>>() {}.getType();

    public record BlockKey(UUID worldId, int x, int y, int z) {
        public static BlockKey of(Block b) {
            return new BlockKey(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
        }
        public static BlockKey of(Location l) {
            return new BlockKey(l.getWorld().getUID(), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        }
        public boolean inChunk(Chunk chunk) {
            return worldId.equals(chunk.getWorld().getUID())
                    && (x >> 4) == chunk.getX()
                    && (z >> 4) == chunk.getZ();
        }
        public ChunkKey chunkKey() {
            return new ChunkKey(worldId, x >> 4, z >> 4);
        }
    }

    public record ChunkKey(UUID worldId, int chunkX, int chunkZ) {
        public static ChunkKey of(Chunk chunk) {
            return new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        }
    }

    public record JournalEntry(String worldId, int x, int y, int z, String tempMaterial, String originalData) {}

    private record ActiveTemp(
            BlockKey key,
            long token,
            Material tempMaterial,
            BlockData originalData,
            boolean applyPhysics,
            @Nullable ScheduledTask revertTask
    ) {
        JournalEntry toJournal() {
            return new JournalEntry(key.worldId().toString(), key.x(), key.y(), key.z(), tempMaterial.name(), originalData.getAsString());
        }
    }

    private final AetherScheduler scheduler;
    private final CombatProtectionProbe protection;
    private final int maxActive;
    private final @Nullable Path journalFile;
    private final ConcurrentHashMap<BlockKey, ActiveTemp> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, Set<BlockKey>> activeByChunk = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, List<JournalEntry>> pendingRecovery = new ConcurrentHashMap<>();
    private final Object journalLock = new Object();
    private final AtomicLong seq = new AtomicLong(0L);
    private volatile @Nullable Runnable onActivate;

    public void setOnActivate(@Nullable Runnable onActivate) {
        this.onActivate = onActivate;
    }

    public TempBlockService(AetherScheduler scheduler, CombatProtectionProbe protection, @Nullable Path journalFile) {
        this(scheduler, protection, DEFAULT_MAX_ACTIVE, journalFile);
    }

    public TempBlockService(AetherScheduler scheduler, CombatProtectionProbe protection, int maxActive, @Nullable Path journalFile) {
        this.scheduler = scheduler;
        this.protection = protection;
        this.maxActive = Math.max(64, maxActive);
        this.journalFile = journalFile;
    }

    /** Loads any un-reverted cross-region entries persisted during the previous shutdown/crash. */
    public int loadJournal() {
        List<JournalEntry> entries = readJournalFile(journalFile);
        if (entries.isEmpty()) return 0;
        pendingRecovery.clear();
        for (JournalEntry entry : entries) {
            UUID wid;
            try {
                wid = UUID.fromString(entry.worldId());
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            World world = Bukkit.getServer() != null ? Bukkit.getWorld(wid) : null;
            if (world != null && world.isChunkLoaded(entry.x() >> 4, entry.z() >> 4)) {
                Location loc = new Location(world, entry.x(), entry.y(), entry.z());
                if (Bukkit.isOwnedByCurrentRegion(loc)) {
                    restoreJournalEntry(world, entry);
                    continue;
                }
            }
            ChunkKey ck = new ChunkKey(wid, entry.x() >> 4, entry.z() >> 4);
            pendingRecovery.computeIfAbsent(ck, _ -> java.util.Collections.synchronizedList(new ArrayList<>())).add(entry);
        }
        flushPendingJournal();
        return pendingRecoveryCount();
    }

    public int pendingRecoveryCount() {
        int total = 0;
        for (List<JournalEntry> list : pendingRecovery.values()) total += list.size();
        return total;
    }

    public boolean isTempBlock(Block block) {
        return block != null && !active.isEmpty() && active.containsKey(BlockKey.of(block));
    }

    public int activeCount() {
        return active.size();
    }

    public boolean place(@Nullable Player actor, Location loc, Material mat, long durationTicks, boolean applyPhysics) {
        if (loc == null || loc.getWorld() == null || mat == null || !mat.isBlock()) return false;
        if (Bukkit.getServer() != null && (!loc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(loc))) return false;
        if (actor != null && !protection.canPlaceTempBlock(actor, loc).allowed()) return false;
        BlockKey key = BlockKey.of(loc);
        ActiveTemp existing = active.get(key);
        if (existing == null && active.size() >= maxActive) return false;

        Block block = loc.getBlock();
        if (existing == null) {
            if (block.getType().getHardness() < 0f) return false;
            if (block.getState(false) instanceof TileState) return false;
        }
        BlockData original = existing != null ? existing.originalData() : block.getBlockData().clone();
        if (existing != null && existing.revertTask() != null) {
            existing.revertTask().cancel();
        }
        long tok = seq.incrementAndGet();
        long ticks = Math.max(2L, durationTicks);
        block.setType(mat, applyPhysics);
        Location snapLoc = loc.getBlock().getLocation();
        ScheduledTask task = scheduler.runAtLocationLater(snapLoc, () -> revertIfToken(key, tok), ticks);
        active.put(key, new ActiveTemp(key, tok, mat, original, applyPhysics, task));
        activeByChunk.computeIfAbsent(key.chunkKey(), _ -> ConcurrentHashMap.newKeySet()).add(key);
        Runnable hook = this.onActivate;
        if (hook != null) hook.run();
        return true;
    }

    public boolean revert(BlockKey key) {
        ActiveTemp removed = active.remove(key);
        if (removed == null) return false;
        removeChunkIndex(key);
        if (removed.revertTask() != null) removed.revertTask().cancel();
        applyRestore(removed);
        return true;
    }

    private void revertIfToken(BlockKey key, long tok) {
        ActiveTemp cur = active.get(key);
        if (cur == null || cur.token() != tok) return;
        if (active.remove(key, cur)) {
            removeChunkIndex(key);
            applyRestore(cur);
        }
    }

    private void removeChunkIndex(BlockKey key) {
        ChunkKey ck = key.chunkKey();
        activeByChunk.computeIfPresent(ck, (_, set) -> {
            set.remove(key);
            return set.isEmpty() ? null : set;
        });
    }

    private static boolean applyRestore(ActiveTemp entry) {
        World world = Bukkit.getWorld(entry.key().worldId());
        if (world == null) return false;
        Location loc = new Location(world, entry.key().x(), entry.key().y(), entry.key().z());
        if (Bukkit.getServer() != null && !Bukkit.isOwnedByCurrentRegion(loc)) return false;
        Block b = loc.getBlock();
        if (b.getType() == entry.tempMaterial()) {
            b.setBlockData(entry.originalData(), entry.applyPhysics());
        }
        return true;
    }

    private static void restoreJournalEntry(World world, JournalEntry entry) {
        Material expected = Material.matchMaterial(entry.tempMaterial());
        if (expected == null) return;
        Block b = world.getBlockAt(entry.x(), entry.y(), entry.z());
        if (b.getType() != expected) return;
        try {
            b.setBlockData(Bukkit.createBlockData(entry.originalData()), false);
        } catch (IllegalArgumentException ignored) {
        }
    }

    public static void writeJournalFile(@Nullable Path file, List<JournalEntry> entries) {
        if (file == null) return;
        try {
            if (entries.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(entries), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            try {
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                if (Files.exists(tmp)) Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
            }
        }
    }

    public static List<JournalEntry> readJournalFile(@Nullable Path file) {
        if (file == null || !Files.isRegularFile(file)) return List.of();
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            List<JournalEntry> parsed = GSON.fromJson(raw, JOURNAL_LIST_TYPE);
            return parsed != null ? List.copyOf(parsed) : List.of();
        } catch (IOException | RuntimeException ex) {
            return List.of();
        }
    }

    private void flushPendingJournal() {
        List<JournalEntry> snapshot = snapshotPendingJournal();
        synchronized (journalLock) {
            writeJournalFile(journalFile, snapshot);
        }
    }

    private void flushPendingJournalAsync() {
        if (journalFile == null) return;
        if (scheduler == null) {
            flushPendingJournal();
            return;
        }
        scheduler.runAsync(this::flushPendingJournal);
    }

    private List<JournalEntry> snapshotPendingJournal() {
        List<JournalEntry> all = new ArrayList<>();
        for (List<JournalEntry> list : pendingRecovery.values()) {
            synchronized (list) {
                all.addAll(list);
            }
        }
        return all;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        BlockKey key = BlockKey.of(event.getBlock());
        if (!active.containsKey(key)) return;
        event.setDropItems(false);
        event.setExpToDrop(0);
        event.setCancelled(true);
        revert(key);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        for (Block b : event.getBlocks()) {
            if (isTempBlock(b)) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        for (Block b : event.getBlocks()) {
            if (isTempBlock(b)) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::isTempBlock);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(this::isTempBlock);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        if (isTempBlock(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (pendingRecovery.isEmpty()) return;
        Chunk chunk = event.getChunk();
        List<JournalEntry> entries = pendingRecovery.remove(ChunkKey.of(chunk));
        if (entries == null || entries.isEmpty()) return;
        World world = chunk.getWorld();
        synchronized (entries) {
            for (JournalEntry entry : entries) {
                restoreJournalEntry(world, entry);
            }
        }
        flushPendingJournalAsync();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (activeByChunk.isEmpty()) return;
        Set<BlockKey> keys = activeByChunk.remove(ChunkKey.of(event.getChunk()));
        if (keys == null || keys.isEmpty()) return;
        for (BlockKey key : keys) {
            revert(key);
        }
    }

    /** Reverts region-owned temporary blocks immediately and journals cross-region blocks for Folia recovery. */
    @Override
    public void close() {
        List<JournalEntry> deferred = new ArrayList<>();
        for (List<JournalEntry> list : pendingRecovery.values()) {
            synchronized (list) {
                deferred.addAll(list);
            }
        }
        pendingRecovery.clear();
        for (BlockKey key : active.keySet().toArray(BlockKey[]::new)) {
            ActiveTemp removed = active.remove(key);
            if (removed == null) continue;
            if (removed.revertTask() != null) removed.revertTask().cancel();
            if (!applyRestore(removed)) {
                deferred.add(removed.toJournal());
            }
        }
        activeByChunk.clear();
        synchronized (journalLock) {
            writeJournalFile(journalFile, deferred);
        }
    }
}

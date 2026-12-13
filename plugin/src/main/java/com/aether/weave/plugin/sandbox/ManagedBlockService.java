package com.aether.weave.plugin.sandbox;

import com.aether.item.CustomBlockRegistry;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.ManagedBlockSpec;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.sandbox.TempBlockService.ChunkKey;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Write-through cached Chunk-PDC special-block sandbox (ADR-05, zero crafting recipes).
 * Negative-caches unmarked chunks so explosion/piston/elevator-column scans do zero JSON parsing.
 */
public final class ManagedBlockService implements Listener {

    private static final Gson GSON = new Gson();
    private static final Type MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    private final NamespacedKey pdcKey;
    private volatile Map<String, ManagedBlockSpec> specsById = Map.of();
    private final ConcurrentHashMap<ChunkKey, Map<String, String>> chunkCache = new ConcurrentHashMap<>();

    public ManagedBlockService(Plugin plugin) {
        this.pdcKey = new NamespacedKey(plugin, "managed_blocks");
    }

    public void reloadSpecs(WeaveRegistrySnapshot snapshot) {
        Map<String, ManagedBlockSpec> next = new HashMap<>();
        for (SkillDefinition s : snapshot.skills().values()) {
            for (ManagedBlockSpec mb : s.managedBlocks()) {
                next.put(mb.id().toLowerCase(Locale.ROOT), mb);
            }
        }
        this.specsById = Collections.unmodifiableMap(next);
    }

    public boolean mark(Block block, String rawId) {
        if (block == null) return false;
        Chunk chunk = block.getChunk();
        Map<String, String> map = getMutable(chunk);
        map.put(localKey(block), stripPrefix(rawId));
        writeChunkMap(chunk, map);
        return true;
    }

    public boolean unmark(Block block) {
        if (block == null) return false;
        Chunk chunk = block.getChunk();
        Map<String, String> map = getReadOnly(chunk);
        if (map.isEmpty()) return false;
        boolean removed = map.remove(localKey(block)) != null;
        if (removed) writeChunkMap(chunk, map);
        return removed;
    }

    public @Nullable String markedId(Block block) {
        if (block == null) return null;
        Map<String, String> map = getReadOnly(block.getChunk());
        return map.isEmpty() ? null : map.get(localKey(block));
    }

    public boolean matches(Block block, String rawId) {
        if (block == null || block.getType().isAir()) return false;
        String id = stripPrefix(rawId);
        if (id.equalsIgnoreCase(markedId(block))) return true;
        ManagedBlockSpec spec = specsById.get(id);
        if (spec == null) return false;
        for (String ext : spec.externalBlocks()) {
            if (CustomBlockRegistry.matches(block, ext)) return true;
        }
        String matName = block.getType().name();
        for (String van : spec.vanillaBlocks()) {
            if (matName.equalsIgnoreCase(van.trim())) return true;
        }
        return false;
    }

    private boolean isPistonProtected(String id) {
        ManagedBlockSpec spec = specsById.get(id);
        return spec == null || spec.protectPiston();
    }

    private boolean isExplosionProtected(Block block) {
        String id = markedId(block);
        if (id == null) return false;
        ManagedBlockSpec spec = specsById.get(id);
        return spec == null || spec.protectExplosion();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        unmark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!handlePiston(event.getBlocks(), event.getDirection())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!handlePiston(event.getBlocks(), event.getDirection())) event.setCancelled(true);
    }

    private boolean handlePiston(List<Block> blocks, BlockFace dir) {
        record Shifted(Block src, String id) {}
        List<Shifted> toMove = null;
        for (Block b : blocks) {
            String id = markedId(b);
            if (id == null) continue;
            if (isPistonProtected(id)) return false;
            if (toMove == null) toMove = new ArrayList<>(4);
            toMove.add(new Shifted(b, id));
        }
        if (toMove != null) {
            Map<ChunkKey, Chunk> dirty = new LinkedHashMap<>(4);
            for (Shifted s : toMove) {
                Chunk c = s.src().getChunk();
                getReadOnly(c).remove(localKey(s.src()));
                dirty.putIfAbsent(ChunkKey.of(c), c);
            }
            for (Shifted s : toMove) {
                Block dst = s.src().getRelative(dir);
                Chunk c = dst.getChunk();
                getMutable(c).put(localKey(dst), s.id());
                dirty.putIfAbsent(ChunkKey.of(c), c);
            }
            for (var e : dirty.entrySet()) {
                Map<String, String> m = chunkCache.get(e.getKey());
                if (m != null) writeChunkMap(e.getValue(), m);
            }
        }
        return true;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::isExplosionProtected);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(this::isExplosionProtected);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        if (markedId(event.getBlock()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        chunkCache.remove(ChunkKey.of(event.getChunk()));
    }

    private Map<String, String> getReadOnly(Chunk chunk) {
        return chunkCache.computeIfAbsent(ChunkKey.of(chunk), _ -> {
            String raw = chunk.getPersistentDataContainer().get(pdcKey, PersistentDataType.STRING);
            if (raw == null || raw.isBlank()) return Map.of();
            try {
                Map<String, String> parsed = GSON.fromJson(raw, MAP_TYPE);
                return (parsed == null || parsed.isEmpty()) ? Map.of() : new LinkedHashMap<>(parsed);
            } catch (RuntimeException ex) {
                return Map.of();
            }
        });
    }

    private Map<String, String> getMutable(Chunk chunk) {
        Map<String, String> cur = getReadOnly(chunk);
        if (cur instanceof LinkedHashMap<String, String>) return cur;
        Map<String, String> mutable = new LinkedHashMap<>();
        chunkCache.put(ChunkKey.of(chunk), mutable);
        return mutable;
    }

    private void writeChunkMap(Chunk chunk, Map<String, String> map) {
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        if (map.isEmpty()) {
            pdc.remove(pdcKey);
            chunkCache.put(ChunkKey.of(chunk), Map.of());
        } else {
            pdc.set(pdcKey, PersistentDataType.STRING, GSON.toJson(map));
        }
    }

    public static String localKey(Block b) {
        return (b.getX() & 15) + "," + b.getY() + "," + (b.getZ() & 15);
    }

    private static String stripPrefix(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return s.startsWith("managed:") ? s.substring("managed:".length()) : s;
    }
}

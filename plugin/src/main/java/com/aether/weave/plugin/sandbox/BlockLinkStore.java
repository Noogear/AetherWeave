package com.aether.weave.plugin.sandbox;

import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.protection.sandbox.TempBlockService.ChunkKey;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Write-through chunk-cached PDC store for wireless cross-region block links. */
final class BlockLinkStore {

    private static final Gson GSON = new Gson();
    private static final Type LINK_MAP_TYPE = new TypeToken<Map<String, List<String>>>() {}.getType();

    private final NamespacedKey linkPdcKey;
    private final ConcurrentHashMap<ChunkKey, Map<String, List<String>>> linkCache = new ConcurrentHashMap<>();
    private volatile @Nullable Runnable onLinksUsed;

    BlockLinkStore(Plugin plugin) {
        this.linkPdcKey = new NamespacedKey(plugin, "block_links");
    }

    void setOnLinksUsed(@Nullable Runnable onLinksUsed) {
        this.onLinksUsed = onLinksUsed;
    }

    void evictChunk(Chunk chunk) {
        linkCache.remove(ChunkKey.of(chunk));
    }

    void linkBlocks(@Nullable Block source, @Nullable Block target) {
        if (source == null || target == null) return;
        Chunk chunk = source.getChunk();
        Map<String, List<String>> map = mutableLinks(chunk);
        String local = ManagedBlockService.localKey(source);
        Set<String> list = new LinkedHashSet<>(map.getOrDefault(local, List.of()));
        if (list.size() >= 8) return;
        list.add(encodeGlobal(target));
        map.put(local, List.copyOf(list));
        writeLinks(chunk, map);
        Runnable hook = this.onLinksUsed;
        if (hook != null) hook.run();
    }

    List<Location> linkedBlocks(@Nullable Block source) {
        if (source == null) return List.of();
        Map<String, List<String>> map = readLinks(source.getChunk());
        if (map.isEmpty()) return List.of();
        List<String> raw = map.get(ManagedBlockService.localKey(source));
        if (raw == null || raw.isEmpty()) return List.of();
        List<Location> out = new ArrayList<>(raw.size());
        for (String enc : raw) {
            Location l = decodeGlobal(enc);
            if (l != null) out.add(l);
        }
        return out;
    }

    void unlinkBlock(@Nullable Block source) {
        if (source == null) return;
        Chunk chunk = source.getChunk();
        Map<String, List<String>> map = readLinks(chunk);
        if (map.isEmpty()) return;
        if (map.remove(ManagedBlockService.localKey(source)) != null) {
            writeLinks(chunk, map);
        }
    }

    void clearCache() {
        linkCache.clear();
    }

    private Map<String, List<String>> readLinks(Chunk chunk) {
        return linkCache.computeIfAbsent(ChunkKey.of(chunk), _ -> {
            String raw = chunk.getPersistentDataContainer().get(linkPdcKey, PersistentDataType.STRING);
            if (raw == null || raw.isBlank()) return Map.of();
            try {
                Map<String, List<String>> parsed = GSON.fromJson(raw, LINK_MAP_TYPE);
                return (parsed == null || parsed.isEmpty()) ? Map.of() : new LinkedHashMap<>(parsed);
            } catch (RuntimeException ex) {
                return Map.of();
            }
        });
    }

    private Map<String, List<String>> mutableLinks(Chunk chunk) {
        Map<String, List<String>> cur = readLinks(chunk);
        if (cur instanceof LinkedHashMap<String, List<String>>) return cur;
        Map<String, List<String>> mutable = new LinkedHashMap<>();
        linkCache.put(ChunkKey.of(chunk), mutable);
        return mutable;
    }

    private void writeLinks(Chunk chunk, Map<String, List<String>> map) {
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        if (map.isEmpty()) {
            pdc.remove(linkPdcKey);
            linkCache.put(ChunkKey.of(chunk), Map.of());
        } else {
            pdc.set(linkPdcKey, PersistentDataType.STRING, GSON.toJson(map));
        }
    }

    private static String encodeGlobal(Block b) {
        return b.getWorld().getUID() + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ();
    }

    private static @Nullable Location decodeGlobal(String enc) {
        String[] parts = enc.split(":");
        if (parts.length != 4) return null;
        try {
            World w = Bukkit.getWorld(UUID.fromString(parts[0]));
            if (w == null) return null;
            return new Location(w, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

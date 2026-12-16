package com.aether.weave.plugin.sandbox;

import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.protection.sandbox.TempBlockService.ChunkKey;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Transformation;
import org.jetbrains.annotations.Nullable;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared sandbox world-state container with:
 * <ul>
 *   <li>Write-through chunk-cached PDC wireless block links (zero JSON parse per redstone pulse);</li>
 *   <li>Chunk-bucketed spatial corpse marker pool with O(1) count and CAS single-consume semantics;</li>
 *   <li>Transient blood-globe pickup orbs (cap 128);</li>
 *   <li>Chunk-bucketed TTL ground snare traps with CAS single-trigger and {@link CombatProtectionProbe} checks;</li>
 *   <li>Race-free transactional item escrow (removed strictly on the owner's entity thread upon delivery).</li>
 * </ul>
 */
public final class WorldSandboxService implements Listener, AutoCloseable {

    private static final Gson GSON = new Gson();
    private static final Type LINK_MAP_TYPE = new TypeToken<Map<String, List<String>>>() {}.getType();
    private static final int MAX_CORPSES = 2048;
    private static final int MAX_SNARES = 512;

    private static final class CorpseMarker {
        final double x, y, z;
        final long expiresAtMs;
        final AtomicBoolean claimed = new AtomicBoolean(false);

        CorpseMarker(double x, double y, double z, long expiresAtMs) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class SnareTrap {
        final UUID ownerId;
        final double x, y, z, radiusSq, damage;
        final long rootTicks, expiresAtMs;
        final AtomicBoolean claimed = new AtomicBoolean(false);

        SnareTrap(UUID ownerId, double x, double y, double z, double radiusSq, double damage, long rootTicks, long expiresAtMs) {
            this.ownerId = ownerId;
            this.x = x;
            this.y = y;
            this.z = z;
            this.radiusSq = radiusSq;
            this.damage = damage;
            this.rootTicks = rootTicks;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final NamespacedKey linkPdcKey;
    private final AetherScheduler scheduler;
    private final @Nullable CombatProtectionProbe combatProtection;
    private final ConcurrentHashMap<ChunkKey, Map<String, List<String>>> linkCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, Set<CorpseMarker>> corpsesByChunk = new ConcurrentHashMap<>();
    private final AtomicInteger corpseCount = new AtomicInteger(0);
    private final ConcurrentHashMap<ChunkKey, Set<SnareTrap>> snaresByChunk = new ConcurrentHashMap<>();
    private final AtomicInteger snareCount = new AtomicInteger(0);
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, ItemStack>> itemEscrow = new ConcurrentHashMap<>();
    private final Set<ItemDisplay> activeGlobes = ConcurrentHashMap.newKeySet();
    private volatile @Nullable Runnable onLinksUsed;

    public void setOnLinksUsed(@Nullable Runnable onLinksUsed) {
        this.onLinksUsed = onLinksUsed;
    }

    public WorldSandboxService(Plugin plugin, AetherScheduler scheduler, @Nullable CombatProtectionProbe combatProtection) {
        this.linkPdcKey = new NamespacedKey(plugin, "block_links");
        this.scheduler = scheduler;
        this.combatProtection = combatProtection;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        linkCache.remove(ChunkKey.of(event.getChunk()));
    }

    // ---- 1. Write-through cached Chunk-PDC cross-region block links ----

    public void linkBlocks(Block source, Block target) {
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

    public List<Location> linkedBlocks(Block source) {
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

    public void unlinkBlock(Block source) {
        if (source == null) return;
        Chunk chunk = source.getChunk();
        Map<String, List<String>> map = readLinks(chunk);
        if (map.isEmpty()) return;
        if (map.remove(ManagedBlockService.localKey(source)) != null) {
            writeLinks(chunk, map);
        }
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

    // ---- 2. Chunk-bucketed spatial corpse marker pool ----

    public void recordCorpse(Location loc, double maxHealth, long ttlMs) {
        if (loc == null || loc.getWorld() == null) return;
        if (corpseCount.get() >= MAX_CORPSES) purgeExpiredCorpses(System.currentTimeMillis());
        if (corpseCount.get() >= MAX_CORPSES) return;
        ChunkKey ck = new ChunkKey(loc.getWorld().getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        corpsesByChunk.computeIfAbsent(ck, _ -> ConcurrentHashMap.newKeySet())
                .add(new CorpseMarker(loc.getX(), loc.getY(), loc.getZ(), System.currentTimeMillis() + Math.max(1000L, ttlMs)));
        corpseCount.incrementAndGet();
    }

    public List<Location> consumeCorpsesNear(Location center, double radius, int maxCount) {
        if (center == null || center.getWorld() == null || maxCount <= 0 || corpseCount.get() <= 0) return List.of();
        World world = center.getWorld();
        UUID wid = world.getUID();
        double cx = center.getX(), cy = center.getY(), cz = center.getZ();
        double rSq = radius * radius;
        long now = System.currentTimeMillis();
        int minCx = ((int) Math.floor(cx - radius)) >> 4;
        int maxCx = ((int) Math.floor(cx + radius)) >> 4;
        int minCz = ((int) Math.floor(cz - radius)) >> 4;
        int maxCz = ((int) Math.floor(cz + radius)) >> 4;
        List<Location> out = new ArrayList<>(Math.min(maxCount, 8));
        for (int x = minCx; x <= maxCx && out.size() < maxCount; x++) {
            for (int z = minCz; z <= maxCz && out.size() < maxCount; z++) {
                ChunkKey ck = new ChunkKey(wid, x, z);
                Set<CorpseMarker> bucket = corpsesByChunk.get(ck);
                if (bucket == null || bucket.isEmpty()) continue;
                Iterator<CorpseMarker> it = bucket.iterator();
                while (it.hasNext() && out.size() < maxCount) {
                    CorpseMarker cm = it.next();
                    if (now > cm.expiresAtMs) {
                        if (cm.claimed.compareAndSet(false, true)) corpseCount.decrementAndGet();
                        it.remove();
                        continue;
                    }
                    double dx = cm.x - cx, dy = cm.y - cy, dz = cm.z - cz;
                    if (dx * dx + dy * dy + dz * dz <= rSq && cm.claimed.compareAndSet(false, true)) {
                        it.remove();
                        corpseCount.decrementAndGet();
                        out.add(new Location(world, cm.x, cm.y, cm.z));
                    }
                }
                if (bucket.isEmpty()) corpsesByChunk.remove(ck, bucket);
            }
        }
        return out;
    }

    private void purgeExpiredCorpses(long now) {
        for (var e : corpsesByChunk.entrySet()) {
            Set<CorpseMarker> bucket = e.getValue();
            bucket.removeIf(cm -> {
                if (now > cm.expiresAtMs) {
                    if (cm.claimed.compareAndSet(false, true)) corpseCount.decrementAndGet();
                    return true;
                }
                return false;
            });
            if (bucket.isEmpty()) corpsesByChunk.remove(e.getKey(), bucket);
        }
    }

    // ---- 3. Blood globes ----

    public void spawnBloodGlobe(Location loc, double healAmount, long durationTicks) {
        spawnBloodGlobe(null, loc, healAmount, durationTicks);
    }

    public void spawnBloodGlobe(@Nullable UUID ownerId, Location loc, double healAmount, long durationTicks) {
        if (loc == null || loc.getWorld() == null || activeGlobes.size() >= 128) return;
        Location spawnLoc = loc.clone().add(0, 0.65, 0);
        ItemDisplay globe = loc.getWorld().spawn(spawnLoc, ItemDisplay.class, d -> {
            d.setPersistent(false);
            d.setItemStack(new ItemStack(Material.REDSTONE_BLOCK));
            d.setTransformation(new Transformation(
                    new Vector3f(0, 0, 0), new AxisAngle4f(0, 0, 1, 0),
                    new Vector3f(0.32f, 0.32f, 0.32f), new AxisAngle4f(0, 0, 1, 0)
            ));
            d.setGlowing(true);
        });
        activeGlobes.add(globe);
        long[] lived = {0L};
        long maxTicks = Math.max(40L, durationTicks);
        scheduler.runForEntityTimer(globe, task -> {
            lived[0] += 5L;
            if (!globe.isValid() || lived[0] >= maxTicks) {
                activeGlobes.remove(globe);
                if (globe.isValid()) globe.remove();
                task.cancel();
                return;
            }
            Player owner = ownerId != null ? Bukkit.getPlayer(ownerId) : null;
            for (Entity near : globe.getNearbyEntities(1.5, 1.5, 1.5)) {
                if (near instanceof Player p && Bukkit.isOwnedByCurrentRegion(p)) {
                    if (ownerId != null && !ownerId.equals(p.getUniqueId())) {
                        if (owner == null || !owner.isOnline()
                                || (combatProtection != null && combatProtection.relation(owner, p) == com.aether.protection.combat.TeamRelation.ENEMY)) {
                            continue;
                        }
                    }
                    var attr = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
                    double max = attr != null ? attr.getValue() : 20.0;
                    if (p.getHealth() < max - 0.1) {
                        p.setHealth(Math.min(max, p.getHealth() + Math.max(1.0, healAmount)));
                        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 0.7f);
                        p.getWorld().spawnParticle(Particle.HEART, p.getLocation().add(0, 1.2, 0), 3, 0.3, 0.2, 0.3, 0.0);
                        activeGlobes.remove(globe);
                        globe.remove();
                        task.cancel();
                        return;
                    }
                }
            }
        }, () -> activeGlobes.remove(globe), 5L, 5L);
    }

    // ---- 4. Chunk-bucketed ground snare traps ----

    public void placeSnareTrap(UUID ownerId, Location loc, double radius, double damage, long rootTicks, long ttlMs) {
        if (loc == null || loc.getWorld() == null) return;
        if (snareCount.get() >= MAX_SNARES) purgeExpiredSnares(System.currentTimeMillis());
        if (snareCount.get() >= MAX_SNARES) return;
        ChunkKey ck = new ChunkKey(loc.getWorld().getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        snaresByChunk.computeIfAbsent(ck, _ -> ConcurrentHashMap.newKeySet())
                .add(new SnareTrap(ownerId, loc.getX(), loc.getY(), loc.getZ(),
                        radius * radius, damage, Math.max(20L, rootTicks), System.currentTimeMillis() + Math.max(2000L, ttlMs)));
        snareCount.incrementAndGet();
    }

    public boolean hasSnares() {
        return snareCount.get() > 0;
    }

    public int triggerSnaresNear(LivingEntity mover) {
        if (mover == null || snareCount.get() <= 0) return 0;
        Location ml = mover.getLocation();
        World world = ml.getWorld();
        if (world == null) return 0;
        UUID wid = world.getUID();
        int baseCx = ml.getBlockX() >> 4;
        int baseCz = ml.getBlockZ() >> 4;
        long now = System.currentTimeMillis();
        int triggered = 0;
        for (int dxC = -1; dxC <= 1; dxC++) {
            for (int dzC = -1; dzC <= 1; dzC++) {
                ChunkKey ck = new ChunkKey(wid, baseCx + dxC, baseCz + dzC);
                Set<SnareTrap> bucket = snaresByChunk.get(ck);
                if (bucket == null || bucket.isEmpty()) continue;
                Iterator<SnareTrap> it = bucket.iterator();
                while (it.hasNext()) {
                    SnareTrap st = it.next();
                    if (now > st.expiresAtMs) {
                        if (st.claimed.compareAndSet(false, true)) snareCount.decrementAndGet();
                        it.remove();
                        continue;
                    }
                    if (st.ownerId.equals(mover.getUniqueId())) continue;
                    double dx = st.x - ml.getX(), dy = st.y - ml.getY(), dz = st.z - ml.getZ();
                    if (dx * dx + dy * dy + dz * dz > st.radiusSq) continue;
                    Player owner = Bukkit.getPlayer(st.ownerId);
                    boolean ownerLocal = owner != null && owner.isOnline() && owner.getWorld() == world && Bukkit.isOwnedByCurrentRegion(owner);
                    if (!ownerLocal) {
                        continue;
                    }
                    if (combatProtection != null
                            && !combatProtection.canAffect(owner, mover, CombatProtectionProbe.classifyDamageAction(mover))) {
                        continue;
                    }
                    if (!st.claimed.compareAndSet(false, true)) continue;
                    it.remove();
                    snareCount.decrementAndGet();
                    mover.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, (int) st.rootTicks, 5, false, true, true));
                    if (st.damage > 0.0) {
                        mover.damage(st.damage, owner);
                    }
                    world.playSound(ml, Sound.BLOCK_TRIPWIRE_CLICK_ON, 1.0f, 0.8f);
                    world.spawnParticle(Particle.CRIT, ml.clone().add(0, 0.5, 0), 12, 0.3, 0.2, 0.3, 0.1);
                    triggered++;
                }
                if (bucket.isEmpty()) snaresByChunk.remove(ck, bucket);
            }
        }
        return triggered;
    }

    private void purgeExpiredSnares(long now) {
        for (var e : snaresByChunk.entrySet()) {
            Set<SnareTrap> bucket = e.getValue();
            bucket.removeIf(st -> {
                if (now > st.expiresAtMs) {
                    if (st.claimed.compareAndSet(false, true)) snareCount.decrementAndGet();
                    return true;
                }
                return false;
            });
            if (bucket.isEmpty()) snaresByChunk.remove(e.getKey(), bucket);
        }
    }

    // ---- 5. Race-free transactional item escrow ----

    public boolean escrowItem(UUID ownerId, String token, ItemStack item) {
        if (ownerId == null || token == null || item == null || item.getType().isAir()) return false;
        var map = itemEscrow.computeIfAbsent(ownerId, _ -> new ConcurrentHashMap<>());
        return map.putIfAbsent(token, item.clone()) == null;
    }

    /** Retains the escrow token until delivery executes on the owner's entity thread (prevents quit-race loss). */
    public void returnEscrow(UUID ownerId, String token) {
        Player p = Bukkit.getPlayer(ownerId);
        if (p == null || !p.isOnline()) return;
        scheduler.runHereOrForEntity(p, () -> {
            if (!p.isOnline()) return;
            var map = itemEscrow.get(ownerId);
            if (map == null) return;
            ItemStack stack = map.remove(token);
            if (stack == null) return;
            if (map.isEmpty()) itemEscrow.remove(ownerId, map);
            var left = p.getInventory().addItem(stack);
            left.values().forEach(rem -> p.getWorld().dropItemNaturally(p.getLocation(), rem));
        }, null);
    }

    public void returnAllEscrow(Player player) {
        if (player == null) return;
        var map = itemEscrow.remove(player.getUniqueId());
        if (map == null || map.isEmpty()) return;
        for (ItemStack stack : map.values()) {
            var left = player.getInventory().addItem(stack);
            left.values().forEach(rem -> player.getWorld().dropItemNaturally(player.getLocation(), rem));
        }
    }

    /** Returns escrowed items safely on death: adds to death drops when keepInventory is false, or preserves into inventory. */
    public void releaseEscrowOnDeath(Player player, boolean keepInventory, List<ItemStack> deathDrops) {
        if (player == null) return;
        var map = itemEscrow.remove(player.getUniqueId());
        if (map == null || map.isEmpty()) return;
        for (ItemStack stack : map.values()) {
            if (!keepInventory && deathDrops != null) {
                deathDrops.add(stack);
            } else {
                var left = player.getInventory().addItem(stack);
                left.values().forEach(rem -> player.getWorld().dropItemNaturally(player.getLocation(), rem));
            }
        }
    }

    @Override
    public void close() {
        for (UUID pid : itemEscrow.keySet().toArray(UUID[]::new)) {
            Player p = Bukkit.getPlayer(pid);
            if (p != null && (Bukkit.getServer() == null || Bukkit.isOwnedByCurrentRegion(p))) {
                returnAllEscrow(p);
            }
        }
        itemEscrow.clear();
        for (ItemDisplay d : activeGlobes.toArray(ItemDisplay[]::new)) {
            activeGlobes.remove(d);
            if (d.isValid() && (Bukkit.getServer() == null || Bukkit.isOwnedByCurrentRegion(d))) {
                d.remove();
            }
        }
        corpsesByChunk.clear();
        corpseCount.set(0);
        snaresByChunk.clear();
        snareCount.set(0);
        linkCache.clear();
    }
}

package com.aether.weave.plugin.sandbox;

import com.aether.runtime.scheduler.AetherScheduler;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Race-free transactional item escrow delivered strictly on the owner's entity thread. */
final class ItemEscrowStore {

    private final AetherScheduler scheduler;
    private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, ItemStack>> itemEscrow = new ConcurrentHashMap<>();

    ItemEscrowStore(AetherScheduler scheduler) {
        this.scheduler = scheduler;
    }

    boolean escrowItem(@Nullable UUID ownerId, @Nullable String token, @Nullable ItemStack item) {
        if (ownerId == null || token == null || item == null || item.getType().isAir()) return false;
        var map = itemEscrow.computeIfAbsent(ownerId, _ -> new ConcurrentHashMap<>());
        return map.putIfAbsent(token, item.clone()) == null;
    }

    void returnEscrow(UUID ownerId, String token) {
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

    void returnAllEscrow(@Nullable Player player) {
        if (player == null) return;
        var map = itemEscrow.remove(player.getUniqueId());
        if (map == null || map.isEmpty()) return;
        for (ItemStack stack : map.values()) {
            var left = player.getInventory().addItem(stack);
            left.values().forEach(rem -> player.getWorld().dropItemNaturally(player.getLocation(), rem));
        }
    }

    void releaseEscrowOnDeath(@Nullable Player player, boolean keepInventory, @Nullable List<ItemStack> deathDrops) {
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

    void closeAll() {
        for (UUID pid : itemEscrow.keySet().toArray(UUID[]::new)) {
            Player p = Bukkit.getPlayer(pid);
            if (p != null && (Bukkit.getServer() == null || Bukkit.isOwnedByCurrentRegion(p))) {
                returnAllEscrow(p);
            }
        }
        itemEscrow.clear();
    }
}

package com.aether.weave.plugin.loom;

import com.aether.item.CustomBlockRegistry;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Physical world ritual entry: sneak-right-clicking a vanilla {@code LOOM} (or configured
 * CraftEngine custom block such as {@code ce:aether_loom}) opens the 2D Aether Loom interface.
 */
public final class LoomBlockListener implements Listener {

    private final Consumer<Player> onOpenLoom;
    private volatile Set<Material> vanillaBlocks = Set.of(Material.LOOM);
    private volatile Set<String> customBlocks = Set.of();

    public LoomBlockListener(Consumer<Player> onOpenLoom) {
        this.onOpenLoom = onOpenLoom;
    }

    public void configureBlocks(Collection<String> specs) {
        Set<Material> van = new LinkedHashSet<>();
        Set<String> custom = new LinkedHashSet<>();
        if (specs != null) {
            for (String raw : specs) {
                if (raw == null || raw.isBlank()) continue;
                String trimmed = raw.trim();
                if (CustomBlockRegistry.hasPrefix(trimmed)) {
                    String norm = CustomBlockRegistry.normalizeId(trimmed);
                    if (norm != null) custom.add(norm);
                } else {
                    Material m = Material.matchMaterial(trimmed.toUpperCase(Locale.ROOT));
                    if (m != null && m.isBlock()) van.add(m);
                }
            }
        }
        if (van.isEmpty() && custom.isEmpty()) van.add(Material.LOOM);
        this.vanillaBlocks = Set.copyOf(van);
        this.customBlocks = Set.copyOf(custom);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractLoom(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!player.isSneaking()) return;
        Block block = event.getClickedBlock();
        if (block == null) return;

        boolean matched = false;
        if (!customBlocks.isEmpty()) {
            String cid = CustomBlockRegistry.identify(block);
            if (cid != null && customBlocks.contains(cid.toLowerCase(Locale.ROOT))) {
                matched = true;
            }
        }
        if (!matched && vanillaBlocks.contains(block.getType())) {
            // Do not hijack a CraftEngine block using LOOM as base note/base material unless listed in customBlocks
            if (CustomBlockRegistry.identify(block) == null) {
                matched = true;
            }
        }
        if (!matched) return;

        event.setCancelled(true);
        player.playSound(block.getLocation(), Sound.UI_LOOM_SELECT_PATTERN, 0.8f, 1.15f);
        onOpenLoom.accept(player);
    }
}

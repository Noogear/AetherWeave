package com.aether.weave.plugin.ui;

import com.aether.item.CustomItemRegistry;
import com.aether.weave.api.model.DisplayMeta;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.List;

/**
 * Instance-scoped, bounded Caffeine prototype cache for Bukkit GUI/Dialog icons.
 * Owned by the plugin runtime and cleanly invalidated on reload and plugin disable.
 */
public final class WeaveIconCache implements AutoCloseable {

    private record IconKey(String icon, boolean glow, @Nullable Integer customModelData) {}

    private final Cache<IconKey, ItemStack> prototypes = Caffeine.newBuilder()
            .maximumSize(512)
            .expireAfterAccess(Duration.ofMinutes(15))
            .build();
    private final Cache<String, com.github.retrooper.packetevents.protocol.item.ItemStack> packetCustomIcons =
            Caffeine.newBuilder()
                    .maximumSize(256)
                    .expireAfterAccess(Duration.ofMinutes(15))
                    .build();

    public @Nullable com.github.retrooper.packetevents.protocol.item.ItemStack packetCustomIcon(String iconSpec) {
        if (iconSpec == null || iconSpec.isBlank()) return null;
        return packetCustomIcons.get(iconSpec, WeaveIconCache::convertCustomIcon);
    }

    private static @Nullable com.github.retrooper.packetevents.protocol.item.ItemStack convertCustomIcon(String iconSpec) {
        ItemStack custom = CustomItemRegistry.build(iconSpec);
        if (custom == null || custom.getType().isAir()) return null;
        return SpigotConversionUtil.fromBukkitItemStack(custom);
    }

    public ItemStack buildBukkitIcon(DisplayMeta display) {
        String iconSpec = display.icon();
        if (CustomItemRegistry.hasPrefix(iconSpec)) {
            ItemStack custom = CustomItemRegistry.build(iconSpec);
            if (custom != null && !custom.getType().isAir()) {
                return custom;
            }
        }
        if (Bukkit.getServer() == null) {
            Material mat = Material.matchMaterial(iconSpec);
            return new ItemStack(mat != null && !mat.isAir() ? mat : Material.BOOK);
        }
        IconKey key = new IconKey(iconSpec, display.glow(), display.customModelData());
        ItemStack proto = prototypes.get(key, WeaveIconCache::createPrototype);
        return proto.clone();
    }

    public void clear() {
        prototypes.invalidateAll();
        packetCustomIcons.invalidateAll();
    }

    @Override
    public void close() {
        prototypes.invalidateAll();
        packetCustomIcons.invalidateAll();
    }

    static ItemStack createPrototype(IconKey k) {
        Material mat = Material.matchMaterial(k.icon());
        if (mat == null || mat.isAir()) mat = Material.BOOK;
        ItemStack stack = new ItemStack(mat);
        if (k.glow()) {
            stack.editMeta(meta -> meta.setEnchantmentGlintOverride(true));
        }
        if (k.customModelData() != null) {
            int cmd = k.customModelData();
            stack.editMeta(meta -> {
                var comp = meta.getCustomModelDataComponent();
                comp.setFloats(List.of((float) cmd));
                meta.setCustomModelDataComponent(comp);
            });
        }
        return stack;
    }

    static ItemStack buildUncached(DisplayMeta display) {
        String iconSpec = display.icon();
        if (CustomItemRegistry.hasPrefix(iconSpec)) {
            ItemStack custom = CustomItemRegistry.build(iconSpec);
            if (custom != null && !custom.getType().isAir()) {
                return custom;
            }
        }
        if (Bukkit.getServer() == null) {
            Material mat = Material.matchMaterial(iconSpec);
            return new ItemStack(mat != null && !mat.isAir() ? mat : Material.BOOK);
        }
        return createPrototype(new IconKey(iconSpec, display.glow(), display.customModelData()));
    }
}

package com.aether.weave.plugin.runtime;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.FurnaceRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Lazily caches smelting outcomes directly from Paper's live {@link FurnaceRecipe} registry,
 * eliminating hardcoded ore/material smelt tables while automatically tracking datapack recipes.
 */
public final class VanillaSmeltResolver {

    private volatile @Nullable Map<Material, Material> cache;

    public ItemStack smeltIfPossible(ItemStack input) {
        if (input == null || input.getType().isAir()) return input;
        Material out = lookup().get(input.getType());
        return out != null ? new ItemStack(out, input.getAmount()) : input;
    }

    public void invalidate() {
        cache = null;
    }

    private Map<Material, Material> lookup() {
        Map<Material, Material> existing = cache;
        if (existing != null) return existing;
        EnumMap<Material, Material> built = new EnumMap<>(Material.class);
        if (Bukkit.getServer() != null) {
            Iterator<Recipe> it = Bukkit.recipeIterator();
            while (it.hasNext()) {
                Recipe recipe = it.next();
                if (!(recipe instanceof FurnaceRecipe fr)) continue;
                Material result = fr.getResult().getType();
                if (result.isAir()) continue;
                RecipeChoice choice = fr.getInputChoice();
                if (choice instanceof RecipeChoice.MaterialChoice mc) {
                    for (Material mat : mc.getChoices()) {
                        built.putIfAbsent(mat, result);
                    }
                } else if (choice instanceof RecipeChoice.ExactChoice ec) {
                    for (ItemStack item : ec.getChoices()) {
                        if (item != null && !item.getType().isAir() && !item.hasItemMeta()) {
                            built.putIfAbsent(item.getType(), result);
                        }
                    }
                }
            }
        }
        cache = built;
        return built;
    }
}

package com.aether.weave.plugin.loom;

import com.aether.item.CustomItemRegistry;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.player.AdvancementSignalService;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Atomic Loom Forge service crafting physical tradable Rune/Conduit items from vanilla or
 * CraftEngine ingredients ({@link CustomItemRegistry}), player experience levels, and Aether Loom Dust.
 */
public final class RuneForgeService {

    public record ForgeOutcome(boolean success, String messageKey, Map<String, String> placeholders) {
        public static ForgeOutcome ok(String key) { return new ForgeOutcome(true, key, Map.of()); }
        public static ForgeOutcome fail(String key, Map<String, String> params) { return new ForgeOutcome(false, key, params); }
    }

    private final PlayerSessionStore players;
    private final RuneItemService runeItems;
    private final @Nullable AdvancementSignalService advancementSignals;

    public RuneForgeService(
            PlayerSessionStore players,
            RuneItemService runeItems,
            @Nullable AdvancementSignalService advancementSignals
    ) {
        this.players = players;
        this.runeItems = runeItems;
        this.advancementSignals = advancementSignals;
    }

    public boolean canCraft(Player player, PlayerSession session, RuneRecipeSpec recipe) {
        return checkRequirements(player, session, recipe) == null;
    }

    public ForgeOutcome craft(Player player, WeaveRegistrySnapshot snap, PlayerSession session, RuneRecipeSpec recipe) {
        ForgeOutcome fail = checkRequirements(player, session, recipe);
        if (fail != null) return fail;

        ItemStack output = runeItems.createRecipeOutput(snap, recipe, recipe.resultAmount());
        if (output == null) {
            return ForgeOutcome.fail("forge.invalid-result", Map.of("result", recipe.resultId().asString()));
        }

        // Atomic deduction: ingredients -> dust -> exp levels
        if (!deductIngredients(player.getInventory(), recipe.ingredients())) {
            return ForgeOutcome.fail("forge.missing-materials", Map.of());
        }
        if (recipe.dustCost() > 0) {
            session.state().addLoomDust(-recipe.dustCost());
            players.markDirtyAndRefresh(player.getUniqueId(), ProfileState.DIRTY_PLAYER);
        }
        if (recipe.expLevelCost() > 0) {
            player.setLevel(Math.max(0, player.getLevel() - recipe.expLevelCost()));
        }

        Map<Integer, ItemStack> overflow = player.getInventory().addItem(output);
        if (!overflow.isEmpty()) {
            for (ItemStack drop : overflow.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), drop);
            }
        }
        player.playSound(player.getLocation(), Sound.BLOCK_ENCHANTMENT_TABLE_USE, 0.9f, 1.25f);
        player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 1.4f);
        if (advancementSignals != null) advancementSignals.forge(player, snap, recipe.resultId());
        return ForgeOutcome.ok("forge.crafted");
    }

    private @Nullable ForgeOutcome checkRequirements(Player player, PlayerSession session, RuneRecipeSpec recipe) {
        if (recipe.requiredAspect() != null && recipe.requiredAspectLevel() > 0) {
            DisciplineProgress dp = session.state().disciplines().get(recipe.requiredAspect());
            int lv = dp != null ? dp.level() : 1;
            if (lv < recipe.requiredAspectLevel()) {
                return ForgeOutcome.fail("forge.missing-aspect-level", Map.of(
                        "aspect", recipe.requiredAspect().key(),
                        "level", String.valueOf(recipe.requiredAspectLevel())));
            }
        }
        if (session.state().loomDust() < recipe.dustCost()) {
            return ForgeOutcome.fail("forge.missing-dust", Map.of(
                    "need", String.valueOf(recipe.dustCost()),
                    "have", String.valueOf(session.state().loomDust())));
        }
        if (player.getLevel() < recipe.expLevelCost()) {
            return ForgeOutcome.fail("forge.missing-exp", Map.of(
                    "need", String.valueOf(recipe.expLevelCost()),
                    "have", String.valueOf(player.getLevel())));
        }
        for (var e : recipe.ingredients().entrySet()) {
            int have = countMatching(player.getInventory(), e.getKey());
            if (have < e.getValue()) {
                return ForgeOutcome.fail("forge.missing-materials", Map.of(
                        "item", e.getKey(),
                        "need", String.valueOf(e.getValue()),
                        "have", String.valueOf(have)));
            }
        }
        return null;
    }

    public static int countMatching(PlayerInventory inv, String spec) {
        int total = 0;
        for (ItemStack s : inv.getStorageContents()) {
            if (matchesSpec(s, spec)) total += s.getAmount();
        }
        return total;
    }

    private static boolean deductIngredients(PlayerInventory inv, Map<String, Integer> reqs) {
        if (reqs.isEmpty()) return true;
        // Verify full availability before mutating any slot
        for (var e : reqs.entrySet()) {
            if (countMatching(inv, e.getKey()) < e.getValue()) return false;
        }
        ItemStack[] contents = inv.getStorageContents();
        Map<String, Integer> remaining = new LinkedHashMap<>(reqs);
        for (int i = 0; i < contents.length; i++) {
            ItemStack s = contents[i];
            if (s == null || s.getType().isAir()) continue;
            for (var e : remaining.entrySet()) {
                int need = e.getValue();
                if (need <= 0) continue;
                if (!matchesSpec(s, e.getKey())) continue;
                int take = Math.min(need, s.getAmount());
                int left = s.getAmount() - take;
                e.setValue(need - take);
                if (left <= 0) contents[i] = null;
                else s.setAmount(left);
                break;
            }
        }
        inv.setStorageContents(contents);
        return true;
    }

    public static boolean matchesSpec(@Nullable ItemStack stack, String spec) {
        if (stack == null || stack.getType().isAir() || spec == null || spec.isBlank()) return false;
        String trimmed = spec.trim();
        if (CustomItemRegistry.hasPrefix(trimmed)) {
            String expected = CustomItemRegistry.normalizeId(trimmed);
            String actual = CustomItemRegistry.identify(stack);
            return actual != null && actual.equalsIgnoreCase(expected);
        }
        Material mat = Material.matchMaterial(trimmed.toUpperCase(Locale.ROOT));
        if (mat == null || stack.getType() != mat) return false;
        // Do not accidentally consume custom CraftEngine items when recipe asks for a plain vanilla material
        return CustomItemRegistry.identify(stack) == null;
    }
}

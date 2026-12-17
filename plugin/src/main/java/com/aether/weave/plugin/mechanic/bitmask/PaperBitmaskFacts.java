package com.aether.weave.plugin.mechanic.bitmask;

import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldBitmaskFact.EvaluatorCompiler;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.keys.tags.EnchantmentTagKeys;
import org.bukkit.World;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.function.Predicate;

/**
 * Registers Paper-native zero-switch {@link FoldBitmaskFact} evaluators into {@link FoldRegistry}
 * at {@link FoldRegistry#PRIORITY_PAPER} for {@code PlayerBitmaskUpdater} and {@code FoldConditionEvaluator}.
 */
public final class PaperBitmaskFacts {

    private static final String OWNER = "aetherweave:paper";

    private PaperBitmaskFacts() {}

    public static void registerAll(FoldRegistry reg) {
        override(reg, "holding", (arg, ctx) -> {
            Predicate<ItemStack> pred = itemPred(arg, ctx);
            return (p, mainOv, _) -> {
                ItemStack hand = mainHand((Player) p, mainOv);
                return hand != null && !hand.getType().isAir() && (pred == null || pred.test(hand));
            };
        });
        override(reg, "offhand", (arg, ctx) -> {
            Predicate<ItemStack> pred = itemPred(arg, ctx);
            return (p, _, offOv) -> {
                ItemStack off = offHand((Player) p, offOv);
                return off != null && !off.getType().isAir() && (pred == null || pred.test(off));
            };
        });
        override(reg, "empty_hand", (_, _) -> (p, mainOv, _) -> {
            ItemStack hand = mainHand((Player) p, mainOv);
            return hand == null || hand.getType().isAir();
        });
        override(reg, "dual_wielding", (_, _) -> (p, mainOv, offOv) -> {
            ItemStack main = mainHand((Player) p, mainOv);
            ItemStack off = offHand((Player) p, offOv);
            return main != null && !main.getType().isAir() && off != null && !off.getType().isAir();
        });
        override(reg, "holding_cursed", (_, _) -> (p, mainOv, _) -> hasCurseEnchant(mainHand((Player) p, mainOv)));
        override(reg, "wearing", (arg, ctx) -> {
            Predicate<ItemStack> pred = itemPred(arg, ctx);
            return (p, _, _) -> {
                ItemStack[] armor = ((Player) p).getInventory().getArmorContents();
                if (armor == null) return false;
                for (ItemStack piece : armor) {
                    if (piece != null && !piece.getType().isAir() && (pred == null || pred.test(piece))) return true;
                }
                return false;
            };
        });

        override(reg, "in_world", (arg, _) -> {
            String target = arg == null ? "" : arg.trim();
            return (p, _, _) -> ((Player) p).getWorld().getName().equalsIgnoreCase(target);
        });
        override(reg, "dimension", (arg, _) -> {
            String clean = arg == null ? "" : arg.trim().toLowerCase(Locale.ROOT);
            World.Environment expected = switch (clean) {
                case "nether", "the_nether" -> World.Environment.NETHER;
                case "end", "the_end" -> World.Environment.THE_END;
                default -> World.Environment.NORMAL;
            };
            return (p, _, _) -> ((Player) p).getWorld().getEnvironment() == expected;
        });

        override(reg, "in_rain", (_, _) -> (p, _, _) -> ((Player) p).getWorld().hasStorm());
        override(reg, "in_storm", (_, _) -> (p, _, _) -> ((Player) p).getWorld().isThundering());
        override(reg, "day", (_, _) -> (p, _, _) -> {
            long t = ((Player) p).getWorld().getTime() % 24000L;
            return t < 12300L || t > 23850L;
        });
        override(reg, "night", (_, _) -> (p, _, _) -> {
            long t = ((Player) p).getWorld().getTime() % 24000L;
            return t >= 12300L && t <= 23850L;
        });
        override(reg, "under_sky", (_, _) -> (p, _, _) -> ((Player) p).getLocation().getBlock().getLightFromSky() >= 15);

        override(reg, "sneaking", (_, _) -> (p, _, _) -> ((Player) p).isSneaking());
        override(reg, "sprinting", (_, _) -> (p, _, _) -> ((Player) p).isSprinting());
        override(reg, "flying", (_, _) -> (p, _, _) -> ((Player) p).isFlying());
        override(reg, "gliding", (_, _) -> (p, _, _) -> ((Player) p).isGliding());
        override(reg, "swimming", (_, _) -> (p, _, _) -> ((Player) p).isSwimming());
        override(reg, "blocking", (_, _) -> (p, _, _) -> ((Player) p).isBlocking());
        override(reg, "in_water", (_, _) -> (p, _, _) -> ((Player) p).isInWater());
        override(reg, "on_ground", (_, _) -> (p, _, _) -> ((Entity) p).isOnGround());
        override(reg, "in_air", (_, _) -> (p, _, _) -> !((Entity) p).isOnGround());
        override(reg, "on_fire", (_, _) -> (p, _, _) -> ((Player) p).getFireTicks() > 0);
    }

    private static void override(FoldRegistry reg, String id, EvaluatorCompiler compiler) {
        FoldBitmaskFact base = reg.bitmaskFact(id);
        if (base == null) return;
        reg.registerBitmaskFact(base.withCompiler(compiler), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static @Nullable Predicate<ItemStack> itemPred(String arg, FoldCompileContext ctx) {
        if (arg == null || arg.isBlank()) return null;
        return ctx instanceof PaperFoldCompileSupport sup ? sup.itemMatcher(arg) : null;
    }

    private static @Nullable ItemStack mainHand(Player p, @Nullable Object override) {
        return override instanceof ItemStack stack ? stack : p.getInventory().getItemInMainHand();
    }

    private static @Nullable ItemStack offHand(Player p, @Nullable Object override) {
        return override instanceof ItemStack stack ? stack : p.getInventory().getItemInOffHand();
    }

    private static boolean hasCurseEnchant(@Nullable ItemStack stack) {
        if (stack == null || stack.getType().isAir() || stack.getEnchantments().isEmpty()) return false;
        var curseTag = RegistryAccess.registryAccess()
                .getRegistry(RegistryKey.ENCHANTMENT)
                .getTag(EnchantmentTagKeys.CURSE);
        for (Enchantment ench : stack.getEnchantments().keySet()) {
            if (curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) return true;
        }
        return false;
    }
}

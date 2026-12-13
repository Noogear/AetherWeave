package com.aether.weave.plugin.runtime.triggers;

import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.plugin.runtime.EventSubscriptionHub;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.keys.tags.EnchantmentTagKeys;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.LingeringPotionSplashEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.GrindstoneInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Utility, brewing, enchanting, anvil, grindstone, and survival trigger channels
 * extracted from {@link BuiltinTriggerChannels}.
 */
final class WorldMiscTriggerChannels {

    private final Plugin plugin;

    WorldMiscTriggerChannels(Plugin plugin) {
        this.plugin = plugin;
    }

    void stageMisc(EventSubscriptionHub hub, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        boolean aFish = active.contains("fish");
        boolean aFishReel = active.contains("fish_reel_entity");
        if (aFish || aFishReel) {
            int sFish = trig.slotOf("fish");
            int sFishReel = trig.slotOf("fish_reel_entity");
            hub.subscribe(PlayerFishEvent.class, EventPriority.HIGH, true, event -> {
                PlayerFishEvent.State st = event.getState();
                if (st == PlayerFishEvent.State.CAUGHT_FISH && aFish && hub.hasDemand(sFish)) {
                    dispatchSimple(event.getPlayer(), "fish", sFish, event, sink);
                } else if (st == PlayerFishEvent.State.CAUGHT_ENTITY && aFishReel && hub.hasDemand(sFishReel)) {
                    Player p = event.getPlayer();
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "fish_reel_entity", null);
                    try {
                        if (event.getCaught() instanceof LivingEntity le) ctx.primaryEntity = le;
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, sFishReel, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                }
            });
        }
        if (active.contains("drink_potion")) {
            int slot = trig.slotOf("drink_potion");
            hub.subscribe(PlayerItemConsumeEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || event.getItem().getType() != Material.POTION) return;
                if (!isRealEffectPotion(event.getItem())) return;
                Player p = event.getPlayer();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "drink_potion", null);
                double mult;
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    mult = ctx.potionDurationMult;
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
                if (Math.abs(mult - 1.0) > 0.01 && mult > 0.0) {
                    Map<PotionEffectType, Integer> before = new HashMap<>();
                    for (PotionEffect pe : p.getActivePotionEffects()) before.put(pe.getType(), pe.getDuration());
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        for (PotionEffect pe : List.copyOf(p.getActivePotionEffects())) {
                            if (pe.getDuration() <= 0 || pe.isInfinite()) continue;
                            if (pe.getDuration() > before.getOrDefault(pe.getType(), 0)) {
                                p.addPotionEffect(pe.withDuration(Math.max(1, (int) Math.round(pe.getDuration() * mult))));
                            }
                        }
                    }, null, 1L);
                }
            });
        }
        if (active.contains("potion_splash")) {
            int slot = trig.slotOf("potion_splash");
            hub.subscribe(PotionSplashEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getEntity().getLocation();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "potion_splash", loc);
                    try {
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(p, "potion_splash", loc);
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
        if (active.contains("lingering_splash")) {
            int slot = trig.slotOf("lingering_splash");
            hub.subscribe(LingeringPotionSplashEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getAreaEffectCloud().getLocation();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "lingering_splash", loc);
                    try {
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(p, "lingering_splash", loc);
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
        if (active.contains("enchant")) {
            int slot = trig.slotOf("enchant");
            hub.subscribe(EnchantItemEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                Player p = event.getEnchanter();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "enchant", null);
                try {
                    ctx.countDelta = event.getExpLevelCost();
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    if (ctx.lapisRefundChance > 0.0 && ThreadLocalRandom.current().nextDouble() < ctx.lapisRefundChance) {
                        var left = p.getInventory().addItem(new ItemStack(Material.LAPIS_LAZULI, event.whichButton() + 1));
                        if (!left.isEmpty()) {
                            Location dropLoc = p.getLocation();
                            left.values().forEach(rem -> p.getWorld().dropItemNaturally(dropLoc, rem));
                        }
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("enchant_prepare")) {
            int slot = trig.slotOf("enchant_prepare");
            hub.subscribe(PrepareItemEnchantEvent.class, EventPriority.MONITOR, true, event -> {
                if (!hub.hasDemand(slot)) return;
                dispatchSimple(event.getEnchanter(), "enchant_prepare", slot, event, sink);
            });
        }
        if (active.contains("anvil")) {
            int slot = trig.slotOf("anvil");
            hub.subscribe(PrepareAnvilEvent.class, EventPriority.HIGH, false, event -> {
                if (!hub.hasDemand(slot) || !(event.getView().getPlayer() instanceof Player p)) return;
                var view = event.getView();
                int original = view.getRepairCost();
                int originalMax = view.getMaximumRepairCost();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "anvil", null);
                try {
                    ctx.anvilCostMod = original;
                    ctx.anvilMaxCost = originalMax;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    int nextMax = Math.max(1, (int) Math.round(ctx.anvilMaxCost));
                    if (nextMax != originalMax) view.setMaximumRepairCost(nextMax);
                    int next = Math.max(0, (int) Math.round(ctx.anvilCostMod));
                    if (next != original) view.setRepairCost(next);
                    if (ctx.anvilMaterialRepair > 0.0) {
                        applyAnvilMaterialRepair(event, ctx.anvilMaterialRepair);
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("anvil_take")) {
            int slot = trig.slotOf("anvil_take");
            hub.subscribe(InventoryClickEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                if (event.getRawSlot() != 2 || !(event.getView().getTopInventory() instanceof AnvilInventory inv)) return;
                if (!(event.getWhoClicked() instanceof Player p)) return;
                ItemStack result = inv.getItem(2);
                if (result == null || result.getType().isAir()) return;
                if (!canTakeGrindstoneResult(event, p, result)) return;
                if (event.getView() instanceof AnvilView av && p.getGameMode() != GameMode.CREATIVE && p.getLevel() < av.getRepairCost()) return;
                dispatchSimple(p, "anvil_take", slot, event, sink);
            });
        }
        if (active.contains("grindstone")) {
            int slot = trig.slotOf("grindstone");
            hub.subscribe(PrepareGrindstoneEvent.class, EventPriority.HIGH, false, event -> {
                if (!hub.hasDemand(slot) || !(event.getView().getPlayer() instanceof Player p)) return;
                dispatchSimple(p, "grindstone", slot, event, sink);
            });
        }
        if (active.contains("grindstone_take")) {
            int slot = trig.slotOf("grindstone_take");
            hub.subscribe(InventoryClickEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                if (event.getRawSlot() != 2 || !(event.getView().getTopInventory() instanceof GrindstoneInventory inv)) return;
                if (!(event.getWhoClicked() instanceof Player p)) return;
                ItemStack result = inv.getItem(2);
                if (result == null || result.getType().isAir()) return;
                if (!canTakeGrindstoneResult(event, p, result)) return;
                int baseExp = computeGrindstoneBaseExp(inv.getItem(0), inv.getItem(1));
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "grindstone_take", null);
                try {
                    ctx.expAmount = baseExp;
                    ctx.expMod = baseExp;
                    ctx.countDelta = baseExp;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    if (baseExp > 0) {
                        int next = Math.max(0, (int) Math.round(ctx.expMod));
                        int extra = next - baseExp;
                        if (extra == 0 && ctx.expMod > baseExp + 1e-6) extra = 1;
                        if (extra > 0) p.giveExp(extra);
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("exp_change")) {
            int slot = trig.slotOf("exp_change");
            hub.subscribe(PlayerExpChangeEvent.class, EventPriority.HIGH, false, event -> {
                int original = event.getAmount();
                if (original <= 0 || !hub.hasDemand(slot)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "exp_change", null);
                try {
                    ctx.expAmount = original;
                    ctx.expMod = original;
                    ctx.countDelta = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                    int next = Math.max(0, (int) Math.round(ctx.expMod));
                    if (next != original) event.setAmount(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("item_damage")) {
            int slot = trig.slotOf("item_damage");
            hub.subscribe(PlayerItemDamageEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                int original = event.getDamage();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "item_damage", null);
                try {
                    ctx.itemDamageMod = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    int next = Math.max(0, (int) Math.round(ctx.itemDamageMod));
                    if (next != original) event.setDamage(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("food_change")) {
            int slot = trig.slotOf("food_change");
            hub.subscribe(FoodLevelChangeEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity() instanceof Player p)) return;
                int original = event.getFoodLevel();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "food_change", null);
                try {
                    ctx.foodMod = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    int next = Math.max(0, Math.min(20, (int) Math.round(ctx.foodMod)));
                    if (next != original) event.setFoodLevel(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
    }

    static void dispatchSimple(Player player, String key, int slot, org.bukkit.event.Event raw, TriggerSink sink) {
        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(player, key, null);
        try {
            ctx.rawEvent = raw;
            sink.dispatchSlot(player, slot, ctx);
        } finally {
            EventSubscriptionHub.releasePayload(ctx);
        }
    }

    private static boolean isRealEffectPotion(ItemStack item) {
        if (!(item.getItemMeta() instanceof PotionMeta pm)) return false;
        if (pm.hasCustomEffects()) return true;
        PotionType base = pm.getBasePotionType();
        if (base == null) return false;
        return base != PotionType.WATER && base != PotionType.AWKWARD && base != PotionType.MUNDANE && base != PotionType.THICK;
    }

    private static void applyAnvilMaterialRepair(PrepareAnvilEvent event, double extraFraction) {
        ItemStack first = event.getInventory().getItem(0);
        ItemStack second = event.getInventory().getItem(1);
        ItemStack result = event.getResult();
        if (first == null || second == null || result == null) return;
        if (first.getType().isAir() || second.getType().isAir() || result.getType().isAir()) return;
        if (first.getType() != result.getType()) return;
        if (second.getType() == first.getType() || second.getType() == Material.ENCHANTED_BOOK) return;
        if (!(first.getItemMeta() instanceof Damageable firstDmg) || !(result.getItemMeta() instanceof Damageable resDmg)) return;
        int vanillaRepaired = firstDmg.getDamage() - resDmg.getDamage();
        if (vanillaRepaired <= 0 || resDmg.getDamage() <= 0) return;
        int extra = Math.max(1, (int) Math.round(vanillaRepaired * extraFraction));
        ItemStack clone = result.clone();
        if (clone.getItemMeta() instanceof Damageable dm) {
            dm.setDamage(Math.max(0, resDmg.getDamage() - extra));
            clone.setItemMeta(dm);
            event.setResult(clone);
        }
    }

    private static boolean canTakeGrindstoneResult(InventoryClickEvent event, Player player, ItemStack result) {
        InventoryAction action = event.getAction();
        return switch (action) {
            case PICKUP_ALL, PICKUP_HALF, PICKUP_SOME, PICKUP_ONE -> {
                ItemStack cursor = event.getCursor();
                yield cursor.getType().isAir()
                        || (cursor.isSimilar(result) && cursor.getAmount() + result.getAmount() <= result.getMaxStackSize());
            }
            case MOVE_TO_OTHER_INVENTORY -> hasInventorySpace(player.getInventory(), result);
            case HOTBAR_SWAP -> {
                if (event.getClick() == ClickType.SWAP_OFFHAND) {
                    yield player.getInventory().getItemInOffHand().getType().isAir();
                }
                int btn = event.getHotbarButton();
                if (btn < 0 || btn > 8) yield false;
                ItemStack hb = player.getInventory().getItem(btn);
                yield hb == null || hb.getType().isAir();
            }
            case DROP_ALL_SLOT, DROP_ONE_SLOT -> true;
            default -> false;
        };
    }

    private static boolean hasInventorySpace(PlayerInventory inv, ItemStack item) {
        if (inv.firstEmpty() != -1) return true;
        int need = item.getAmount();
        int maxStack = item.getMaxStackSize();
        for (ItemStack slot : inv.getStorageContents()) {
            if (slot != null && slot.isSimilar(item)) {
                need -= (maxStack - slot.getAmount());
                if (need <= 0) return true;
            }
        }
        return false;
    }

    private static int computeGrindstoneBaseExp(ItemStack top, ItemStack bottom) {
        int totalMinCost = enchantMinCostSum(top) + enchantMinCostSum(bottom);
        if (totalMinCost <= 0) return 0;
        int half = (totalMinCost + 1) / 2;
        return half + (half > 0 ? ThreadLocalRandom.current().nextInt(half) : 0);
    }

    private static int enchantMinCostSum(ItemStack item) {
        if (item == null || item.getType().isAir()) return 0;
        var curseTag = RegistryAccess.registryAccess()
                .getRegistry(RegistryKey.ENCHANTMENT)
                .getTag(EnchantmentTagKeys.CURSE);
        int sum = 0;
        for (var entry : item.getEnchantments().entrySet()) {
            Enchantment ench = entry.getKey();
            if (!curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) {
                sum += Math.max(0, ench.getMinModifiedCost(entry.getValue()));
            }
        }
        if (item.getItemMeta() instanceof EnchantmentStorageMeta esm) {
            for (var entry : esm.getStoredEnchants().entrySet()) {
                Enchantment ench = entry.getKey();
                if (!curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) {
                    sum += Math.max(0, ench.getMinModifiedCost(entry.getValue()));
                }
            }
        }
        return sum;
    }
}

package com.aether.weave.plugin.combat;

import com.aether.item.CustomItemRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.LootEntry;
import com.aether.weave.api.model.DomainDefinitions.LootPoolDefinition;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** Generation-cached CDF loot pool roller for skills and mechanics. */
public final class LootRollerService {

    private record CompiledLootEntry(
            String itemKey, boolean isCustom, @Nullable Material material,
            int minAmount, int maxAmount, double chance
    ) {}

    private record CompiledLootPool(
            int rolls, double bonusChancePerLevel, double totalWeight,
            double[] cdf, CompiledLootEntry[] entries
    ) {}

    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private volatile long lootCacheGeneration = -1L;
    private volatile Map<WeaveKey, CompiledLootPool> compiledLootPools = Map.of();

    public LootRollerService(Supplier<WeaveRegistrySnapshot> snapshotSupplier) {
        this.snapshotSupplier = snapshotSupplier;
    }

    public int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, Location loc, boolean directInventory) {
        WeaveRegistrySnapshot snap = snapshotSupplier != null ? snapshotSupplier.get() : null;
        if (snap == null || loc == null || loc.getWorld() == null) return 0;
        CompiledLootPool pool = compiledLootPoolsFor(snap).get(poolId);
        if (pool == null || pool.entries.length == 0 || pool.totalWeight <= 0.0) return 0;
        int dropped = 0;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int r = 0; r < pool.rolls; r++) {
            double pick = rng.nextDouble() * pool.totalWeight;
            int idx = Arrays.binarySearch(pool.cdf, pick);
            if (idx < 0) idx = -idx - 1;
            if (idx >= pool.entries.length) idx = pool.entries.length - 1;
            CompiledLootEntry chosen = pool.entries[idx];
            double effChance = Math.min(1.0, chosen.chance + pool.bonusChancePerLevel * skillLevel);
            if (rng.nextDouble() > effChance) continue;
            ItemStack stack = chosen.isCustom
                    ? CustomItemRegistry.build(chosen.itemKey)
                    : (chosen.material != null ? new ItemStack(chosen.material) : null);
            if (stack == null || stack.getType().isAir()) continue;
            int amt = chosen.minAmount == chosen.maxAmount
                    ? chosen.minAmount
                    : rng.nextInt(chosen.minAmount, chosen.maxAmount + 1);
            stack.setAmount(amt);
            if (directInventory) {
                var left = actor.getInventory().addItem(stack);
                left.values().forEach(rem -> loc.getWorld().dropItemNaturally(loc, rem));
            } else {
                loc.getWorld().dropItemNaturally(loc, stack);
            }
            dropped++;
        }
        return dropped;
    }

    private Map<WeaveKey, CompiledLootPool> compiledLootPoolsFor(WeaveRegistrySnapshot snap) {
        long gen = snap.generation();
        if (this.lootCacheGeneration == gen) return this.compiledLootPools;
        Map<WeaveKey, LootPoolDefinition> raw = snap.lootPools();
        if (raw.isEmpty()) {
            this.compiledLootPools = Map.of();
            this.lootCacheGeneration = gen;
            return Map.of();
        }
        Map<WeaveKey, CompiledLootPool> built = new HashMap<>(raw.size() * 2);
        for (var e : raw.entrySet()) {
            LootPoolDefinition def = e.getValue();
            List<LootEntry> list = def.entries();
            CompiledLootEntry[] entries = new CompiledLootEntry[list.size()];
            double[] cdf = new double[list.size()];
            double sum = 0.0;
            for (int i = 0; i < list.size(); i++) {
                LootEntry le = list.get(i);
                boolean custom = CustomItemRegistry.hasPrefix(le.item());
                Material mat = custom ? null : Material.matchMaterial(le.item());
                entries[i] = new CompiledLootEntry(le.item(), custom, mat, le.minAmount(), le.maxAmount(), le.chance());
                sum += le.weight();
                cdf[i] = sum;
            }
            built.put(e.getKey(), new CompiledLootPool(def.rolls(), def.bonusChancePerLevel(), sum, cdf, entries));
        }
        this.compiledLootPools = built;
        this.lootCacheGeneration = gen;
        return built;
    }
}

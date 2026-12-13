package com.aether.weave.engine.runtime;

import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.StatOperation;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Aggregates base stat values, passive/toggle skill modifiers, and timed buff/debuff modifiers
 * into a dense {@code double[]} slot array using configurable {@link StackingPolicy} rules.
 */
public final class StatAggregator {

    public enum StackingPolicy { REFRESH, STACK_N, MAX_ONLY, INDEPENDENT }

    public record StatModifier(
            String sourceId,
            int statSlot,
            StatOperation operation,
            double amount,
            int stacks,
            int maxStacks,
            StackingPolicy policy,
            long expiresAtTick
    ) {
        public boolean isExpired(long currentTick) {
            return expiresAtTick > 0L && currentTick >= expiresAtTick;
        }
        public double effectiveAmount() {
            return amount * Math.max(1, stacks);
        }
    }

    private record TimedKey(String sourceId, int statSlot, StatOperation operation) {}

    private final List<StatModifier> passive = new ArrayList<>();
    private final Map<TimedKey, StatModifier> keyedTimed = new HashMap<>();
    private final List<StatModifier> independentTimed = new ArrayList<>();

    public void setPassiveModifiers(List<StatModifier> modifiers) {
        passive.clear();
        passive.addAll(modifiers);
    }

    public void applyTimed(StatModifier mod, long currentTick) {
        if (mod.policy() == StackingPolicy.INDEPENDENT) {
            independentTimed.add(mod);
            return;
        }
        TimedKey key = new TimedKey(mod.sourceId(), mod.statSlot(), mod.operation());
        StatModifier existing = keyedTimed.get(key);
        if (existing == null || existing.isExpired(currentTick)) {
            keyedTimed.put(key, mod);
            return;
        }
        StatModifier merged = switch (mod.policy()) {
            case REFRESH -> new StatModifier(
                    mod.sourceId(), mod.statSlot(), mod.operation(), mod.amount(),
                    mod.stacks(), mod.maxStacks(), mod.policy(), mod.expiresAtTick());
            case STACK_N -> {
                int cap = mod.maxStacks() > 0 ? mod.maxStacks() : Integer.MAX_VALUE;
                int nextStacks = Math.min(cap, existing.stacks() + Math.max(1, mod.stacks()));
                yield new StatModifier(
                        mod.sourceId(), mod.statSlot(), mod.operation(), mod.amount(),
                        nextStacks, mod.maxStacks(), mod.policy(),
                        Math.max(existing.expiresAtTick(), mod.expiresAtTick()));
            }
            case MAX_ONLY -> Math.abs(mod.effectiveAmount()) >= Math.abs(existing.effectiveAmount()) ? mod : existing;
            case INDEPENDENT -> mod;
        };
        keyedTimed.put(key, merged);
    }

    public boolean purgeExpired(long currentTick) {
        boolean changed = false;
        Iterator<Map.Entry<TimedKey, StatModifier>> it = keyedTimed.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().isExpired(currentTick)) {
                it.remove();
                changed = true;
            }
        }
        changed |= independentTimed.removeIf(m -> m.isExpired(currentTick));
        return changed;
    }

    public boolean hasTimedModifiers() {
        return !keyedTimed.isEmpty() || !independentTimed.isEmpty();
    }

    public double[] compute(WeaveRegistrySnapshot snapshot, long currentTick) {
        SlotTables.IndexTable table = snapshot.slots().stats();
        int count = table.size();
        if (count == 0) return new double[0];

        double[] flat = snapshot.slots().newBaseStatsArray();
        double[] addPct = new double[count];
        double[] mul = new double[count];
        Arrays.fill(mul, 1.0);

        accumulate(passive, flat, addPct, mul, currentTick);
        accumulate(keyedTimed.values(), flat, addPct, mul, currentTick);
        accumulate(independentTimed, flat, addPct, mul, currentTick);

        for (int i = 0; i < count; i++) {
            double v = flat[i] * (1.0 + addPct[i]) * mul[i];
            StatDefinition def = snapshot.stats().get(table.keyAt(i));
            if (def != null) {
                v = Math.max(def.minValue(), Math.min(def.maxValue(), v));
            }
            flat[i] = v;
        }
        return flat;
    }

    private static void accumulate(
            Iterable<StatModifier> mods,
            double[] flat,
            double[] addPct,
            double[] mul,
            long currentTick
    ) {
        for (StatModifier m : mods) {
            if (m.statSlot() < 0 || m.statSlot() >= flat.length || m.isExpired(currentTick)) continue;
            double v = m.effectiveAmount();
            switch (m.operation()) {
                case ADD_FLAT -> flat[m.statSlot()] += v;
                case ADD_PERCENT -> addPct[m.statSlot()] += v;
                case MULTIPLY_FINAL -> mul[m.statSlot()] *= (1.0 + v);
            }
        }
    }

    public void clearAll() {
        passive.clear();
        keyedTimed.clear();
        independentTimed.clear();
    }
}

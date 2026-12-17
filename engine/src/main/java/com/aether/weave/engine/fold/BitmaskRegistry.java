package com.aether.weave.engine.fold;

import com.aether.weave.api.fold.PredicateNode.BitmaskFact;
import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global per-snapshot registry mapping every referenced T2 {@link BitmaskFact}
 * (held item/#group, worn armor, world, sneak/water/ground/weather) to a dense bit index in {@code long[] equipWorldBits}.
 *
 * <p>Also tracks mutually exclusive groups resolved from open {@link FoldRegistry#bitmaskFacts()}
 * so Pass 6 VRP proves exclusion automatically.
 */
public final class BitmaskRegistry {

    public static final BitmaskRegistry EMPTY = new BitmaskRegistry(List.of(), List.of(), Map.of(), Map.of());

    private final List<BitmaskFact> facts;
    private final List<@Nullable String> factMutexGroups;
    private final Map<String, Integer> keyToBit;
    private final Map<String, List<Integer>> mutexGroups;

    private BitmaskRegistry(
            List<BitmaskFact> facts,
            List<@Nullable String> factMutexGroups,
            Map<String, Integer> keyToBit,
            Map<String, List<Integer>> mutexGroups
    ) {
        this.facts = facts;
        this.factMutexGroups = factMutexGroups;
        this.keyToBit = keyToBit;
        this.mutexGroups = mutexGroups;
    }

    public static Builder builder() {
        return new Builder(BuiltinFoldRegistry.sharedDefaults());
    }

    public static Builder builder(FoldRegistry registry) {
        return new Builder(registry);
    }

    public int bitCount() { return facts.size(); }

    public int wordCount() { return facts.isEmpty() ? 0 : ((facts.size() + 63) >>> 6); }

    public int bitIndexOf(BitmaskFact fact) { return keyToBit.getOrDefault(fact.canonicalKey(), -1); }

    public List<BitmaskFact> facts() { return facts; }

    public BitmaskFact factAt(int bitIndex) { return facts.get(bitIndex); }

    /** Returns all sibling bit indices in the same mutually exclusive group (excluding {@code bitIndex}), or empty list. */
    public List<Integer> mutuallyExclusiveWith(int bitIndex) {
        if (bitIndex < 0 || bitIndex >= facts.size()) return List.of();
        String group = factMutexGroups.get(bitIndex);
        if (group == null) return List.of();
        List<Integer> peers = mutexGroups.get(group);
        if (peers == null || peers.size() <= 1) return List.of();
        List<Integer> out = new ArrayList<>(peers.size() - 1);
        for (int p : peers) {
            if (p != bitIndex) out.add(p);
        }
        return out;
    }

    public static int wordOf(int bitIndex) { return bitIndex >>> 6; }

    public static long maskOf(int bitIndex) { return 1L << (bitIndex & 63); }

    public static final class Builder {
        private final FoldRegistry registry;
        private final List<BitmaskFact> facts = new ArrayList<>();
        private final List<@Nullable String> factMutexGroups = new ArrayList<>();
        private final Map<String, Integer> keyToBit = new LinkedHashMap<>();
        private final Map<String, List<Integer>> mutexGroups = new LinkedHashMap<>();

        private Builder(FoldRegistry registry) {
            this.registry = registry;
        }

        public int register(BitmaskFact fact) {
            String key = fact.canonicalKey();
            Integer existing = keyToBit.get(key);
            if (existing != null) return existing;
            int idx = facts.size();
            facts.add(fact);
            FoldBitmaskFact def = registry.bitmaskFact(fact.kind());
            @Nullable String group = def != null ? def.mutexGroup() : null;
            factMutexGroups.add(group);
            keyToBit.put(key, idx);
            if (group != null) {
                mutexGroups.computeIfAbsent(group, _ -> new ArrayList<>()).add(idx);
            }
            return idx;
        }

        public BitmaskRegistry build() {
            Map<String, List<Integer>> frozenGroups = new LinkedHashMap<>(mutexGroups.size());
            for (var e : mutexGroups.entrySet()) {
                frozenGroups.put(e.getKey(), List.copyOf(e.getValue()));
            }
            return new BitmaskRegistry(
                    List.copyOf(facts),
                    Collections.unmodifiableList(new ArrayList<>(factMutexGroups)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(keyToBit)),
                    Collections.unmodifiableMap(frozenGroups)
            );
        }
    }
}

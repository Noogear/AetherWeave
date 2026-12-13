package com.aether.weave.engine.compile;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.PreferenceSpec;
import com.aether.weave.api.tag.WeaveTag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Dense {@code int} slot indexers and pre-expanded {@code long[]} hierarchical tag bitmasks
 * compiled once per reload (ADR-06), eliminating hot-path string hashing.
 */
public final class SlotTables {

    private final IndexTable statSlots;
    private final double[] statBaseValues;
    private final IndexTable resourceSlots;
    private final IndexTable triggerSlots;
    private final TagIndex tagIndex;
    private final Map<WeaveKey, IndexTable> preferenceSlots;

    private SlotTables(
            IndexTable statSlots,
            double[] statBaseValues,
            IndexTable resourceSlots,
            IndexTable triggerSlots,
            TagIndex tagIndex,
            Map<WeaveKey, IndexTable> preferenceSlots
    ) {
        this.statSlots = statSlots;
        this.statBaseValues = statBaseValues;
        this.resourceSlots = resourceSlots;
        this.triggerSlots = triggerSlots;
        this.tagIndex = tagIndex;
        this.preferenceSlots = preferenceSlots;
    }

    public static SlotTables build(
            Collection<StatDefinition> stats,
            Collection<ResourceDefinition> resources,
            Collection<String> triggers,
            Collection<WeaveTag> knownTags,
            Collection<SkillDefinition> skills
    ) {
        List<String> statIds = new ArrayList<>(stats.size());
        double[] bases = new double[stats.size()];
        int idx = 0;
        for (StatDefinition s : stats) {
            statIds.add(s.id());
            bases[idx++] = s.baseValue();
        }
        List<String> resIds = new ArrayList<>(resources.size());
        for (ResourceDefinition r : resources) {
            resIds.add(r.id());
        }
        IndexTable trigTable = IndexTable.of(triggers);

        List<WeaveTag> allTags = new ArrayList<>(knownTags);
        Map<WeaveKey, IndexTable> prefMap = new LinkedHashMap<>();
        for (SkillDefinition skill : skills) {
            allTags.addAll(skill.tags());
            List<String> pKeys = new ArrayList<>(skill.preferences().size() + 1);
            pKeys.add("enabled");
            for (PreferenceSpec ps : skill.preferences()) {
                String k = ps.key().toLowerCase(Locale.ROOT).replace('-', '_');
                if (!pKeys.contains(k)) pKeys.add(k);
            }
            prefMap.put(skill.id(), IndexTable.of(pKeys));
        }
        return new SlotTables(
                IndexTable.of(statIds),
                bases,
                IndexTable.of(resIds),
                trigTable,
                TagIndex.build(allTags),
                Collections.unmodifiableMap(prefMap)
        );
    }

    public IndexTable stats() { return statSlots; }
    public double[] newBaseStatsArray() { return statBaseValues.clone(); }
    public IndexTable resources() { return resourceSlots; }
    public IndexTable triggers() { return triggerSlots; }
    public TagIndex tags() { return tagIndex; }
    public IndexTable preferencesFor(WeaveKey skillId) {
        return preferenceSlots.getOrDefault(skillId, IndexTable.EMPTY);
    }

    /** Immutable bidirectional string-to-dense-slot table. */
    public static final class IndexTable {
        public static final IndexTable EMPTY = new IndexTable(Map.of(), new String[0]);

        private final Map<String, Integer> toSlot;
        private final String[] bySlot;

        private IndexTable(Map<String, Integer> toSlot, String[] bySlot) {
            this.toSlot = toSlot;
            this.bySlot = bySlot;
        }

        public static IndexTable of(Collection<String> keys) {
            Map<String, Integer> map = new LinkedHashMap<>();
            List<String> list = new ArrayList<>();
            for (String raw : keys) {
                if (raw == null || raw.isBlank()) continue;
                String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
                if (!map.containsKey(norm)) {
                    map.put(norm, list.size());
                    list.add(norm);
                }
            }
            return new IndexTable(Collections.unmodifiableMap(map), list.toArray(String[]::new));
        }

        public int slotOf(String key) {
            if (key == null) return -1;
            Integer direct = toSlot.get(key);
            if (direct != null) return direct;
            Integer v = toSlot.get(key.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
            return v != null ? v : -1;
        }

        public String keyAt(int slot) {
            return bySlot[slot];
        }

        public int size() {
            return bySlot.length;
        }
    }

    /**
     * Hierarchical tag slot index where every tag pre-computes the bitmask containing itself
     * AND all ancestor prefixes (e.g. {@code state.marked.frostbite} sets bits for
     * {@code state}, {@code state.marked}, and {@code state.marked.frostbite}).
     */
    public static final class TagIndex {
        private final Map<String, Integer> toSlot;
        private final String[] bySlot;
        private final long[][] expandedMasks;
        private final int wordCount;

        private TagIndex(Map<String, Integer> toSlot, String[] bySlot, long[][] expandedMasks, int wordCount) {
            this.toSlot = toSlot;
            this.bySlot = bySlot;
            this.expandedMasks = expandedMasks;
            this.wordCount = wordCount;
        }

        public static TagIndex build(Collection<WeaveTag> tags) {
            Map<String, Integer> map = new LinkedHashMap<>();
            List<String> ordered = new ArrayList<>();
            for (WeaveTag tag : tags) {
                for (String seg : tag.hierarchy()) {
                    if (!map.containsKey(seg)) {
                        map.put(seg, ordered.size());
                        ordered.add(seg);
                    }
                }
            }
            int words = Math.max(1, (ordered.size() + 63) >>> 6);
            long[][] masks = new long[ordered.size()][words];
            for (int i = 0; i < ordered.size(); i++) {
                WeaveTag t = WeaveTag.of(ordered.get(i));
                for (String ancestor : t.hierarchy()) {
                    int bit = map.get(ancestor);
                    masks[i][bit >>> 6] |= (1L << (bit & 63));
                }
            }
            return new TagIndex(Collections.unmodifiableMap(map), ordered.toArray(String[]::new), masks, words);
        }

        public int wordCount() { return wordCount; }
        public int size() { return bySlot.length; }

        public int slotOf(String rawTag) {
            if (rawTag == null || rawTag.isBlank()) return -1;
            Integer direct = toSlot.get(rawTag);
            if (direct != null) return direct;
            Integer v = toSlot.get(rawTag.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
            return v != null ? v : -1;
        }

        public int slotOf(WeaveTag tag) {
            return slotOf(tag.value());
        }

        public long[] expandedMask(int slot) {
            return expandedMasks[slot];
        }

        public long[] packSet(Collection<WeaveTag> tags) {
            long[] bits = new long[wordCount];
            for (WeaveTag t : tags) {
                int slot = slotOf(t);
                if (slot >= 0) {
                    long[] m = expandedMasks[slot];
                    for (int w = 0; w < wordCount; w++) {
                        bits[w] |= m[w];
                    }
                }
            }
            return bits;
        }

        public static boolean hasSlot(long[] bits, int querySlot) {
            if (querySlot < 0) return false;
            int w = querySlot >>> 6;
            return w < bits.length && (bits[w] & (1L << (querySlot & 63))) != 0L;
        }
    }
}

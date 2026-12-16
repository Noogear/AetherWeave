package com.aether.weave.engine.compile;

import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.runtime.tag.TagIndex;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.PreferenceSpec;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Dense {@code int} slot indexers and pre-expanded {@code long[]} hierarchical tag bitmasks
 * compiled once per reload (ADR-06), backed by AetherLib's {@link IndexTable} and {@link TagIndex}.
 */
public final class SlotTables {

    private final IndexTable statSlots;
    private final double[] statBaseValues;
    private final double[] statMinValues;
    private final double[] statMaxValues;
    private final IndexTable resourceSlots;
    private final IndexTable triggerSlots;
    private final TagIndex tagIndex;
    private final Map<WeaveKey, IndexTable> preferenceSlots;

    private SlotTables(
            IndexTable statSlots,
            double[] statBaseValues,
            double[] statMinValues,
            double[] statMaxValues,
            IndexTable resourceSlots,
            IndexTable triggerSlots,
            TagIndex tagIndex,
            Map<WeaveKey, IndexTable> preferenceSlots
    ) {
        this.statSlots = statSlots;
        this.statBaseValues = statBaseValues;
        this.statMinValues = statMinValues;
        this.statMaxValues = statMaxValues;
        this.resourceSlots = resourceSlots;
        this.triggerSlots = triggerSlots;
        this.tagIndex = tagIndex;
        this.preferenceSlots = preferenceSlots;
    }

    public static SlotTables build(
            Collection<StatDefinition> stats,
            Collection<ResourceDefinition> resources,
            Collection<String> triggers,
            Collection<HierarchicalTag> knownTags,
            Collection<SkillDefinition> skills
    ) {
        List<String> statIds = new ArrayList<>(stats.size());
        Map<String, StatDefinition> statsByNorm = new LinkedHashMap<>(Math.max(4, stats.size() * 2));
        for (StatDefinition s : stats) {
            if (s.id() == null || s.id().isBlank()) continue;
            String norm = s.id().trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (!statsByNorm.containsKey(norm)) {
                statsByNorm.put(norm, s);
                statIds.add(norm);
            }
        }
        IndexTable statTable = IndexTable.of(statIds);
        int statCount = statTable.size();
        double[] bases = new double[statCount];
        double[] mins = new double[statCount];
        double[] maxs = new double[statCount];
        for (int i = 0; i < statCount; i++) {
            StatDefinition s = statsByNorm.get(statTable.keyAt(i));
            if (s != null) {
                bases[i] = s.baseValue();
                mins[i] = s.minValue();
                maxs[i] = s.maxValue();
            } else {
                mins[i] = Double.NEGATIVE_INFINITY;
                maxs[i] = Double.POSITIVE_INFINITY;
            }
        }
        List<String> resIds = new ArrayList<>(resources.size());
        for (ResourceDefinition r : resources) {
            resIds.add(r.id());
        }
        IndexTable trigTable = IndexTable.of(triggers);

        List<HierarchicalTag> allTags = new ArrayList<>(knownTags);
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
                statTable,
                bases,
                mins,
                maxs,
                IndexTable.of(resIds),
                trigTable,
                TagIndex.build(allTags),
                Collections.unmodifiableMap(prefMap)
        );
    }

    public IndexTable stats() { return statSlots; }
    public double[] statBaseValues() { return statBaseValues; }
    public double[] newBaseStatsArray() { return statBaseValues.clone(); }
    public double statMin(int slot) { return statMinValues[slot]; }
    public double statMax(int slot) { return statMaxValues[slot]; }
    public double[] statMinValues() { return statMinValues; }
    public double[] statMaxValues() { return statMaxValues; }
    public IndexTable resources() { return resourceSlots; }
    public IndexTable triggers() { return triggerSlots; }
    public TagIndex tags() { return tagIndex; }
    public IndexTable preferencesFor(WeaveKey skillId) {
        return preferenceSlots.getOrDefault(skillId, IndexTable.EMPTY);
    }
}

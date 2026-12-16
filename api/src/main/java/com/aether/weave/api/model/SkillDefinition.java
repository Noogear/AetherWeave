package com.aether.weave.api.model;

import com.aether.weave.api.WeaveKey;
import com.aether.runtime.tag.HierarchicalTag;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable, normalized, validated skill definition compiled from YAML DSL v2.
 */
public record SkillDefinition(
        WeaveKey id,
        WeaveKey disciplineId,
        DisplayMeta display,
        Set<HierarchicalTag> tags,
        int priority,
        Set<String> disableWorlds,
        Map<String, VarSpec> vars,
        WeaveSpecs.ProgressionSpec progression,
        WeaveSpecs.GraphNodeSpec graph,
        WeaveSpecs.UnlockGateSpec unlockGate,
        List<WeaveSpecs.ManagedBlockSpec> managedBlocks,
        List<WeaveSpecs.PreferenceSpec> preferences,
        List<WeaveSpecs.MilestoneSpec> milestones,
        List<BehaviorSpec> behaviors,
        @Nullable String sourcePath
) {
    public SkillDefinition {
        tags = tags != null ? Set.copyOf(tags) : Set.of();
        disableWorlds = disableWorlds != null ? Set.copyOf(disableWorlds) : Set.of();
        vars = vars != null ? Collections.unmodifiableMap(new LinkedHashMap<>(vars)) : Map.of();
        managedBlocks = managedBlocks != null ? List.copyOf(managedBlocks) : List.of();
        preferences = preferences != null ? List.copyOf(preferences) : List.of();
        milestones = milestones != null ? List.copyOf(milestones) : List.of();
        behaviors = behaviors != null ? List.copyOf(behaviors) : List.of();
    }

    public boolean isWorldDisabled(String worldName) {
        return worldName != null && disableWorlds.contains(worldName.toLowerCase(java.util.Locale.ROOT));
    }

    /** Infers the effective advancement frame when {@code advancement.frame == AUTO}. */
    public WeaveSpecs.AdvancementFrame effectiveFrame() {
        WeaveSpecs.AdvancementFrame configured = graph.advancement().frame();
        if (configured != WeaveSpecs.AdvancementFrame.AUTO) {
            return configured;
        }
        if (progression.mode() == ProgressionMode.FIXED || graph.conflictGroup() != null) {
            return WeaveSpecs.AdvancementFrame.CHALLENGE;
        }
        for (BehaviorSpec b : behaviors) {
            if (b.trigger() instanceof TriggerSpec.ActiveInput
                    || b.trigger() instanceof TriggerSpec.Charge
                    || b.trigger() instanceof TriggerSpec.Toggle) {
                return WeaveSpecs.AdvancementFrame.GOAL;
            }
        }
        return WeaveSpecs.AdvancementFrame.TASK;
    }
}

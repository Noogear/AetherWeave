package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Axis 7 behavior strand compiled from an {@code on-<trigger>[#label]:} section.
 */
public record BehaviorSpec(
        String id,
        int minLevel,
        int maxLevel,
        int priority,
        int maxChainDepth,
        @Nullable String sourceTag,
        boolean allowSelfReentry,
        @Nullable WeaveSpecs.ModuleBinding module,
        TriggerSpec trigger,
        List<String> when,
        WeaveSpecs.AntiAbuseSpec antiAbuse,
        @Nullable WeaveSpecs.CountSpec count,
        WeaveSpecs.CooldownSpec cooldown,
        WeaveSpecs.CostSpec cost,
        List<WeaveSpecs.ModifierSpec> modifiers,
        WeaveSpecs.DeliverySpec delivery,
        @Nullable WeaveSpecs.TargeterSpec targeter,
        List<WeaveSpecs.EffectNode> effects,
        List<WeaveSpecs.CueSpec> cues,
        List<WeaveSpecs.EffectNode> onStart,
        List<WeaveSpecs.EffectNode> onTick,
        List<WeaveSpecs.EffectNode> onStop,
        List<WeaveSpecs.EffectNode> onCancel
) {
    public BehaviorSpec {
        minLevel = Math.max(1, minLevel);
        maxLevel = maxLevel <= 0 ? Integer.MAX_VALUE : Math.max(minLevel, maxLevel);
        maxChainDepth = Math.max(0, maxChainDepth);
        when = when != null ? List.copyOf(when) : List.of();
        antiAbuse = antiAbuse != null ? antiAbuse : WeaveSpecs.AntiAbuseSpec.NONE;
        cooldown = cooldown != null ? cooldown : WeaveSpecs.CooldownSpec.NONE;
        cost = cost != null ? cost : WeaveSpecs.CostSpec.NONE;
        modifiers = modifiers != null ? List.copyOf(modifiers) : List.of();
        delivery = delivery != null ? delivery : WeaveSpecs.DeliverySpec.INSTANT;
        effects = effects != null ? List.copyOf(effects) : List.of();
        cues = cues != null ? List.copyOf(cues) : List.of();
        onStart = onStart != null ? List.copyOf(onStart) : List.of();
        onTick = onTick != null ? List.copyOf(onTick) : List.of();
        onStop = onStop != null ? List.copyOf(onStop) : List.of();
        onCancel = onCancel != null ? List.copyOf(onCancel) : List.of();
    }

    public boolean activeAtLevel(int level) {
        return level >= minLevel && level <= maxLevel;
    }
}

package com.aether.weave.api.model;

import com.aether.weave.api.WeaveKey;
import com.aether.runtime.tag.HierarchicalTag;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.event.EventPriority;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Top-level data-driven definitions: disciplines, stats, resources, augments, XP sources, and external event mappings.
 */
public final class DomainDefinitions {
    private DomainDefinitions() {}

    public static BossBar.Color parseBossBarColor(@Nullable String raw, BossBar.Color fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return BossBar.Color.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    public static @Nullable BossBar.Color parseBossBarColorOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return BossBar.Color.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static AttributeModifier.Operation parseAttributeOperation(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return AttributeModifier.Operation.ADD_NUMBER;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
            case "ADD_SCALAR", "ADD_PERCENT" -> AttributeModifier.Operation.ADD_SCALAR;
            case "MULTIPLY_SCALAR_1", "MULTIPLY" -> AttributeModifier.Operation.MULTIPLY_SCALAR_1;
            default -> AttributeModifier.Operation.ADD_NUMBER;
        };
    }

    public static EventPriority parseEventPriority(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return EventPriority.NORMAL;
        try {
            return EventPriority.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return EventPriority.NORMAL;
        }
    }

    public record DisciplineDefinition(
            WeaveKey id,
            String domain,
            DisplayMeta display,
            int order,
            int maxLevel,
            String xpFormula,
            String pointsPerLevelFormula,
            @Nullable BudgetMode budgetMode,
            @Nullable String capacityFormula,
            String advancementBackground,
            boolean advancementEnabled,
            BossBar.Color bossBarColor,
            boolean enabled,
            @Nullable String sourcePath
    ) {
        public DisciplineDefinition {
            domain = (domain == null || domain.isBlank()) ? "general" : domain.trim().toLowerCase(Locale.ROOT);
            maxLevel = Math.max(1, maxLevel);
            xpFormula = (xpFormula == null || xpFormula.isBlank()) ? "100 * (level ^ 1.5)" : xpFormula.trim();
            pointsPerLevelFormula = (pointsPerLevelFormula == null || pointsPerLevelFormula.isBlank()) ? "1" : pointsPerLevelFormula.trim();
            advancementBackground = (advancementBackground == null || advancementBackground.isBlank())
                    ? "minecraft:gui/advancements/backgrounds/stone"
                    : advancementBackground.trim();
            bossBarColor = bossBarColor != null ? bossBarColor : BossBar.Color.BLUE;
        }

        public BudgetMode effectiveBudgetMode(BudgetMode globalDefault) {
            return budgetMode != null ? budgetMode : globalDefault;
        }
    }

    public record StatDefinition(
            String id,
            String displayName,
            String symbol,
            String color,
            double baseValue,
            double minValue,
            double maxValue,
            @Nullable String vanillaAttribute,
            AttributeModifier.Operation attributeOperation,
            Map<String, Double> traitWeights
    ) {
        public StatDefinition {
            id = id.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            displayName = displayName != null ? displayName : id;
            symbol = symbol != null ? symbol : "";
            color = color != null ? color : "<white>";
            attributeOperation = attributeOperation != null ? attributeOperation : AttributeModifier.Operation.ADD_NUMBER;
            traitWeights = traitWeights != null ? Collections.unmodifiableMap(new LinkedHashMap<>(traitWeights)) : Map.of();
        }
    }

    public record ResourceDefinition(
            String id,
            String displayName,
            String color,
            String symbol,
            String maxFormula,
            String regenFormula,
            long regenIntervalTicks,
            boolean startFull,
            boolean persistent
    ) {
        public ResourceDefinition {
            id = id.trim().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
            displayName = displayName != null ? displayName : id;
            color = color != null ? color : "<aqua>";
            symbol = symbol != null ? symbol : "";
            maxFormula = (maxFormula == null || maxFormula.isBlank()) ? "100" : maxFormula.trim();
            regenFormula = (regenFormula == null || regenFormula.isBlank()) ? "2" : regenFormula.trim();
            regenIntervalTicks = Math.max(1L, regenIntervalTicks);
        }
    }

    public record AugmentUnlockRule(
            boolean unlockedByDefault,
            @Nullable WeaveKey disciplineId,
            int disciplineLevel,
            int masterLevel
    ) {
        public static final AugmentUnlockRule MANUAL = new AugmentUnlockRule(false, null, 0, 0);

        public AugmentUnlockRule {
            disciplineLevel = Math.max(0, disciplineLevel);
            masterLevel = Math.max(0, masterLevel);
        }

        public boolean isAutoUnlockable() {
            return unlockedByDefault || (disciplineId != null && disciplineLevel > 0) || masterLevel > 0;
        }
    }

    public record AugmentDefinition(
            WeaveKey id,
            DisplayMeta display,
            Set<HierarchicalTag> compatibleTags,
            Set<HierarchicalTag> incompatibleTags,
            @Nullable String uniqueGroup,
            Map<String, Double> multipliers,
            Map<String, Object> targetRewrite,
            @Nullable String convertDamageType,
            double convertRatio,
            List<WeaveSpecs.EffectNode> appendEffects,
            List<WeaveSpecs.CueSpec> overrideCues,
            List<WeaveSpecs.CueSpec> appendCues,
            @Nullable String sourcePath,
            AugmentUnlockRule unlockRule,
            LoomModels.RuneRarity rarity,
            LoomModels.RuneTopology topology,
            int loadCost,
            double rankScalePerLevel,
            @Nullable String itemId
    ) {
        public AugmentDefinition(
                WeaveKey id,
                DisplayMeta display,
                Set<HierarchicalTag> compatibleTags,
                Set<HierarchicalTag> incompatibleTags,
                @Nullable String uniqueGroup,
                Map<String, Double> multipliers,
                Map<String, Object> targetRewrite,
                @Nullable String convertDamageType,
                double convertRatio,
                List<WeaveSpecs.EffectNode> appendEffects,
                List<WeaveSpecs.CueSpec> overrideCues,
                List<WeaveSpecs.CueSpec> appendCues,
                @Nullable String sourcePath
        ) {
            this(id, display, compatibleTags, incompatibleTags, uniqueGroup, multipliers, targetRewrite,
                    convertDamageType, convertRatio, appendEffects, overrideCues, appendCues, sourcePath,
                    AugmentUnlockRule.MANUAL, LoomModels.RuneRarity.COMMON, LoomModels.RuneTopology.CROSS, 1, 0.15, null);
        }

        public AugmentDefinition(
                WeaveKey id,
                DisplayMeta display,
                Set<HierarchicalTag> compatibleTags,
                Set<HierarchicalTag> incompatibleTags,
                @Nullable String uniqueGroup,
                Map<String, Double> multipliers,
                Map<String, Object> targetRewrite,
                @Nullable String convertDamageType,
                double convertRatio,
                List<WeaveSpecs.EffectNode> appendEffects,
                List<WeaveSpecs.CueSpec> overrideCues,
                List<WeaveSpecs.CueSpec> appendCues,
                @Nullable String sourcePath,
                AugmentUnlockRule unlockRule
        ) {
            this(id, display, compatibleTags, incompatibleTags, uniqueGroup, multipliers, targetRewrite,
                    convertDamageType, convertRatio, appendEffects, overrideCues, appendCues, sourcePath,
                    unlockRule, LoomModels.RuneRarity.COMMON, LoomModels.RuneTopology.CROSS, 1, 0.15, null);
        }

        public AugmentDefinition {
            compatibleTags = compatibleTags != null ? Set.copyOf(compatibleTags) : Set.of();
            incompatibleTags = incompatibleTags != null ? Set.copyOf(incompatibleTags) : Set.of();
            multipliers = multipliers != null ? Collections.unmodifiableMap(new LinkedHashMap<>(multipliers)) : Map.of();
            targetRewrite = targetRewrite != null ? Collections.unmodifiableMap(new LinkedHashMap<>(targetRewrite)) : Map.of();
            convertRatio = Math.max(0.0, Math.min(1.0, convertRatio <= 0.0 ? 1.0 : convertRatio));
            appendEffects = appendEffects != null ? List.copyOf(appendEffects) : List.of();
            overrideCues = overrideCues != null ? List.copyOf(overrideCues) : List.of();
            appendCues = appendCues != null ? List.copyOf(appendCues) : List.of();
            unlockRule = unlockRule != null ? unlockRule : AugmentUnlockRule.MANUAL;
            rarity = rarity != null ? rarity : LoomModels.RuneRarity.COMMON;
            topology = topology != null ? topology : LoomModels.RuneTopology.CROSS;
            loadCost = Math.max(0, loadCost);
            rankScalePerLevel = Math.max(0.0, rankScalePerLevel);
        }
    }

    public record LootEntry(
            String item,
            int minAmount,
            int maxAmount,
            double weight,
            double chance,
            @Nullable String when
    ) {
        public LootEntry {
            minAmount = Math.max(1, minAmount);
            maxAmount = Math.max(minAmount, maxAmount);
            weight = Math.max(0.0, weight);
            chance = Math.max(0.0, Math.min(1.0, chance <= 0.0 ? 1.0 : chance));
        }
    }

    public record LootPoolDefinition(
            WeaveKey id,
            int rolls,
            double bonusChancePerLevel,
            List<LootEntry> entries
    ) {
        public LootPoolDefinition {
            rolls = Math.max(1, rolls);
            entries = entries != null ? List.copyOf(entries) : List.of();
        }
    }

    public record DamageTypeDefinition(
            String id,
            String displayName,
            String color,
            boolean bypassArmor,
            @Nullable String resistanceStat
    ) {
        public DamageTypeDefinition {
            id = id.trim().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
            displayName = displayName != null ? displayName : id;
            color = color != null ? color : "<white>";
        }
    }

    public record XpSourceDefinition(
            WeaveKey id,
            WeaveKey disciplineId,
            String triggerEvent,
            List<String> when,
            @Nullable WeaveSpecs.CountSpec count,
            String xpFormula,
            WeaveSpecs.AntiAbuseSpec antiAbuse,
            @Nullable BossBar.Color bossBarColor
    ) {
        public XpSourceDefinition {
            triggerEvent = triggerEvent.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            when = when != null ? List.copyOf(when) : List.of();
            xpFormula = (xpFormula == null || xpFormula.isBlank()) ? "0" : xpFormula.trim();
            antiAbuse = antiAbuse != null ? antiAbuse : WeaveSpecs.AntiAbuseSpec.NONE;
        }
    }

    public record EventMappingSpec(
            String alias,
            String eventClassName,
            String playerGetter,
            @Nullable String targetGetter,
            @Nullable String blockGetter,
            @Nullable String damageGetter,
            EventPriority priority,
            boolean ignoreCancelled
    ) {
        public EventMappingSpec {
            alias = alias.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            priority = priority != null ? priority : EventPriority.NORMAL;
        }
    }
}

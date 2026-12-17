package com.aether.weave.api.fold;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Carrier attachment metadata defining how a {@link FoldModule} is acquired, equipped, or activated.
 * All carriers share the exact same {@link FoldRule} model and 10-pass AetherFold optimizing compiler.
 */
public sealed interface AttachmentSpec permits
        AttachmentSpec.Skill,
        AttachmentSpec.Rune,
        AttachmentSpec.Conduit,
        AttachmentSpec.Item,
        AttachmentSpec.ItemSet,
        AttachmentSpec.Status,
        AttachmentSpec.Entity,
        AttachmentSpec.Global {

    Kind kind();

    enum Kind { SKILL, RUNE, CONDUIT, ITEM, ITEM_SET, STATUS, ENTITY, GLOBAL }

    /** Learnable progression skill mounted in a Discipline tree and placeable as a Form on the 5x7 Loom Grid. */
    record Skill(
            WeaveKey disciplineId,
            int capacityCost,
            @Nullable String capacityFormula,
            @Nullable String socketsFormula,
            boolean masteryEnabled,
            @Nullable String masteryXpFormula,
            WeaveSpecs.GraphNodeSpec graph,
            WeaveSpecs.UnlockGateSpec unlockGate,
            List<WeaveSpecs.MilestoneSpec> milestones
    ) implements AttachmentSpec {
        public Skill {
            capacityCost = Math.max(0, capacityCost);
            graph = graph != null ? graph : new WeaveSpecs.GraphNodeSpec(List.of(), List.of(), null, 1, null, null, WeaveSpecs.AdvancementMeta.DEFAULT);
            unlockGate = unlockGate != null ? unlockGate : WeaveSpecs.UnlockGateSpec.DEFAULT;
            milestones = milestones != null ? List.copyOf(milestones) : List.of();
        }

        @Override public Kind kind() { return Kind.SKILL; }
    }

    /** Spatial Loom Rune: injects compile-time {@link MutationNode.PatchMutation}s and appended rules into connected Forms in Pass 0. */
    record Rune(
            LoomModels.RuneRarity rarity,
            LoomModels.RuneTopology topology,
            int loadCost,
            double rankScalePerLevel,
            Set<HierarchicalTag> compatibleTags,
            Set<HierarchicalTag> incompatibleTags,
            @Nullable String uniqueGroup,
            @Nullable String itemId,
            DomainDefinitions.AugmentUnlockRule unlockRule
    ) implements AttachmentSpec {
        public Rune {
            rarity = rarity != null ? rarity : LoomModels.RuneRarity.COMMON;
            topology = topology != null ? topology : LoomModels.RuneTopology.CROSS;
            loadCost = Math.max(0, loadCost);
            rankScalePerLevel = Math.max(0.0, rankScalePerLevel);
            compatibleTags = compatibleTags != null ? Set.copyOf(compatibleTags) : Set.of();
            incompatibleTags = incompatibleTags != null ? Set.copyOf(incompatibleTags) : Set.of();
            unlockRule = unlockRule != null ? unlockRule : DomainDefinitions.AugmentUnlockRule.MANUAL;
        }

        @Override public Kind kind() { return Kind.RUNE; }
    }

    /** Directed Loom Conduit Relay: lowered in Pass 0 into a native {@code SIGNAL} emission + listener link between Forms. */
    record Conduit(
            LoomModels.ConduitTrigger trigger,
            LoomModels.RuneRarity rarity,
            int loadCost,
            double powerScale,
            double cooldownSeconds,
            double procChance,
            @Nullable String itemId,
            DomainDefinitions.AugmentUnlockRule unlockRule
    ) implements AttachmentSpec {
        public Conduit {
            trigger = trigger != null ? trigger : LoomModels.ConduitTrigger.ON_HIT;
            rarity = rarity != null ? rarity : LoomModels.RuneRarity.EPIC;
            loadCost = Math.max(0, loadCost);
            powerScale = Math.max(0.1, Math.min(2.0, powerScale <= 0.0 ? 0.65 : powerScale));
            cooldownSeconds = Math.max(0.25, cooldownSeconds <= 0.0 ? 2.5 : cooldownSeconds);
            procChance = Math.max(0.05, Math.min(1.0, procChance <= 0.0 ? 1.0 : procChance));
            unlockRule = unlockRule != null ? unlockRule : DomainDefinitions.AugmentUnlockRule.MANUAL;
        }

        @Override public Kind kind() { return Kind.CONDUIT; }
    }

    /** Item/Weapon-bound rule module (auto-injects {@code holding:<itemMatcher>} or {@code wearing:<itemMatcher>} T2 bitmask guard). */
    record Item(String itemMatcher, Slot slot) implements AttachmentSpec {
        public enum Slot { MAIN_HAND, OFF_HAND, ANY_HAND, ARMOR, INVENTORY }

        public Item {
            itemMatcher = itemMatcher != null ? itemMatcher.trim() : "";
            slot = slot != null ? slot : Slot.MAIN_HAND;
        }

        @Override public Kind kind() { return Kind.ITEM; }
    }

    /** Multi-piece armor/equipment set bonus module (pieces matched via T2 bitmask). */
    record ItemSet(String itemGroupTag, int minPieces) implements AttachmentSpec {
        public ItemSet {
            itemGroupTag = itemGroupTag != null ? itemGroupTag.trim() : "";
            minPieces = Math.max(1, minPieces);
        }

        @Override public Kind kind() { return Kind.ITEM_SET; }
    }

    /** Temporary status/buff rule module active while the entity holds {@code statusTag}. */
    record Status(String statusTag, long defaultDurationTicks) implements AttachmentSpec {
        public Status {
            statusTag = statusTag != null ? statusTag.trim().toLowerCase(java.util.Locale.ROOT) : "";
            defaultDurationTicks = Math.max(1L, defaultDurationTicks);
        }

        @Override public Kind kind() { return Kind.STATUS; }
    }

    /** Entity/Boss mechanic module active for matching entity types/tags. */
    record Entity(String entityMatcher) implements AttachmentSpec {
        public Entity { entityMatcher = entityMatcher != null ? entityMatcher.trim() : ""; }
        @Override public Kind kind() { return Kind.ENTITY; }
    }

    /** Server-wide or world-scoped global mechanics module active for all players. */
    record Global(Set<String> worlds) implements AttachmentSpec {
        public Global { worlds = worlds != null ? Set.copyOf(worlds) : Set.of(); }
        @Override public Kind kind() { return Kind.GLOBAL; }
    }
}

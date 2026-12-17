package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Single declarative rule defining triggers, conditions, gates, mutations, display updates, or rune patches.
 * Users may author arbitrarily fragmented, overlapping, or redundant rules; the 10-pass AetherFold compiler folds them
 * into near-optimal Java 25 Hidden Class bytecode.
 */
public record FoldRule(
        String id,
        FoldTrigger trigger,
        int priority,
        List<PredicateNode> predicates,
        GateSpec gate,
        @Nullable String lockedPreviewLore,
        List<MutationNode> mutations
) {
    public FoldRule {
        id = (id == null || id.isBlank()) ? "rule" : id.trim();
        Objects.requireNonNull(trigger, "trigger");
        predicates = predicates != null ? List.copyOf(predicates) : List.of();
        gate = gate != null ? gate : GateSpec.NONE;
        lockedPreviewLore = (lockedPreviewLore == null || lockedPreviewLore.isBlank()) ? null : lockedPreviewLore;
        mutations = mutations != null ? List.copyOf(mutations) : List.of();
    }
}

package com.aether.weave.api.model;

import java.util.Locale;

/**
 * Dual-mode build-budget control policy (ADR-01), configurable globally and per discipline.
 */
public enum BudgetMode {
    /** Spend skill points granted on discipline/master level-up to learn and upgrade along the tree. */
    SKILL_POINTS,
    /** Unlocked skills must be equipped into active slots constrained by weave capacity formula. */
    CAPACITY,
    /** Skill points control {@code learnedLevel}; capacity controls simultaneously equipped {@code activeLevel}. */
    HYBRID;

    public static BudgetMode parseOrDefault(String raw, BudgetMode fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
            case "SKILL_POINTS", "POINTS" -> SKILL_POINTS;
            case "CAPACITY", "POWER" -> CAPACITY;
            case "HYBRID", "BOTH" -> HYBRID;
            default -> fallback;
        };
    }
}

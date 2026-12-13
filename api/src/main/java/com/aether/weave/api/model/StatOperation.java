package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Aggregation phase for custom AetherWeave stat modifiers:
 * {@code final = (base + sum(ADD_FLAT)) * (1 + sum(ADD_PERCENT)) * product(1 + MULTIPLY_FINAL)}.
 */
public enum StatOperation {
    ADD_FLAT,
    ADD_PERCENT,
    MULTIPLY_FINAL;

    public static StatOperation parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return ADD_FLAT;
        return switch (raw.trim().toLowerCase(Locale.ROOT).replace('-', '_')) {
            case "add_percent", "percent" -> ADD_PERCENT;
            case "multiply", "multiply_final" -> MULTIPLY_FINAL;
            default -> ADD_FLAT;
        };
    }
}

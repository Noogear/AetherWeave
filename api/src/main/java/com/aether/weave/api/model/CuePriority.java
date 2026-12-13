package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Visual/audio cue priority tier used by TPS-adaptive FX budgeting.
 */
public enum CuePriority {
    LOW,
    NORMAL,
    HIGH,
    ESSENTIAL;

    public static CuePriority parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return NORMAL;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "LOW" -> LOW;
            case "HIGH" -> HIGH;
            case "ESSENTIAL" -> ESSENTIAL;
            default -> NORMAL;
        };
    }
}

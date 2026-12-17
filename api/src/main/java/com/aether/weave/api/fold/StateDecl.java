package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Controlled state slot declaration supporting player/entity/block scopes, UI preferences, and tracked blocks.
 * Compiled to dense {@code int} slot indices for zero-lookup array access on the hot path.
 */
public record StateDecl(
        String key,
        Scope scope,
        ValueKind valueKind,
        double defaultValue,
        double min,
        double max,
        long decayTicks,
        boolean persistent,
        @Nullable UiSpec ui,
        @Nullable BlockTrackSpec blockTrack
) {
    public enum Scope {
        PLAYER,
        ENTITY,
        BLOCK,
        FRAME;

        public static Scope parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return PLAYER;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ENTITY", "TARGET" -> ENTITY;
                case "BLOCK" -> BLOCK;
                case "FRAME", "LOCAL", "TEMP" -> FRAME;
                default -> PLAYER;
            };
        }
    }

    public enum ValueKind {
        INT,
        DOUBLE,
        BOOL;

        public static ValueKind parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return INT;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "DOUBLE", "FLOAT", "NUMBER" -> DOUBLE;
                case "BOOL", "BOOLEAN", "TOGGLE" -> BOOL;
                default -> INT;
            };
        }
    }

    public record UiOption(int value, String id, String label, int minLevel) {
        public UiOption {
            id = id != null ? id.trim().toLowerCase(Locale.ROOT) : Integer.toString(value);
            label = label != null ? label : id;
            minLevel = Math.max(1, minLevel);
        }
    }

    public record UiSpec(
            Kind kind,
            String label,
            @Nullable String description,
            List<UiOption> options,
            double step,
            @Nullable String visibleWhen
    ) {
        public enum Kind { TOGGLE, CHOICE, SLIDER }

        public UiSpec {
            kind = kind != null ? kind : Kind.TOGGLE;
            label = label != null ? label : "";
            options = options != null ? List.copyOf(options) : List.of();
            if (step <= 0.0) step = 1.0;
        }
    }

    public record BlockTrackSpec(
            List<String> externalBlocks,
            List<String> vanillaBlocks,
            boolean allowManualMark,
            boolean protectPiston,
            boolean protectExplosion
    ) {
        public BlockTrackSpec {
            externalBlocks = externalBlocks != null ? List.copyOf(externalBlocks) : List.of();
            vanillaBlocks = vanillaBlocks != null ? List.copyOf(vanillaBlocks) : List.of();
        }
    }

    public StateDecl {
        Objects.requireNonNull(key, "key");
        key = key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        scope = scope != null ? scope : Scope.PLAYER;
        valueKind = valueKind != null ? valueKind : ValueKind.INT;
        if (max < min) {
            double tmp = min;
            min = max;
            max = tmp;
        }
        decayTicks = Math.max(0L, decayTicks);
    }
}

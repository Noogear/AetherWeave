package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Named spatial-temporal anchor declaration (e.g., shadow decoy, arcane circle, sword array).
 * Lifecycle triggers ({@code anchor.spawn/tick/expire/clear}) stay dormant (zero tick cost) when no anchor is alive.
 */
public record AnchorDecl(
        String key,
        int maxActive,
        String ttlExpr,
        VisualKind visualKind,
        Map<String, Object> visualParams
) {
    public enum VisualKind {
        NONE,
        VIRTUAL_DECOY,
        PARTICLE_RING,
        HOLOGRAM,
        ITEM_DISPLAY;

        private static final Map<String, VisualKind> BY_NAME = Map.ofEntries(
                Map.entry("VIRTUAL_DECOY", VIRTUAL_DECOY), Map.entry("DECOY", VIRTUAL_DECOY),
                Map.entry("SHADOW", VIRTUAL_DECOY), Map.entry("CLONE", VIRTUAL_DECOY),
                Map.entry("PARTICLE_RING", PARTICLE_RING), Map.entry("RING", PARTICLE_RING),
                Map.entry("CIRCLE", PARTICLE_RING), Map.entry("SIGIL", PARTICLE_RING),
                Map.entry("HOLOGRAM", HOLOGRAM), Map.entry("TEXT", HOLOGRAM),
                Map.entry("ITEM_DISPLAY", ITEM_DISPLAY), Map.entry("DISPLAY", ITEM_DISPLAY)
        );

        public static VisualKind parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return NONE;
            return BY_NAME.getOrDefault(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'), NONE);
        }
    }

    public AnchorDecl {
        Objects.requireNonNull(key, "key");
        key = key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        maxActive = Math.max(1, Math.min(8, maxActive));
        ttlExpr = (ttlExpr == null || ttlExpr.isBlank()) ? "6s" : ttlExpr.trim();
        visualKind = visualKind != null ? visualKind : VisualKind.NONE;
        visualParams = visualParams != null ? Collections.unmodifiableMap(new LinkedHashMap<>(visualParams)) : Map.of();
    }
}

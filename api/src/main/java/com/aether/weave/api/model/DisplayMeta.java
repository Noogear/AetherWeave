package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Display metadata shared across disciplines, skills, augments, and tooltips.
 * Supports both inline MiniMessage strings and {@code lang:<key>} lookups.
 */
public record DisplayMeta(
        String name,
        String brief,
        List<String> detail,
        String icon,
        @Nullable String head,
        @Nullable Integer customModelData,
        boolean glow
) {
    public DisplayMeta {
        name = name != null ? name : "";
        brief = brief != null ? brief : "";
        detail = detail != null ? List.copyOf(detail) : List.of();
        icon = (icon == null || icon.isBlank()) ? "BOOK" : icon.trim();
    }

    public static DisplayMeta minimal(String name) {
        return new DisplayMeta(name, "", List.of(), "BOOK", null, null, false);
    }

    public List<String> effectiveLore(boolean unlocked) {
        if (!unlocked && !brief.isBlank()) {
            return List.of(brief);
        }
        if (!detail.isEmpty()) {
            return detail;
        }
        return brief.isBlank() ? List.of() : List.of(brief);
    }
}

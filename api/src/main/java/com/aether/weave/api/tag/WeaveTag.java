package com.aether.weave.api.tag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Hierarchical dot-separated semantic tag (e.g. {@code state.marked.frostbite}).
 *
 * <p>Matching follows prefix semantics: {@code state.marked.frostbite} matches
 * {@code state.marked} and {@code state}. At runtime, {@code TagSlotRegistry} expands all
 * ancestor segments into {@code long[]} bitmasks for single-instruction matching.
 */
public final class WeaveTag implements Comparable<WeaveTag> {

    private final String value;
    private final List<String> hierarchy;

    private WeaveTag(String normalized, List<String> hierarchy) {
        this.value = normalized;
        this.hierarchy = hierarchy;
    }

    public static WeaveTag of(String raw) {
        Objects.requireNonNull(raw, "tag");
        String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("WeaveTag must not be blank");
        }
        String[] parts = normalized.split("\\.");
        List<String> chain = new ArrayList<>(parts.length);
        StringBuilder acc = new StringBuilder(normalized.length());
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                throw new IllegalArgumentException("Empty segment in WeaveTag: " + raw);
            }
            for (int c = 0; c < part.length(); c++) {
                char ch = part.charAt(c);
                if (!((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_')) {
                    throw new IllegalArgumentException("Illegal char '" + ch + "' in WeaveTag: " + raw);
                }
            }
            if (i > 0) acc.append('.');
            acc.append(part);
            chain.add(acc.toString());
        }
        return new WeaveTag(normalized, List.copyOf(chain));
    }

    public String value() {
        return value;
    }

    /** Returns every tag in the ancestor chain from root to self (inclusive). */
    public List<String> hierarchy() {
        return hierarchy;
    }

    /** Returns {@code true} if {@code this} tag is equal to or more specific than {@code query}. */
    public boolean matches(WeaveTag query) {
        String q = query.value;
        if (value.equals(q)) {
            return true;
        }
        return value.length() > q.length()
                && value.startsWith(q)
                && value.charAt(q.length()) == '.';
    }

    public int depth() {
        return hierarchy.size();
    }

    @Override
    public int compareTo(WeaveTag other) {
        return this.value.compareTo(other.value);
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof WeaveTag other && value.equals(other.value));
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return value;
    }
}

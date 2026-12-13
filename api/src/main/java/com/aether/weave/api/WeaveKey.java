package com.aether.weave.api;

import org.bukkit.NamespacedKey;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Platform-independent namespaced identifier usable in headless compilation, tests, and runtime.
 */
public record WeaveKey(String namespace, String key) implements Comparable<WeaveKey> {

    public static final String DEFAULT_NAMESPACE = "weave";

    public WeaveKey {
        if (namespace == null || namespace.isBlank()) {
            throw new IllegalArgumentException("namespace must not be blank");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        namespace = sanitizeSegment(namespace, false);
        key = sanitizeSegment(key, true);
    }

    public static WeaveKey of(String namespace, String key) {
        return new WeaveKey(namespace, key);
    }

    public static WeaveKey parse(String raw) {
        return parse(raw, DEFAULT_NAMESPACE);
    }

    public static WeaveKey parse(String raw, String defaultNamespace) {
        Objects.requireNonNull(raw, "raw");
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("WeaveKey must not be blank");
        }
        int colon = trimmed.indexOf(':');
        if (colon < 0) {
            return new WeaveKey(defaultNamespace, trimmed);
        }
        if (colon == 0 || colon == trimmed.length() - 1) {
            throw new IllegalArgumentException("Invalid namespaced key: " + raw);
        }
        return new WeaveKey(trimmed.substring(0, colon), trimmed.substring(colon + 1));
    }

    public static @Nullable WeaveKey tryParse(@Nullable String raw, String defaultNamespace) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return parse(raw, defaultNamespace);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static WeaveKey fromBukkit(NamespacedKey bukkitKey) {
        return new WeaveKey(bukkitKey.getNamespace(), bukkitKey.getKey());
    }

    public NamespacedKey toBukkit() {
        return new NamespacedKey(namespace, key);
    }

    public String asString() {
        return namespace + ":" + key;
    }

    /** Returns an identifier safe for use in Minecraft advancement resource paths. */
    public String toResourcePath(String pluginNamespace) {
        return pluginNamespace + ":" + namespace + "/" + key;
    }

    private static String sanitizeSegment(String raw, boolean allowSlash) {
        String lower = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        StringBuilder sb = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || (allowSlash && c == '/');
            if (!ok) {
                throw new IllegalArgumentException("Illegal character '" + c + "' in key segment: " + raw);
            }
            sb.append(c);
        }
        if (sb.isEmpty()) {
            throw new IllegalArgumentException("Key segment must not be empty: " + raw);
        }
        return sb.toString();
    }

    @Override
    public int compareTo(WeaveKey other) {
        int nsCmp = this.namespace.compareTo(other.namespace);
        return nsCmp != 0 ? nsCmp : this.key.compareTo(other.key);
    }

    @Override
    public String toString() {
        return asString();
    }
}

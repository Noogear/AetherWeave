package com.aether.weave.api.spi;

import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Compile-once adaptive value handles enabling zero-overhead static fast paths alongside
 * lock-free PlaceholderAPI / dynamic template resolution when tokens are actually present.
 */
public final class BoundValues {
    private BoundValues() {}

    /** Adaptive text/markup value compiled strictly once per behavior or UI slot. */
    public sealed interface BoundText permits BoundText.StaticText, BoundText.DynamicText {
        StaticText EMPTY = new StaticText("", Component.empty());

        boolean isStatic();
        String raw();
        String evalPlain(StrandRuntime.InvocationContext ctx);
        @Nullable Component evalComponent(StrandRuntime.InvocationContext ctx);

        static StaticText literal(String raw, @Nullable Component preRendered) {
            if ((raw == null || raw.isEmpty()) && preRendered == null) return EMPTY;
            return new StaticText(raw != null ? raw : "", preRendered);
        }

        static DynamicText dynamic(
                String raw,
                Function<StrandRuntime.InvocationContext, String> plainEval,
                Function<StrandRuntime.InvocationContext, @Nullable Component> componentEval
        ) {
            return new DynamicText(raw, plainEval, componentEval);
        }

        record StaticText(String raw, @Nullable Component preRendered) implements BoundText {
            @Override public boolean isStatic() { return true; }
            @Override public String evalPlain(StrandRuntime.InvocationContext ctx) { return raw; }
            @Override public @Nullable Component evalComponent(StrandRuntime.InvocationContext ctx) { return preRendered; }
        }

        record DynamicText(
                String raw,
                Function<StrandRuntime.InvocationContext, String> plainEval,
                Function<StrandRuntime.InvocationContext, @Nullable Component> componentEval
        ) implements BoundText {
            @Override public boolean isStatic() { return false; }
            @Override public String evalPlain(StrandRuntime.InvocationContext ctx) { return plainEval.apply(ctx); }
            @Override public @Nullable Component evalComponent(StrandRuntime.InvocationContext ctx) { return componentEval.apply(ctx); }
        }
    }

    /**
     * Adaptive typed parameter (e.g. {@code Material}, {@code Particle}, {@code Sound}, element slot, loot key).
     * Static parameters unwrap to a single constant field read; dynamic PAPI-driven parameters memoize parsed entries.
     */
    public sealed interface BoundValue<T> permits BoundValue.Constant, BoundValue.Dynamic {
        boolean isConstant();
        @Nullable T constantValue();
        @Nullable T resolve(StrandRuntime.InvocationContext ctx);

        static <T> BoundValue<T> constant(@Nullable T value) {
            return new Constant<>(value);
        }

        static <T> BoundValue<T> dynamic(BoundText template, Function<String, @Nullable T> parser, int maxCacheEntries) {
            if (template.isStatic()) {
                return constant(parser.apply(template.raw()));
            }
            return new Dynamic<>(template, Objects.requireNonNull(parser, "parser"), Math.max(16, maxCacheEntries));
        }

        static <T> BoundValue<T> dynamic(BoundText template, Function<String, @Nullable T> parser) {
            return dynamic(template, parser, 256);
        }

        record Constant<T>(@Nullable T value) implements BoundValue<T> {
            @Override public boolean isConstant() { return true; }
            @Override public @Nullable T constantValue() { return value; }
            @Override public @Nullable T resolve(StrandRuntime.InvocationContext ctx) { return value; }
        }

        final class Dynamic<T> implements BoundValue<T> {
            private static final Object NULL_SENTINEL = new Object();
            private final BoundText template;
            private final Function<String, @Nullable T> parser;
            private final int maxEntries;
            private final ConcurrentHashMap<String, Object> cache = new ConcurrentHashMap<>();

            Dynamic(BoundText template, Function<String, @Nullable T> parser, int maxEntries) {
                this.template = template;
                this.parser = parser;
                this.maxEntries = maxEntries;
            }

            @Override public boolean isConstant() { return false; }
            @Override public @Nullable T constantValue() { return null; }

            @Override
            @SuppressWarnings("unchecked")
            public @Nullable T resolve(StrandRuntime.InvocationContext ctx) {
                String raw = template.evalPlain(ctx);
                if (raw == null) return null;
                Object cached = cache.get(raw);
                if (cached != null) return cached == NULL_SENTINEL ? null : (T) cached;
                T parsed = parser.apply(raw);
                if (cache.size() >= maxEntries) cache.clear();
                cache.putIfAbsent(raw, parsed != null ? parsed : NULL_SENTINEL);
                return parsed;
            }
        }
    }

    /** Compile-time normalized entity filter avoiding runtime string lowercasing. */
    public enum TeamFilter {
        ENEMY, ALLY, ANY, SELF;

        public static TeamFilter parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return ENEMY;
            return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "ally", "allies" -> ALLY;
                case "any", "all" -> ANY;
                case "self" -> SELF;
                default -> ENEMY;
            };
        }
    }

    /** Compile-time normalized sphere target sort order. */
    public enum TargetSort {
        NEAREST, LOWEST_HP, HIGHEST_HP, RANDOM;

        public static TargetSort parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return NEAREST;
            return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "lowest-hp", "lowest_hp" -> LOWEST_HP;
                case "highest-hp", "highest_hp" -> HIGHEST_HP;
                case "random" -> RANDOM;
                default -> NEAREST;
            };
        }
    }

    /** Pre-compiled hierarchical tag binding eliminating runtime {@code HierarchicalTag.of} and prefix concatenation. */
    public record CompiledTag(com.aether.runtime.tag.HierarchicalTag tag, int actorSlot, String scoreboardKey) {
        public static CompiledTag compile(String rawTag, int actorSlot, String prefix) {
            com.aether.runtime.tag.HierarchicalTag t = com.aether.runtime.tag.HierarchicalTag.of(rawTag);
            return new CompiledTag(t, actorSlot, prefix + t.value());
        }
    }

    /** Opaque pre-compiled VFX/SFX cue batch executed with zero runtime cache lookups. */
    public interface CompiledCueBatch {
        CompiledCueBatch EMPTY = new CompiledCueBatch() {
            @Override public boolean isEmpty() { return true; }
        };
        boolean isEmpty();
    }
}

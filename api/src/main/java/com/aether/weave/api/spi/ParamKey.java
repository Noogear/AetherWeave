package com.aether.weave.api.spi;

import com.aether.action.Action;
import com.aether.action.ActionRegistry;
import com.aether.action.meta.ParamSpec;
import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.*;
import com.aether.weave.api.spi.StrandRuntime.*;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** A parameter's editor contract and compile-time decoder. No invocation stores a ParamKey. */
public record ParamKey<T>(ParamSpec spec, List<String> aliases, ParamBinder<T> binder) {
    @FunctionalInterface
    public interface ParamBinder<T> {
        T bind(@Nullable Object raw, CompileContext ctx);
    }

    public ParamKey {
        aliases = List.copyOf(aliases);
        Objects.requireNonNull(spec);
        Objects.requireNonNull(binder);
    }

    public static <T> ParamKey<T> of(ParamSpec spec, ParamBinder<T> binder) {
        return new ParamKey<>(spec, List.of(), binder);
    }

    public T read(Map<String, Object> raw, CompileContext ctx) {
        Object value = raw.get(spec.key());
        for (String alias : aliases) {
            if (value != null) break;
            value = raw.get(alias);
        }
        if (value == null && spec.required()) throw new IllegalArgumentException("Missing " + spec.key());
        return binder.bind(value, ctx);
    }

    public ParamKey<T> alias(String... names) {
        if (names == null || names.length == 0) return this;
        var merged = new java.util.ArrayList<String>(aliases.size() + names.length);
        merged.addAll(aliases);
        for (String name : names) {
            if (name != null && !name.isBlank() && !merged.contains(name)) merged.add(name);
        }
        return new ParamKey<>(spec, merged, binder);
    }
    public ParamKey<T> advanced() { return new ParamKey<>(spec.asAdvanced(), aliases, binder); }
    public ParamKey<T> required() {
        return new ParamKey<>(new ParamSpec(spec.key(), spec.type(), true, spec.defaultValue(), spec.refKind(),
                spec.options(), spec.min(), spec.max(), spec.elementType(), spec.advanced()), aliases, binder);
    }

    public static ParamKey<BoundNumber<VarScope>> formula(String key, double def) {
        return of(ParamSpec.of(key, ParamType.FORMULA, false, Double.isFinite(def) ? def : null),
                (v, c) -> c.number(v, def));
    }

    public static ParamKey<BoundNumber<VarScope>> formula(String key, ToDoubleFunction<CompileContext> def) {
        return of(ParamSpec.of(key, ParamType.FORMULA, false), (v, c) -> c.number(v, def.applyAsDouble(c)));
    }

    public static ParamKey<BoundNumber<VarScope>> formula(String key, double def, double min, double max) {
        return of(new ParamSpec(key, ParamType.FORMULA, false, def, null, List.of(),
                Double.isFinite(min) ? min : null, Double.isFinite(max) ? max : null, null),
                (v, c) -> c.number(v, def).clamped(min, max));
    }

    public static ParamKey<BoundNumber<VarScope>> ticks(String key, long def) {
        return of(ParamSpec.duration(key, false, def + "t"), (v, c) -> c.durationTicks(v, def));
    }

    public static ParamKey<BoundNumber<VarScope>> millis(String key, long def) {
        return of(ParamSpec.duration(key, false, def + "ms"), (v, c) -> c.durationMillis(v, def));
    }

    public static ParamKey<Integer> integer(String key, int def, int min, int max) {
        return of(ParamSpec.integer(key, false, def, (double) min, (double) max),
                (v, c) -> {
                    if (v == null) return Math.clamp(def, min, max);
                    if (v instanceof Number n) return Math.clamp((int) Math.round(n.doubleValue()), min, max);
                    String raw = v.toString().trim();
                    if (raw.isEmpty()) return Math.clamp(def, min, max);
                    try {
                        return Math.clamp((int) Math.round(Double.parseDouble(raw)), min, max);
                    } catch (NumberFormatException invalid) {
                        return Math.clamp(def, min, max);
                    }
                });
    }

    public static ParamKey<Boolean> bool(String key, boolean def) {
        return of(ParamSpec.bool(key, def), (v, c) -> v == null ? def : c.params(Map.of(key, v)).bool(key, def));
    }

    public static <E extends Enum<E>> ParamKey<E> enumOf(String key, Class<E> type, E def) {
        return of(ParamSpec.enumOf(key, type, false, def), (v, c) -> {
            if (v == null) return def;
            String norm = v.toString().trim().replace('-', '_').toUpperCase(Locale.ROOT);
            if (norm.isEmpty()) return def;
            try {
                return Enum.valueOf(type, norm);
            } catch (IllegalArgumentException invalid) {
                return def;
            }
        });
    }

    public static ParamKey<BoundValue<Integer>> damageType(String key) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_DAMAGE_TYPE), (v, c) -> c.damageType(v, c.defaultDamageTypeSlot()));
    }

    public static ParamKey<Integer> resource(String key) { return resource(key, ""); }

    public static ParamKey<Integer> resource(String key, String fallback) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_RESOURCE), (v, c) -> c.resourceSlot(Objects.toString(v, fallback)));
    }

    public static ParamKey<Integer> stat(String key) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_STAT), (v, c) -> c.statSlot(Objects.toString(v, "")));
    }

    public static ParamKey<BoundValue<WeaveKey>> skill(String key) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_SKILL), (v, c) ->
                c.value(v, null, s -> WeaveKey.tryParse(s, c.skillId() == null ? WeaveKey.DEFAULT_NAMESPACE : c.skillId().namespace())));
    }

    public static ParamKey<BoundValue<WeaveKey>> lootPool(String key) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_LOOT_POOL),
                (v, c) -> c.value(v, null, s -> WeaveKey.tryParse(s, c.disciplineKey() == null ? WeaveKey.DEFAULT_NAMESPACE : c.disciplineKey())));
    }

    public static ParamKey<String> cue(String key) { return ref(key, RefKinds.WEAVE_CUE); }
    public static ParamKey<String> ref(String key, String kind) {
        return of(ParamSpec.ref(key, false, kind), (v, c) -> Objects.toString(v, ""));
    }

    public static ParamKey<Predicate<ItemStack>> itemMatcher(String key) {
        return of(ParamSpec.of(key, ParamType.ITEM_SPEC, false), (v, c) -> c.itemMatcher(Objects.toString(v, "")));
    }

    public static ParamKey<Predicate<Material>> blockMatcher(String key) {
        return of(ParamSpec.of(key, ParamType.BLOCK_SPEC, false), (v, c) -> c.blockMatcher(Objects.toString(v, "")));
    }

    public static ParamKey<CompiledTag> tag(String key) {
        return of(ParamSpec.ref(key, false, RefKinds.WEAVE_TAG), (v, c) -> c.tag(Objects.toString(v, "")));
    }

    public static ParamKey<BoundText> text(String key, String def) {
        return of(ParamSpec.of(key, ParamType.MINIMESSAGE, false, def), (v, c) -> c.text(v, def));
    }

    public static ParamKey<String> string(String key, String def) {
        return of(ParamSpec.of(key, ParamType.STRING, false, def), (v, c) -> Objects.toString(v, def));
    }

    public static ParamKey<Object> raw(String key, ParamType type) {
        return of(ParamSpec.of(key, type, false), (v, c) -> v);
    }
    public static ParamKey<String> potion(String key) {
        return of(ParamSpec.of(key, ParamType.POTION_EFFECT, false), (v, c) -> Objects.toString(v, "").trim());
    }
    public static ParamKey<BoundValue<Particle>> particle(String key) { return particle(key, Particle.CRIT); }
    public static ParamKey<BoundValue<Particle>> particle(String key, Particle fallback) {
        return of(ParamSpec.of(key, ParamType.PARTICLE, false), (v, c) ->
                c.value(v, fallback, name -> {
                    try {
                        return Particle.valueOf(name.trim().toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException invalid) {
                        return fallback;
                    }
                }));
    }
    public static ParamKey<BoundText> sound(String key) {
        return of(ParamSpec.of(key, ParamType.SOUND, false), (v, c) -> c.text(v, ""));
    }

    public static ParamKey<CompiledEffect> actionLine(String key) {
        return of(ParamSpec.of(key, ParamType.ACTION_LINE, false), (v, c) -> {
            BoundText line = c.text(v, "");
            ActionRegistry registry = c.capability(ActionRegistry.class);
            if (line.isStatic() && registry != null) {
                if (line.raw().isBlank()) return CompiledEffect.NOOP;
                Action action = registry.compile(line.raw().trim());
                return (ctx, _) -> {
                    ctx.services().executeAction(ctx.actor(), action);
                    return 1;
                };
            }
            return (ctx, _) -> {
                String resolved = line.evalPlain(ctx).trim();
                if (resolved.isEmpty()) return 0;
                ctx.services().executeActionLine(ctx.actor(), resolved);
                return 1;
            };
        });
    }
}

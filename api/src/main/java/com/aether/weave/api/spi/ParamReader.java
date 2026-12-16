package com.aether.weave.api.spi;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Ergonomic compile-time parameter accessor shared by built-in primitives and Tier 3 mechanic modules.
 * Every numeric, text, duration, tag, damage-type, and registry parameter automatically gains constant
 * folding and lock-free PlaceholderAPI support without boilerplate.
 */
public final class ParamReader {

    private final Map<String, Object> params;
    private final CompileContext ctx;

    public ParamReader(Map<String, Object> params, CompileContext ctx) {
        this.params = params != null ? params : Map.of();
        this.ctx = ctx;
    }

    public boolean has(String key) {
        return params.containsKey(key);
    }

    public @Nullable Object raw(String key) {
        return params.get(key);
    }

    public @Nullable Object raw(String key, String alias) {
        Object v = params.get(key);
        return v != null ? v : params.get(alias);
    }

    public BoundNumber<VarScope> num(String key, double fallback) {
        return ctx.number(params.get(key), fallback);
    }

    public BoundNumber<VarScope> num(String key, String alias, double fallback) {
        return ctx.number(raw(key, alias), fallback);
    }

    public BoundNumber<VarScope> ticks(String key, long fallbackTicks) {
        return ctx.durationTicks(params.get(key), fallbackTicks);
    }

    public BoundNumber<VarScope> ticks(String key, String alias, long fallbackTicks) {
        return ctx.durationTicks(raw(key, alias), fallbackTicks);
    }

    public BoundNumber<VarScope> millis(String key, long fallbackMillis) {
        return ctx.durationMillis(params.get(key), fallbackMillis);
    }

    public BoundNumber<VarScope> millis(String key, String alias, long fallbackMillis) {
        return ctx.durationMillis(raw(key, alias), fallbackMillis);
    }

    public boolean bool(String key, boolean fallback) {
        Object v = params.get(key);
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0.0;
        String s = v.toString().trim();
        if ("true".equalsIgnoreCase(s)) return true;
        if ("false".equalsIgnoreCase(s)) return false;
        BoundNumber<VarScope> bn = ctx.number(s, fallback ? 1.0 : 0.0);
        return bn.isConstant() ? bn.constantValue() != 0.0 : fallback;
    }

    public BoundNumber<VarScope> boolNumber(String key, boolean fallback) {
        return ctx.number(params.get(key), fallback ? 1.0 : 0.0);
    }

    public String str(String key, String fallback) {
        Object v = params.get(key);
        return v != null ? v.toString() : fallback;
    }

    public String str(String key, String alias, String fallback) {
        Object v = raw(key, alias);
        return v != null ? v.toString() : fallback;
    }

    public String lower(String key, String fallback) {
        return str(key, fallback).trim().toLowerCase(Locale.ROOT);
    }

    public BoundText text(String key, String fallback) {
        return ctx.text(params.get(key), fallback);
    }

    public BoundText text(String key, String alias, String fallback) {
        return ctx.text(raw(key, alias), fallback);
    }

    public <T> BoundValue<T> value(String key, @Nullable T fallback, Function<String, @Nullable T> parser) {
        return ctx.value(params.get(key), fallback, parser);
    }

    public <T> BoundValue<T> value(String key, String alias, @Nullable T fallback, Function<String, @Nullable T> parser) {
        return ctx.value(raw(key, alias), fallback, parser);
    }

    public BoundValue<Integer> damageType(String key) {
        return ctx.damageType(params.get(key), ctx.defaultDamageTypeSlot());
    }

    public BoundValue<Integer> damageType(String key, int fallbackSlot) {
        return ctx.damageType(params.get(key), fallbackSlot);
    }

    public CompiledTag tag(String rawTag) {
        return ctx.tag(rawTag);
    }

    public @Nullable <T> T capability(Class<T> type) {
        return ctx.capability(type);
    }
}

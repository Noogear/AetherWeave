package com.aether.weave.plugin.mechanic.delivery;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.PaperFoldRuntimeContext;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import org.bukkit.Bukkit;
import org.bukkit.Particle;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

/** Shared parameter compilation and runtime evaluation utilities for Paper delivery types. */
final class DeliveryParamHelper {

    private DeliveryParamHelper() {}

    static @Nullable PaperFoldCompileSupport asSupport(@Nullable FoldCompileContext ctx) {
        return ctx instanceof PaperFoldCompileSupport s ? s : null;
    }

    static BoundNumber<VarScope> bindNum(@Nullable PaperFoldCompileSupport sup, Map<String, Double> t1, @Nullable Object raw, double def) {
        if (sup != null) {
            CompileContext cctx = sup.newCompileContext(null, "delivery", t1, null);
            return cctx.number(raw, def);
        }
        if (raw instanceof Number n) return BoundNumber.constant(n.doubleValue());
        if (raw != null) {
            try { return BoundNumber.constant(Double.parseDouble(raw.toString().trim())); }
            catch (NumberFormatException ignored) {}
        }
        return BoundNumber.constant(def);
    }

    static BoundNumber<VarScope> bindTicks(@Nullable PaperFoldCompileSupport sup, Map<String, Double> t1, @Nullable Object raw, long defTicks) {
        if (sup != null) {
            CompileContext cctx = sup.newCompileContext(null, "delivery", t1, null);
            return cctx.durationTicks(raw, defTicks);
        }
        return BoundNumber.constant(defTicks);
    }

    static double evalDouble(PaperFoldRuntimeContext p, BoundNumber<VarScope> num, double min, double max) {
        if (num.isConstant()) return Math.max(min, Math.min(max, num.constantValue()));
        RuntimeInvocation inv = p.acquireInvocation();
        try { return num.evalClamped(inv, min, max); } finally { inv.release(); }
    }

    static long evalTicks(PaperFoldRuntimeContext p, BoundNumber<VarScope> num, long min) {
        if (num.isConstant()) return Math.max(min, Math.round(num.constantValue()));
        RuntimeInvocation inv = p.acquireInvocation();
        try { return num.evalTicks(inv, min); } finally { inv.release(); }
    }

    static boolean boolParam(Map<String, Object> params, String key, boolean def) {
        Object raw = params.get(key);
        if (raw == null) return def;
        if (raw instanceof Boolean b) return b;
        return Boolean.parseBoolean(raw.toString().trim());
    }

    static int intParam(Map<String, Object> params, String key, int def) {
        Object raw = params.get(key);
        if (raw instanceof Number n) return n.intValue();
        if (raw != null) {
            try { return Integer.parseInt(raw.toString().trim()); }
            catch (NumberFormatException ignored) {}
        }
        return def;
    }

    static TeamFilter teamParam(Map<String, Object> params, TeamFilter def) {
        Object raw = params.get("team");
        if (raw == null) return def;
        try { return TeamFilter.valueOf(raw.toString().trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ignored) { return def; }
    }

    static Particle particleParam(Map<String, Object> params, Particle fallback) {
        if (Bukkit.getServer() == null) return fallback;
        Object raw = params.get("particle");
        if (raw == null) return fallback;
        String clean = raw.toString().trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if (clean.contains(":")) clean = clean.substring(clean.indexOf(':') + 1);
        try { return Particle.valueOf(clean); }
        catch (IllegalArgumentException ignored) { return fallback; }
    }

    static @Nullable Object first(Map<String, Object> params, String... keys) {
        for (String k : keys) if (params.containsKey(k)) return params.get(k);
        return null;
    }
}

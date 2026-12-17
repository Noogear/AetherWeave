package com.aether.weave.engine.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.GateSpec;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.WeaveSpecs;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Platform compilation bridge injected by {@code :plugin} to bind Paper-specific object handles
 * (cues, potions, compiled tags, custom SPI conditions/targeters/effects, Tier 3 modules, gates, PAPI slots)
 * and the active open {@link FoldRegistry} once at compile time so generated Hidden Classes fetch them via
 * Java 25 {@code ConstantDynamic} ({@code BSM_CLASS_DATA_AT}).
 */
public interface FoldCompileSupport extends FoldCompileContext {

    FoldCompileSupport HEADLESS = new FoldCompileSupport() {};

    Map<String, Integer> HEADLESS_DAMAGE_TYPES = Map.of(
            "physical", 0, "fire", 1, "frost", 2, "ice", 2,
            "lightning", 3, "poison", 4, "void", 5, "true", 6
    );

    /** Returns the active open {@link FoldRegistry} used throughout compilation and optimization. */
    default FoldRegistry foldRegistry() {
        return BuiltinFoldRegistry.sharedDefaults();
    }

    @Override
    default int damageTypeSlot(@Nullable String element) {
        if (element == null || element.isBlank()) return 0;
        String norm = element.trim().toLowerCase(java.util.Locale.ROOT);
        Integer known = HEADLESS_DAMAGE_TYPES.get(norm);
        return known != null ? known : Math.abs(element.hashCode()) % 64;
    }

    default Object compileCustomCondition(String conditionId, String argument, Map<String, Double> t1Constants) {
        return conditionId + ":" + argument;
    }

    default Object compileAtomicEffect(String effectId, Map<String, Object> params, Map<String, Double> t1Constants) {
        return effectId + ":" + params;
    }

    @Override
    default Object compileAtomicEffect(@Nullable WeaveKey moduleId, String effectId, Map<String, Object> params, Map<String, Double> t1Constants) {
        return compileAtomicEffect(effectId, params, t1Constants);
    }

    default @Nullable Object compileGateHandle(WeaveKey moduleId, String ruleId, GateSpec gate, Map<String, Double> t1Constants) {
        return gate.isEmpty() ? null : moduleId.asString() + "#" + ruleId;
    }
}

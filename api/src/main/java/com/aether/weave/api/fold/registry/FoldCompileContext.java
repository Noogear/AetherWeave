package com.aether.weave.api.fold.registry;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Platform-independent compile-time lookup bridge exposed to open Fold registries
 * ({@link FoldActionType}, {@link FoldEntityCheck}, {@link FoldBitmaskFact},
 * {@link FoldTargetSelector}, {@link FoldDeliveryType}).
 */
public interface FoldCompileContext {

    default int statSlot(String statId) { return -1; }
    default int resourceSlot(String resourceId) { return -1; }
    default int damageTypeSlot(@Nullable String element) { return 0; }
    default int defaultDamageTypeSlot() { return 0; }
    default int stateSlot(StateDecl.Scope scope, String key) { return -1; }
    default boolean isStateDouble(StateDecl.Scope scope, String key) { return false; }
    default int anchorSlot(String key) { return -1; }
    default int signalSlot(String key) { return -1; }
    default int papiSlot(String placeholder) { return -1; }

    default @Nullable Object resolvePotionHandle(String potionType) { return potionType; }
    default Object compileTagHandle(String rawTag) { return rawTag; }
    default @Nullable Object compileEntityCheckArg(String kind, String arg) { return arg.isEmpty() ? null : arg; }
    default Object compileCueBatch(List<WeaveSpecs.CueSpec> cues, Map<String, Double> t1Constants) {
        return List.copyOf(cues);
    }
    default Object compileAtomicEffect(@Nullable WeaveKey moduleId, String effectId, Map<String, Object> params, Map<String, Double> t1Constants) {
        return effectId + ":" + params;
    }
    default Object compileAtomicModule(WeaveKey moduleId, Map<String, Object> config, Map<String, Double> t1Constants) {
        return moduleId.asString() + ":" + config;
    }
    default Object compileCustomTargeter(TargetExpr.Custom custom, Map<String, Double> t1Constants) {
        return custom.queryKey();
    }
    default <T> @Nullable T capability(Class<T> type) { return null; }
}

package com.aether.weave.api.fold;

import java.util.List;

/**
 * Compilation telemetry produced by the 10-pass AetherFold optimizing compiler.
 * Exposed to {@code /weave trace}, equivalence/regression tests, and AetherStudio's Live Fold Inspector.
 */
public record FoldCompilationReport(
        int inputModuleCount,
        int inputRuleCount,
        int loomPatchesApplied,
        int conduitSignalsLowered,
        int deadRulesPruned,
        int staticPredicatesFolded,
        int vrpPredicatesEliminated,
        int bitmaskPredicatesCompressed,
        int switchesLowered,
        int spatialQueriesDeduplicated,
        int staticDamagesFused,
        boolean dynamicDamageCoalescingEnabled,
        int deadStoresEliminated,
        int reactiveAurasCompiled,
        int gatedPulsesCompiled,
        int hiddenClassesCompiled,
        int hiddenClassesReused,
        int dagNodeCount,
        List<String> diagnostics
) {
    public static final FoldCompilationReport EMPTY = new FoldCompilationReport(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, 0, 0, 0, 0, 0, 0, List.of());

    public FoldCompilationReport {
        diagnostics = diagnostics != null ? List.copyOf(diagnostics) : List.of();
    }

    public String summaryLine() {
        return inputRuleCount + " rules -> "
                + deadRulesPruned + " pruned, "
                + (staticPredicatesFolded + vrpPredicatesEliminated) + " preds folded (" + vrpPredicatesEliminated + " VRP), "
                + bitmaskPredicatesCompressed + " bitmask, "
                + spatialQueriesDeduplicated + " queries CSE, "
                + staticDamagesFused + " dmg fused, "
                + hiddenClassesCompiled + " new / " + hiddenClassesReused + " shared classes";
    }
}

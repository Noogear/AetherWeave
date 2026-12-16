package com.aether.weave.engine.compile;

import com.aether.math.bound.BoundNumber;
import com.aether.math.bound.BoundNumber.DoubleInput;
import com.aether.math.bound.UnitParser;
import com.aether.runtime.slot.IndexTable;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Weave-domain DSL variable &amp; call-sugar adapter over AetherLib's generic
 * {@link com.aether.math.bound.FormulaBinder}, {@link UnitParser}, and {@link PapiSlotBinder}.
 */
public final class FormulaBinder {

    private static final Pattern CALL_STAT = Pattern.compile("\\bstat\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_TARGET_STAT = Pattern.compile("\\btarget[_-]stat\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_RESOURCE = Pattern.compile("\\bresource\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_MAX_RESOURCE = Pattern.compile("\\bmax[_-]resource\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_STATE = Pattern.compile("\\bstate\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_PREF = Pattern.compile("\\bpref\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");

    public static final Set<String> BUILTIN_RUNTIME_VARS = Set.of(
            "level", "max_level", "level_pct", "mastery_level", "discipline_level",
            "master_level", "total_level", "prestige", "charge_pct", "event_damage",
            "distance", "target_count", "bounce_index", "stacks", "count_amount",
            "state_current", "state_trigger_count", "state_remainder",
            "hp", "max_hp", "hp_pct", "target_hp", "target_max_hp", "target_hp_pct",
            "food", "y", "next_level", "points_spent",
            "fall_distance", "player_speed", "vel_speed", "exp_amount",
            "held_enchant_count", "active_effect_count", "bow_force"
    );

    private FormulaBinder() {}

    public static String rewriteWeaveCalls(String input) {
        if (input.indexOf('(') < 0) return input;
        String out = UnitParser.rewriteNamedCall(input, CALL_TARGET_STAT, "__tstat_");
        out = UnitParser.rewriteNamedCall(out, CALL_STAT, "__stat_");
        out = UnitParser.rewriteNamedCall(out, CALL_MAX_RESOURCE, "__maxres_");
        out = UnitParser.rewriteNamedCall(out, CALL_RESOURCE, "__res_");
        out = UnitParser.rewriteNamedCall(out, CALL_STATE, "__state_");
        return UnitParser.rewriteNamedCall(out, CALL_PREF, "__pref_");
    }

    public static String normalizeWeaveFormula(@Nullable String raw, boolean convertTimeToTicks) {
        return UnitParser.normalizeFormula(raw, convertTimeToTicks, FormulaBinder::rewriteWeaveCalls);
    }

    public static boolean isSyntheticDynamicVar(String varName) {
        return varName.startsWith("__stat_")
                || varName.startsWith("__tstat_")
                || varName.startsWith("__res_")
                || varName.startsWith("__maxres_")
                || varName.startsWith("__state_")
                || varName.startsWith("__pref_");
    }

    public static BoundNumber<VarScope> bindObject(
            @Nullable Object raw,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiSlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallback);
        if (raw instanceof Number n) return BoundNumber.constant(n.doubleValue());
        if (raw instanceof Boolean b) return b ? BoundNumber.one() : BoundNumber.zero();
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallback);
        return bind(text, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
    }

    public static BoundNumber<VarScope> bindObject(
            @Nullable Object raw,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots
    ) {
        return bindObject(raw, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber<VarScope> bindDurationTicks(
            @Nullable Object raw,
            long fallbackTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiSlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallbackTicks);
        if (raw instanceof Number n) return BoundNumber.constant(Math.max(0.0, n.doubleValue()));
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallbackTicks);
        if (text.indexOf('%') < 0) {
            try {
                return BoundNumber.constant(UnitParser.parseTicks(text, fallbackTicks, false));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return bind(text, fallbackTicks, true, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
    }

    public static BoundNumber<VarScope> bindDurationTicks(
            @Nullable Object raw,
            long fallbackTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots
    ) {
        return bindDurationTicks(raw, fallbackTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber<VarScope> bindDurationMillis(
            @Nullable Object raw,
            long fallbackMillis,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiSlotCollector papiCollector
    ) {
        if (raw == null) return BoundNumber.constant(fallbackMillis);
        if (raw instanceof Number n) return BoundNumber.constant(Math.max(0.0, n.doubleValue()));
        String text = raw.toString().trim();
        if (text.isEmpty()) return BoundNumber.constant(fallbackMillis);
        if (text.indexOf('%') < 0) {
            try {
                return BoundNumber.constant(UnitParser.parseMillis(text, fallbackMillis));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return bind(text, fallbackMillis / 50.0, true, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector)
                .scaledBy(50.0);
    }

    public static BoundNumber<VarScope> bindDurationMillis(
            @Nullable Object raw,
            long fallbackMillis,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots
    ) {
        return bindDurationMillis(raw, fallbackMillis, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber<VarScope> bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots
    ) {
        return bind(rawExpr, fallback, convertTimeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, 0L, null, null);
    }

    public static BoundNumber<VarScope> bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            SlotTables slots,
            IndexTable prefSlots,
            long preferenceBits,
            @Nullable String statePrefix,
            @Nullable PapiSlotCollector papiCollector
    ) {
        if (rawExpr == null || rawExpr.isBlank()) {
            return BoundNumber.constant(fallback);
        }
        String withPapi = PapiSlotBinder.extractFormulaTokens(rawExpr, papiCollector);
        Map<String, Double> effectiveConsts = foldPreferences(withPapi, dynamicVarExprs, constantVars, prefSlots, preferenceBits);
        return com.aether.math.bound.FormulaBinder.bind(
                withPapi,
                fallback,
                convertTimeToTicks,
                effectiveConsts,
                dynamicVarExprs,
                FormulaBinder::rewriteWeaveCalls,
                papiCollector != null ? s -> PapiSlotBinder.extractFormulaTokens(s, papiCollector) : null,
                (name, consts) -> resolveInput(name, slots, consts, statePrefix)
        );
    }

    private static Map<String, Double> foldPreferences(
            String expr,
            Map<String, String> dynamicVarExprs,
            Map<String, Double> baseConsts,
            IndexTable prefSlots,
            long preferenceBits
    ) {
        if (prefSlots.size() == 0) return baseConsts;
        boolean mayUsePref = expr.contains("pref(") || expr.contains("__pref_");
        if (!mayUsePref && dynamicVarExprs != null) {
            for (String v : dynamicVarExprs.values()) {
                if (v.contains("pref(") || v.contains("__pref_")) {
                    mayUsePref = true;
                    break;
                }
            }
        }
        if (!mayUsePref) return baseConsts;
        Map<String, Double> merged = new HashMap<>(baseConsts);
        for (int i = 0; i < prefSlots.size(); i++) {
            boolean enabled = i < 64 && (preferenceBits & (1L << i)) != 0L;
            merged.putIfAbsent("__pref_" + prefSlots.keyAt(i), enabled ? 1.0 : 0.0);
        }
        return merged;
    }

    public static DoubleInput<VarScope> resolveInput(
            String name,
            SlotTables slots,
            Map<String, Double> constantVars,
            @Nullable String statePrefix
    ) {
        if (name.startsWith("__papi_")) {
            int slot = Integer.parseInt(name.substring(7));
            return scope -> scope.papiDouble(slot);
        }
        if (name.startsWith("__stat_")) {
            int slot = slots.stats().slotOf(name.substring(7));
            return slot >= 0 ? scope -> scope.statAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__tstat_")) {
            int slot = slots.stats().slotOf(name.substring(8));
            return slot >= 0 ? scope -> scope.targetStatAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__res_")) {
            int slot = slots.resources().slotOf(name.substring(6));
            return slot >= 0 ? scope -> scope.resourceAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__maxres_")) {
            int slot = slots.resources().slotOf(name.substring(9));
            return slot >= 0 ? scope -> scope.maxResourceAt(slot) : _ -> 0.0;
        }
        if (name.startsWith("__state_")) {
            String local = name.substring(8);
            String fullKey = statePrefix != null ? statePrefix + local : local;
            return scope -> scope.stateValue(fullKey);
        }
        int builtin = VarScope.builtinSlot(name);
        if (builtin >= 0) {
            return scope -> scope.builtin(builtin);
        }
        double fallback = constantVars.getOrDefault(name, 0.0);
        return _ -> fallback;
    }

    public static List<String> unresolvedVarNames(String rawOrNormalizedExpr, Map<String, Double> constants) {
        String safe = PapiSlotBinder.extractFormulaTokens(rawOrNormalizedExpr, new PapiSlotCollector());
        return com.aether.math.bound.FormulaBinder.unresolvedVarNames(safe, constants);
    }
}

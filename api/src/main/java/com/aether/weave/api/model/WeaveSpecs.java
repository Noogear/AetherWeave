package com.aether.weave.api.model;

import com.aether.text.CuePriority;
import com.aether.weave.api.WeaveKey;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable sub-specifications grouped under a {@link SkillDefinition} and {@link BehaviorSpec}.
 */
public final class WeaveSpecs {
    private WeaveSpecs() {}

    public enum AdvancementFrame {
        AUTO,
        TASK,
        GOAL,
        CHALLENGE;

        public static AdvancementFrame parse(@Nullable String raw, AdvancementFrame fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "AUTO" -> AUTO;
                case "TASK" -> TASK;
                case "GOAL" -> GOAL;
                case "CHALLENGE" -> CHALLENGE;
                default -> fallback;
            };
        }
    }

    public enum CountMode {
        EVENTS,
        DISTANCE,
        XP,
        DAMAGE;

        public static CountMode parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return EVENTS;
            return switch (raw.trim().toLowerCase(Locale.ROOT).replace('-', '_')) {
                case "distance", "blocks", "meters" -> DISTANCE;
                case "xp", "exp" -> XP;
                case "damage" -> DAMAGE;
                default -> EVENTS;
            };
        }
    }

    public enum CueKind {
        REF,
        PARTICLE,
        SOUND,
        ACTIONBAR,
        TITLE;

        public static @Nullable CueKind tryParse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return null;
            return switch (raw.trim().toLowerCase(Locale.ROOT).replace('-', '_')) {
                case "ref" -> REF;
                case "particle" -> PARTICLE;
                case "sound" -> SOUND;
                case "actionbar", "action_bar" -> ACTIONBAR;
                case "title" -> TITLE;
                default -> null;
            };
        }
    }

    public record ProgressionSpec(
            ProgressionMode mode,
            int maxLevel,
            boolean masteryEnabled,
            @Nullable String masteryXpFormula,
            @Nullable String socketsFormula,
            int capacityCost,
            @Nullable String capacityFormula
    ) {
        public ProgressionSpec {
            mode = mode != null ? mode : ProgressionMode.FIXED;
            maxLevel = Math.max(1, maxLevel);
            capacityCost = Math.max(0, capacityCost);
        }
    }

    public record AdvancementMeta(
            AdvancementFrame frame,
            boolean hidden,
            boolean showToast,
            @Nullable String background,
            @Nullable String tab
    ) {
        public static final AdvancementMeta DEFAULT = new AdvancementMeta(AdvancementFrame.AUTO, false, true, null, null);
        public AdvancementMeta {
            frame = frame != null ? frame : AdvancementFrame.AUTO;
        }
    }

    public record GraphNodeSpec(
            List<WeaveKey> parents,
            List<WeaveKey> conflicts,
            @Nullable String conflictGroup,
            int maxInGroup,
            @Nullable Float x,
            @Nullable Float y,
            AdvancementMeta advancement
    ) {
        public GraphNodeSpec {
            parents = parents != null ? List.copyOf(parents) : List.of();
            conflicts = conflicts != null ? List.copyOf(conflicts) : List.of();
            maxInGroup = Math.max(1, maxInGroup);
            advancement = advancement != null ? advancement : AdvancementMeta.DEFAULT;
        }
    }

    public record UnlockGateSpec(
            Map<WeaveKey, Integer> requiredDisciplines,
            List<WeaveKey> requiredSkills,
            List<String> requiredPermissions,
            List<String> requiredAdvancements,
            String pointCostFormula,
            @Nullable String moneyCostFormula,
            List<String> itemCosts,
            double refundRatio
    ) {
        public static final UnlockGateSpec DEFAULT = new UnlockGateSpec(
                Map.of(), List.of(), List.of(), List.of(), "1", null, List.of(), -1.0
        );
        public UnlockGateSpec {
            requiredDisciplines = requiredDisciplines != null ? Map.copyOf(requiredDisciplines) : Map.of();
            requiredSkills = requiredSkills != null ? List.copyOf(requiredSkills) : List.of();
            requiredPermissions = requiredPermissions != null ? List.copyOf(requiredPermissions) : List.of();
            requiredAdvancements = requiredAdvancements != null ? List.copyOf(requiredAdvancements) : List.of();
            pointCostFormula = (pointCostFormula == null || pointCostFormula.isBlank()) ? "1" : pointCostFormula.trim();
            itemCosts = itemCosts != null ? List.copyOf(itemCosts) : List.of();
        }
    }

    public record ManagedBlockSpec(
            String id,
            List<String> externalBlocks,
            List<String> vanillaBlocks,
            boolean allowManualMark,
            boolean protectPiston,
            boolean protectExplosion
    ) {
        public ManagedBlockSpec {
            externalBlocks = externalBlocks != null ? List.copyOf(externalBlocks) : List.of();
            vanillaBlocks = vanillaBlocks != null ? List.copyOf(vanillaBlocks) : List.of();
        }
    }

    public record PreferenceOption(String id, String label, int minLevel) {
        public PreferenceOption {
            minLevel = Math.max(1, minLevel);
        }
    }

    public record PreferenceSpec(
            String key,
            Kind type,
            String label,
            @Nullable String description,
            Object defaultValue,
            List<PreferenceOption> options,
            double min,
            double max,
            double step,
            @Nullable String visibleWhen
    ) {
        public enum Kind { TOGGLE, CHOICE, SLIDER }

        public PreferenceSpec {
            type = type != null ? type : Kind.TOGGLE;
            label = label != null ? label : key;
            options = options != null ? List.copyOf(options) : List.of();
            if (step <= 0.0) step = 1.0;
        }
    }

    public record MilestoneSpec(
            String id,
            Kind type,
            @Nullable String counter,
            double target,
            AdvancementFrame frame,
            @Nullable String parentId,
            double rewardXp,
            List<String> rewardActions,
            @Nullable String title,
            @Nullable String description
    ) {
        public enum Kind { COUNTER, EVENT }

        public MilestoneSpec {
            type = type != null ? type : Kind.COUNTER;
            target = Math.max(1.0, target);
            frame = (frame != null && frame != AdvancementFrame.AUTO) ? frame : AdvancementFrame.GOAL;
            rewardActions = rewardActions != null ? List.copyOf(rewardActions) : List.of();
        }
    }

    public record CostSpec(
            Map<String, String> resources,
            @Nullable String healthFormula,
            @Nullable String foodFormula,
            @Nullable String expFormula,
            @Nullable String moneyFormula,
            List<String> items,
            boolean refundOnMiss,
            @Nullable String onFail
    ) {
        public static final CostSpec NONE = new CostSpec(Map.of(), null, null, null, null, List.of(), false, null);
        public CostSpec {
            resources = resources != null ? Map.copyOf(resources) : Map.of();
            items = items != null ? List.copyOf(items) : List.of();
        }
        public boolean isEmpty() {
            return resources.isEmpty() && healthFormula == null && foodFormula == null
                    && expFormula == null && moneyFormula == null && items.isEmpty();
        }
    }

    public record CooldownSpec(
            @Nullable String durationFormula,
            @Nullable String chargesFormula,
            @Nullable String group,
            boolean respectPrivilege
    ) {
        public static final CooldownSpec NONE = new CooldownSpec(null, null, null, true);
        public boolean isEmpty() {
            return durationFormula == null || durationFormula.isBlank();
        }
    }

    public record PressureSpec(double threshold, long resetAfterMs, double multiplier) {
        public PressureSpec {
            threshold = Math.max(1.0, threshold);
            resetAfterMs = Math.max(1000L, resetAfterMs);
            multiplier = Math.max(0.0, Math.min(1.0, multiplier));
        }
    }

    public record AntiAbuseSpec(
            boolean ignorePlaced,
            boolean ignoreInternalBreaks,
            boolean ignoreSpawner,
            long targetCooldownMs,
            double maxXpPerMinute,
            @Nullable PressureSpec pressure
    ) {
        public static final AntiAbuseSpec NONE = new AntiAbuseSpec(false, true, false, 0L, 0.0, null);
    }

    public record CountSpec(CountMode mode, double every, @Nullable String everyFormula, boolean carryRemainder) {
        public CountSpec(CountMode mode, double every, boolean carryRemainder) {
            this(mode, every, null, carryRemainder);
        }

        public CountSpec {
            mode = mode != null ? mode : CountMode.EVENTS;
            every = Math.max(0.0001, every);
            everyFormula = (everyFormula == null || everyFormula.isBlank()) ? null : everyFormula.trim();
        }
    }

    public record ModifierSpec(
            String id,
            List<String> when,
            String field,
            ModifierOp op,
            String valueFormula
    ) {
        public ModifierSpec {
            when = when != null ? List.copyOf(when) : List.of();
            field = field.trim().toLowerCase(Locale.ROOT);
            op = op != null ? op : ModifierOp.SET;
        }
    }

    public record DeliverySpec(String type, Map<String, Object> params) {
        public static final DeliverySpec INSTANT = new DeliverySpec("instant", Map.of());
        public DeliverySpec {
            type = (type == null || type.isBlank()) ? "instant" : type.trim().toLowerCase(java.util.Locale.ROOT);
            params = params != null ? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(params)) : Map.of();
        }
    }

    public record TargeterSpec(
            String type,
            Map<String, Object> params,
            @Nullable String excludePassive,
            List<EffectNode> after
    ) {
        public TargeterSpec {
            type = (type == null || type.isBlank()) ? "self" : type.trim().toLowerCase(java.util.Locale.ROOT);
            params = params != null ? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(params)) : Map.of();
            after = after != null ? List.copyOf(after) : List.of();
        }
    }

    public record CueSpec(CueKind kind, Map<String, Object> params, CuePriority priority) {
        public CueSpec {
            kind = kind != null ? kind : CueKind.PARTICLE;
            params = params != null ? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(params)) : Map.of();
            priority = priority != null ? priority : CuePriority.NORMAL;
        }
    }

    public record EffectNode(
            String id,
            String type,
            Map<String, Object> params,
            @Nullable TargeterSpec targetOverride,
            List<EffectNode> children,
            List<EffectNode> elseChildren,
            List<CueSpec> inlineCues
    ) {
        public EffectNode {
            id = id != null ? id : "";
            type = type.trim().toLowerCase(java.util.Locale.ROOT);
            params = params != null ? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(params)) : Map.of();
            children = children != null ? List.copyOf(children) : List.of();
            elseChildren = elseChildren != null ? List.copyOf(elseChildren) : List.of();
            inlineCues = inlineCues != null ? List.copyOf(inlineCues) : List.of();
        }
    }

    public record ModuleBinding(WeaveKey moduleId, Map<String, Object> config) {
        public ModuleBinding {
            config = config != null ? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(config)) : Map.of();
        }
    }

    private static final class Collections {
        static <K, V> Map<K, V> unmodifiableMap(Map<K, V> m) {
            return java.util.Collections.unmodifiableMap(m);
        }
    }
}

package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import com.aether.weave.api.WeaveKey;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open T1 compile-time profile metric/flag predicate folded away completely before bytecode emission.
 */
public record FoldProfilePred(
        String id,
        List<String> aliases,
        String labelZh,
        Kind kind,
        String argType,
        @Nullable MetricEval metricEval,
        @Nullable FlagEval flagEval
) implements SchemaDescriptor.Described {

    public enum Kind { METRIC, FLAG }

    /** Read-only T1 profile facts exposed to {@link FoldProfilePred} evaluators at brain compile time. */
    public interface ProfileInput {
        int activeLevel();
        int maxLevel();
        int disciplineLevel();
        int masterLevel();
        int prestige();
        double t1Constant(String key);
        int skillLevel(WeaveKey key);
        boolean hasPermission(String permission);
        boolean hasActiveTag(String tagLower);
        boolean hasUnlockedRune(WeaveKey key);
        boolean prefFlag(String keyLower);
    }

    @FunctionalInterface
    public interface MetricEval {
        double eval(ProfileInput input);
    }

    @FunctionalInterface
    public interface FlagEval {
        boolean test(ProfileInput input, String arg);
    }

    public FoldProfilePred {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        labelZh = labelZh != null ? labelZh : id;
        kind = Objects.requireNonNull(kind, "kind");
        argType = (argType == null || argType.isBlank()) ? "text" : argType.trim().toLowerCase(Locale.ROOT);
    }

    public static FoldProfilePred metric(String id, List<String> aliases, String labelZh, MetricEval eval) {
        return new FoldProfilePred(id, aliases, labelZh, Kind.METRIC, "number", Objects.requireNonNull(eval), null);
    }

    public static FoldProfilePred flag(String id, List<String> aliases, String labelZh, String argType, FlagEval eval) {
        return new FoldProfilePred(id, aliases, labelZh, Kind.FLAG, argType, null, Objects.requireNonNull(eval));
    }

    public double evalMetric(ProfileInput input) {
        return metricEval != null ? metricEval.eval(input) : input.t1Constant(id);
    }

    public boolean evalFlag(ProfileInput input, String arg) {
        return flagEval != null && flagEval.test(input, arg);
    }

    public Map<String, Object> toSchemaMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        if (!aliases.isEmpty()) m.put("aliases", aliases);
        m.put("labelZh", labelZh);
        m.put("kind", kind.name().toLowerCase(Locale.ROOT));
        m.put("argType", argType);
        return m;
    }

    @Override
    public SchemaDescriptor schema() {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_profile_pred")
                .owner("aetherweave")
                .summary(labelZh)
                .meta("labelZh", labelZh)
                .meta("kind", kind.name().toLowerCase(Locale.ROOT))
                .meta("argType", argType)
                .build();
    }
}

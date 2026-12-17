package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open numeric runtime metric definition backed by a zero-allocation {@link FoldExec.MetricReader}
 * singleton loaded via {@code BSM_CLASS_DATA_AT} condy into generated Hidden Classes.
 */
public record FoldMetric(
        String id,
        List<String> aliases,
        String labelZh,
        int staticCost,
        boolean targetDependent,
        boolean eventTrackable,
        double naturalMin,
        double naturalMax,
        FoldExec.MetricReader reader,
        @Nullable FoldExec.PlayerMetricReader playerReader
) implements SchemaDescriptor.Described {

    public FoldMetric {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        labelZh = labelZh != null ? labelZh : id;
        staticCost = Math.max(1, staticCost);
        Objects.requireNonNull(reader, "reader");
    }

    public FoldMetric(
            String id,
            List<String> aliases,
            String labelZh,
            int staticCost,
            boolean targetDependent,
            boolean eventTrackable,
            double naturalMin,
            double naturalMax,
            FoldExec.MetricReader reader
    ) {
        this(id, aliases, labelZh, staticCost, targetDependent, eventTrackable, naturalMin, naturalMax, reader, null);
    }

    public boolean hasNaturalRange() {
        return !Double.isNaN(naturalMin);
    }

    /** Evaluates this metric directly against a player object outside a combat frame (for reactive auras). */
    public double readForPlayer(Object player) {
        return playerReader != null ? playerReader.readPlayer(player) : 0.0;
    }

    public FoldMetric withReaders(FoldExec.MetricReader nextReader, @Nullable FoldExec.PlayerMetricReader nextPlayerReader) {
        return new FoldMetric(id, aliases, labelZh, staticCost, targetDependent, eventTrackable,
                naturalMin, naturalMax, nextReader, nextPlayerReader);
    }

    public Map<String, Object> toSchemaMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        if (!aliases.isEmpty()) m.put("aliases", aliases);
        m.put("labelZh", labelZh);
        m.put("targetDependent", targetDependent);
        m.put("eventTrackable", eventTrackable);
        if (hasNaturalRange()) {
            m.put("min", naturalMin);
            if (Double.isFinite(naturalMax)) m.put("max", naturalMax);
        }
        return m;
    }

    @Override
    public SchemaDescriptor schema() {
        var b = SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_metric")
                .owner("aetherweave")
                .summary(labelZh)
                .meta("labelZh", labelZh)
                .meta("targetDependent", targetDependent)
                .meta("eventTrackable", eventTrackable);
        if (hasNaturalRange()) {
            b.meta("min", naturalMin);
            if (Double.isFinite(naturalMax)) b.meta("max", naturalMax);
        }
        return b.build();
    }
}

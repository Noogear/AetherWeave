package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Self-describing step &amp; field schema records attached directly to each {@link FoldActionType}
 * (and structural compiler step) so {@code AetherStudio/src/generated/weaveSchema.json} is generated
 * strictly from live registered types with zero hardcoded monolith tables.
 */
public final class FoldStepSchema {

    private FoldStepSchema() {}

    public record FieldSpec(
            String key,
            String labelZh,
            String kind,
            boolean required,
            @Nullable Object defaultValue,
            List<String> options,
            boolean advanced,
            @Nullable String placeholder
    ) {
        public FieldSpec {
            options = options != null ? List.copyOf(options) : List.of();
        }

        public Map<String, Object> toSchemaMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("key", key);
            m.put("labelZh", labelZh);
            m.put("kind", kind);
            if (required) m.put("required", true);
            if (defaultValue != null) m.put("default", defaultValue);
            if (!options.isEmpty()) m.put("options", options);
            if (advanced) m.put("advanced", true);
            if (placeholder != null && !placeholder.isEmpty()) m.put("placeholder", placeholder);
            return m;
        }
    }

    public record StepSpec(
            String key,
            List<String> aliases,
            String group,
            String labelZh,
            String summaryTemplate,
            boolean runeOnly,
            boolean scalarForm,
            Object defaultPayload,
            List<FieldSpec> fields
    ) implements SchemaDescriptor.Described {

        public StepSpec {
            aliases = aliases != null ? List.copyOf(aliases) : List.of();
            fields = fields != null ? List.copyOf(fields) : List.of();
        }

        public Map<String, Object> toSchemaMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("key", key);
            if (!aliases.isEmpty()) m.put("aliases", aliases);
            m.put("group", group);
            m.put("labelZh", labelZh);
            m.put("summaryTemplate", summaryTemplate);
            if (runeOnly) m.put("runeOnly", true);
            if (scalarForm) m.put("scalarForm", true);
            m.put("defaultPayload", defaultPayload);
            m.put("fields", fields.stream().map(FieldSpec::toSchemaMap).toList());
            return m;
        }

        @Override
        public SchemaDescriptor schema() {
            var b = SchemaDescriptor.builder(key)
                    .aliases(aliases)
                    .category("weave_step:" + group)
                    .owner("aetherweave")
                    .summary(labelZh)
                    .template(summaryTemplate)
                    .meta("group", group)
                    .meta("labelZh", labelZh)
                    .meta("summaryTemplate", summaryTemplate)
                    .meta("defaultPayload", defaultPayload)
                    .meta("stepFields", fields.stream().map(FieldSpec::toSchemaMap).toList());
            if (runeOnly) b.meta("runeOnly", true);
            if (scalarForm) b.meta("scalarForm", true);
            return b.build();
        }
    }

    public static FieldSpec req(String key, String labelZh, String kind, @Nullable Object def, @Nullable String ph) {
        return new FieldSpec(key, labelZh, kind, true, def, List.of(), false, ph);
    }

    public static FieldSpec opt(String key, String labelZh, String kind, @Nullable Object def) {
        return new FieldSpec(key, labelZh, kind, false, def, List.of(), false, null);
    }

    public static FieldSpec adv(String key, String labelZh, String kind, @Nullable Object def) {
        return new FieldSpec(key, labelZh, kind, false, def, List.of(), true, null);
    }

    public static FieldSpec sel(String key, String labelZh, String def, List<String> options) {
        return new FieldSpec(key, labelZh, "select", true, def, options, false, null);
    }

    public static Map<String, Object> map(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return Collections.unmodifiableMap(m);
    }
}

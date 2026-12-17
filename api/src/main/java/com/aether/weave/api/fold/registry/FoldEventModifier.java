package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open event modifier field mutated via {@code modifiers:} blocks, backed by a zero-allocation
 * {@link FoldExec.EventModifierApplier} singleton loaded via {@code BSM_CLASS_DATA_AT} condy.
 */
public record FoldEventModifier(
        String id,
        List<String> aliases,
        String labelZh,
        ValueKind valueKind,
        String defaultOp,
        String defaultValue,
        FoldExec.EventModifierApplier applier
) implements SchemaDescriptor.Described {

    public enum ValueKind { FORMULA, BOOLEAN }

    public FoldEventModifier {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        labelZh = labelZh != null ? labelZh : id;
        valueKind = valueKind != null ? valueKind : ValueKind.FORMULA;
        defaultOp = (defaultOp == null || defaultOp.isBlank()) ? "set" : defaultOp.trim().toLowerCase(Locale.ROOT);
        defaultValue = defaultValue != null ? defaultValue : "0";
        Objects.requireNonNull(applier, "applier");
    }

    public FoldEventModifier withApplier(FoldExec.EventModifierApplier nextApplier) {
        return new FoldEventModifier(id, aliases, labelZh, valueKind, defaultOp, defaultValue, nextApplier);
    }

    public Map<String, Object> toSchemaMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        if (!aliases.isEmpty()) m.put("aliases", aliases);
        m.put("labelZh", labelZh);
        m.put("valueKind", valueKind.name().toLowerCase(Locale.ROOT));
        m.put("defaultOp", defaultOp);
        m.put("defaultValue", defaultValue);
        return m;
    }

    @Override
    public SchemaDescriptor schema() {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_event_modifier")
                .owner("aetherweave")
                .summary(labelZh)
                .meta("labelZh", labelZh)
                .meta("valueKind", valueKind.name().toLowerCase(Locale.ROOT))
                .meta("defaultOp", defaultOp)
                .meta("defaultValue", defaultValue)
                .build();
    }
}

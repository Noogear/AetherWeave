package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open dynamic entity/block/biome predicate check backed by a compile-time {@link ArgCompiler}
 * and a zero-allocation {@link FoldExec.EntityChecker} singleton loaded via {@code BSM_CLASS_DATA_AT} condy.
 */
public record FoldEntityCheck(
        String id,
        List<String> aliases,
        String labelZh,
        String argType,
        int staticCost,
        ArgCompiler argCompiler,
        FoldExec.EntityChecker checker
) implements SchemaDescriptor.Described {

    @FunctionalInterface
    public interface ArgCompiler {
        ArgCompiler PASS_THROUGH = (rawArg, _) -> (rawArg == null || rawArg.isBlank()) ? null : rawArg.trim().toLowerCase(Locale.ROOT);
        ArgCompiler NONE = (_, _) -> null;

        @Nullable Object compile(String rawArg, FoldCompileContext ctx);
    }

    public FoldEntityCheck {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        labelZh = labelZh != null ? labelZh : id;
        argType = (argType == null || argType.isBlank()) ? "none" : argType.trim().toLowerCase(Locale.ROOT);
        staticCost = Math.max(1, staticCost);
        argCompiler = argCompiler != null ? argCompiler : ("none".equals(argType) ? ArgCompiler.NONE : ArgCompiler.PASS_THROUGH);
        Objects.requireNonNull(checker, "checker");
    }

    public boolean requiresArg() {
        return !"none".equals(argType);
    }

    public FoldEntityCheck withRuntime(ArgCompiler nextArgCompiler, FoldExec.EntityChecker nextChecker) {
        return new FoldEntityCheck(id, aliases, labelZh, argType, staticCost, nextArgCompiler, nextChecker);
    }

    public Map<String, Object> toSchemaMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        if (!aliases.isEmpty()) m.put("aliases", aliases);
        m.put("labelZh", labelZh);
        m.put("argType", argType);
        m.put("cost", staticCost);
        return m;
    }

    @Override
    public SchemaDescriptor schema() {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_entity_check")
                .owner("aetherweave")
                .summary(labelZh)
                .meta("labelZh", labelZh)
                .meta("argType", argType)
                .meta("cost", staticCost)
                .build();
    }
}

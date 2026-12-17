package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open T2 bitmask-backed player state/equipment/world fact definition.
 * Compiles each referenced argument once at reload into a zero-switch {@link FoldExec.BitmaskEvaluator}.
 */
public record FoldBitmaskFact(
        String id,
        List<String> aliases,
        String labelZh,
        String argType,
        Channel channel,
        @Nullable String mutexGroup,
        EvaluatorCompiler evaluatorCompiler
) implements SchemaDescriptor.Described {

    public enum Channel { HAND, ARMOR, WORLD, STANCE, ENV }

    @FunctionalInterface
    public interface EvaluatorCompiler {
        EvaluatorCompiler ALWAYS_FALSE = (_, _) -> (_, _, _) -> false;

        FoldExec.BitmaskEvaluator compile(String arg, FoldCompileContext ctx);
    }

    public FoldBitmaskFact {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        labelZh = labelZh != null ? labelZh : id;
        argType = (argType == null || argType.isBlank()) ? "none" : argType.trim().toLowerCase(Locale.ROOT);
        channel = Objects.requireNonNull(channel, "channel");
        evaluatorCompiler = evaluatorCompiler != null ? evaluatorCompiler : EvaluatorCompiler.ALWAYS_FALSE;
    }

    public boolean requiresArg() {
        return !"none".equals(argType);
    }

    public boolean isItemFact() {
        return "item".equals(argType);
    }

    public FoldBitmaskFact withCompiler(EvaluatorCompiler nextCompiler) {
        return new FoldBitmaskFact(id, aliases, labelZh, argType, channel, mutexGroup, nextCompiler);
    }

    public Map<String, Object> toSchemaMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        if (!aliases.isEmpty()) m.put("aliases", aliases);
        m.put("labelZh", labelZh);
        m.put("argType", argType);
        m.put("channel", channel.name().toLowerCase(Locale.ROOT));
        if (mutexGroup != null) m.put("mutexGroup", mutexGroup);
        return m;
    }

    @Override
    public SchemaDescriptor schema() {
        var b = SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_bitmask_fact")
                .owner("aetherweave")
                .summary(labelZh)
                .meta("labelZh", labelZh)
                .meta("argType", argType)
                .meta("channel", channel.name().toLowerCase(Locale.ROOT));
        if (mutexGroup != null) b.meta("mutexGroup", mutexGroup);
        return b.build();
    }
}

package com.aether.weave.api.fold.registry;

import com.aether.config.node.ConfigNode;
import com.aether.registry.SchemaDescriptor;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open target selector definition supporting both entity buffers and block buffers,
 * driving YAML parsing, Spatial Query CSE canonical keys, and condy {@link FoldExec.TargetPopulator} execution.
 */
public record FoldTargetSelector(
        String id,
        List<String> aliases,
        String description,
        boolean spatialQuery,
        boolean producesBlocks,
        TargetParser parser,
        @Nullable TargetCompiler compiler,
        @Nullable FoldExec.TargetPopulator populator
) implements SchemaDescriptor.Described {

    @FunctionalInterface
    public interface TargetParser {
        TargetExpr parse(@Nullable ConfigNode.MapNode map, @Nullable String scalar, TeamFilter team, boolean excludePassive);
    }

    @FunctionalInterface
    public interface TargetCompiler {
        @Nullable Object compile(TargetExpr.Custom expr, Map<String, Double> t1Constants, FoldCompileContext ctx);
    }

    public FoldTargetSelector {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        description = description != null ? description : id;
        Objects.requireNonNull(parser, "parser");
    }

    public static FoldTargetSelector builtinGeometry(
            String id, List<String> aliases, String description, boolean spatialQuery, boolean producesBlocks, TargetParser parser
    ) {
        return new FoldTargetSelector(id, aliases, description, spatialQuery, producesBlocks, parser, null, null);
    }

    public static FoldTargetSelector custom(
            String id,
            List<String> aliases,
            String description,
            boolean spatialQuery,
            boolean producesBlocks,
            TargetParser parser,
            TargetCompiler compiler,
            FoldExec.TargetPopulator populator
    ) {
        return new FoldTargetSelector(id, aliases, description, spatialQuery, producesBlocks,
                parser, Objects.requireNonNull(compiler, "compiler"), Objects.requireNonNull(populator, "populator"));
    }

    public boolean isPopulatorBacked() {
        return populator != null;
    }

    @Override
    public SchemaDescriptor schema() {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_targeter")
                .owner("aetherweave")
                .summary(description)
                .meta("spatialQuery", spatialQuery)
                .meta("producesBlocks", producesBlocks)
                .build();
    }
}

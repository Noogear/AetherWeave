package com.aether.weave.api.fold.registry;

import com.aether.registry.SchemaDescriptor;
import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Open delivery transport definition ({@code instant}, {@code projectile}, {@code zone}, {@code beam},
 * or custom addon deliveries) wired natively into Loom rune patching, Fold lowering, and Hidden Class dispatch.
 */
public record FoldDeliveryType(
        String id,
        List<String> aliases,
        String description,
        DeliveryCompiler compiler,
        FoldExec.DeliveryExecutor executor
) implements SchemaDescriptor.Described {

    @FunctionalInterface
    public interface DeliveryCompiler {
        DeliveryCompiler NOOP = (_, _, _) -> null;

        @Nullable Object compile(WeaveSpecs.DeliverySpec spec, Map<String, Double> t1Constants, FoldCompileContext ctx);
    }

    public FoldDeliveryType {
        id = Objects.requireNonNull(id, "id").trim().toLowerCase(Locale.ROOT).replace('-', '_');
        aliases = aliases != null ? List.copyOf(aliases) : List.of();
        description = description != null ? description : id;
        compiler = compiler != null ? compiler : DeliveryCompiler.NOOP;
        Objects.requireNonNull(executor, "executor");
    }

    public boolean isInstant() {
        return "instant".equals(id);
    }

    @Override
    public SchemaDescriptor schema() {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("weave_delivery")
                .owner("aetherweave")
                .summary(description)
                .build();
    }
}

package com.aether.weave.api.spi;

import com.aether.action.meta.ParamSpec;
import com.aether.registry.SchemaDescriptor;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.ConditionCompiler;
import com.aether.weave.api.spi.StrandRuntime.DeliveryCompiler;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.api.spi.StrandRuntime.TriggerAdapter;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Self-describing metadata and unified open {@link StrandRegistry} shared by built-in primitives,
 * {@code :content}, and third-party {@code aether-extension} addons.
 */
public record PrimitiveMetadata(
        String id,
        Category category,
        String description,
        List<ParamSpec> params,
        @Nullable String shorthandParamKey
) implements SchemaDescriptor.Described {
    public enum Category {
        TRIGGER, CONDITION, COST, MODIFIER, DELIVERY, TARGETER, EFFECT, CUE, MODULE
    }

    public static PrimitiveMetadata of(Category category, String id, String description,
                                       @Nullable String shorthand, ParamKey<?>... keys) {
        return new PrimitiveMetadata(id, category, description,
                java.util.Arrays.stream(keys).map(ParamKey::spec).toList(), shorthand);
    }

    public static final class Builder<C> {
        private final Category category;
        private final String id;
        private final java.util.function.BiFunction<PrimitiveMetadata, C, AutoCloseable> register;
        private String description = "";
        private String shorthand;
        private ParamKey<?>[] keys = {};

        Builder(Category category, String id, java.util.function.BiFunction<PrimitiveMetadata, C, AutoCloseable> register) {
            this.category = category;
            this.id = id;
            this.register = register;
        }

        public Builder<C> describe(String text) { description = text; return this; }
        public Builder<C> params(ParamKey<?>... params) { keys = params.clone(); return this; }
        public Builder<C> shorthand(String key) { shorthand = key; return this; }
        public AutoCloseable bind(C compiler) {
            return register.apply(of(category, id, description, shorthand, keys), compiler);
        }
    }

    public PrimitiveMetadata {
        id = id.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        description = description != null ? description : "";
        params = List.copyOf(params);
        if (shorthandParamKey != null && params.stream().noneMatch(p -> p.key().equals(shorthandParamKey))) {
            throw new IllegalArgumentException("Undeclared shorthand for " + id);
        }
    }

    public static PrimitiveMetadata simple(Category cat, String id, String desc, boolean shorthand) {
        return shorthand ? of(cat, id, desc, "value", ParamKey.string("value", ""))
                : of(cat, id, desc, null);
    }

    @Override
    public SchemaDescriptor schema() {
        var builder = SchemaDescriptor.builder(id)
                .category(category.name().toLowerCase(Locale.ROOT))
                .owner("aetherweave")
                .summary(description)
                .fields(params.stream().map(ParamSpec::toFieldDescriptor).toList());
        if (shorthandParamKey != null) {
            builder.meta("shorthandParamKey", shorthandParamKey);
        }
        return builder.build();
    }

    /**
     * Compile-once public SPI for Tier 3 stateful mechanic kernels mounted inside a YAML skill shell.
     * Binds all parameters, formulas, PAPI tokens, damage types, and sandbox capabilities at compile time
     * for zero-parse execution. Returned {@link CompiledEffect} reports affected count ({@code >0} settles
     * deferred cost; {@code 0} triggers refund-on-miss).
     */
    public interface MechanicModule {
        WeaveKey id();
        PrimitiveMetadata metadata();
        CompiledEffect compile(Map<String, Object> config, CompileContext ctx);
        default void onDisable(UUID playerId) {}
    }

    /**
     * Service provider interface implemented by {@code :content} and third-party {@code aether-extension} addons.
     */
    public interface WeaveContentPack {
        String packId();
        void registerPrimitives(StrandRegistry registry);
        default List<String> defaultYamlResources() { return List.of(); }
    }

    /**
     * Open executable registry binding metadata directly alongside primitive compilers,
     * lazy {@link TriggerAdapter}s, and compile-once Tier 3 {@link MechanicModule} kernels.
     */
    public interface StrandRegistry {
        default Builder<EffectCompiler> effect(String id) {
            return new Builder<>(Category.EFFECT, id, this::registerEffect);
        }
        default Builder<ConditionCompiler> condition(String id) {
            return new Builder<>(Category.CONDITION, id, this::registerCondition);
        }
        default Builder<DeliveryCompiler> delivery(String id) {
            return new Builder<>(Category.DELIVERY, id, this::registerDelivery);
        }
        default Builder<TargeterCompiler> targeter(String id) {
            return new Builder<>(Category.TARGETER, id, this::registerTargeter);
        }
        default Builder<ModifierHandler> modifier(String id) {
            return new Builder<>(Category.MODIFIER, id, this::registerModifier);
        }

        AutoCloseable register(PrimitiveMetadata metadata);
        AutoCloseable registerCondition(PrimitiveMetadata metadata, ConditionCompiler compiler);
        AutoCloseable registerEffect(PrimitiveMetadata metadata, EffectCompiler compiler);
        AutoCloseable registerTargeter(PrimitiveMetadata metadata, TargeterCompiler compiler);
        AutoCloseable registerDelivery(PrimitiveMetadata metadata, DeliveryCompiler compiler);
        AutoCloseable registerModifier(PrimitiveMetadata metadata, ModifierHandler handler);
        AutoCloseable registerTriggerAdapter(TriggerAdapter adapter);
        AutoCloseable registerModule(MechanicModule module);

        @Nullable PrimitiveMetadata find(Category category, String id);
        Collection<PrimitiveMetadata> all(Category category);
        Collection<String> ids(Category category);

        @Nullable ConditionCompiler conditionCompiler(String id);
        @Nullable EffectCompiler effectCompiler(String id);
        @Nullable TargeterCompiler targeterCompiler(String id);
        @Nullable DeliveryCompiler deliveryCompiler(String id);
        @Nullable ModifierHandler modifierHandler(String id);
        Collection<TriggerAdapter> triggerAdapters();

        @Nullable MechanicModule findModule(WeaveKey id);
        Collection<MechanicModule> allModules();

        default int unregisterOwner(String owner) { return 0; }
    }
}

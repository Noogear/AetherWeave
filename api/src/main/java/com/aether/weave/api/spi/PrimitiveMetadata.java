package com.aether.weave.api.spi;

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
        Map<String, ParamSchema> params,
        boolean acceptsScalarShorthand
) {
    public enum Category {
        TRIGGER, CONDITION, COST, MODIFIER, DELIVERY, TARGETER, EFFECT, CUE, MODULE
    }

    public record ParamSchema(
            String type,
            String description,
            boolean required,
            @Nullable Object defaultValue,
            List<String> enumValues
    ) {
        public ParamSchema {
            type = type != null ? type : "string";
            description = description != null ? description : "";
            enumValues = enumValues != null ? List.copyOf(enumValues) : List.of();
        }

        public static ParamSchema of(String type, String desc, boolean required) {
            return new ParamSchema(type, desc, required, null, List.of());
        }

        public static ParamSchema enumOf(String desc, boolean required, String... values) {
            return new ParamSchema("string", desc, required, null, List.of(values));
        }
    }

    public PrimitiveMetadata {
        id = id.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        description = description != null ? description : "";
        params = params != null ? Map.copyOf(params) : Map.of();
    }

    public static PrimitiveMetadata simple(Category cat, String id, String desc, boolean shorthand) {
        return new PrimitiveMetadata(id, cat, desc, Map.of(), shorthand);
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
    }
}

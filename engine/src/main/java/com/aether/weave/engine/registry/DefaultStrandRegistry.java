package com.aether.weave.engine.registry;

import com.aether.registry.RegistrationHandle;
import com.aether.registry.TypeRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.ConditionCompiler;
import com.aether.weave.api.spi.StrandRuntime.DeliveryCompiler;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.api.spi.StrandRuntime.TriggerAdapter;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Thread-safe, hot-reloadable {@link TypeRegistry}-backed unified registry storing self-describing
 * {@link PrimitiveMetadata} alongside executable compilers, lazy {@link TriggerAdapter}s, and
 * Tier 3 {@link MechanicModule} kernels.
 */
public final class DefaultStrandRegistry implements StrandRegistry {

    private static final String DEFAULT_OWNER = "aetherweave";

    private final Map<Category, TypeRegistry<PrimitiveMetadata>> byCategory;
    private final TypeRegistry<ConditionCompiler> conditions = new TypeRegistry<>();
    private final TypeRegistry<EffectCompiler> effects = new TypeRegistry<>();
    private final TypeRegistry<TargeterCompiler> targeters = new TypeRegistry<>();
    private final TypeRegistry<DeliveryCompiler> deliveries = new TypeRegistry<>();
    private final TypeRegistry<ModifierHandler> modifiers = new TypeRegistry<>();
    private final TypeRegistry<TriggerAdapter> triggerAdapters = new TypeRegistry<>();
    private final TypeRegistry<MechanicModule> modules = new TypeRegistry<>();

    public DefaultStrandRegistry() {
        EnumMap<Category, TypeRegistry<PrimitiveMetadata>> map = new EnumMap<>(Category.class);
        for (Category cat : Category.values()) {
            map.put(cat, new TypeRegistry<>());
        }
        this.byCategory = Collections.unmodifiableMap(map);
    }

    public TypeRegistry<PrimitiveMetadata> metadataRegistry(Category category) {
        return byCategory.get(Objects.requireNonNull(category, "category"));
    }

    @Override
    public AutoCloseable register(PrimitiveMetadata metadata) {
        return register(metadata, DEFAULT_OWNER, TypeRegistry.DEFAULT_PRIORITY);
    }

    public RegistrationHandle register(PrimitiveMetadata metadata, String owner, int priority) {
        Objects.requireNonNull(metadata, "metadata");
        return byCategory.get(metadata.category())
                .register(normalize(metadata.id()), metadata, owner, priority, List.of());
    }

    @Override
    public AutoCloseable registerCondition(PrimitiveMetadata metadata, ConditionCompiler compiler) {
        return registerExecutable(metadata, Category.CONDITION, conditions, compiler);
    }

    @Override
    public AutoCloseable registerEffect(PrimitiveMetadata metadata, EffectCompiler compiler) {
        String key = metadata.shorthandParamKey();
        if (key == null || key.equals("value")) return registerExecutable(metadata, Category.EFFECT, effects, compiler);
        Objects.requireNonNull(compiler, "compiler");
        return registerExecutable(metadata, Category.EFFECT, effects, (node, context) -> {
            var params = node.params();
            if (params.size() == 1 && params.get("value") != null) {
                node = new EffectNode(node.id(), node.type(), Map.of(key, params.get("value")),
                        node.targetOverride(), node.children(), node.elseChildren(), node.inlineCues());
            }
            return compiler.compile(node, context);
        });
    }

    @Override
    public AutoCloseable registerTargeter(PrimitiveMetadata metadata, TargeterCompiler compiler) {
        return registerExecutable(metadata, Category.TARGETER, targeters, compiler);
    }

    @Override
    public AutoCloseable registerDelivery(PrimitiveMetadata metadata, DeliveryCompiler compiler) {
        return registerExecutable(metadata, Category.DELIVERY, deliveries, compiler);
    }

    @Override
    public AutoCloseable registerModifier(PrimitiveMetadata metadata, ModifierHandler handler) {
        return registerExecutable(metadata, Category.MODIFIER, modifiers, handler);
    }

    @Override
    public AutoCloseable registerTriggerAdapter(TriggerAdapter adapter) {
        Objects.requireNonNull(adapter, "adapter");
        String id = normalize(adapter.id());
        List<RegistrationHandle> handles = new ArrayList<>(1 + adapter.handledTriggers().size());
        handles.add(triggerAdapters.register(id, adapter, DEFAULT_OWNER, TypeRegistry.DEFAULT_PRIORITY, List.of()));
        for (String trigger : adapter.handledTriggers()) {
            handles.add(register(PrimitiveMetadata.simple(Category.TRIGGER, trigger, "Trigger: " + trigger, false),
                    DEFAULT_OWNER, TypeRegistry.DEFAULT_PRIORITY));
        }
        return RegistrationHandle.composite(handles.toArray(RegistrationHandle[]::new));
    }

    @Override
    public AutoCloseable registerModule(MechanicModule module) {
        Objects.requireNonNull(module, "module");
        String owner = module.id().namespace();
        RegistrationHandle modHandle = modules.register(
                module.id().asString(), module, owner, TypeRegistry.DEFAULT_PRIORITY, List.of());
        RegistrationHandle metaHandle = register(module.metadata(), owner, TypeRegistry.DEFAULT_PRIORITY);
        return RegistrationHandle.composite(modHandle, metaHandle);
    }

    private <T> RegistrationHandle registerExecutable(
            PrimitiveMetadata metadata,
            Category expectedCategory,
            TypeRegistry<T> target,
            T impl
    ) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(impl, "compiler");
        if (metadata.category() != expectedCategory) {
            throw new IllegalArgumentException("Expected category " + expectedCategory + " for '" + metadata.id() + "', got " + metadata.category());
        }
        String id = normalize(metadata.id());
        RegistrationHandle execHandle = target.register(id, impl, DEFAULT_OWNER, TypeRegistry.DEFAULT_PRIORITY, List.of());
        RegistrationHandle metaHandle = register(metadata, DEFAULT_OWNER, TypeRegistry.DEFAULT_PRIORITY);
        return RegistrationHandle.composite(execHandle, metaHandle);
    }

    @Override
    public int unregisterOwner(String owner) {
        int removed = 0;
        for (TypeRegistry<PrimitiveMetadata> bucket : byCategory.values()) {
            removed += bucket.unregisterOwner(owner);
        }
        removed += conditions.unregisterOwner(owner);
        removed += effects.unregisterOwner(owner);
        removed += targeters.unregisterOwner(owner);
        removed += deliveries.unregisterOwner(owner);
        removed += modifiers.unregisterOwner(owner);
        removed += triggerAdapters.unregisterOwner(owner);
        removed += modules.unregisterOwner(owner);
        return removed;
    }

    @Override
    public @Nullable PrimitiveMetadata find(Category category, String id) {
        if (category == null || id == null || id.isBlank()) return null;
        return byCategory.get(category).find(normalize(id)).orElse(null);
    }

    @Override
    public Collection<PrimitiveMetadata> all(Category category) {
        return List.copyOf(byCategory.get(category).values());
    }

    @Override
    public Collection<String> ids(Category category) {
        return List.copyOf(byCategory.get(category).primaryKeys());
    }

    @Override
    public @Nullable ConditionCompiler conditionCompiler(String id) {
        return id == null || id.isBlank() ? null : conditions.find(normalize(id)).orElse(null);
    }

    @Override
    public @Nullable EffectCompiler effectCompiler(String id) {
        return id == null || id.isBlank() ? null : effects.find(normalize(id)).orElse(null);
    }

    @Override
    public @Nullable TargeterCompiler targeterCompiler(String id) {
        return id == null || id.isBlank() ? null : targeters.find(normalize(id)).orElse(null);
    }

    @Override
    public @Nullable DeliveryCompiler deliveryCompiler(String id) {
        return id == null || id.isBlank() ? null : deliveries.find(normalize(id)).orElse(null);
    }

    @Override
    public @Nullable ModifierHandler modifierHandler(String id) {
        return id == null || id.isBlank() ? null : modifiers.find(normalize(id)).orElse(null);
    }

    @Override
    public Collection<TriggerAdapter> triggerAdapters() {
        return List.copyOf(triggerAdapters.values());
    }

    @Override
    public @Nullable MechanicModule findModule(WeaveKey id) {
        return id == null ? null : modules.find(id.asString()).orElse(null);
    }

    @Override
    public Collection<MechanicModule> allModules() {
        return List.copyOf(modules.values());
    }

    public static String normalize(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }
}

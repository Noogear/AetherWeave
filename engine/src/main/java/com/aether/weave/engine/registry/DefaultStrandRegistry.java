package com.aether.weave.engine.registry;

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

import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, hot-reloadable unified registry storing self-describing metadata alongside
 * executable compilers, lazy {@link TriggerAdapter}s, and Tier 3 {@link MechanicModule} kernels.
 */
public final class DefaultStrandRegistry implements StrandRegistry {

    private final Map<Category, ConcurrentHashMap<String, PrimitiveMetadata>> byCategory;
    private final ConcurrentHashMap<String, ConditionCompiler> conditions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EffectCompiler> effects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TargeterCompiler> targeters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DeliveryCompiler> deliveries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ModifierHandler> modifiers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TriggerAdapter> triggerAdapters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<WeaveKey, MechanicModule> modules = new ConcurrentHashMap<>();

    public DefaultStrandRegistry() {
        EnumMap<Category, ConcurrentHashMap<String, PrimitiveMetadata>> map = new EnumMap<>(Category.class);
        for (Category cat : Category.values()) {
            map.put(cat, new ConcurrentHashMap<>());
        }
        this.byCategory = Collections.unmodifiableMap(map);
    }

    @Override
    public AutoCloseable register(PrimitiveMetadata metadata) {
        Objects.requireNonNull(metadata, "metadata");
        String id = normalize(metadata.id());
        ConcurrentHashMap<String, PrimitiveMetadata> bucket = byCategory.get(metadata.category());
        PrimitiveMetadata prev = bucket.put(id, metadata);
        return () -> restoreOrRemove(bucket, id, metadata, prev);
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
        TriggerAdapter prev = triggerAdapters.put(id, adapter);
        List<AutoCloseable> handles = adapter.handledTriggers().stream()
                .map(t -> register(PrimitiveMetadata.simple(Category.TRIGGER, t, "Trigger: " + t, false)))
                .toList();
        return () -> {
            restoreOrRemove(triggerAdapters, id, adapter, prev);
            for (AutoCloseable h : handles) closeQuietly(h);
        };
    }

    @Override
    public AutoCloseable registerModule(MechanicModule module) {
        Objects.requireNonNull(module, "module");
        MechanicModule prev = modules.put(module.id(), module);
        AutoCloseable metaHandle = register(module.metadata());
        return () -> {
            restoreOrRemove(modules, module.id(), module, prev);
            closeQuietly(metaHandle);
        };
    }

    private <T> AutoCloseable registerExecutable(
            PrimitiveMetadata metadata,
            Category expectedCategory,
            ConcurrentHashMap<String, T> map,
            T impl
    ) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(impl, "compiler");
        if (metadata.category() != expectedCategory) {
            throw new IllegalArgumentException("Expected category " + expectedCategory + " for '" + metadata.id() + "', got " + metadata.category());
        }
        String id = normalize(metadata.id());
        T prev = map.put(id, impl);
        AutoCloseable metaHandle = register(metadata);
        return () -> {
            restoreOrRemove(map, id, impl, prev);
            closeQuietly(metaHandle);
        };
    }

    private static <K, V> void restoreOrRemove(ConcurrentHashMap<K, V> map, K key, V current, @Nullable V previous) {
        if (previous != null) {
            map.replace(key, current, previous);
        } else {
            map.remove(key, current);
        }
    }

    private static void closeQuietly(AutoCloseable handle) {
        try {
            handle.close();
        } catch (Exception ignored) {
        }
    }

    @Override
    public @Nullable PrimitiveMetadata find(Category category, String id) {
        if (category == null || id == null || id.isBlank()) return null;
        return byCategory.get(category).get(normalize(id));
    }

    @Override
    public Collection<PrimitiveMetadata> all(Category category) {
        return List.copyOf(byCategory.get(category).values());
    }

    @Override
    public Collection<String> ids(Category category) {
        return List.copyOf(byCategory.get(category).keySet());
    }

    @Override
    public @Nullable ConditionCompiler conditionCompiler(String id) {
        return id == null || id.isBlank() ? null : conditions.get(normalize(id));
    }

    @Override
    public @Nullable EffectCompiler effectCompiler(String id) {
        return id == null || id.isBlank() ? null : effects.get(normalize(id));
    }

    @Override
    public @Nullable TargeterCompiler targeterCompiler(String id) {
        return id == null || id.isBlank() ? null : targeters.get(normalize(id));
    }

    @Override
    public @Nullable DeliveryCompiler deliveryCompiler(String id) {
        return id == null || id.isBlank() ? null : deliveries.get(normalize(id));
    }

    @Override
    public @Nullable ModifierHandler modifierHandler(String id) {
        return id == null || id.isBlank() ? null : modifiers.get(normalize(id));
    }

    @Override
    public Collection<TriggerAdapter> triggerAdapters() {
        return List.copyOf(triggerAdapters.values());
    }

    @Override
    public @Nullable MechanicModule findModule(WeaveKey id) {
        return id == null ? null : modules.get(id);
    }

    @Override
    public Collection<MechanicModule> allModules() {
        return List.copyOf(modules.values());
    }

    public static String normalize(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }
}

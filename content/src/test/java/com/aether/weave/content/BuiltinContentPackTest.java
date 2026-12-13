package com.aether.weave.content;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuiltinContentPackTest {

    @Test
    void manifestListsValidDefaultResources() {
        BuiltinContentPack pack = new BuiltinContentPack();
        List<String> resources = pack.defaultYamlResources();
        assertFalse(resources.isEmpty(), "defaults/manifest.txt must list default YAML resources");
        assertTrue(resources.contains("config.yml"), "config.yml must be included in manifest");
        for (String rel : resources) {
            assertNotNull(pack.getClass().getClassLoader().getResource("defaults/" + rel),
                    "Missing classpath resource for manifest entry: defaults/" + rel);
        }
    }

    @Test
    void registersAllCorePrimitiveCategoriesAndMechanicModules() {
        BuiltinContentPack pack = new BuiltinContentPack();
        Map<Category, Map<String, PrimitiveMetadata>> registered = new EnumMap<>(Category.class);
        for (Category c : Category.values()) {
            registered.put(c, new HashMap<>());
        }
        Map<WeaveKey, MechanicModule> modules = new HashMap<>();
        StrandRegistry fake = new StrandRegistry() {
            @Override public AutoCloseable register(PrimitiveMetadata meta) {
                registered.get(meta.category()).put(meta.id(), meta);
                return () -> {};
            }
            @Override public AutoCloseable registerCondition(PrimitiveMetadata m, StrandRuntime.ConditionCompiler c) { return register(m); }
            @Override public AutoCloseable registerEffect(PrimitiveMetadata m, StrandRuntime.EffectCompiler c) { return register(m); }
            @Override public AutoCloseable registerTargeter(PrimitiveMetadata m, StrandRuntime.TargeterCompiler c) { return register(m); }
            @Override public AutoCloseable registerDelivery(PrimitiveMetadata m, StrandRuntime.DeliveryCompiler c) { return register(m); }
            @Override public AutoCloseable registerModifier(PrimitiveMetadata m, StrandRuntime.ModifierHandler h) { return register(m); }
            @Override public AutoCloseable registerTriggerAdapter(StrandRuntime.TriggerAdapter a) { return () -> {}; }
            @Override public AutoCloseable registerModule(MechanicModule module) {
                modules.put(module.id(), module);
                return register(module.metadata());
            }
            @Override public PrimitiveMetadata find(Category cat, String id) { return registered.get(cat).get(id); }
            @Override public Collection<PrimitiveMetadata> all(Category cat) { return registered.get(cat).values(); }
            @Override public Collection<String> ids(Category cat) { return registered.get(cat).keySet(); }
            @Override public StrandRuntime.ConditionCompiler conditionCompiler(String id) { return null; }
            @Override public StrandRuntime.EffectCompiler effectCompiler(String id) { return null; }
            @Override public StrandRuntime.TargeterCompiler targeterCompiler(String id) { return null; }
            @Override public StrandRuntime.DeliveryCompiler deliveryCompiler(String id) { return null; }
            @Override public StrandRuntime.ModifierHandler modifierHandler(String id) { return null; }
            @Override public Collection<StrandRuntime.TriggerAdapter> triggerAdapters() { return List.of(); }
            @Override public MechanicModule findModule(WeaveKey id) { return modules.get(id); }
            @Override public Collection<MechanicModule> allModules() { return modules.values(); }
        };
        pack.registerPrimitives(fake);
        assertFalse(registered.get(Category.TRIGGER).isEmpty(), "Triggers must be registered");
        assertFalse(registered.get(Category.CONDITION).isEmpty(), "Conditions must be registered");
        assertFalse(registered.get(Category.DELIVERY).isEmpty(), "Deliveries must be registered");
        assertFalse(registered.get(Category.TARGETER).isEmpty(), "Targeters must be registered");
        assertFalse(registered.get(Category.EFFECT).isEmpty(), "Effects must be registered");
        assertFalse(modules.isEmpty(), "Tier 3 MechanicModules must be registered");
    }
}

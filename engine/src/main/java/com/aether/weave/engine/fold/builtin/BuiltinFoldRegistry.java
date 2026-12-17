package com.aether.weave.engine.fold.builtin;

import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;

import java.util.Collection;

/**
 * Factory assembling a standard {@link FoldRegistry} populated with all built-in headless actions,
 * metrics, entity checks, bitmask facts, event modifiers, profile predicates, target selectors,
 * deliveries, and ordered Studio step schemas.
 */
public final class BuiltinFoldRegistry {

    private static final FoldRegistry SHARED_DEFAULTS = createDefault();

    private BuiltinFoldRegistry() {}

    /** Returns an immutable-by-convention shared default registry for headless parsing/compilation. */
    public static FoldRegistry sharedDefaults() {
        return SHARED_DEFAULTS;
    }

    /** Creates a fresh mutable {@link FoldRegistry} pre-populated with all built-in headless defaults. */
    public static FoldRegistry createDefault() {
        FoldRegistry registry = new FoldRegistry();
        installDefaults(registry);
        return registry;
    }

    /** Installs all built-in headless defaults into {@code registry} in exact deterministic Studio order. */
    public static void installDefaults(FoldRegistry registry) {
        BuiltinMetrics.registerAll(registry);
        BuiltinFoldPrimitives.registerAll(registry);

        // Register actions & structural step schemas in exact AetherStudio ordering
        BuiltinCombatActions.registerAll(registry);
        BuiltinMotionAndTagActions.registerAll(registry);
        BuiltinStructuralStepSchemas.registerAuraSchemas(registry);
        BuiltinStateWriteAction.registerAll(registry);
        BuiltinAnchorAndSignalActions.registerAnchorAndSignal(registry);
        BuiltinStructuralStepSchemas.registerVarSchemas(registry);
        BuiltinAnchorAndSignalActions.registerModuleAndFallbacks(registry);
        BuiltinStructuralStepSchemas.registerViewAndPatchSchemas(registry);
    }

    /** Adapts and registers Tier-3 {@link MechanicModule}s into {@code registry} via {@link ModuleActionAdapter}. */
    public static void registerModules(FoldRegistry registry, Collection<MechanicModule> modules, String owner) {
        for (MechanicModule mod : modules) {
            registry.registerAction(new ModuleActionAdapter(mod), owner, FoldRegistry.PRIORITY_HEADLESS);
        }
    }
}

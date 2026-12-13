package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;

/**
 * Registers every built-in executable strand primitive through the exact same public
 * {@link StrandRegistry} contract exposed to third-party addons.
 */
public final class BuiltinPrimitives {

    private BuiltinPrimitives() {}

    public static void registerAll(StrandRegistry registry) {
        registerManaged(registry);
    }

    public static CombatEffects registerManaged(StrandRegistry registry) {
        BuiltinConditions.registerAll(registry);
        BuiltinTargeters.registerAll(registry);
        BuiltinDeliveries.registerAll(registry);
        BuiltinModifiers.registerAll(registry);
        ControlFlowEffects.registerAll(registry);
        CombatEffects combatEffects = CombatEffects.createAndRegister(registry);
        MovementEffects.registerAll(registry);
        BlockEffects.registerAll(registry);
        UtilityEffects.registerAll(registry);
        return combatEffects;
    }
}

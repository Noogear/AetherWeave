package com.aether.weave.plugin.content;

import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import com.aether.weave.plugin.mechanic.action.TriggerSkillAction;
import com.aether.weave.plugin.mechanic.action.block.BlockAtomicActions;
import com.aether.weave.plugin.mechanic.action.combat.CombatForceAtomicActions;
import com.aether.weave.plugin.mechanic.action.combat.CombatStatusAtomicActions;
import com.aether.weave.plugin.mechanic.action.movement.MovementAtomicActions;
import com.aether.weave.plugin.mechanic.action.utility.PlayerEconomyAndHudAtomicActions;
import com.aether.weave.plugin.mechanic.action.utility.PotionAndTagAtomicActions;
import com.aether.weave.plugin.mechanic.action.world.WorldAndSandboxAtomicActions;
import com.aether.weave.plugin.mechanic.bitmask.PaperBitmaskFacts;
import com.aether.weave.plugin.mechanic.check.PaperEntityChecks;
import com.aether.weave.plugin.mechanic.delivery.BeamDelivery;
import com.aether.weave.plugin.mechanic.delivery.ProjectileDelivery;
import com.aether.weave.plugin.mechanic.delivery.ZoneDelivery;
import com.aether.weave.plugin.mechanic.metric.PaperMetrics;
import com.aether.weave.plugin.mechanic.modifier.PaperEventModifiers;
import com.aether.weave.plugin.mechanic.targeter.PaperTargetSelectors;

/**
 * Single authoritative Paper + Core registry bootstrap populating both the open {@link FoldRegistry}
 * and {@link StrandRegistry} (shared by runtime boot, Studio schema export, and integration tests).
 */
public final class FoldRegistryBootstrap {

    private FoldRegistryBootstrap() {}

    public static void registerPaperDefaults(FoldRegistry foldRegistry, StrandRegistry strandRegistry) {
        registerPaperDefaults(foldRegistry, strandRegistry, new BuiltinContentPack());
    }

    public static void registerPaperDefaults(
            FoldRegistry foldRegistry,
            StrandRegistry strandRegistry,
            BuiltinContentPack builtinPack
    ) {
        // 1. Headless Fold defaults + built-in content pack primitives & 16 Tier-3 MechanicModules
        BuiltinFoldRegistry.installDefaults(foldRegistry);
        builtinPack.registerPrimitives(strandRegistry);
        BuiltinFoldRegistry.registerModules(foldRegistry, strandRegistry.allModules(), "aetherweave:core");

        // 2. Paper-native Fold overrides (PRIORITY_PAPER) + first-class Paper actions/selectors/deliveries
        PaperMetrics.registerAll(foldRegistry);
        PaperBitmaskFacts.registerAll(foldRegistry);
        PaperEventModifiers.registerAll(foldRegistry);
        PaperEntityChecks.registerAll(foldRegistry);
        PaperTargetSelectors.registerAll(foldRegistry);
        ProjectileDelivery.register(foldRegistry);
        ZoneDelivery.register(foldRegistry);
        BeamDelivery.register(foldRegistry);
        foldRegistry.registerAction(new TriggerSkillAction(), "aetherweave:paper", FoldRegistry.PRIORITY_PAPER);

        // 3. Non-Fold atomic SPI effects
        CombatStatusAtomicActions.registerAll(strandRegistry);
        CombatForceAtomicActions.registerAll(strandRegistry);
        BlockAtomicActions.registerAll(strandRegistry);
        MovementAtomicActions.registerAll(strandRegistry);
        PotionAndTagAtomicActions.registerAll(strandRegistry);
        WorldAndSandboxAtomicActions.registerAll(strandRegistry);
        PlayerEconomyAndHudAtomicActions.registerAll(strandRegistry);
    }
}

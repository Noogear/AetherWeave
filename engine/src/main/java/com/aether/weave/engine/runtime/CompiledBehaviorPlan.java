package com.aether.weave.engine.runtime;

import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.CompiledDelivery;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;
import com.aether.weave.engine.compile.PapiBinding.CompiledPapiSlot;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.function.ToIntFunction;

/**
 * Fully specialized, immutable hot-path execution plan attached to each {@link CompiledPlayerWeave.BoundBehavior}.
 * Pre-compiles formulas, PAPI slots, cues, modules, item-cost templates, and fused execution body so runtime
 * dispatch skips every unused pipeline stage.
 */
public record CompiledBehaviorPlan(
        String behaviorKey,
        @Nullable String cooldownKey,
        BoundNumber cooldownTicks,
        BoundNumber countEvery,
        int charges,
        boolean hasCooldown,
        boolean hasCost,
        boolean hasAntiAbuse,
        boolean alwaysFalse,
        boolean hasBody,
        boolean fastDirect,
        boolean emitSkillCast,
        CompiledCondition[] when,
        CompiledCondition[] armWhen,
        ResourceCost[] resourceCosts,
        ItemCost[] itemCosts,
        BoundNumber healthCost,
        BoundNumber foodCost,
        BoundNumber expCost,
        CompiledModifier[] modifiers,
        CompiledDelivery delivery,
        CompiledTargeter targeter,
        CompiledEffect[] effects,
        CompiledEffect[] afterEffects,
        CompiledEffect[] onStart,
        CompiledEffect[] onTick,
        CompiledEffect[] onStop,
        CompiledEffect[] onCancel,
        @Nullable CompiledEffect compiledModule,
        CompiledCueBatch compiledCues,
        CompiledPapiSlot[] papiSlots,
        ToIntFunction<InvocationContext> fusedBody
) {
    public record ResourceCost(int slot, String resourceId, BoundNumber amount) {}

    public record ItemCost(Material material, int amount, @Nullable ItemStack unitTemplate, @Nullable ItemStack removeTemplate) {
        public ItemStack unit() {
            return unitTemplate != null ? unitTemplate : new ItemStack(material, 1);
        }
        public ItemStack stackToRemove() {
            return removeTemplate != null ? removeTemplate.clone() : new ItemStack(material, amount);
        }
    }

    public record CompiledModifier(
            CompiledCondition[] when,
            ModifierOp op,
            BoundNumber value,
            ModifierHandler handler
    ) {}
}

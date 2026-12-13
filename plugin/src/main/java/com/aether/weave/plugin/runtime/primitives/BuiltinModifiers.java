package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;

/**
 * Registers all built-in event-value modifier handlers directly into {@link StrandRegistry}.
 */
public final class BuiltinModifiers {

    private BuiltinModifiers() {}

    public static void registerAll(StrandRegistry reg) {
        bind(reg, "cancel", "Cancel the underlying Bukkit event", (ctx, _, v) -> ctx.setCancelled(v != 0.0));
        bind(reg, "prevent_death", "Prevent lethal damage on death_prevent", (ctx, _, v) -> ctx.setPreventDeath(v != 0.0));
        bind(reg, "damage", "Modify event damage scalar", (ctx, op, v) -> ctx.setEventDamage(Math.max(0.0, op.apply(ctx.eventDamage(), v))));
        bind(reg, "item_damage", "Modify item durability loss", (ctx, op, v) -> ctx.setItemDamageMod(Math.max(0.0, op.apply(ctx.itemDamageMod(), v))));
        bind(reg, "exp", "Modify dropped/gained experience", (ctx, op, v) -> ctx.setExpMod(Math.max(0.0, op.apply(ctx.expMod(), v))));
        bind(reg, "food", "Modify hunger/food value", (ctx, op, v) -> ctx.setFoodMod(Math.max(0.0, op.apply(ctx.foodMod(), v))));
        bind(reg, "anvil_cost", "Modify anvil repair level cost", (ctx, op, v) -> ctx.setAnvilCostMod(Math.max(0.0, op.apply(ctx.anvilCostMod(), v))));
        bind(reg, "anvil_max_cost", "Modify anvil maximum repair level cap", (ctx, op, v) -> {
            double base = ctx.anvilMaxCost() > 0.0 ? ctx.anvilMaxCost() : 40.0;
            ctx.setAnvilMaxCost(Math.max(1.0, op.apply(base, v)));
        });
        bind(reg, "anvil_material_repair", "Extra durability restore ratio for anvil raw-material repairs", (ctx, op, v) ->
                ctx.setAnvilMaterialRepair(Math.max(0.0, Math.min(1.0, op.apply(ctx.anvilMaterialRepair(), v)))));
        bind(reg, "absorption_damage", "Scale only the damage segment absorbed by golden hearts", (ctx, op, v) -> {
            double abs = ctx.actor() != null ? ctx.actor().getAbsorptionAmount() : 0.0;
            ctx.setEventDamage(scaleAbsorptionDamage(ctx.eventDamage(), abs, op, v));
        });
        bind(reg, "lapis_refund", "Chance to refund enchanting lapis lazuli", (ctx, _, v) -> ctx.setLapisRefundChance(v));
        bind(reg, "potion_duration", "Scale potion effect duration multiplier", (ctx, op, v) -> ctx.setPotionDurationMult(op.apply(ctx.potionDurationMult(), v)));
    }

    /** Scales strictly the portion of {@code eventDamage} absorbed by golden hearts, leaving overflow untouched. */
    public static double scaleAbsorptionDamage(double eventDamage, double absorption, ModifierOp op, double value) {
        if (eventDamage <= 0.0 || absorption <= 0.0) return eventDamage;
        double absorbed = Math.min(absorption, eventDamage);
        double overflow = eventDamage - absorbed;
        double scaledAbsorbed = Math.max(0.0, op.apply(absorbed, value));
        return Math.max(0.0, overflow + scaledAbsorbed);
    }

    private static void bind(StrandRegistry reg, String id, String desc, ModifierHandler handler) {
        reg.registerModifier(PrimitiveMetadata.simple(Category.MODIFIER, id, desc, true), handler);
    }
}

package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;

/**
 * Registers all built-in event-value modifier handlers directly into {@link StrandRegistry}.
 */
public final class BuiltinModifiers {

    private BuiltinModifiers() {}

    public static void registerAll(StrandRegistry reg) {
        reg.modifier("cancel").describe("Cancel the underlying Bukkit event")
                .params(ParamKey.raw("value", ParamType.BOOLEAN)).shorthand("value")
                .bind((ctx, _, v) -> ctx.setCancelled(v != 0.0));
        reg.modifier("prevent_death").describe("Prevent lethal damage on death_prevent")
                .params(ParamKey.raw("value", ParamType.BOOLEAN)).shorthand("value")
                .bind((ctx, _, v) -> ctx.setPreventDeath(v != 0.0));
        reg.modifier("damage").describe("Modify event damage scalar")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setEventDamage(Math.max(0.0, op.apply(ctx.eventDamage(), v))));
        reg.modifier("item_damage").describe("Modify item durability loss")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setItemDamageMod(Math.max(0.0, op.apply(ctx.itemDamageMod(), v))));
        reg.modifier("exp").describe("Modify dropped/gained experience")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setExpMod(Math.max(0.0, op.apply(ctx.expMod(), v))));
        reg.modifier("food").describe("Modify hunger/food value")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setFoodMod(Math.max(0.0, op.apply(ctx.foodMod(), v))));
        reg.modifier("anvil_cost").describe("Modify anvil repair level cost")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setAnvilCostMod(Math.max(0.0, op.apply(ctx.anvilCostMod(), v))));
        reg.modifier("anvil_max_cost").describe("Modify anvil maximum repair level cap")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> {
            double base = ctx.anvilMaxCost() > 0.0 ? ctx.anvilMaxCost() : 40.0;
            ctx.setAnvilMaxCost(Math.max(1.0, op.apply(base, v)));
        });
        reg.modifier("anvil_material_repair").describe("Extra durability restore ratio for anvil raw-material repairs")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) ->
                ctx.setAnvilMaterialRepair(Math.max(0.0, Math.min(1.0, op.apply(ctx.anvilMaterialRepair(), v)))));
        reg.modifier("absorption_damage").describe("Scale only the damage segment absorbed by golden hearts")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> {
            double abs = ctx.actor() != null ? ctx.actor().getAbsorptionAmount() : 0.0;
            ctx.setEventDamage(scaleAbsorptionDamage(ctx.eventDamage(), abs, op, v));
        });
        reg.modifier("lapis_refund").describe("Chance to refund enchanting lapis lazuli")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, _, v) -> ctx.setLapisRefundChance(v));
        reg.modifier("potion_duration").describe("Scale potion effect duration multiplier")
                .params(ParamKey.raw("value", ParamType.FORMULA)).shorthand("value")
                .bind((ctx, op, v) -> ctx.setPotionDurationMult(op.apply(ctx.potionDurationMult(), v)));
    }

    /** Scales strictly the portion of {@code eventDamage} absorbed by golden hearts, leaving overflow untouched. */
    public static double scaleAbsorptionDamage(double eventDamage, double absorption, ModifierOp op, double value) {
        if (eventDamage <= 0.0 || absorption <= 0.0) return eventDamage;
        double absorbed = Math.min(absorption, eventDamage);
        double overflow = eventDamage - absorbed;
        double scaledAbsorbed = Math.max(0.0, op.apply(absorbed, value));
        return Math.max(0.0, overflow + scaledAbsorbed);
    }

}

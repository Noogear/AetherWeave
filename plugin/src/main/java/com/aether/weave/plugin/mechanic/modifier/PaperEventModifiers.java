package com.aether.weave.plugin.mechanic.modifier;

import com.aether.weave.api.fold.registry.FoldEventModifier;
import com.aether.weave.api.fold.registry.FoldExec.EventModifierApplier;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.plugin.fold.PaperContextView;
import org.bukkit.entity.Player;

import java.util.List;

/**
 * Registers Paper-native zero-switch {@link FoldEventModifier} appliers (plus {@code absorption_damage}
 * migrated from deleted {@code BuiltinModifiers}) into {@link FoldRegistry} at {@link FoldRegistry#PRIORITY_PAPER}.
 */
public final class PaperEventModifiers {

    private static final String OWNER = "aetherweave:paper";

    private PaperEventModifiers() {}

    public static void registerAll(FoldRegistry reg) {
        override(reg, "damage", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            p.payload().eventDamage = Math.max(0.0, applyOp(p.payload().eventDamage, op, v));
            p.recordAction();
        });
        override(reg, "item_damage", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            double cur = p.payload().itemDamageMod < 0 ? 1.0 : p.payload().itemDamageMod;
            p.payload().itemDamageMod = Math.max(0.0, applyOp(cur, op, v));
            p.recordAction();
        });
        override(reg, "exp", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            double cur = p.payload().expMod < 0 ? 1.0 : p.payload().expMod;
            p.payload().expMod = Math.max(0.0, applyOp(cur, op, v));
            p.recordAction();
        });
        override(reg, "food", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            double cur = p.payload().foodMod < 0 ? 1.0 : p.payload().foodMod;
            p.payload().foodMod = Math.max(0.0, applyOp(cur, op, v));
            p.recordAction();
        });
        override(reg, "anvil_cost", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            double cur = p.payload().anvilCostMod < 0 ? 1.0 : p.payload().anvilCostMod;
            p.payload().anvilCostMod = Math.max(0.0, applyOp(cur, op, v));
            p.recordAction();
        });
        override(reg, "anvil_max_cost", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            double base = p.payload().anvilMaxCost > 0.0 ? p.payload().anvilMaxCost : 40.0;
            p.payload().anvilMaxCost = Math.max(1.0, applyOp(base, op, v));
            p.recordAction();
        });
        override(reg, "anvil_material_repair", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            p.payload().anvilMaterialRepair = Math.max(0.0, Math.min(1.0, applyOp(p.payload().anvilMaterialRepair, op, v)));
            p.recordAction();
        });
        override(reg, "lapis_refund", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            p.payload().lapisRefundChance = Math.min(1.0, Math.max(0.0, applyOp(p.payload().lapisRefundChance, op, v)));
            p.recordAction();
        });
        override(reg, "potion_duration", (ctx, op, v) -> {
            PaperContextView p = v(ctx);
            p.payload().potionDurationMult = applyOp(p.payload().potionDurationMult, op, v);
            p.recordAction();
        });
        override(reg, "cancel", (ctx, _, v) -> {
            PaperContextView p = v(ctx);
            p.payload().cancelled = v > 0.0;
            p.recordAction();
        });
        override(reg, "prevent_death", (ctx, _, v) -> {
            PaperContextView p = v(ctx);
            p.payload().preventDeath = v > 0.0;
            p.recordAction();
        });
        override(reg, "preserve_exp", (ctx, _, v) -> {
            PaperContextView p = v(ctx);
            p.payload().preserveExp = v > 0.0;
            p.recordAction();
        });
        override(reg, "auto_smelt", (ctx, _, v) -> {
            PaperContextView p = v(ctx);
            p.payload().autoSmelt = v > 0.0;
            p.recordAction();
        });
        override(reg, "drop_to_inventory", (ctx, _, v) -> {
            PaperContextView p = v(ctx);
            p.payload().dropToInventory = v > 0.0;
            p.recordAction();
        });

        // Migrated from deleted BuiltinModifiers: scales strictly the golden-heart absorption segment
        reg.registerEventModifier(new FoldEventModifier(
                "absorption_damage", List.of(), "护盾吸收段伤害",
                FoldEventModifier.ValueKind.FORMULA, "mul", "0.5",
                (ctx, opOrd, val) -> {
                    PaperContextView p = v(ctx);
                    Player actor = p.actor();
                    double absorption = actor != null ? actor.getAbsorptionAmount() : 0.0;
                    p.payload().eventDamage = scaleAbsorptionDamage(p.payload().eventDamage, absorption, opOf(opOrd), val);
                    p.recordAction();
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    /** Scales strictly the portion of {@code eventDamage} absorbed by {@code absorption} hearts. */
    public static double scaleAbsorptionDamage(double eventDamage, double absorption, ModifierOp op, double value) {
        if (eventDamage <= 0.0 || absorption <= 0.0) return eventDamage;
        double absorbed = Math.min(absorption, eventDamage);
        double overflow = eventDamage - absorbed;
        double scaledAbsorbed = Math.max(0.0, op.apply(absorbed, value));
        return Math.max(0.0, overflow + scaledAbsorbed);
    }

    private static void override(FoldRegistry reg, String id, EventModifierApplier applier) {
        FoldEventModifier base = reg.eventModifier(id);
        if (base == null) return;
        reg.registerEventModifier(base.withApplier(applier), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static ModifierOp opOf(int opOrd) {
        ModifierOp[] vals = ModifierOp.values();
        return vals[Math.max(0, Math.min(vals.length - 1, opOrd))];
    }

    private static double applyOp(double cur, int opOrd, double v) {
        return switch (opOf(opOrd)) {
            case ADD -> cur + v;
            case SUB -> Math.max(0.0, cur - v);
            case MUL -> Math.max(0.0, cur * v);
            case SET -> v;
        };
    }

    private static PaperContextView v(Object ctx) {
        return (PaperContextView) ctx;
    }
}

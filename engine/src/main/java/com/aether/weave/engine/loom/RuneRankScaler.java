package com.aether.weave.engine.loom;

import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Scales a Rune ({@link AugmentDefinition}) deterministically by its virtual catalog Rank (Lv.1..Lv.5)
 * and optional Loom {@code OVERLOAD} anchor bonus (+20% beneficial power).
 *
 * <p>Higher ranks amplify beneficial stats (damage/radius/duration/CD-reduction/cost-reduction/splits/chains)
 * while softening trade-off penalties (extra cost/cooldown/damage trade-off).
 */
public final class RuneRankScaler {

    public static final double OVERLOAD_BONUS_MULTIPLIER = 1.20;
    private static final double PENALTY_REDUCTION_PER_RANK = 0.10;

    private RuneRankScaler() {}

    public static AugmentDefinition scale(AugmentDefinition base, int rank, boolean overloaded) {
        int r = Math.max(1, Math.min(5, rank));
        if (r == 1 && !overloaded) return base;

        double benefitScale = (1.0 + (r - 1) * base.rankScalePerLevel()) * (overloaded ? OVERLOAD_BONUS_MULTIPLIER : 1.0);
        double penaltyScale = Math.max(0.50, 1.0 - (r - 1) * PENALTY_REDUCTION_PER_RANK);

        Map<String, Double> scaledMults = new LinkedHashMap<>(base.multipliers().size());
        for (var e : base.multipliers().entrySet()) {
            String k = e.getKey();
            double v = e.getValue();
            double next = switch (k) {
                case "damage_multiplier", "radius_multiplier", "duration_multiplier" ->
                        v >= 1.0
                                ? 1.0 + (v - 1.0) * benefitScale
                                : Math.max(0.25, 1.0 - (1.0 - v) * penaltyScale);
                case "cost_multiplier", "cooldown_multiplier" ->
                        v <= 1.0
                                ? Math.max(0.25, 1.0 - (1.0 - v) * benefitScale)
                                : 1.0 + (v - 1.0) * penaltyScale;
                case "charge_bonus" -> v > 0.0 ? v + (r >= 4 ? 1.0 : 0.0) : v;
                default -> v;
            };
            scaledMults.put(k, round4(next));
        }

        Map<String, Object> scaledRewrite = new LinkedHashMap<>(base.targetRewrite());
        int discreteBonus = (r >= 5 ? 2 : (r >= 3 ? 1 : 0)) + (overloaded ? 1 : 0);
        if (discreteBonus > 0) {
            bumpInt(scaledRewrite, "chain_entities", discreteBonus);
            bumpInt(scaledRewrite, "chain", discreteBonus);
            bumpInt(scaledRewrite, "split_projectile", discreteBonus);
            bumpInt(scaledRewrite, "split", discreteBonus);
            bumpInt(scaledRewrite, "pierce", discreteBonus);
        }
        if (scaledRewrite.get("echo_power") instanceof Number n) {
            scaledRewrite.put("echo_power", round4(Math.min(1.0, n.doubleValue() * benefitScale)));
        }

        double scaledConvert = base.convertDamageType() != null
                ? Math.min(1.0, base.convertRatio() * (1.0 + (r - 1) * 0.05))
                : base.convertRatio();

        return new AugmentDefinition(
                base.id(), base.display(), base.compatibleTags(), base.incompatibleTags(),
                base.uniqueGroup(), scaledMults, scaledRewrite, base.convertDamageType(),
                scaledConvert, base.appendEffects(), base.overrideCues(), base.appendCues(),
                base.sourcePath(), base.unlockRule(), base.rarity(), base.topology(),
                base.loadCost(), base.rankScalePerLevel(), base.itemId()
        );
    }

    private static void bumpInt(Map<String, Object> map, String key, int delta) {
        Object raw = map.get(key);
        if (raw instanceof Number n && n.intValue() > 0) {
            map.put(key, n.intValue() + delta);
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}

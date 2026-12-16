package com.aether.weave.engine.augment;

import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.runtime.tag.HierarchicalTag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compile-time player weave-socket transformer (ADR-02).
 *
 * <p>Applies the 5 standard augment transformation classes once when building
 * {@code CompiledPlayerWeave} so the combat/event hot path performs zero {@code hasAugment} checks:
 * <ol>
 *   <li>Formula multipliers ({@code cost}, {@code cooldown}, {@code damage}, {@code radius}, {@code duration}, {@code charge_bonus})</li>
 *   <li>Targeter / delivery rewrites ({@code chain_entities}, {@code split_projectile}, {@code expand_aoe}, {@code pierce}, {@code homing}, {@code pull_to_center})</li>
 *   <li>Element &amp; tag conversion ({@code convert-damage-type})</li>
 *   <li>Additional effect injection ({@code append-effects} and {@code echo} delayed recast)</li>
 *   <li>VFX/SFX skin override or append ({@code override-cues} / {@code append-cues})</li>
 * </ol>
 */
public final class AugmentCompiler {

    public record CompatibilityResult(boolean compatible, @Nullable String reasonKey, Map<String, String> params) {
        public static final CompatibilityResult OK = new CompatibilityResult(true, null, Map.of());
        public static CompatibilityResult fail(String key, Map<String, String> params) {
            return new CompatibilityResult(false, key, params != null ? Map.copyOf(params) : Map.of());
        }
    }

    public record TransformedSummary(
            double damageMultiplier,
            double costMultiplier,
            double cooldownMultiplier,
            double radiusMultiplier,
            double durationMultiplier,
            int chargeBonus,
            @Nullable String convertedElement,
            double convertRatio,
            int chainBounces,
            int splitProjectiles,
            int pierceBonus,
            boolean homing,
            boolean expandAoe,
            long echoDelayTicks,
            double echoPower
    ) {
        public static final TransformedSummary IDENTITY = new TransformedSummary(
                1.0, 1.0, 1.0, 1.0, 1.0, 0, null, 1.0, 0, 0, 0, false, false, 0L, 0.0
        );
    }

    @FunctionalInterface
    public interface BehaviorTransformer {
        BehaviorSpec transform(BehaviorSpec base, AugmentDefinition augment);
    }

    private AugmentCompiler() {}

    /** Validates tag compatibility and {@code unique-group} exclusivity before socketing an augment. */
    public static CompatibilityResult checkCompatible(
            SkillDefinition skill,
            AugmentDefinition candidate,
            List<AugmentDefinition> alreadySocketed
    ) {
        Set<HierarchicalTag> skillTags = skill.tags();
        // Every required compatible-tag must be matched by at least one skill tag (prefix hierarchy)
        for (HierarchicalTag req : candidate.compatibleTags()) {
            boolean matched = false;
            for (HierarchicalTag st : skillTags) {
                if (st.matches(req)) { matched = true; break; }
            }
            if (!matched) {
                return CompatibilityResult.fail("augment.incompatible-tag", Map.of("tag", req.value()));
            }
        }
        for (HierarchicalTag ban : candidate.incompatibleTags()) {
            for (HierarchicalTag st : skillTags) {
                if (st.matches(ban)) {
                    return CompatibilityResult.fail("augment.forbidden-tag", Map.of("tag", ban.value()));
                }
            }
        }
        for (AugmentDefinition existing : alreadySocketed) {
            if (existing.id().equals(candidate.id())) {
                return CompatibilityResult.fail("augment.duplicate", Map.of("augment", candidate.display().name()));
            }
            if (candidate.uniqueGroup() != null && !candidate.uniqueGroup().isBlank()
                    && candidate.uniqueGroup().equalsIgnoreCase(existing.uniqueGroup())) {
                return CompatibilityResult.fail("augment.unique-group", Map.of("group", candidate.uniqueGroup()));
            }
        }
        return CompatibilityResult.OK;
    }

    /** Computes combined numeric/rewrite summary of an ordered list of socketed augments (for UI &amp; preview). */
    public static TransformedSummary summarize(List<AugmentDefinition> augments, boolean costPenaltyReduced) {
        return summarize(augments, costPenaltyReduced, 0.8);
    }

    public static TransformedSummary summarize(List<AugmentDefinition> augments, boolean costPenaltyReduced, double discountFactor) {
        if (augments == null || augments.isEmpty()) return TransformedSummary.IDENTITY;
        double dmg = 1.0, cost = 1.0, cd = 1.0, rad = 1.0, dur = 1.0;
        int charges = 0, chain = 0, split = 0, pierce = 0;
        boolean homing = false, expandAoe = false;
        long echoDelay = 0L;
        double echoPower = 0.0;
        String element = null;
        double convRatio = 1.0;

        for (AugmentDefinition a : augments) {
            Map<String, Double> m = a.multipliers();
            dmg *= m.getOrDefault("damage_multiplier", 1.0);
            double rawCost = m.getOrDefault("cost_multiplier", 1.0);
            if (costPenaltyReduced && rawCost > 1.0) {
                rawCost = 1.0 + (rawCost - 1.0) * discountFactor;
            }
            cost *= rawCost;
            cd *= m.getOrDefault("cooldown_multiplier", 1.0);
            rad *= m.getOrDefault("radius_multiplier", 1.0);
            dur *= m.getOrDefault("duration_multiplier", 1.0);
            charges += (int) Math.round(m.getOrDefault("charge_bonus", 0.0));

            if (a.convertDamageType() != null && !a.convertDamageType().isBlank()) {
                element = a.convertDamageType().trim().toLowerCase(java.util.Locale.ROOT);
                convRatio = a.convertRatio();
            }
            Map<String, Object> rw = a.targetRewrite();
            chain += intParam(rw, "chain_entities", intParam(rw, "chain", 0));
            split += intParam(rw, "split_projectile", intParam(rw, "split", 0));
            pierce += intParam(rw, "pierce", 0);
            if (boolParam(rw, "homing")) homing = true;
            if (boolParam(rw, "expand_aoe")) expandAoe = true;
            if (rw.containsKey("echo_delay_ticks") || rw.containsKey("echo_power")) {
                echoDelay = Math.max(1L, intParam(rw, "echo_delay_ticks", 6));
                echoPower = Math.max(echoPower, doubleParam(rw, "echo_power", 0.45));
            }
        }
        return new TransformedSummary(
                dmg, cost, cd, rad, dur, charges, element, convRatio,
                chain, split, pierce, homing, expandAoe, echoDelay, echoPower
        );
    }

    /** Rewrites a {@link BehaviorSpec} at compile time with all socketed augments. */
    public static BehaviorSpec applyAll(BehaviorSpec base, List<AugmentDefinition> augments, boolean costPenaltyReduced) {
        return applyAll(base, augments, costPenaltyReduced, 0.80);
    }

    /** Rewrites a {@link BehaviorSpec} at compile time using a configurable synergy penalty discount factor. */
    public static BehaviorSpec applyAll(
            BehaviorSpec base,
            List<AugmentDefinition> augments,
            boolean costPenaltyReduced,
            double discountFactor
    ) {
        if (augments == null || augments.isEmpty()) return base;
        TransformedSummary sum = summarize(augments, costPenaltyReduced, discountFactor);

        // 1. Cooldown & charge rewrite
        CooldownSpec cd = base.cooldown();
        if (!cd.isEmpty() && (Math.abs(sum.cooldownMultiplier() - 1.0) > 1e-6 || sum.chargeBonus() != 0)) {
            String nextDur = (cd.durationFormula() != null && Math.abs(sum.cooldownMultiplier() - 1.0) > 1e-6)
                    ? "(" + cd.durationFormula() + ") * " + sum.cooldownMultiplier()
                    : cd.durationFormula();
            String nextCharges = sum.chargeBonus() != 0
                    ? "(" + (cd.chargesFormula() != null ? cd.chargesFormula() : "1") + ") + " + sum.chargeBonus()
                    : cd.chargesFormula();
            cd = new CooldownSpec(nextDur, nextCharges, cd.group(), cd.respectPrivilege());
        }

        // 2. Cost multiplier rewrite
        CostSpec cost = base.cost();
        if (!cost.isEmpty() && Math.abs(sum.costMultiplier() - 1.0) > 1e-6) {
            Map<String, String> scaledRes = new LinkedHashMap<>();
            cost.resources().forEach((k, f) -> scaledRes.put(k, "(" + f + ") * " + sum.costMultiplier()));
            cost = new CostSpec(
                    scaledRes,
                    scaleOpt(cost.healthFormula(), sum.costMultiplier()),
                    scaleOpt(cost.foodFormula(), sum.costMultiplier()),
                    scaleOpt(cost.expFormula(), sum.costMultiplier()),
                    scaleOpt(cost.moneyFormula(), sum.costMultiplier()),
                    cost.items(), cost.refundOnMiss(), cost.onFail()
            );
        }

        // 3. Delivery rewrite (split_projectile, pierce, homing, duration, radius)
        DeliverySpec delivery = rewriteDelivery(base.delivery(), sum);

        // 4. Targeter rewrite (radius multiplier, chain_entities, expand_aoe)
        TargeterSpec targeter = base.targeter() != null ? rewriteTargeter(base.targeter(), sum) : null;

        // 5. Effect tree rewrite (damage multiplier, element conversion, duration multiplier, append effects, echo)
        List<EffectNode> effects = rewriteEffects(base.effects(), sum);
        List<EffectNode> injected = new ArrayList<>();
        for (AugmentDefinition a : augments) {
            injected.addAll(a.appendEffects());
        }
        if (!injected.isEmpty()) {
            List<EffectNode> combined = new ArrayList<>(effects);
            combined.addAll(injected);
            effects = combined;
        }
        if (sum.echoDelayTicks() > 0L && sum.echoPower() > 0.0 && !base.effects().isEmpty()) {
            TransformedSummary echoSum = new TransformedSummary(
                    sum.damageMultiplier() * sum.echoPower(), 1.0, 1.0, sum.radiusMultiplier(),
                    sum.durationMultiplier(), 0, sum.convertedElement(), sum.convertRatio(),
                    0, 0, 0, false, false, 0L, 0.0
            );
            List<EffectNode> echoBody = rewriteEffects(base.effects(), echoSum);
            List<EffectNode> combined = new ArrayList<>(effects);
            combined.add(new EffectNode("augment_echo", "delay",
                    Map.of("ticks", sum.echoDelayTicks()), null, echoBody, List.of(), List.of()));
            effects = combined;
        }

        // 6. Cue override / append
        List<CueSpec> cues = new ArrayList<>(base.cues());
        for (AugmentDefinition a : augments) {
            if (!a.overrideCues().isEmpty()) {
                cues = new ArrayList<>(a.overrideCues());
            }
            if (!a.appendCues().isEmpty()) {
                cues.addAll(a.appendCues());
            }
        }

        return new BehaviorSpec(
                base.id(), base.minLevel(), base.maxLevel(), base.priority(),
                base.maxChainDepth(), base.sourceTag(), base.allowSelfReentry(), base.module(), base.trigger(),
                base.when(), base.antiAbuse(), base.count(), cd, cost, base.modifiers(),
                delivery, targeter, effects, cues,
                rewriteEffects(base.onStart(), sum),
                rewriteEffects(base.onTick(), sum),
                rewriteEffects(base.onStop(), sum),
                rewriteEffects(base.onCancel(), sum)
        );
    }

    private static DeliverySpec rewriteDelivery(DeliverySpec base, TransformedSummary sum) {
        if (sum.splitProjectiles() == 0 && sum.pierceBonus() == 0 && !sum.homing()
                && sum.chainBounces() == 0 && !sum.expandAoe()
                && Math.abs(sum.radiusMultiplier() - 1.0) < 1e-6 && Math.abs(sum.durationMultiplier() - 1.0) < 1e-6) {
            return base;
        }
        Map<String, Object> p = new LinkedHashMap<>(base.params());
        if (sum.splitProjectiles() > 0) {
            int cur = intParam(p, "count", 1);
            p.put("count", cur + sum.splitProjectiles());
            p.putIfAbsent("spread-angle", 12.0);
        }
        if (sum.pierceBonus() > 0) {
            p.put("pierce", intParam(p, "pierce", 0) + sum.pierceBonus());
        }
        if (sum.homing()) {
            p.put("homing", true);
        }
        if (sum.chainBounces() > 0) {
            p.put("augment_chain_bounces", intParam(p, "augment_chain_bounces", 0) + sum.chainBounces());
            p.putIfAbsent("augment_chain_radius", 5.0 * sum.radiusMultiplier());
        }
        if (sum.expandAoe()) {
            p.put("expand_aoe", true);
            p.put("expand_aoe_radius", 3.0 * sum.radiusMultiplier());
        }
        if (p.containsKey("radius") && Math.abs(sum.radiusMultiplier() - 1.0) > 1e-6) {
            p.put("radius", "(" + p.get("radius") + ") * " + sum.radiusMultiplier());
        }
        if (p.containsKey("duration") && Math.abs(sum.durationMultiplier() - 1.0) > 1e-6) {
            p.put("duration", "(" + p.get("duration") + ") * " + sum.durationMultiplier());
        }
        return new DeliverySpec(base.type(), p);
    }

    private static TargeterSpec rewriteTargeter(TargeterSpec base, TransformedSummary sum) {
        Map<String, Object> p = new LinkedHashMap<>(base.params());
        String type = base.type();
        if (sum.expandAoe() && ("victim".equals(type) || "raycast".equals(type))) {
            type = "sphere";
            p.putIfAbsent("radius", "3.0");
            p.putIfAbsent("team", "enemy");
        }
        if (p.containsKey("radius") && Math.abs(sum.radiusMultiplier() - 1.0) > 1e-6) {
            p.put("radius", "(" + p.get("radius") + ") * " + sum.radiusMultiplier());
        }
        if (sum.chainBounces() > 0) {
            p.put("augment_chain_bounces", intParam(p, "augment_chain_bounces", 0) + sum.chainBounces());
            p.putIfAbsent("augment_chain_radius", 5.0 * sum.radiusMultiplier());
        }
        return new TargeterSpec(type, p, base.excludePassive(), rewriteEffects(base.after(), sum));
    }

    private static List<EffectNode> rewriteEffects(List<EffectNode> nodes, TransformedSummary sum) {
        if (nodes.isEmpty()) return nodes;
        List<EffectNode> out = new ArrayList<>(nodes.size());
        for (EffectNode n : nodes) {
            Map<String, Object> p = new LinkedHashMap<>(n.params());
            if ("damage".equals(n.type()) || "sonic_boom".equals(n.type()) || "pin_to_wall".equals(n.type())) {
                String dmgKey = "pin_to_wall".equals(n.type()) ? "damage" : "amount";
                Object amt = p.getOrDefault(dmgKey, p.get("value"));
                if (amt != null && Math.abs(sum.damageMultiplier() - 1.0) > 1e-6) {
                    p.put(dmgKey, "(" + amt + ") * " + sum.damageMultiplier());
                }
                if (sum.convertedElement() != null) {
                    if (sum.convertRatio() >= 0.999) {
                        p.put("element", sum.convertedElement());
                    } else if ("damage".equals(n.type())) {
                        p.put("convert_element", sum.convertedElement());
                        p.put("convert_ratio", sum.convertRatio());
                    }
                }
            }
            if (("temp_block".equals(n.type()) || "replace_blocks_temp".equals(n.type()) || "ignite".equals(n.type())
                    || "potion".equals(n.type()) || "status".equals(n.type()))
                    && Math.abs(sum.durationMultiplier() - 1.0) > 1e-6) {
                p.put("duration_multiplier", sum.durationMultiplier());
            }
            TargeterSpec nextTarget = n.targetOverride() != null ? rewriteTargeter(n.targetOverride(), sum) : null;
            out.add(new EffectNode(
                    n.id(), n.type(), p, nextTarget,
                    rewriteEffects(n.children(), sum),
                    rewriteEffects(n.elseChildren(), sum),
                    n.inlineCues()
            ));
        }
        return out;
    }

    private static @Nullable String scaleOpt(@Nullable String f, double mult) {
        return f != null ? "(" + f + ") * " + mult : null;
    }

    private static int intParam(Map<String, Object> m, String key, int def) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try { return (int) Math.round(Double.parseDouble(v.toString().trim())); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static double doubleParam(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v != null) {
            try { return Double.parseDouble(v.toString().trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean boolParam(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Boolean b) return b;
        return v != null && "true".equalsIgnoreCase(v.toString().trim());
    }
}

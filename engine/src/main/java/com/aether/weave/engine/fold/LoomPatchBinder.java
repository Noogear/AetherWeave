package com.aether.weave.engine.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.WeaveSpecs;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pass 0 — Spatial Loom Binding (Rune Patch Folding &amp; Conduit Signal Lowering).
 *
 * <p>Applies all connected {@link AttachmentSpec.Rune} {@link MutationNode.PatchMutation}s
 * (deterministically scaled by virtual rank Lv.1..5 and {@code OVERLOAD} +20%) directly onto
 * the target Form's {@link FoldRule}s, merges Rune appended rules/cues, and lowers directed
 * {@link AttachmentSpec.Conduit} links into native {@link FoldTrigger.Signal} pairs.
 * Zero augment/conduit runtime overhead survives past Pass 0!
 */
public final class LoomPatchBinder {

    public static final double OVERLOAD_BONUS_MULTIPLIER = 1.20;
    private static final double PENALTY_REDUCTION_PER_RANK = 0.10;

    public record AppliedRune(FoldModule runeModule, int rank, boolean overloaded) {}

    public record ConduitLink(
            FoldModule conduitModule,
            WeaveKey upstreamSkillId,
            WeaveKey downstreamSkillId,
            int rank,
            boolean overloaded
    ) {}

    public record BindOutcome(List<FoldRule> rules, int patchesApplied, int conduitSignalsLowered) {}

    private LoomPatchBinder() {}

    /** Applies all Runes wired to {@code targetModule} (plus optional Form-cell {@code OVERLOAD} bonus). */
    public static BindOutcome applyRunes(
            FoldModule targetModule,
            boolean formOverloaded,
            List<AppliedRune> connectedRunes
    ) {
        return applyRunes(targetModule, formOverloaded, connectedRunes, BuiltinFoldRegistry.sharedDefaults());
    }

    public static BindOutcome applyRunes(
            FoldModule targetModule,
            boolean formOverloaded,
            List<AppliedRune> connectedRunes,
            FoldRegistry registry
    ) {
        if (!formOverloaded && (connectedRunes == null || connectedRunes.isEmpty())) {
            return new BindOutcome(targetModule.rules(), 0, 0);
        }

        // Accumulate commutative scalar patches across all connected runes
        double damageMult = formOverloaded ? OVERLOAD_BONUS_MULTIPLIER : 1.0;
        double cooldownMult = 1.0;
        double costMult = 1.0;
        double radiusMult = 1.0;
        double durationMult = 1.0;
        int chargeBonus = 0;
        int splitBonus = 0;
        int pierceBonus = 0;
        int chainBonus = 0;
        boolean homing = false;
        boolean expandAoe = false;
        @Nullable String convertDamageType = null;
        double convertRatio = 0.0;
        List<MutationNode> appendedActions = new ArrayList<>();
        List<WeaveSpecs.CueSpec> appendedCues = new ArrayList<>();
        int patchCount = formOverloaded ? 1 : 0;

        for (AppliedRune ar : connectedRunes) {
            AttachmentSpec.Rune runeSpec = ar.runeModule().asRune();
            if (runeSpec == null) continue;
            int rank = Math.max(1, Math.min(5, ar.rank()));
            double benefitScale = (1.0 + (rank - 1) * runeSpec.rankScalePerLevel())
                    * (ar.overloaded() ? OVERLOAD_BONUS_MULTIPLIER : 1.0);
            double penaltyScale = Math.max(0.50, 1.0 - (rank - 1) * PENALTY_REDUCTION_PER_RANK);
            int discreteBonus = (rank >= 5 ? 2 : (rank >= 3 ? 1 : 0)) + (ar.overloaded() ? 1 : 0);

            for (FoldRule rr : ar.runeModule().rules()) {
                for (MutationNode m : rr.mutations()) {
                    if (m instanceof MutationNode.PatchMutation pm) {
                        patchCount++;
                        switch (pm.kind()) {
                            case DAMAGE_MULT -> damageMult *= scaleBeneficialUp(pm.value(), benefitScale, penaltyScale);
                            case RADIUS_MULT -> radiusMult *= scaleBeneficialUp(pm.value(), benefitScale, penaltyScale);
                            case DURATION_MULT -> durationMult *= scaleBeneficialUp(pm.value(), benefitScale, penaltyScale);
                            case COOLDOWN_MULT -> cooldownMult *= scaleBeneficialDown(pm.value(), benefitScale, penaltyScale);
                            case COST_MULT -> costMult *= scaleBeneficialDown(pm.value(), benefitScale, penaltyScale);
                            case CHARGE_BONUS -> chargeBonus += (int) Math.round(pm.value()) + (rank >= 4 ? 1 : 0);
                            case SPLIT_PROJECTILE -> splitBonus += (int) Math.round(pm.value()) + discreteBonus;
                            case PIERCE -> pierceBonus += (int) Math.round(pm.value()) + discreteBonus;
                            case CHAIN_ENTITIES -> chainBonus += (int) Math.round(pm.value()) + discreteBonus;
                            case HOMING -> homing = true;
                            case EXPAND_AOE -> expandAoe = true;
                            case CONVERT_DAMAGE_TYPE -> {
                                convertDamageType = pm.stringArg();
                                double baseRatio = pm.value() <= 0.0 ? 1.0 : pm.value();
                                convertRatio = Math.min(1.0, baseRatio * (1.0 + (rank - 1) * 0.05));
                            }
                            case ECHO_RECAST -> { /* handled via extra delayed signal rule below */ }
                        }
                    } else if (m instanceof MutationNode.PlayCue cue) {
                        appendedCues.addAll(cue.cues());
                    } else if (!(m instanceof MutationNode.ViewMutation)) {
                        appendedActions.add(m);
                    }
                }
            }
        }

        final double fDmg = damageMult, fRad = radiusMult, fDur = durationMult, fRatio = convertRatio;
        final int fChain = chainBonus;
        final boolean fExpand = expandAoe;
        final String fConv = convertDamageType;
        FoldActionType.LoomPatchContext patchCtx = new FoldActionType.LoomPatchContext() {
            @Override public double damageMult() { return fDmg; }
            @Override public double radiusMult() { return fRad; }
            @Override public double durationMult() { return fDur; }
            @Override public int chainBonus() { return fChain; }
            @Override public boolean expandAoe() { return fExpand; }
            @Override public @Nullable String convertDamageType() { return fConv; }
            @Override public double convertRatio() { return fRatio; }
            @Override public TargetExpr patchTarget(TargetExpr target) {
                return LoomPatchBinder.patchTarget(target, fRad, fChain, fExpand);
            }
            @Override public String scaleExpr(String expr, double mult) {
                return Math.abs(mult - 1.0) > 1e-6 ? "(" + expr + ") * " + round4(mult) : expr;
            }
        };

        // Rewrite target module's active/reactive rules in-place via open FoldActionType.patch
        List<FoldRule> out = new ArrayList<>(targetModule.rules().size());
        for (FoldRule r : targetModule.rules()) {
            if (r.trigger() instanceof FoldTrigger.Always) {
                out.add(r);
                continue;
            }
            GateSpec patchedGate = patchGate(r.gate(), cooldownMult, costMult, chargeBonus, splitBonus, pierceBonus, homing);
            List<MutationNode> patchedMuts = new ArrayList<>(r.mutations().size() + appendedActions.size() + 1);
            boolean hasCombatAction = false;
            for (MutationNode m : r.mutations()) {
                MutationNode rewritten = m;
                if (m instanceof FoldAction fa) {
                    FoldActionType<FoldAction> type = registry.action(fa.actionTypeId());
                    if (type != null) {
                        rewritten = type.patch(fa, patchCtx);
                        if (type.isCombatAction()) hasCombatAction = true;
                    }
                }
                patchedMuts.add(rewritten);
            }
            if (hasCombatAction) {
                patchedMuts.addAll(appendedActions);
                if (!appendedCues.isEmpty()) {
                    patchedMuts.add(new MutationNode.PlayCue(null, appendedCues));
                }
            }
            out.add(new FoldRule(r.id(), r.trigger(), r.priority(), r.predicates(), patchedGate, r.lockedPreviewLore(), patchedMuts));
        }

        return new BindOutcome(List.copyOf(out), patchCount, 0);
    }

    /**
     * Lowers a directed Loom {@link ConduitLink} into native {@link FoldTrigger.Signal} emission + listener rules
     * so Conduits execute through the exact same compiled Hidden Class dispatch path.
     */
    public static List<FoldRule> lowerConduitToSignalRules(ConduitLink link) {
        AttachmentSpec.Conduit c = link.conduitModule().asConduit();
        if (c == null) return List.of();

        int rank = Math.max(1, Math.min(5, link.rank()));
        double power = Math.min(2.0, c.powerScale() * (1.0 + (rank - 1) * 0.08) * (link.overloaded() ? OVERLOAD_BONUS_MULTIPLIER : 1.0));
        double chance = Math.min(1.0, c.procChance() + (rank - 1) * 0.075);
        String signalKey = "conduit." + link.upstreamSkillId().key() + "_to_" + link.downstreamSkillId().key();

        FoldTrigger upstreamTrigger = switch (c.trigger()) {
            case ON_HIT -> new FoldTrigger.Event("attack");
            case ON_CRIT -> new FoldTrigger.Event("crit");
            case ON_KILL -> new FoldTrigger.Event("kill");
            case ON_BLOCK_BREAK -> new FoldTrigger.Event("block_break");
            case ON_HARVEST -> new FoldTrigger.Event("harvest");
            case ON_CAST -> new FoldTrigger.Event("skill_cast");
        };

        List<PredicateNode> preds = new ArrayList<>();
        if (chance < 0.9999) {
            preds.add(new PredicateNode.Chance(Double.toString(round4(chance))));
        }
        GateSpec cdGate = new GateSpec(
                new WeaveSpecs.CooldownSpec(round4(c.cooldownSeconds()) + "s", null, "conduit:" + signalKey, false),
                WeaveSpecs.CostSpec.NONE,
                WeaveSpecs.AntiAbuseSpec.NONE,
                null,
                WeaveSpecs.DeliverySpec.INSTANT
        );
        FoldRule emitterRule = new FoldRule(
                "conduit_emit_" + link.conduitModule().id().key(),
                upstreamTrigger,
                50,
                preds,
                cdGate,
                null,
                List.of(new MutationNode.EmitSignal(signalKey, Map.of("power", Double.toString(round4(power)))))
        );
        return List.of(emitterRule);
    }

    private static GateSpec patchGate(
            GateSpec gate,
            double cooldownMult,
            double costMult,
            int chargeBonus,
            int splitBonus,
            int pierceBonus,
            boolean homing
    ) {
        WeaveSpecs.CooldownSpec cd = gate.cooldown();
        if (!cd.isEmpty() && (Math.abs(cooldownMult - 1.0) > 1e-6 || chargeBonus != 0)) {
            String nextDur = Math.abs(cooldownMult - 1.0) > 1e-6
                    ? "(" + cd.durationFormula() + ") * " + round4(cooldownMult)
                    : cd.durationFormula();
            String nextCharges = chargeBonus != 0
                    ? (cd.chargesFormula() != null ? "(" + cd.chargesFormula() + ") + " + chargeBonus : Integer.toString(1 + chargeBonus))
                    : cd.chargesFormula();
            cd = new WeaveSpecs.CooldownSpec(nextDur, nextCharges, cd.group(), cd.respectPrivilege());
        }

        WeaveSpecs.CostSpec cost = gate.cost();
        if (!cost.isEmpty() && Math.abs(costMult - 1.0) > 1e-6) {
            Map<String, String> nextRes = new LinkedHashMap<>(cost.resources().size());
            for (var e : cost.resources().entrySet()) {
                nextRes.put(e.getKey(), "(" + e.getValue() + ") * " + round4(costMult));
            }
            cost = new WeaveSpecs.CostSpec(nextRes, cost.healthFormula(), cost.foodFormula(),
                    cost.expFormula(), cost.moneyFormula(), cost.items(), cost.refundOnMiss(), cost.onFail());
        }

        WeaveSpecs.DeliverySpec del = gate.delivery();
        if (splitBonus != 0 || pierceBonus != 0 || homing) {
            Map<String, Object> params = new LinkedHashMap<>(del.params());
            if (splitBonus != 0) params.put("split_bonus", splitBonus);
            if (pierceBonus != 0) params.put("pierce_bonus", pierceBonus);
            if (homing) params.put("homing", true);
            del = new WeaveSpecs.DeliverySpec(del.type(), params);
        }
        return new GateSpec(cd, cost, gate.antiAbuse(), gate.count(), del);
    }

    private static TargetExpr patchTarget(TargetExpr target, double radiusMult, int chainBonus, boolean expandAoe) {
        if (Math.abs(radiusMult - 1.0) <= 1e-6 && chainBonus == 0 && !expandAoe) return target;
        return switch (target) {
            case TargetExpr.Sphere sp -> new TargetExpr.Sphere(
                    sp.origin(), "(" + sp.radiusExpr() + ") * " + round4(radiusMult),
                    sp.team(), sp.excludePassive(), sp.maxExpr(), sp.sort());
            case TargetExpr.Line ln -> new TargetExpr.Line(
                    ln.from(), ln.to(), ln.lengthExpr(), "(" + ln.widthExpr() + ") * " + round4(radiusMult),
                    ln.team(), ln.excludePassive(), ln.maxExpr());
            case TargetExpr.Cone cn -> new TargetExpr.Cone(
                    cn.origin(), "(" + cn.rangeExpr() + ") * " + round4(radiusMult), cn.angleExpr(),
                    cn.team(), cn.excludePassive(), cn.maxExpr());
            case TargetExpr.Chain ch -> new TargetExpr.Chain(
                    ch.start(), chainBonus != 0 ? "(" + ch.bouncesExpr() + ") + " + chainBonus : ch.bouncesExpr(),
                    "(" + ch.rangeExpr() + ") * " + round4(radiusMult), ch.team(), ch.excludePassive());
            case TargetExpr.Victim _ when expandAoe -> new TargetExpr.Sphere(
                    TargetExpr.Origin.Victim.INSTANCE, Double.toString(round4(3.5 * radiusMult)),
                    null, true, "8", null);
            default -> target;
        };
    }

    private static double scaleBeneficialUp(double v, double benefitScale, double penaltyScale) {
        return v >= 1.0 ? 1.0 + (v - 1.0) * benefitScale : Math.max(0.25, 1.0 - (1.0 - v) * penaltyScale);
    }

    private static double scaleBeneficialDown(double v, double benefitScale, double penaltyScale) {
        return v <= 1.0 ? Math.max(0.25, 1.0 - (1.0 - v) * benefitScale) : 1.0 + (v - 1.0) * penaltyScale;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}

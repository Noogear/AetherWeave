package com.aether.weave.engine.combat;

import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Unified 9-stage skill damage pipeline with Java 25 {@link ScopedValue} re-entrancy tracking,
 * {@code source-tag} tagging, bounded {@code max-chain-depth}, element conversion, and
 * bidirectional {@link EvEStatSource} actor-vs-target stat queries.
 */
public final class DamagePipeline {

    public enum EvalMode { PREVIEW, CONSUME }

    @FunctionalInterface
    public interface EvEStatSource {
        EvEStatSource NONE = (_, _, _, _) -> 0.0;
        double evaluate(UUID actorId, @Nullable UUID targetId, String statKey, EvalMode mode);
    }

    public record DamageOrigin(
            UUID actorId,
            @Nullable String skillId,
            @Nullable String sourceTag,
            int chainDepth
    ) {}

    /** Active skill-damage origin bound strictly to the dynamic call stack via Java 25 ScopedValue. */
    public static final ScopedValue<DamageOrigin> CURRENT_ORIGIN = ScopedValue.newInstance();

    public record DamageRequest(
            UUID actorId,
            @Nullable UUID targetId,
            double baseDamage,
            double addBase,
            String element,
            @Nullable String convertElement,
            double convertRatio,
            double critChance,
            double critMultiplier,
            double critRoll,
            double addCombined,
            double finalMultiplier,
            double armorMitigation,
            double elementResistance,
            double secondaryElementResistance,
            double shieldAmount,
            double lifestealRatio,
            double reflectRatio,
            @Nullable String sourceTag,
            EvalMode mode
    ) {
        public DamageRequest(
                UUID actorId, @Nullable UUID targetId, double baseDamage, double addBase,
                String element, @Nullable String convertElement, double convertRatio,
                double critChance, double critMultiplier, double critRoll,
                double addCombined, double finalMultiplier, double armorMitigation,
                double elementResistance, double shieldAmount, double lifestealRatio,
                double reflectRatio, @Nullable String sourceTag, EvalMode mode
        ) {
            this(actorId, targetId, baseDamage, addBase, element, convertElement, convertRatio,
                    critChance, critMultiplier, critRoll, addCombined, finalMultiplier, armorMitigation,
                    elementResistance, 0.0, shieldAmount, lifestealRatio, reflectRatio, sourceTag, mode);
        }

        public static DamageRequest simple(UUID actorId, @Nullable UUID targetId, double amount, String element, @Nullable String sourceTag) {
            return new DamageRequest(
                    actorId, targetId, amount, 0.0, element, null, 0.0,
                    0.0, 1.5, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, sourceTag, EvalMode.CONSUME
            );
        }
    }

    public record DamageResult(
            double finalDamage,
            double absorbedByShield,
            String primaryElement,
            double primaryDamage,
            boolean primaryBypassArmor,
            @Nullable String secondaryElement,
            double secondaryDamage,
            boolean secondaryBypassArmor,
            boolean critical,
            double lifestealHeal,
            double reflectedDamage,
            @Nullable String sourceTag,
            int chainDepth
    ) {}

    private DamagePipeline() {}

    public static boolean isInsideSkillDamage() {
        return CURRENT_ORIGIN.isBound();
    }

    public static int currentChainDepth() {
        return CURRENT_ORIGIN.isBound() ? CURRENT_ORIGIN.get().chainDepth() : 0;
    }

    public static boolean currentHasSourceTag(String queryTag) {
        if (!CURRENT_ORIGIN.isBound() || queryTag == null || queryTag.isEmpty()) return false;
        String active = CURRENT_ORIGIN.get().sourceTag();
        if (active == null || active.isEmpty()) return false;
        int qLen = queryTag.length();
        int aLen = active.length();
        if (aLen < qLen) return false;
        return active.regionMatches(true, 0, queryTag, 0, qLen)
                && (aLen == qLen || active.charAt(qLen) == '.');
    }

    /** Executes {@code body} inside a nested {@link ScopedValue} frame incrementing {@code chainDepth}. */
    public static void runWithOrigin(UUID actorId, @Nullable String skillId, @Nullable String sourceTag, Runnable body) {
        runWithOriginAtDepth(actorId, skillId, sourceTag, currentChainDepth() + 1, body);
    }

    /** Executes {@code body} with an explicit {@code chainDepth} (preserves depth across async/Folia region hops). */
    public static void runWithOriginAtDepth(UUID actorId, @Nullable String skillId, @Nullable String sourceTag, int chainDepth, Runnable body) {
        ScopedValue.where(CURRENT_ORIGIN, new DamageOrigin(actorId, skillId, sourceTag, Math.max(1, chainDepth))).run(body);
    }

    public static <T> T callWithOrigin(UUID actorId, @Nullable String skillId, @Nullable String sourceTag, Callable<T> body) throws Exception {
        int nextDepth = currentChainDepth() + 1;
        return ScopedValue.where(CURRENT_ORIGIN, new DamageOrigin(actorId, skillId, sourceTag, nextDepth)).call(body::call);
    }

    /**
     * Evaluates the ordered 9-stage pipeline:
     * {@code BASE -> ADD_BASE -> ELEMENT_CONVERT -> CRIT -> ADD_COMBINED -> MULTIPLY -> MITIGATION -> SHIELD_ABSORB -> POST_HIT}.
     */
    public static DamageResult evaluate(
            DamageRequest req,
            Map<String, DamageTypeDefinition> elementRegistry,
            EvEStatSource eveSource
    ) {
        // 1. BASE & 2. ADD_BASE
        double base = Math.max(0.0, req.baseDamage());
        double eveFlat = eveSource != null ? eveSource.evaluate(req.actorId(), req.targetId(), "damage_flat", req.mode()) : 0.0;
        double dmg = Math.max(0.0, base + req.addBase() + eveFlat);

        // 3. ELEMENT_CONVERT
        String primaryEl = normalizeElement(req.element());
        String secondaryEl = null;
        double primaryShare = 1.0;
        double secondaryShare = 0.0;
        if (req.convertElement() != null && !req.convertElement().isBlank() && req.convertRatio() > 0.0) {
            double ratio = Math.min(1.0, req.convertRatio());
            String conv = normalizeElement(req.convertElement());
            if (ratio >= 0.999) {
                primaryEl = conv;
            } else {
                secondaryEl = conv;
                primaryShare = 1.0 - ratio;
                secondaryShare = ratio;
            }
        }

        // 4. CRIT
        double eveCrit = eveSource != null ? eveSource.evaluate(req.actorId(), req.targetId(), "crit_chance", req.mode()) : 0.0;
        double totalCritChance = Math.max(0.0, Math.min(1.0, req.critChance() + eveCrit));
        boolean crit = totalCritChance > 0.0 && req.critRoll() < totalCritChance;
        if (crit) {
            dmg *= Math.max(1.0, req.critMultiplier());
        }

        // 5. ADD_COMBINED & 6. MULTIPLY
        double evePct = eveSource != null ? eveSource.evaluate(req.actorId(), req.targetId(), "damage_multiplier", req.mode()) : 0.0;
        dmg = Math.max(0.0, dmg + req.addCombined());
        dmg *= Math.max(0.0, req.finalMultiplier() * (1.0 + evePct));

        // 7. MITIGATION (TRUE element or bypassArmor=true skips armor mitigation)
        DamageTypeDefinition pDef = elementRegistry != null ? elementRegistry.get(primaryEl) : null;
        boolean pBypass = "true".equals(primaryEl) || (pDef != null && pDef.bypassArmor());
        double pDmg = dmg * primaryShare;
        if (!pBypass) {
            pDmg *= (1.0 - clampMitigation(req.armorMitigation()));
        }
        if (!"true".equals(primaryEl)) {
            pDmg *= (1.0 - Math.max(-1.0, Math.min(0.95, req.elementResistance())));
        }

        double sDmg = 0.0;
        boolean sBypass = false;
        if (secondaryEl != null && secondaryShare > 0.0) {
            DamageTypeDefinition sDef = elementRegistry != null ? elementRegistry.get(secondaryEl) : null;
            sBypass = "true".equals(secondaryEl) || (sDef != null && sDef.bypassArmor());
            sDmg = dmg * secondaryShare;
            if (!sBypass) sDmg *= (1.0 - clampMitigation(req.armorMitigation()));
            if (!"true".equals(secondaryEl)) {
                sDmg *= (1.0 - Math.max(-1.0, Math.min(0.95, req.secondaryElementResistance())));
            }
        }

        double postMit = Math.max(0.0, pDmg + sDmg);

        // 8. SHIELD_ABSORB
        double shield = Math.max(0.0, req.shieldAmount());
        double absorbed = Math.min(shield, postMit);
        double finalDmg = Math.max(0.0, postMit - absorbed);

        // 9. POST_HIT (lifesteal / reflection)
        double lifesteal = finalDmg * Math.max(0.0, req.lifestealRatio());
        double reflected = postMit * Math.max(0.0, req.reflectRatio());

        return new DamageResult(
                finalDmg, absorbed, primaryEl, pDmg, pBypass, secondaryEl, sDmg, sBypass,
                crit, lifesteal, reflected, req.sourceTag(), currentChainDepth()
        );
    }

    private static String normalizeElement(@Nullable String raw) {
        return (raw == null || raw.isBlank()) ? "physical" : raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    private static double clampMitigation(double v) {
        return Math.max(0.0, Math.min(0.95, v));
    }
}

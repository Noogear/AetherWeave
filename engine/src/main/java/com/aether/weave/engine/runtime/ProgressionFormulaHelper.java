package com.aether.weave.engine.runtime;

import com.aether.math.MathEngine;
import com.aether.math.MathEngine.CompiledMathExpression;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Cached progression formula evaluation, capacity budgeting, and synergy-tag helpers. */
public final class ProgressionFormulaHelper {

    private static final String[] PROG_VARS = {"level", "next_level", "max_level", "master_level", "discipline_level", "prestige"};
    private static final Cache<String, CompiledMathExpression> PROG_FORMULA_CACHE =
            Caffeine.newBuilder().maximumSize(512).build();

    private ProgressionFormulaHelper() {}

    public static List<FoldModule> resolveSocketedRunes(WeaveRegistrySnapshot snapshot, List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) return List.of();
        List<FoldModule> out = new ArrayList<>(rawIds.size());
        for (String raw : rawIds) {
            WeaveKey key = WeaveKey.tryParse(raw, "augment");
            FoldModule def = key != null ? snapshot.rune(key) : null;
            if (def != null) out.add(def);
        }
        return out;
    }

    public static boolean hasSynergyTag(WeaveRegistrySnapshot snapshot, PlayerWeaveView view, HierarchicalTag tag) {
        for (SkillProgress sp : view.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) {
                FoldModule def = snapshot.skill(sp.skillId());
                if (def != null && def.baseTags().contains(tag)) return true;
            }
        }
        for (TempSkillGrant tg : view.tempSkills().values()) {
            if (tg.level() > 0) {
                FoldModule def = snapshot.skill(tg.skillId());
                if (def != null && def.baseTags().contains(tag)) return true;
            }
        }
        return false;
    }

    public static boolean hasSynergyTag(WeaveRegistrySnapshot snapshot, ProfileState state, HierarchicalTag tag) {
        long now = System.currentTimeMillis();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) {
                FoldModule def = snapshot.skill(sp.skillId());
                if (def != null && def.baseTags().contains(tag)) return true;
            }
        }
        for (TempSkillGrant tg : state.tempSkills().values()) {
            if (tg.level() > 0 && !tg.isExpired(now)) {
                FoldModule def = snapshot.skill(tg.skillId());
                if (def != null && def.baseTags().contains(tag)) return true;
            }
        }
        return false;
    }

    public static int maxCapacity(WeaveRegistrySnapshot snapshot, ProfileState state, @Nullable DisciplineDefinition disc) {
        String formula = (disc != null && disc.capacityFormula() != null)
                ? disc.capacityFormula()
                : snapshot.settings().globalCapacityFormula();
        int discLv = disc != null ? levelOf(state, disc.id()) : 1;
        return Math.max(1, (int) Math.floor(evalProg(formula, discLv, discLv, 1, state.masterLevel(), discLv, state.prestigeCount(), 6.0)));
    }

    public static int maxCapacity(WeaveRegistrySnapshot snapshot, PlayerWeaveView view, @Nullable DisciplineDefinition disc) {
        String formula = (disc != null && disc.capacityFormula() != null)
                ? disc.capacityFormula()
                : snapshot.settings().globalCapacityFormula();
        DisciplineProgress dp = disc != null ? view.disciplines().get(disc.id()) : null;
        int discLv = dp != null ? dp.level() : 1;
        return Math.max(1, (int) Math.floor(evalProg(formula, discLv, discLv, 1, view.masterLevel(), discLv, view.prestigeCount(), 6.0)));
    }

    public static int usedCapacity(WeaveRegistrySnapshot snapshot, ProfileState state, @Nullable WeaveKey scopedDiscipline) {
        int sum = 0;
        BudgetMode defaultMode = snapshot.settings().defaultBudgetMode();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() <= 0 || !sp.equipped()) continue;
            FoldModule def = snapshot.skill(sp.skillId());
            if (def == null || def.asSkill() == null) continue;
            WeaveKey discId = def.asSkill().disciplineId();
            if (scopedDiscipline != null) {
                if (!discId.equals(scopedDiscipline)) continue;
            } else {
                DisciplineDefinition disc = snapshot.discipline(discId);
                if (disc != null && disc.effectiveBudgetMode(defaultMode) == BudgetMode.SKILL_POINTS) continue;
            }
            sum += skillCapacityCost(def, sp.learnedLevel());
        }
        return sum;
    }

    public static int skillCapacityCost(FoldModule skill, int level) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return 0;
        if (sk.capacityFormula() != null) {
            return Math.max(0, (int) Math.ceil(evalProg(
                    sk.capacityFormula(), level, level, skill.maxLevel(), 1, 1, 0, sk.capacityCost())));
        }
        return sk.capacityCost();
    }

    public static int pointCostForLevel(FoldModule skill, int nextLevel) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return 1;
        return Math.max(0, (int) Math.ceil(evalProg(
                sk.unlockGate().pointCostFormula(), nextLevel, nextLevel, skill.maxLevel(), 1, 1, 0, 1.0)));
    }

    public static double moneyCostForLevel(FoldModule skill, int nextLevel) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null || sk.unlockGate().moneyCostFormula() == null) return 0.0;
        return Math.max(0.0, evalProg(
                sk.unlockGate().moneyCostFormula(), nextLevel, nextLevel, skill.maxLevel(), 1, 1, 0, 0.0));
    }

    public static double xpRequiredForLevel(String xpFormula, int level) {
        int lv = Math.max(1, level);
        return Math.max(1.0, evalProg(xpFormula, lv, lv + 1, lv, lv, lv, 0, 100.0 * lv));
    }

    public static int maxSocketsFor(WeaveRegistrySnapshot snapshot, ProfileState state, FoldModule skill, int level) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (level <= 0 || sk == null || sk.socketsFormula() == null) return 0;
        int base = Math.max(0, (int) Math.floor(evalProg(
                sk.socketsFormula(), level, level, skill.maxLevel(), state.masterLevel(), 1, state.prestigeCount(), 0.0)));
        if (base <= 0) return 0;
        return hasSynergyTag(snapshot, state, snapshot.bonusSocketTag()) ? Math.min(4, base + 1) : base;
    }

    public static int learnedLevel(ProfileState state, WeaveKey skillId) {
        SkillProgress sp = state.skills().get(skillId);
        return sp != null ? sp.learnedLevel() : 0;
    }

    public static int levelOf(ProfileState state, WeaveKey discId) {
        DisciplineProgress dp = state.disciplines().get(discId);
        return dp != null ? dp.level() : 1;
    }

    public static double evalProg(String formula, double level, double nextLevel, double maxLevel,
                                  double masterLevel, double discLevel, double prestige, double fallback) {
        if (formula == null || formula.isBlank()) return fallback;
        try {
            CompiledMathExpression expr = PROG_FORMULA_CACHE.get(formula, f -> MathEngine.compileSafe(f, PROG_VARS));
            double v = (expr instanceof MathEngine.Expr6 e6)
                    ? e6.eval(level, nextLevel, maxLevel, masterLevel, discLevel, prestige)
                    : expr.evaluate(level, nextLevel, maxLevel, masterLevel, discLevel, prestige);
            return Double.isFinite(v) ? v : fallback;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }
}

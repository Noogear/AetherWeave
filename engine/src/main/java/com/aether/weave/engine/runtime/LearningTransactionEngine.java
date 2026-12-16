package com.aether.weave.engine.runtime;

import com.aether.math.MathEngine;
import com.aether.math.MathEngine.CompiledMathExpression;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.AbsorbOutcome;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.RuneProgress;
import com.aether.weave.api.model.LoomModels.RuneRarity;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Atomic dual-mode progression transaction engine ({@code SKILL_POINTS}, {@code CAPACITY}, {@code HYBRID}).
 * Pure platform-agnostic logic: external permission/advancement/economy checks are injected via {@link GateChecks}.
 */
public final class LearningTransactionEngine {

    public interface GateChecks {
        GateChecks ALLOW_ALL = new GateChecks() {};
        default boolean hasPermission(String permission) { return true; }
        default boolean hasAdvancement(String advancementKey) { return true; }
        default boolean hasMoney(double amount) { return true; }
        default boolean withdrawMoney(double amount, String reason) { return true; }
        default void depositMoney(double amount, String reason) {}
    }

    public record XpGainOutcome(int oldLevel, int newLevel, int pointsGranted, double newXp, double xpForNext, boolean masterLeveledUp) {
        public boolean leveledUp() { return newLevel > oldLevel; }
        public boolean anyLevelUp() { return newLevel > oldLevel || masterLeveledUp; }
    }

    public record Outcome(TransactionResult result, int dirtyMask, List<WeaveKey> affectedSkills) {}

    private static final String[] PROG_VARS = {"level", "next_level", "max_level", "master_level", "discipline_level", "prestige"};
    private static final Cache<String, CompiledMathExpression> PROG_FORMULA_CACHE =
            Caffeine.newBuilder().maximumSize(512).build();

    private LearningTransactionEngine() {}

    /** Resolves raw socketed augment keys once against the active snapshot. */
    public static List<AugmentDefinition> resolveSocketedAugments(WeaveRegistrySnapshot snapshot, List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) return List.of();
        List<AugmentDefinition> out = new ArrayList<>(rawIds.size());
        for (String raw : rawIds) {
            WeaveKey key = WeaveKey.tryParse(raw, "augment");
            AugmentDefinition def = key != null ? snapshot.augment(key) : null;
            if (def != null) out.add(def);
        }
        return out;
    }

    /** Returns {@code true} if any equipped learned or active temporary skill bears {@code tag}. */
    public static boolean hasSynergyTag(WeaveRegistrySnapshot snapshot, PlayerWeaveView view, HierarchicalTag tag) {
        for (SkillProgress sp : view.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) {
                SkillDefinition def = snapshot.skill(sp.skillId());
                if (def != null && def.tags().contains(tag)) return true;
            }
        }
        for (TempSkillGrant tg : view.tempSkills().values()) {
            if (tg.level() > 0) {
                SkillDefinition def = snapshot.skill(tg.skillId());
                if (def != null && def.tags().contains(tag)) return true;
            }
        }
        return false;
    }

    public static boolean hasSynergyTag(WeaveRegistrySnapshot snapshot, ProfileState state, HierarchicalTag tag) {
        long now = System.currentTimeMillis();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) {
                SkillDefinition def = snapshot.skill(sp.skillId());
                if (def != null && def.tags().contains(tag)) return true;
            }
        }
        for (TempSkillGrant tg : state.tempSkills().values()) {
            if (tg.level() > 0 && !tg.isExpired(now)) {
                SkillDefinition def = snapshot.skill(tg.skillId());
                if (def != null && def.tags().contains(tag)) return true;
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
            SkillDefinition def = snapshot.skill(sp.skillId());
            if (def == null) continue;
            if (scopedDiscipline != null) {
                if (!def.disciplineId().equals(scopedDiscipline)) continue;
            } else {
                DisciplineDefinition disc = snapshot.discipline(def.disciplineId());
                if (disc != null && disc.effectiveBudgetMode(defaultMode) == BudgetMode.SKILL_POINTS) {
                    continue;
                }
            }
            sum += skillCapacityCost(def, sp.learnedLevel());
        }
        return sum;
    }

    public static int skillCapacityCost(SkillDefinition skill, int level) {
        if (skill.progression().capacityFormula() != null) {
            return Math.max(0, (int) Math.ceil(evalProg(
                    skill.progression().capacityFormula(), level, level, skill.progression().maxLevel(), 1, 1, 0,
                    skill.progression().capacityCost())));
        }
        return skill.progression().capacityCost();
    }

    public static int pointCostForLevel(SkillDefinition skill, int nextLevel) {
        return Math.max(0, (int) Math.ceil(evalProg(
                skill.unlockGate().pointCostFormula(), nextLevel, nextLevel, skill.progression().maxLevel(), 1, 1, 0, 1.0)));
    }

    public static double moneyCostForLevel(SkillDefinition skill, int nextLevel) {
        if (skill.unlockGate().moneyCostFormula() == null) return 0.0;
        return Math.max(0.0, evalProg(
                skill.unlockGate().moneyCostFormula(), nextLevel, nextLevel, skill.progression().maxLevel(), 1, 1, 0, 0.0));
    }

    public static double xpRequiredForLevel(String xpFormula, int level) {
        int lv = Math.max(1, level);
        return Math.max(1.0, evalProg(xpFormula, lv, lv + 1, lv, lv, lv, 0, 100.0 * lv));
    }

    public static Outcome learnOrUpgrade(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            WeaveKey skillId,
            GateChecks gates,
            long nowMs
    ) {
        SkillDefinition skill = snapshot.skill(skillId);
        if (skill == null) {
            return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        }
        DisciplineDefinition disc = snapshot.discipline(skill.disciplineId());
        if (disc == null) {
            return fail(TransactionResult.Code.DISCIPLINE_NOT_FOUND, "tx.discipline-not-found", Map.of("discipline", skill.disciplineId().asString()));
        }

        SkillProgress cur = state.skills().get(skillId);
        int curLv = cur != null ? cur.learnedLevel() : 0;
        if (curLv >= skill.progression().maxLevel()) {
            return fail(TransactionResult.Code.ALREADY_MAX_LEVEL, "tx.already-max", Map.of("skill", skill.display().name()));
        }
        int nextLv = curLv + 1;

        // First unlock checks: parents, requirements, conflicts, permissions, advancements
        if (curLv == 0) {
            for (WeaveKey parent : skill.graph().parents()) {
                if (learnedLevel(state, parent) <= 0) {
                    return fail(TransactionResult.Code.MISSING_PARENT, "tx.missing-parent", Map.of("parent", parent.asString()));
                }
            }
            for (var reqD : skill.unlockGate().requiredDisciplines().entrySet()) {
                if (levelOf(state, reqD.getKey()) < reqD.getValue()) {
                    return fail(TransactionResult.Code.MISSING_DISCIPLINE_LEVEL, "tx.missing-discipline-level",
                            Map.of("discipline", reqD.getKey().asString(), "level", String.valueOf(reqD.getValue())));
                }
            }
            for (WeaveKey reqS : skill.unlockGate().requiredSkills()) {
                if (learnedLevel(state, reqS) <= 0) {
                    return fail(TransactionResult.Code.MISSING_SKILL_REQUIREMENT, "tx.missing-skill-req", Map.of("skill", reqS.asString()));
                }
            }
            for (String perm : skill.unlockGate().requiredPermissions()) {
                if (!gates.hasPermission(perm)) {
                    return fail(TransactionResult.Code.MISSING_PERMISSION, "tx.missing-permission", Map.of("permission", perm));
                }
            }
            for (String adv : skill.unlockGate().requiredAdvancements()) {
                if (!gates.hasAdvancement(adv)) {
                    return fail(TransactionResult.Code.MISSING_ADVANCEMENT, "tx.missing-advancement", Map.of("advancement", adv));
                }
            }
            Outcome conflictFail = checkConflicts(snapshot, state, skill, false);
            if (conflictFail != null) return conflictFail;
        }

        BudgetMode mode = disc.effectiveBudgetMode(snapshot.settings().defaultBudgetMode());
        int pointCost = (mode == BudgetMode.CAPACITY) ? 0 : pointCostForLevel(skill, nextLv);
        double moneyCost = moneyCostForLevel(skill, nextLv);

        DisciplineProgress dp = state.disciplines().computeIfAbsent(
                disc.id(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs)
        );
        int totalAvailablePts = dp.spendablePoints() + state.globalPoints();
        if (pointCost > totalAvailablePts) {
            return fail(TransactionResult.Code.INSUFFICIENT_POINTS, "tx.insufficient-points",
                    Map.of("need", String.valueOf(pointCost), "have", String.valueOf(totalAvailablePts)));
        }
        if (moneyCost > 0.0 && !gates.hasMoney(moneyCost)) {
            return fail(TransactionResult.Code.INSUFFICIENT_MONEY, "tx.insufficient-money",
                    Map.of("need", String.valueOf(moneyCost)));
        }

        // Determine auto-equip status under mode
        boolean wantEquip = cur != null ? cur.equipped() : true;
        if (mode == BudgetMode.CAPACITY || mode == BudgetMode.HYBRID) {
            WeaveKey capScope = disc.capacityFormula() != null ? disc.id() : null;
            int maxCap = maxCapacity(snapshot, state, capScope != null ? disc : null);
            int curCap = usedCapacity(snapshot, state, capScope);
            int deltaCap = (cur != null && cur.equipped())
                    ? skillCapacityCost(skill, nextLv) - skillCapacityCost(skill, curLv)
                    : skillCapacityCost(skill, nextLv);
            if (curCap + deltaCap > maxCap) {
                if (mode == BudgetMode.CAPACITY) {
                    return fail(TransactionResult.Code.CAPACITY_EXCEEDED, "tx.capacity-exceeded",
                            Map.of("used", String.valueOf(curCap + deltaCap), "max", String.valueOf(maxCap)));
                }
                // In HYBRID mode, allow learning/upgrading while unequipped so progress is never blocked
                wantEquip = false;
            }
        }

        // Atomic withdraw
        if (moneyCost > 0.0 && !gates.withdrawMoney(moneyCost, "aetherweave:learn:" + skillId)) {
            return fail(TransactionResult.Code.INSUFFICIENT_MONEY, "tx.insufficient-money",
                    Map.of("need", String.valueOf(moneyCost)));
        }

        int dirty = ProfileState.DIRTY_SKILLS;
        int fromGlobal = 0;
        if (pointCost > 0) {
            int fromDisc = Math.min(dp.spendablePoints(), pointCost);
            fromGlobal = pointCost - fromDisc;
            if (fromDisc > 0) {
                state.disciplines().put(disc.id(), new DisciplineProgress(
                        disc.id(), dp.xp(), dp.level(), dp.spendablePoints() - fromDisc, dp.unlockedAtMs()));
                dirty |= ProfileState.DIRTY_DISCIPLINES;
            }
            if (fromGlobal > 0) {
                state.setGlobalPoints(state.globalPoints() - fromGlobal);
                dirty |= ProfileState.DIRTY_PLAYER;
            }
        }

        RefundReceipt oldReceipt = (cur != null && cur.refundReceipt() != null) ? cur.refundReceipt() : RefundReceipt.EMPTY;
        List<RefundReceipt.LevelCharge> history = new ArrayList<>(oldReceipt.history());
        history.add(new RefundReceipt.LevelCharge(nextLv, pointCost, moneyCost, nowMs));
        RefundReceipt nextReceipt = new RefundReceipt(
                oldReceipt.totalPointsSpent() + pointCost,
                oldReceipt.globalPointsSpent() + fromGlobal,
                oldReceipt.totalMoneySpent() + moneyCost,
                history
        );

        SkillProgress updated = new SkillProgress(
                skillId,
                nextLv,
                cur != null ? cur.masteryXp() : 0.0,
                cur != null ? cur.masteryLevel() : 0,
                wantEquip,
                cur != null ? cur.socketedAugments() : List.of(),
                cur != null ? cur.preferences() : Map.of(),
                cur != null ? cur.counters() : Map.of(),
                nextReceipt,
                cur != null ? cur.unlockedAtMs() : nowMs
        );
        boolean wasEquipped = cur != null && cur.equipped();
        state.skills().put(skillId, updated);
        state.deletedSkills().remove(skillId);
        if (wantEquip || wasEquipped) {
            syncActiveLoadout(state);
            dirty |= ProfileState.DIRTY_LOADOUTS;
        }
        String key = curLv == 0 ? "tx.learned" : "tx.upgraded";
        return new Outcome(TransactionResult.ok(key, nextLv, -pointCost, -moneyCost), dirty, List.of(skillId));
    }

    /** Unlearns a skill completely (with optional cascade to dependents) and refunds via its receipt. */
    public static Outcome unlearn(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            WeaveKey skillId,
            boolean cascade,
            GateChecks gates,
            long nowMs
    ) {
        SkillProgress rootProg = state.skills().get(skillId);
        if (rootProg == null || rootProg.learnedLevel() <= 0) {
            return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skillId.asString()));
        }

        Set<WeaveKey> toRemove = new LinkedHashSet<>();
        Deque<WeaveKey> queue = new ArrayDeque<>();
        queue.add(skillId);
        while (!queue.isEmpty()) {
            WeaveKey cur = queue.poll();
            if (!toRemove.add(cur)) continue;
            for (WeaveKey dep : snapshot.dependentsOf(cur)) {
                if (learnedLevel(state, dep) > 0 && !toRemove.contains(dep)) {
                    if (!cascade) {
                        return fail(TransactionResult.Code.HAS_DEPENDENTS, "tx.has-dependents", Map.of("dependent", dep.asString()));
                    }
                    queue.add(dep);
                }
            }
        }

        int totalRefundPts = 0;
        double totalRefundMoney = 0.0;
        int dirty = ProfileState.DIRTY_SKILLS | ProfileState.DIRTY_LOADOUTS;
        for (WeaveKey k : toRemove) {
            SkillProgress sp = state.skills().remove(k);
            if (sp == null) continue;
            state.deletedSkills().add(k);
            SkillDefinition def = snapshot.skill(k);
            double ratio = (def != null && def.unlockGate().refundRatio() >= 0.0)
                    ? def.unlockGate().refundRatio()
                    : snapshot.settings().defaultRefundRatio();
            RefundReceipt rec = sp.refundReceipt() != null ? sp.refundReceipt() : RefundReceipt.EMPTY;
            int pts = (int) Math.floor(rec.totalPointsSpent() * ratio);
            int globalRefund = Math.min(pts, (int) Math.floor(rec.globalPointsSpent() * ratio));
            int discRefund = Math.max(0, pts - globalRefund);
            double money = rec.totalMoneySpent() * ratio;
            totalRefundPts += pts;
            totalRefundMoney += money;
            if (globalRefund > 0) {
                state.setGlobalPoints(state.globalPoints() + globalRefund);
                dirty |= ProfileState.DIRTY_PLAYER;
            }
            if (discRefund > 0 && def != null) {
                DisciplineProgress dp = state.disciplines().computeIfAbsent(
                        def.disciplineId(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs));
                state.disciplines().put(def.disciplineId(), new DisciplineProgress(
                        def.disciplineId(), dp.xp(), dp.level(), dp.spendablePoints() + discRefund, dp.unlockedAtMs()));
                dirty |= ProfileState.DIRTY_DISCIPLINES;
            }
        }
        if (totalRefundMoney > 0.0) {
            gates.depositMoney(totalRefundMoney, "aetherweave:unlearn:" + skillId);
        }
        syncActiveLoadout(state);
        return new Outcome(
                TransactionResult.ok("tx.unlearned", 0, totalRefundPts, totalRefundMoney),
                dirty,
                List.copyOf(toRemove)
        );
    }

    public static Outcome setEquipped(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            WeaveKey skillId,
            boolean equipped
    ) {
        return setEquipped(snapshot, state, skillId, equipped, true);
    }

    private static Outcome setEquipped(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            WeaveKey skillId,
            boolean equipped,
            boolean syncLoadout
    ) {
        SkillDefinition skill = snapshot.skill(skillId);
        if (skill == null) {
            return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        }
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null || cur.learnedLevel() <= 0) {
            return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skill.display().name()));
        }
        if (cur.equipped() == equipped) {
            return new Outcome(TransactionResult.ok(equipped ? "tx.equipped" : "tx.unequipped", cur.learnedLevel(), 0, 0.0), 0, List.of());
        }
        if (equipped) {
            Outcome conflict = checkConflicts(snapshot, state, skill, true);
            if (conflict != null) return conflict;
            DisciplineDefinition disc = snapshot.discipline(skill.disciplineId());
            BudgetMode mode = disc != null
                    ? disc.effectiveBudgetMode(snapshot.settings().defaultBudgetMode())
                    : snapshot.settings().defaultBudgetMode();
            if (mode == BudgetMode.CAPACITY || mode == BudgetMode.HYBRID) {
                WeaveKey scope = (disc != null && disc.capacityFormula() != null) ? disc.id() : null;
                int maxCap = maxCapacity(snapshot, state, scope != null ? disc : null);
                int curCap = usedCapacity(snapshot, state, scope);
                int add = skillCapacityCost(skill, cur.learnedLevel());
                if (curCap + add > maxCap) {
                    return fail(TransactionResult.Code.CAPACITY_EXCEEDED, "tx.capacity-exceeded",
                            Map.of("used", String.valueOf(curCap + add), "max", String.valueOf(maxCap)));
                }
            }
        }
        state.skills().put(skillId, new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), equipped,
                cur.socketedAugments(), cur.preferences(), cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()
        ));
        if (syncLoadout) {
            syncActiveLoadout(state);
        }
        return new Outcome(
                TransactionResult.ok(equipped ? "tx.equipped" : "tx.unequipped", cur.learnedLevel(), 0, 0.0),
                ProfileState.DIRTY_SKILLS | ProfileState.DIRTY_LOADOUTS,
                List.of(skillId)
        );
    }

    public static int saveLoadout(ProfileState state, String loadoutId, String displayName) {
        Set<WeaveKey> equipped = new LinkedHashSet<>();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) equipped.add(sp.skillId());
        }
        LoadoutSpec prev = state.loadouts().get(loadoutId);
        Map<String, WeaveKey> bindings = prev != null ? prev.slotBindings() : Map.of();
        LoomBoardSpec board = prev != null ? prev.loomBoard() : state.activeLoomBoard();
        state.loadouts().put(loadoutId, new LoadoutSpec(loadoutId, displayName, equipped, bindings, board));
        state.deletedLoadouts().remove(loadoutId);
        state.setActiveLoadout(loadoutId);
        return ProfileState.DIRTY_LOADOUTS | ProfileState.DIRTY_PLAYER;
    }

    public static Outcome switchLoadout(WeaveRegistrySnapshot snapshot, ProfileState state, String loadoutId) {
        LoadoutSpec target = state.loadouts().get(loadoutId);
        if (target == null) {
            return fail(TransactionResult.Code.NOT_LEARNED, "tx.loadout-not-found", Map.of("loadout", loadoutId));
        }
        // First unequip all, then equip loadout members that remain learned & within capacity
        for (var e : new ArrayList<>(state.skills().entrySet())) {
            SkillProgress sp = e.getValue();
            if (sp.equipped()) {
                state.skills().put(e.getKey(), new SkillProgress(
                        sp.skillId(), sp.learnedLevel(), sp.masteryXp(), sp.masteryLevel(), false,
                        sp.socketedAugments(), sp.preferences(), sp.counters(), sp.refundReceipt(), sp.unlockedAtMs()));
            }
        }
        List<WeaveKey> applied = new ArrayList<>();
        for (WeaveKey id : target.equippedSkills()) {
            if (setEquipped(snapshot, state, id, true, false).result().success()) {
                applied.add(id);
            }
        }
        state.setActiveLoadout(loadoutId);
        syncActiveLoadout(state);
        return new Outcome(
                TransactionResult.ok("tx.loadout-switched", applied.size(), 0, 0.0),
                ProfileState.DIRTY_SKILLS | ProfileState.DIRTY_PLAYER | ProfileState.DIRTY_LOADOUTS,
                applied
        );
    }

    public static Outcome deleteLoadout(ProfileState state, String loadoutId) {
        if (loadoutId == null || loadoutId.isBlank() || "default".equalsIgnoreCase(loadoutId)) {
            return fail(TransactionResult.Code.CONFLICT_ACTIVE, "tx.loadout-delete-protected", Map.of("loadout", String.valueOf(loadoutId)));
        }
        LoadoutSpec removed = state.loadouts().remove(loadoutId);
        if (removed == null) {
            return fail(TransactionResult.Code.NOT_LEARNED, "tx.loadout-not-found", Map.of("loadout", loadoutId));
        }
        state.deletedLoadouts().add(loadoutId);
        int dirty = ProfileState.DIRTY_LOADOUTS;
        if (loadoutId.equals(state.activeLoadout())) {
            state.setActiveLoadout("default");
            syncActiveLoadout(state);
            dirty |= ProfileState.DIRTY_PLAYER;
        }
        return new Outcome(TransactionResult.ok("tx.loadout-deleted", 0, 0, 0.0), dirty, List.of());
    }

    public static int bindSlot(ProfileState state, String slotName, @Nullable WeaveKey skillId) {
        String activeId = state.activeLoadout();
        LoadoutSpec cur = state.loadouts().computeIfAbsent(activeId, id -> new LoadoutSpec(id, id, Set.of(), Map.of(), LoomBoardSpec.EMPTY));
        Map<String, WeaveKey> next = new LinkedHashMap<>(cur.slotBindings());
        if (skillId == null) next.remove(slotName);
        else next.put(slotName, skillId);
        state.loadouts().put(activeId, new LoadoutSpec(cur.loadoutId(), cur.name(), cur.equippedSkills(), next, cur.loomBoard()));
        return ProfileState.DIRTY_LOADOUTS;
    }

    public static XpGainOutcome grantDisciplineXp(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            DisciplineDefinition disc,
            double amount,
            long nowMs
    ) {
        DisciplineProgress cur = state.disciplines().computeIfAbsent(
                disc.id(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs));
        if (amount <= 0.0 || !Double.isFinite(amount)) {
            return new XpGainOutcome(cur.level(), cur.level(), 0, cur.xp(), xpRequiredForLevel(disc.xpFormula(), cur.level()), false);
        }
        int oldLv = cur.level();
        int lv = oldLv;
        double xp = cur.xp() + amount;
        int ptsGained = 0;
        while (lv < disc.maxLevel()) {
            double req = xpRequiredForLevel(disc.xpFormula(), lv);
            if (xp + 1e-9 < req) break;
            xp = Math.max(0.0, xp - req);
            lv++;
            int deltaPts = Math.max(0, (int) Math.floor(evalProg(disc.pointsPerLevelFormula(), lv, lv, disc.maxLevel(), state.masterLevel(), lv, state.prestigeCount(), 1.0)));
            ptsGained += deltaPts;
        }
        state.disciplines().put(disc.id(), new DisciplineProgress(
                disc.id(), xp, lv, cur.spendablePoints() + ptsGained, cur.unlockedAtMs()));

        // Advance bounded master XP / level
        double mXp = state.masterXp() + amount;
        int oldMasterLv = state.masterLevel();
        int mLv = oldMasterLv;
        int maxMasterLv = snapshot.runtimeRules().maxMasterLevel();
        while (mLv < maxMasterLv) {
            double req = xpRequiredForLevel(snapshot.settings().masterXpFormula(), mLv);
            if (mXp + 1e-9 < req) break;
            mXp = Math.max(0.0, mXp - req);
            mLv++;
            int gPts = Math.max(0, (int) Math.floor(evalProg(snapshot.settings().masterPointsPerLevelFormula(), mLv, mLv, maxMasterLv, mLv, lv, state.prestigeCount(), 0.0)));
            state.setGlobalPoints(state.globalPoints() + gPts);
        }
        state.setMasterXp(mXp);
        state.setMasterLevel(mLv);

        return new XpGainOutcome(oldLv, lv, ptsGained, xp, xpRequiredForLevel(disc.xpFormula(), lv), mLv > oldMasterLv);
    }

    public static int updatePreference(ProfileState state, WeaveKey skillId, String key, Object value) {
        return updatePreferences(state, skillId, Map.of(key, value));
    }

    public static int updatePreferences(ProfileState state, WeaveKey skillId, Map<String, Object> updates) {
        if (updates == null || updates.isEmpty()) return 0;
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null) return 0;
        Map<String, Object> next = new LinkedHashMap<>(cur.preferences());
        next.putAll(updates);
        state.skills().put(skillId, new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                cur.socketedAugments(), next, cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()));
        return ProfileState.DIRTY_SKILLS;
    }

    /** Computes total weave socket count for a learned skill (honors {@code synergy.bonus_socket} resonance tag). */
    public static int maxSocketsFor(WeaveRegistrySnapshot snapshot, ProfileState state, SkillDefinition skill, int level) {
        if (level <= 0 || skill.progression().socketsFormula() == null) return 0;
        int base = Math.max(0, (int) Math.floor(evalProg(
                skill.progression().socketsFormula(), level, level, skill.progression().maxLevel(), state.masterLevel(), 1, state.prestigeCount(), 0.0)));
        if (base <= 0) return 0;
        return hasSynergyTag(snapshot, state, snapshot.bonusSocketTag()) ? Math.min(4, base + 1) : base;
    }

    public static Outcome socketAugment(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            WeaveKey skillId,
            WeaveKey augmentId,
            boolean requireCatalogUnlock
    ) {
        SkillDefinition skill = snapshot.skill(skillId);
        if (skill == null) return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null || cur.learnedLevel() <= 0) return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skill.display().name()));
        AugmentDefinition aug = snapshot.augment(augmentId);
        if (aug == null) return fail(TransactionResult.Code.SKILL_NOT_FOUND, "augment.not-found", Map.of("augment", augmentId.asString()));
        if (requireCatalogUnlock && !state.hasRune(augmentId)) {
            return fail(TransactionResult.Code.MISSING_SKILL_REQUIREMENT, "augment.locked", Map.of("augment", aug.display().name()));
        }
        int cap = maxSocketsFor(snapshot, state, skill, cur.learnedLevel());
        if (cur.socketedAugments().size() >= cap) {
            return fail(TransactionResult.Code.CAPACITY_EXCEEDED, "augment.no-free-socket",
                    Map.of("used", String.valueOf(cur.socketedAugments().size()), "max", String.valueOf(cap)));
        }
        List<AugmentDefinition> existing = resolveSocketedAugments(snapshot, cur.socketedAugments());
        var compat = AugmentCompiler.checkCompatible(skill, aug, existing);
        if (!compat.compatible()) {
            return fail(TransactionResult.Code.CONFLICT_ACTIVE, compat.reasonKey(), compat.params());
        }
        List<String> next = new ArrayList<>(cur.socketedAugments());
        next.add(augmentId.asString());
        state.skills().put(skillId, new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                next, cur.preferences(), cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()));
        return new Outcome(TransactionResult.ok("augment.socketed", next.size(), 0, 0.0), ProfileState.DIRTY_SKILLS, List.of(skillId));
    }

    public static Outcome unsocketAugment(ProfileState state, WeaveKey skillId, WeaveKey augmentId) {
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null) return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skillId.asString()));
        List<String> next = new ArrayList<>(cur.socketedAugments());
        boolean removed = next.removeIf(raw -> augmentId.equals(WeaveKey.tryParse(raw, "augment")));
        if (!removed) {
            return fail(TransactionResult.Code.NOT_LEARNED, "augment.not-socketed", Map.of("augment", augmentId.asString()));
        }
        state.skills().put(skillId, new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                next, cur.preferences(), cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()));
        return new Outcome(TransactionResult.ok("augment.unsocketed", next.size(), 0, 0.0), ProfileState.DIRTY_SKILLS, List.of(skillId));
    }

    /** Evaluates all data-driven augment unlock rules and returns newly unlocked augment definitions. */
    public static List<AugmentDefinition> syncAutoUnlockedAugments(WeaveRegistrySnapshot snapshot, ProfileState state) {
        if (snapshot == null || state == null || snapshot.augments().isEmpty()) return List.of();
        List<AugmentDefinition> newlyUnlocked = new ArrayList<>();
        int masterLv = state.masterLevel();
        for (AugmentDefinition aug : snapshot.augments().values()) {
            if (state.hasRune(aug.id())) continue;
            var rule = aug.unlockRule();
            if (!rule.isAutoUnlockable()) continue;
            boolean ok = rule.unlockedByDefault();
            if (!ok && rule.masterLevel() > 0 && masterLv >= rule.masterLevel()) {
                ok = true;
            }
            if (!ok && rule.disciplineId() != null && rule.disciplineLevel() > 0) {
                DisciplineProgress dp = state.disciplines().get(rule.disciplineId());
                if (dp != null && dp.level() >= rule.disciplineLevel()) {
                    ok = true;
                }
            }
            if (ok) {
                state.runes().put(aug.id(), new RuneProgress(aug.id(), 1, 0, System.currentTimeMillis()));
                newlyUnlocked.add(aug);
            }
        }
        return newlyUnlocked;
    }

    /** Validates and persists an updated 2D Loom Board on the active Loadout, syncing equipped Form flags. */
    public static Outcome applyLoomBoard(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            LoomBoardSpec nextBoard,
            boolean bypassOwnership
    ) {
        LoomBoardSpec safeBoard = nextBoard != null ? nextBoard : LoomBoardSpec.EMPTY;
        var compiled = com.aether.weave.engine.loom.LoomGridCompiler.compile(snapshot, state.toView(), safeBoard, bypassOwnership);
        if (!compiled.withinCapacity()) {
            return fail(TransactionResult.Code.CAPACITY_EXCEEDED, "tx.capacity-exceeded",
                    Map.of("used", String.valueOf(compiled.loadUsed()), "max", String.valueOf(compiled.maxLoad())));
        }
        WeaveKey resolvedRes = compiled.activeResonance() != null ? compiled.activeResonance().id() : null;
        LoomBoardSpec normalizedBoard = safeBoard.withActiveResonance(resolvedRes);
        Set<WeaveKey> activeFormKeys = new LinkedHashSet<>(compiled.formsBySkill().keySet());
        if (resolvedRes != null) activeFormKeys.add(resolvedRes);

        for (var e : new ArrayList<>(state.skills().entrySet())) {
            SkillProgress sp = e.getValue();
            boolean shouldEquip = activeFormKeys.contains(e.getKey());
            if (sp.equipped() != shouldEquip) {
                state.skills().put(e.getKey(), new SkillProgress(
                        sp.skillId(), sp.learnedLevel(), sp.masteryXp(), sp.masteryLevel(), shouldEquip,
                        sp.socketedAugments(), sp.preferences(), sp.counters(), sp.refundReceipt(), sp.unlockedAtMs()));
            }
        }
        String activeId = state.activeLoadout();
        LoadoutSpec cur = state.loadouts().computeIfAbsent(activeId, id -> new LoadoutSpec(id, id, Set.of(), Map.of(), LoomBoardSpec.EMPTY));
        state.loadouts().put(activeId, new LoadoutSpec(cur.loadoutId(), cur.name(), activeFormKeys, cur.slotBindings(), normalizedBoard));
        return new Outcome(
                TransactionResult.ok("tx.loom-saved", activeFormKeys.size(), 0, 0.0),
                ProfileState.DIRTY_LOADOUTS | ProfileState.DIRTY_SKILLS,
                List.copyOf(activeFormKeys)
        );
    }

    /** Evaluates auto-unlock rules for Conduits (in addition to Runes). */
    public static List<com.aether.weave.api.model.LoomModels.ConduitDefinition> syncAutoUnlockedConduits(
            WeaveRegistrySnapshot snapshot,
            ProfileState state
    ) {
        if (snapshot == null || state == null || snapshot.conduits().isEmpty()) return List.of();
        List<com.aether.weave.api.model.LoomModels.ConduitDefinition> newly = new ArrayList<>();
        int masterLv = state.masterLevel();
        for (var cd : snapshot.conduits().values()) {
            if (state.hasRune(cd.id())) continue;
            var rule = cd.unlockRule();
            if (!rule.isAutoUnlockable()) continue;
            boolean ok = rule.unlockedByDefault();
            if (!ok && rule.masterLevel() > 0 && masterLv >= rule.masterLevel()) ok = true;
            if (!ok && rule.disciplineId() != null && rule.disciplineLevel() > 0) {
                DisciplineProgress dp = state.disciplines().get(rule.disciplineId());
                if (dp != null && dp.level() >= rule.disciplineLevel()) ok = true;
            }
            if (ok) {
                state.runes().put(cd.id(), new RuneProgress(cd.id(), 1, 0, System.currentTimeMillis()));
                newly.add(cd);
            }
        }
        return newly;
    }

    /** Absorbs physical Rune/Conduit copies into virtual catalog progression (Lv.1 -> Lv.5 + overflow dust). */
    public static AbsorbOutcome absorbRuneCopies(ProfileState state, WeaveKey runeId, RuneRarity rarity, int copies, long nowMs) {
        RuneProgress existing = state.runes().get(runeId);
        AbsorbOutcome out = RuneProgress.absorb(existing, runeId, rarity, copies, nowMs);
        state.runes().put(runeId, out.updated());
        if (out.gainedDust() > 0) {
            state.addLoomDust(out.gainedDust());
        }
        return out;
    }

    /** Increments a skill counter and returns any {@link MilestoneSpec} newly completed by this increment. */
    public static List<MilestoneSpec> incrementCounter(
            SkillDefinition skill,
            ProfileState state,
            String counterKey,
            double delta,
            long nowMs
    ) {
        SkillProgress cur = state.skills().get(skill.id());
        if (cur == null || delta <= 0.0) return List.of();
        Map<String, Double> counters = new LinkedHashMap<>(cur.counters());
        double nextVal = counters.getOrDefault(counterKey, 0.0) + delta;
        counters.put(counterKey, nextVal);
        state.skills().put(skill.id(), new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                cur.socketedAugments(), cur.preferences(), counters, cur.refundReceipt(), cur.unlockedAtMs()));

        List<MilestoneSpec> unlocked = new ArrayList<>();
        for (MilestoneSpec ms : skill.milestones()) {
            if (ms.type() != MilestoneSpec.Kind.COUNTER || !counterKey.equalsIgnoreCase(ms.counter())) continue;
            String mKey = skill.id().asString() + ":" + ms.id();
            MilestoneProgress prev = state.milestones().get(mKey);
            if (prev != null && prev.isCompleted()) continue;
            if (nextVal + 1e-9 >= ms.target()) {
                state.milestones().put(mKey, new MilestoneProgress(mKey, nextVal, nowMs));
                unlocked.add(ms);
            } else {
                state.milestones().put(mKey, new MilestoneProgress(mKey, nextVal, 0L));
            }
        }
        return unlocked;
    }

    /** Marks an {@code EVENT}-type (or explicit) milestone completed if not yet earned. */
    public static @Nullable MilestoneSpec grantMilestone(SkillDefinition skill, ProfileState state, String milestoneId, long nowMs) {
        for (MilestoneSpec ms : skill.milestones()) {
            if (!ms.id().equalsIgnoreCase(milestoneId)) continue;
            String mKey = skill.id().asString() + ":" + ms.id();
            MilestoneProgress prev = state.milestones().get(mKey);
            if (prev != null && prev.isCompleted()) return null;
            state.milestones().put(mKey, new MilestoneProgress(mKey, ms.target(), nowMs));
            return ms;
        }
        return null;
    }

    private static @Nullable Outcome checkConflicts(
            WeaveRegistrySnapshot snapshot,
            ProfileState state,
            SkillDefinition skill,
            boolean equippedOnly
    ) {
        Predicate<WeaveKey> activePred = equippedOnly
                ? k -> { SkillProgress sp = state.skills().get(k); return sp != null && sp.learnedLevel() > 0 && sp.equipped(); }
                : k -> learnedLevel(state, k) > 0;

        for (WeaveKey c : snapshot.allConflictsOf(skill.id())) {
            if (!c.equals(skill.id()) && activePred.test(c)) {
                return fail(TransactionResult.Code.CONFLICT_ACTIVE, "tx.conflict-active", Map.of("conflict", c.asString()));
            }
        }
        String group = skill.graph().conflictGroup();
        if (group != null && !group.isBlank()) {
            int limit = snapshot.maxInConflictGroup(group, skill.graph().maxInGroup());
            int count = 0;
            for (WeaveKey peer : snapshot.skillsInConflictGroup(group)) {
                if (!peer.equals(skill.id()) && activePred.test(peer)) count++;
            }
            if (count >= limit) {
                return fail(TransactionResult.Code.CONFLICT_GROUP_LIMIT, "tx.conflict-group-limit",
                        Map.of("group", group, "limit", String.valueOf(limit)));
            }
        }
        return null;
    }

    private static void syncActiveLoadout(ProfileState state) {
        String id = state.activeLoadout();
        LoadoutSpec cur = state.loadouts().get(id);
        Set<WeaveKey> eq = new LinkedHashSet<>();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) eq.add(sp.skillId());
        }
        state.loadouts().put(id, new LoadoutSpec(
                id,
                cur != null ? cur.name() : id,
                eq,
                cur != null ? cur.slotBindings() : Map.of(),
                cur != null ? cur.loomBoard() : LoomBoardSpec.EMPTY
        ));
    }

    private static int learnedLevel(ProfileState state, WeaveKey skillId) {
        SkillProgress sp = state.skills().get(skillId);
        return sp != null ? sp.learnedLevel() : 0;
    }

    private static int levelOf(ProfileState state, WeaveKey discId) {
        DisciplineProgress dp = state.disciplines().get(discId);
        return dp != null ? dp.level() : 1;
    }

    private static double evalProg(String formula, double level, double nextLevel, double maxLevel,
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

    private static Outcome fail(TransactionResult.Code code, String key, Map<String, String> placeholders) {
        return new Outcome(TransactionResult.fail(code, key, placeholders), 0, List.of());
    }
}

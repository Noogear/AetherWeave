package com.aether.weave.engine.runtime;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

import static com.aether.weave.engine.runtime.ProgressionFormulaHelper.*;

/**
 * Atomic dual-mode progression transaction engine ({@code SKILL_POINTS}, {@code CAPACITY}, {@code HYBRID}).
 * Pure platform-agnostic logic delegating formulas to {@link ProgressionFormulaHelper} and
 * loadout/loom/milestone operations to {@link LoomAndLoadoutTransactions}.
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

    private LearningTransactionEngine() {}

    public static Outcome learnOrUpgrade(
            WeaveRegistrySnapshot snapshot, ProfileState state, WeaveKey skillId, GateChecks gates, long nowMs
    ) {
        FoldModule skill = snapshot.skill(skillId);
        if (skill == null || skill.asSkill() == null) {
            return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        }
        AttachmentSpec.Skill sk = skill.asSkill();
        DisciplineDefinition disc = snapshot.discipline(sk.disciplineId());
        if (disc == null) {
            return fail(TransactionResult.Code.DISCIPLINE_NOT_FOUND, "tx.discipline-not-found", Map.of("discipline", sk.disciplineId().asString()));
        }

        SkillProgress cur = state.skills().get(skillId);
        int curLv = cur != null ? cur.learnedLevel() : 0;
        if (curLv >= skill.maxLevel()) {
            return fail(TransactionResult.Code.ALREADY_MAX_LEVEL, "tx.already-max", Map.of("skill", skill.baseDisplay().name()));
        }
        int nextLv = curLv + 1;

        if (curLv == 0) {
            Outcome gateFail = verifyUnlockGates(snapshot, state, skill, sk, gates);
            if (gateFail != null) return gateFail;
        }

        BudgetMode mode = disc.effectiveBudgetMode(snapshot.settings().defaultBudgetMode());
        int pointCost = (mode == BudgetMode.CAPACITY) ? 0 : pointCostForLevel(skill, nextLv);
        double moneyCost = moneyCostForLevel(skill, nextLv);

        DisciplineProgress dp = state.disciplines().computeIfAbsent(disc.id(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs));
        int totalAvailablePts = dp.spendablePoints() + state.globalPoints();
        if (pointCost > totalAvailablePts) {
            return fail(TransactionResult.Code.INSUFFICIENT_POINTS, "tx.insufficient-points",
                    Map.of("need", String.valueOf(pointCost), "have", String.valueOf(totalAvailablePts)));
        }
        if (moneyCost > 0.0 && !gates.hasMoney(moneyCost)) {
            return fail(TransactionResult.Code.INSUFFICIENT_MONEY, "tx.insufficient-money", Map.of("need", String.valueOf(moneyCost)));
        }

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
                wantEquip = false;
            }
        }

        if (moneyCost > 0.0 && !gates.withdrawMoney(moneyCost, "aetherweave:learn:" + skillId)) {
            return fail(TransactionResult.Code.INSUFFICIENT_MONEY, "tx.insufficient-money", Map.of("need", String.valueOf(moneyCost)));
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
                oldReceipt.totalMoneySpent() + moneyCost, history);

        SkillProgress updated = new SkillProgress(
                skillId, nextLv,
                cur != null ? cur.masteryXp() : 0.0, cur != null ? cur.masteryLevel() : 0, wantEquip,
                cur != null ? cur.socketedAugments() : List.of(), cur != null ? cur.preferences() : Map.of(),
                cur != null ? cur.counters() : Map.of(), nextReceipt, cur != null ? cur.unlockedAtMs() : nowMs);
        boolean wasEquipped = cur != null && cur.equipped();
        state.skills().put(skillId, updated);
        state.deletedSkills().remove(skillId);
        if (wantEquip || wasEquipped) {
            LoomAndLoadoutTransactions.syncActiveLoadout(state);
            dirty |= ProfileState.DIRTY_LOADOUTS;
        }
        return new Outcome(TransactionResult.ok(curLv == 0 ? "tx.learned" : "tx.upgraded", nextLv, -pointCost, -moneyCost), dirty, List.of(skillId));
    }

    public static Outcome unlearn(
            WeaveRegistrySnapshot snapshot, ProfileState state, WeaveKey skillId, boolean cascade, GateChecks gates, long nowMs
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
                    if (!cascade) return fail(TransactionResult.Code.HAS_DEPENDENTS, "tx.has-dependents", Map.of("dependent", dep.asString()));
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
            FoldModule def = snapshot.skill(k);
            AttachmentSpec.Skill sk = def != null ? def.asSkill() : null;
            double ratio = (sk != null && sk.unlockGate().refundRatio() >= 0.0)
                    ? sk.unlockGate().refundRatio() : snapshot.settings().defaultRefundRatio();
            RefundReceipt rec = sp.refundReceipt() != null ? sp.refundReceipt() : RefundReceipt.EMPTY;
            int pts = (int) Math.floor(rec.totalPointsSpent() * ratio);
            int globalRefund = Math.min(pts, (int) Math.floor(rec.globalPointsSpent() * ratio));
            int discRefund = Math.max(0, pts - globalRefund);
            totalRefundPts += pts;
            totalRefundMoney += rec.totalMoneySpent() * ratio;
            if (globalRefund > 0) {
                state.setGlobalPoints(state.globalPoints() + globalRefund);
                dirty |= ProfileState.DIRTY_PLAYER;
            }
            if (discRefund > 0 && sk != null) {
                DisciplineProgress dp = state.disciplines().computeIfAbsent(sk.disciplineId(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs));
                state.disciplines().put(sk.disciplineId(), new DisciplineProgress(
                        sk.disciplineId(), dp.xp(), dp.level(), dp.spendablePoints() + discRefund, dp.unlockedAtMs()));
                dirty |= ProfileState.DIRTY_DISCIPLINES;
            }
        }
        if (totalRefundMoney > 0.0) gates.depositMoney(totalRefundMoney, "aetherweave:unlearn:" + skillId);
        LoomAndLoadoutTransactions.syncActiveLoadout(state);
        return new Outcome(TransactionResult.ok("tx.unlearned", 0, totalRefundPts, totalRefundMoney), dirty, List.copyOf(toRemove));
    }

    public static Outcome setEquipped(WeaveRegistrySnapshot snapshot, ProfileState state, WeaveKey skillId, boolean equipped) {
        return setEquipped(snapshot, state, skillId, equipped, true);
    }

    static Outcome setEquipped(
            WeaveRegistrySnapshot snapshot, ProfileState state, WeaveKey skillId, boolean equipped, boolean syncLoadout
    ) {
        FoldModule skill = snapshot.skill(skillId);
        if (skill == null || skill.asSkill() == null) {
            return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        }
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null || cur.learnedLevel() <= 0) {
            return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skill.baseDisplay().name()));
        }
        if (cur.equipped() == equipped) {
            return new Outcome(TransactionResult.ok(equipped ? "tx.equipped" : "tx.unequipped", cur.learnedLevel(), 0, 0.0), 0, List.of());
        }
        if (equipped) {
            Outcome conflict = checkConflicts(snapshot, state, skill, true);
            if (conflict != null) return conflict;
            DisciplineDefinition disc = snapshot.discipline(skill.asSkill().disciplineId());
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
                cur.socketedAugments(), cur.preferences(), cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()));
        if (syncLoadout) LoomAndLoadoutTransactions.syncActiveLoadout(state);
        return new Outcome(
                TransactionResult.ok(equipped ? "tx.equipped" : "tx.unequipped", cur.learnedLevel(), 0, 0.0),
                ProfileState.DIRTY_SKILLS | ProfileState.DIRTY_LOADOUTS, List.of(skillId));
    }

    public static XpGainOutcome grantDisciplineXp(
            WeaveRegistrySnapshot snapshot, ProfileState state, DisciplineDefinition disc, double amount, long nowMs
    ) {
        DisciplineProgress cur = state.disciplines().computeIfAbsent(disc.id(), id -> new DisciplineProgress(id, 0.0, 1, 0, nowMs));
        if (amount <= 0.0 || !Double.isFinite(amount)) {
            return new XpGainOutcome(cur.level(), cur.level(), 0, cur.xp(), xpRequiredForLevel(disc.xpFormula(), cur.level()), false);
        }
        int oldLv = cur.level(), lv = oldLv, ptsGained = 0;
        double xp = cur.xp() + amount;
        while (lv < disc.maxLevel()) {
            double req = xpRequiredForLevel(disc.xpFormula(), lv);
            if (xp + 1e-9 < req) break;
            xp = Math.max(0.0, xp - req);
            lv++;
            ptsGained += Math.max(0, (int) Math.floor(evalProg(disc.pointsPerLevelFormula(), lv, lv, disc.maxLevel(), state.masterLevel(), lv, state.prestigeCount(), 1.0)));
        }
        state.disciplines().put(disc.id(), new DisciplineProgress(disc.id(), xp, lv, cur.spendablePoints() + ptsGained, cur.unlockedAtMs()));

        double mXp = state.masterXp() + amount;
        int oldMasterLv = state.masterLevel(), mLv = oldMasterLv, maxMasterLv = snapshot.runtimeRules().maxMasterLevel();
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

    private static @Nullable Outcome verifyUnlockGates(
            WeaveRegistrySnapshot snapshot, ProfileState state, FoldModule skill, AttachmentSpec.Skill sk, GateChecks gates
    ) {
        for (WeaveKey parent : sk.graph().parents()) {
            if (learnedLevel(state, parent) <= 0) return fail(TransactionResult.Code.MISSING_PARENT, "tx.missing-parent", Map.of("parent", parent.asString()));
        }
        for (var reqD : sk.unlockGate().requiredDisciplines().entrySet()) {
            if (levelOf(state, reqD.getKey()) < reqD.getValue()) {
                return fail(TransactionResult.Code.MISSING_DISCIPLINE_LEVEL, "tx.missing-discipline-level",
                        Map.of("discipline", reqD.getKey().asString(), "level", String.valueOf(reqD.getValue())));
            }
        }
        for (WeaveKey reqS : sk.unlockGate().requiredSkills()) {
            if (learnedLevel(state, reqS) <= 0) return fail(TransactionResult.Code.MISSING_SKILL_REQUIREMENT, "tx.missing-skill-req", Map.of("skill", reqS.asString()));
        }
        for (String perm : sk.unlockGate().requiredPermissions()) {
            if (!gates.hasPermission(perm)) return fail(TransactionResult.Code.MISSING_PERMISSION, "tx.missing-permission", Map.of("permission", perm));
        }
        for (String adv : sk.unlockGate().requiredAdvancements()) {
            if (!gates.hasAdvancement(adv)) return fail(TransactionResult.Code.MISSING_ADVANCEMENT, "tx.missing-advancement", Map.of("advancement", adv));
        }
        return checkConflicts(snapshot, state, skill, false);
    }

    private static @Nullable Outcome checkConflicts(WeaveRegistrySnapshot snapshot, ProfileState state, FoldModule skill, boolean equippedOnly) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return null;
        Predicate<WeaveKey> activePred = equippedOnly
                ? k -> { SkillProgress sp = state.skills().get(k); return sp != null && sp.learnedLevel() > 0 && sp.equipped(); }
                : k -> learnedLevel(state, k) > 0;
        for (WeaveKey c : snapshot.allConflictsOf(skill.id())) {
            if (!c.equals(skill.id()) && activePred.test(c)) {
                return fail(TransactionResult.Code.CONFLICT_ACTIVE, "tx.conflict-active", Map.of("conflict", c.asString()));
            }
        }
        String group = sk.graph().conflictGroup();
        if (group != null && !group.isBlank()) {
            int limit = snapshot.maxInConflictGroup(group, sk.graph().maxInGroup());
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

    private static Outcome fail(TransactionResult.Code code, String key, Map<String, String> placeholders) {
        return new Outcome(TransactionResult.fail(code, key, placeholders), 0, List.of());
    }

    // ---- Delegated Facade Methods ----
    public static List<FoldModule> resolveSocketedRunes(WeaveRegistrySnapshot s, List<String> r) { return ProgressionFormulaHelper.resolveSocketedRunes(s, r); }
    public static boolean hasSynergyTag(WeaveRegistrySnapshot s, PlayerWeaveView v, HierarchicalTag t) { return ProgressionFormulaHelper.hasSynergyTag(s, v, t); }
    public static boolean hasSynergyTag(WeaveRegistrySnapshot s, ProfileState st, HierarchicalTag t) { return ProgressionFormulaHelper.hasSynergyTag(s, st, t); }
    public static int maxCapacity(WeaveRegistrySnapshot s, ProfileState st, @Nullable DisciplineDefinition d) { return ProgressionFormulaHelper.maxCapacity(s, st, d); }
    public static int maxCapacity(WeaveRegistrySnapshot s, PlayerWeaveView v, @Nullable DisciplineDefinition d) { return ProgressionFormulaHelper.maxCapacity(s, v, d); }
    public static int usedCapacity(WeaveRegistrySnapshot s, ProfileState st, @Nullable WeaveKey sc) { return ProgressionFormulaHelper.usedCapacity(s, st, sc); }
    public static int skillCapacityCost(FoldModule sk, int lv) { return ProgressionFormulaHelper.skillCapacityCost(sk, lv); }
    public static int pointCostForLevel(FoldModule sk, int lv) { return ProgressionFormulaHelper.pointCostForLevel(sk, lv); }
    public static double moneyCostForLevel(FoldModule sk, int lv) { return ProgressionFormulaHelper.moneyCostForLevel(sk, lv); }
    public static double xpRequiredForLevel(String f, int lv) { return ProgressionFormulaHelper.xpRequiredForLevel(f, lv); }
    public static int maxSocketsFor(WeaveRegistrySnapshot s, ProfileState st, FoldModule sk, int lv) { return ProgressionFormulaHelper.maxSocketsFor(s, st, sk, lv); }
    public static int saveLoadout(ProfileState st, String id, String name) { return LoomAndLoadoutTransactions.saveLoadout(st, id, name); }
    public static Outcome switchLoadout(WeaveRegistrySnapshot s, ProfileState st, String id) { return LoomAndLoadoutTransactions.switchLoadout(s, st, id); }
    public static Outcome deleteLoadout(ProfileState st, String id) { return LoomAndLoadoutTransactions.deleteLoadout(st, id); }
    public static int bindSlot(ProfileState st, String slot, @Nullable WeaveKey sk) { return LoomAndLoadoutTransactions.bindSlot(st, slot, sk); }
    public static int updatePreferences(ProfileState st, WeaveKey sk, Map<String, Object> u) { return LoomAndLoadoutTransactions.updatePreferences(st, sk, u); }
    public static Outcome socketAugment(WeaveRegistrySnapshot s, ProfileState st, WeaveKey sk, WeaveKey aug, boolean req) { return LoomAndLoadoutTransactions.socketAugment(s, st, sk, aug, req); }
    public static Outcome unsocketAugment(ProfileState st, WeaveKey sk, WeaveKey aug) { return LoomAndLoadoutTransactions.unsocketAugment(st, sk, aug); }
    public static List<FoldModule> syncAutoUnlockedRunes(WeaveRegistrySnapshot s, ProfileState st) { return LoomAndLoadoutTransactions.syncAutoUnlocked(s, st, s != null ? s.runes().values() : List.of()); }
    public static List<FoldModule> syncAutoUnlockedConduits(WeaveRegistrySnapshot s, ProfileState st) { return LoomAndLoadoutTransactions.syncAutoUnlocked(s, st, s != null ? s.conduits().values() : List.of()); }
    public static Outcome applyLoomBoard(WeaveRegistrySnapshot s, ProfileState st, LoomBoardSpec b, boolean byp) { return LoomAndLoadoutTransactions.applyLoomBoard(s, st, b, byp); }
    public static AbsorbOutcome absorbRuneCopies(ProfileState st, WeaveKey r, RuneRarity rar, int c, long now) { return LoomAndLoadoutTransactions.absorbRuneCopies(st, r, rar, c, now); }
    public static List<MilestoneSpec> incrementCounter(FoldModule sk, ProfileState st, String k, double d, long now) { return LoomAndLoadoutTransactions.incrementCounter(sk, st, k, d, now); }
    public static @Nullable MilestoneSpec grantMilestone(FoldModule sk, ProfileState st, String m, long now) { return LoomAndLoadoutTransactions.grantMilestone(sk, st, m, now); }
}

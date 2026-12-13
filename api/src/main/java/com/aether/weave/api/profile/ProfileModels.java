package com.aether.weave.api.profile;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.RuneProgress;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable public read-only snapshots of player progression state and transaction outcomes.
 */
public final class ProfileModels {
    private ProfileModels() {}

    public record DisciplineProgress(
            WeaveKey disciplineId,
            double xp,
            int level,
            int spendablePoints,
            long unlockedAtMs
    ) {}

    public record SkillProgress(
            WeaveKey skillId,
            int learnedLevel,
            double masteryXp,
            int masteryLevel,
            boolean equipped,
            List<String> socketedAugments,
            Map<String, Object> preferences,
            Map<String, Double> counters,
            @Nullable RefundReceipt refundReceipt,
            long unlockedAtMs
    ) {
        public SkillProgress {
            socketedAugments = socketedAugments != null ? List.copyOf(socketedAugments) : List.of();
            preferences = preferences != null ? Map.copyOf(preferences) : Map.of();
            counters = counters != null ? Map.copyOf(counters) : Map.of();
        }
    }

    public record RefundReceipt(
            int totalPointsSpent,
            int globalPointsSpent,
            double totalMoneySpent,
            List<LevelCharge> history
    ) {
        public static final RefundReceipt EMPTY = new RefundReceipt(0, 0, 0.0, List.of());
        public RefundReceipt(int totalPointsSpent, double totalMoneySpent, List<LevelCharge> history) {
            this(totalPointsSpent, 0, totalMoneySpent, history);
        }
        public RefundReceipt {
            history = history != null ? List.copyOf(history) : List.of();
        }
        public record LevelCharge(int targetLevel, int pointsSpent, double moneySpent, long timestampMs) {}
    }

    public record LoadoutSpec(
            String loadoutId,
            String name,
            Set<WeaveKey> equippedSkills,
            Map<String, WeaveKey> slotBindings,
            LoomBoardSpec loomBoard
    ) {
        public LoadoutSpec(String loadoutId, String name, Set<WeaveKey> equippedSkills, Map<String, WeaveKey> slotBindings) {
            this(loadoutId, name, equippedSkills, slotBindings, LoomBoardSpec.EMPTY);
        }

        public LoadoutSpec {
            equippedSkills = equippedSkills != null ? Set.copyOf(equippedSkills) : Set.of();
            slotBindings = slotBindings != null ? Map.copyOf(slotBindings) : Map.of();
            loomBoard = loomBoard != null ? loomBoard : LoomBoardSpec.EMPTY;
        }
    }

    public record TempSkillGrant(
            WeaveKey skillId,
            int level,
            boolean remember,
            long expiresAtMs,
            String source
    ) {
        public boolean isExpired(long nowMs) {
            return expiresAtMs > 0L && nowMs >= expiresAtMs;
        }
    }

    public record MilestoneProgress(
            String milestoneId,
            double value,
            long completedAtMs
    ) {
        public boolean isCompleted() {
            return completedAtMs > 0L;
        }
    }

    public record PlayerWeaveView(
            UUID playerId,
            double masterXp,
            int masterLevel,
            int globalPoints,
            String activeLoadout,
            int prestigeCount,
            long version,
            Map<WeaveKey, DisciplineProgress> disciplines,
            Map<WeaveKey, SkillProgress> skills,
            Map<String, LoadoutSpec> loadouts,
            Map<String, MilestoneProgress> milestones,
            Map<WeaveKey, TempSkillGrant> tempSkills,
            Map<String, Double> resources,
            Map<WeaveKey, RuneProgress> runes,
            int loomDust,
            Set<WeaveKey> discoveredAspects
    ) {
        public PlayerWeaveView(
                UUID playerId,
                double masterXp,
                int masterLevel,
                int globalPoints,
                String activeLoadout,
                int prestigeCount,
                long version,
                Map<WeaveKey, DisciplineProgress> disciplines,
                Map<WeaveKey, SkillProgress> skills,
                Map<String, LoadoutSpec> loadouts,
                Map<String, MilestoneProgress> milestones,
                Map<WeaveKey, TempSkillGrant> tempSkills,
                Map<String, Double> resources
        ) {
            this(playerId, masterXp, masterLevel, globalPoints, activeLoadout, prestigeCount, version,
                    disciplines, skills, loadouts, milestones, tempSkills, resources, Map.of(), 0, Set.of());
        }

        public PlayerWeaveView {
            runes = runes != null ? Map.copyOf(runes) : Map.of();
            loomDust = Math.max(0, loomDust);
            discoveredAspects = discoveredAspects != null ? Set.copyOf(discoveredAspects) : Set.of();
        }

        public LoomBoardSpec activeLoomBoard() {
            LoadoutSpec ls = loadouts.get(activeLoadout);
            return ls != null ? ls.loomBoard() : LoomBoardSpec.EMPTY;
        }

        public int effectiveLevel(WeaveKey skillId) {
            SkillProgress sp = skills.get(skillId);
            int base = sp != null ? sp.learnedLevel() : 0;
            TempSkillGrant grant = tempSkills.get(skillId);
            int temp = (grant != null && !grant.isExpired(System.currentTimeMillis())) ? grant.level() : 0;
            return Math.max(base, temp);
        }

        public boolean isEquippedOrTemp(WeaveKey skillId) {
            TempSkillGrant grant = tempSkills.get(skillId);
            if (grant != null && !grant.isExpired(System.currentTimeMillis()) && grant.level() > 0) {
                return true;
            }
            SkillProgress sp = skills.get(skillId);
            return sp != null && sp.learnedLevel() > 0 && sp.equipped();
        }
    }

    public record TransactionResult(
            boolean success,
            Code code,
            String messageKey,
            Map<String, String> placeholders,
            int newLevel,
            int pointsDelta,
            double moneyDelta
    ) {
        public enum Code {
            OK,
            ALREADY_MAX_LEVEL,
            NOT_LEARNED,
            SKILL_NOT_FOUND,
            DISCIPLINE_NOT_FOUND,
            MISSING_PARENT,
            MISSING_DISCIPLINE_LEVEL,
            MISSING_SKILL_REQUIREMENT,
            MISSING_PERMISSION,
            MISSING_ADVANCEMENT,
            CONFLICT_ACTIVE,
            CONFLICT_GROUP_LIMIT,
            INSUFFICIENT_POINTS,
            INSUFFICIENT_MONEY,
            INSUFFICIENT_ITEMS,
            CAPACITY_EXCEEDED,
            HAS_DEPENDENTS,
            BUSY
        }

        public static TransactionResult ok(String messageKey, int newLevel, int pointsDelta, double moneyDelta) {
            return new TransactionResult(true, Code.OK, messageKey, Map.of(), newLevel, pointsDelta, moneyDelta);
        }

        public static TransactionResult fail(Code code, String messageKey, Map<String, String> placeholders) {
            return new TransactionResult(false, code, messageKey, placeholders != null ? Map.copyOf(placeholders) : Map.of(), 0, 0, 0.0);
        }
    }
}

package com.aether.weave.engine.runtime;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import com.aether.weave.engine.runtime.LearningTransactionEngine.Outcome;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Loadout switching, slot bindings, preferences, rune socketing, Loom board persistence, and milestones. */
public final class LoomAndLoadoutTransactions {

    private LoomAndLoadoutTransactions() {}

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
            if (LearningTransactionEngine.setEquipped(snapshot, state, id, true, false).result().success()) {
                applied.add(id);
            }
        }
        state.setActiveLoadout(loadoutId);
        syncActiveLoadout(state);
        return new Outcome(
                TransactionResult.ok("tx.loadout-switched", applied.size(), 0, 0.0),
                ProfileState.DIRTY_SKILLS | ProfileState.DIRTY_PLAYER | ProfileState.DIRTY_LOADOUTS,
                applied);
    }

    public static Outcome deleteLoadout(ProfileState state, String loadoutId) {
        if (loadoutId == null || loadoutId.isBlank() || "default".equalsIgnoreCase(loadoutId)) {
            return fail(TransactionResult.Code.CONFLICT_ACTIVE, "tx.loadout-delete-protected", Map.of("loadout", String.valueOf(loadoutId)));
        }
        if (state.loadouts().remove(loadoutId) == null) {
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

    public static Outcome socketAugment(
            WeaveRegistrySnapshot snapshot, ProfileState state, WeaveKey skillId, WeaveKey augmentId, boolean requireCatalogUnlock
    ) {
        FoldModule skill = snapshot.skill(skillId);
        if (skill == null) return fail(TransactionResult.Code.SKILL_NOT_FOUND, "tx.skill-not-found", Map.of("skill", skillId.asString()));
        SkillProgress cur = state.skills().get(skillId);
        if (cur == null || cur.learnedLevel() <= 0) return fail(TransactionResult.Code.NOT_LEARNED, "tx.not-learned", Map.of("skill", skill.baseDisplay().name()));
        FoldModule aug = snapshot.rune(augmentId);
        if (aug == null) return fail(TransactionResult.Code.SKILL_NOT_FOUND, "augment.not-found", Map.of("augment", augmentId.asString()));
        if (requireCatalogUnlock && !state.hasRune(augmentId)) {
            return fail(TransactionResult.Code.MISSING_SKILL_REQUIREMENT, "augment.locked", Map.of("augment", aug.baseDisplay().name()));
        }
        int cap = ProgressionFormulaHelper.maxSocketsFor(snapshot, state, skill, cur.learnedLevel());
        if (cur.socketedAugments().size() >= cap) {
            return fail(TransactionResult.Code.CAPACITY_EXCEEDED, "augment.no-free-socket",
                    Map.of("used", String.valueOf(cur.socketedAugments().size()), "max", String.valueOf(cap)));
        }
        List<FoldModule> existing = ProgressionFormulaHelper.resolveSocketedRunes(snapshot, cur.socketedAugments());
        var compat = LoomGridCompiler.checkCompatible(skill, aug, existing);
        if (!compat.compatible()) return fail(TransactionResult.Code.CONFLICT_ACTIVE, compat.reasonKey(), compat.params());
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
        if (!next.removeIf(raw -> augmentId.equals(WeaveKey.tryParse(raw, "augment")))) {
            return fail(TransactionResult.Code.NOT_LEARNED, "augment.not-socketed", Map.of("augment", augmentId.asString()));
        }
        state.skills().put(skillId, new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                next, cur.preferences(), cur.counters(), cur.refundReceipt(), cur.unlockedAtMs()));
        return new Outcome(TransactionResult.ok("augment.unsocketed", next.size(), 0, 0.0), ProfileState.DIRTY_SKILLS, List.of(skillId));
    }

    public static List<FoldModule> syncAutoUnlocked(WeaveRegistrySnapshot snapshot, ProfileState state, Collection<FoldModule> candidates) {
        if (snapshot == null || state == null || candidates.isEmpty()) return List.of();
        List<FoldModule> newlyUnlocked = new ArrayList<>();
        int masterLv = state.masterLevel();
        for (FoldModule mod : candidates) {
            var rule = mod.asRune() != null ? mod.asRune().unlockRule()
                    : (mod.asConduit() != null ? mod.asConduit().unlockRule() : null);
            if (rule == null || state.hasRune(mod.id()) || !rule.isAutoUnlockable()) continue;
            boolean ok = rule.unlockedByDefault();
            if (!ok && rule.masterLevel() > 0 && masterLv >= rule.masterLevel()) ok = true;
            if (!ok && rule.disciplineId() != null && rule.disciplineLevel() > 0) {
                DisciplineProgress dp = state.disciplines().get(rule.disciplineId());
                if (dp != null && dp.level() >= rule.disciplineLevel()) ok = true;
            }
            if (ok) {
                state.runes().put(mod.id(), new RuneProgress(mod.id(), 1, 0, System.currentTimeMillis()));
                newlyUnlocked.add(mod);
            }
        }
        return newlyUnlocked;
    }

    public static Outcome applyLoomBoard(
            WeaveRegistrySnapshot snapshot, ProfileState state, LoomBoardSpec nextBoard, boolean bypassOwnership
    ) {
        LoomBoardSpec safeBoard = nextBoard != null ? nextBoard : LoomBoardSpec.EMPTY;
        var compiled = LoomGridCompiler.compile(snapshot, state.toView(), safeBoard, bypassOwnership);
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
                List.copyOf(activeFormKeys));
    }

    public static AbsorbOutcome absorbRuneCopies(ProfileState state, WeaveKey runeId, RuneRarity rarity, int copies, long nowMs) {
        AbsorbOutcome out = RuneProgress.absorb(state.runes().get(runeId), runeId, rarity, copies, nowMs);
        state.runes().put(runeId, out.updated());
        if (out.gainedDust() > 0) state.addLoomDust(out.gainedDust());
        return out;
    }

    public static List<MilestoneSpec> incrementCounter(FoldModule skill, ProfileState state, String counterKey, double delta, long nowMs) {
        AttachmentSpec.Skill sk = skill.asSkill();
        SkillProgress cur = state.skills().get(skill.id());
        if (sk == null || cur == null || delta <= 0.0) return List.of();
        Map<String, Double> counters = new LinkedHashMap<>(cur.counters());
        double nextVal = counters.getOrDefault(counterKey, 0.0) + delta;
        counters.put(counterKey, nextVal);
        state.skills().put(skill.id(), new SkillProgress(
                cur.skillId(), cur.learnedLevel(), cur.masteryXp(), cur.masteryLevel(), cur.equipped(),
                cur.socketedAugments(), cur.preferences(), counters, cur.refundReceipt(), cur.unlockedAtMs()));

        List<MilestoneSpec> unlocked = new ArrayList<>();
        for (MilestoneSpec ms : sk.milestones()) {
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

    public static @Nullable MilestoneSpec grantMilestone(FoldModule skill, ProfileState state, String milestoneId, long nowMs) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return null;
        for (MilestoneSpec ms : sk.milestones()) {
            if (!ms.id().equalsIgnoreCase(milestoneId)) continue;
            String mKey = skill.id().asString() + ":" + ms.id();
            MilestoneProgress prev = state.milestones().get(mKey);
            if (prev != null && prev.isCompleted()) return null;
            state.milestones().put(mKey, new MilestoneProgress(mKey, ms.target(), nowMs));
            return ms;
        }
        return null;
    }

    public static void syncActiveLoadout(ProfileState state) {
        String id = state.activeLoadout();
        LoadoutSpec cur = state.loadouts().get(id);
        Set<WeaveKey> eq = new LinkedHashSet<>();
        for (SkillProgress sp : state.skills().values()) {
            if (sp.learnedLevel() > 0 && sp.equipped()) eq.add(sp.skillId());
        }
        state.loadouts().put(id, new LoadoutSpec(
                id, cur != null ? cur.name() : id, eq,
                cur != null ? cur.slotBindings() : Map.of(),
                cur != null ? cur.loomBoard() : LoomBoardSpec.EMPTY));
    }

    private static Outcome fail(TransactionResult.Code code, String key, Map<String, String> placeholders) {
        return new Outcome(TransactionResult.fail(code, key, placeholders), 0, List.of());
    }
}

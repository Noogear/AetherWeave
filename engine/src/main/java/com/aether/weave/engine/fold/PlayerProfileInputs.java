package com.aether.weave.engine.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler.ActiveModuleInput;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.loom.LoomGridCompiler;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Assembles active module inputs, preferences, and {@link ProfileFacts} from a player's live profile &amp; Loom board. */
public final class PlayerProfileInputs {

    public record ResolvedInputs(
            LoomGridCompiler.CompiledBoard board,
            List<ActiveModuleInput> modules,
            ProfileFacts facts
    ) {}

    private PlayerProfileInputs() {}

    public static ResolvedInputs resolve(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView view,
            @Nullable String worldName
    ) {
        LoomGridCompiler.CompiledBoard board = LoomGridCompiler.compile(snapshot, view);
        Map<WeaveKey, Integer> skillLevels = new LinkedHashMap<>();
        Map<WeaveKey, Integer> discLevels = new LinkedHashMap<>();
        Map<String, Boolean> preferences = new LinkedHashMap<>();

        for (DisciplineProgress dp : view.disciplines().values()) {
            discLevels.put(dp.disciplineId(), dp.level());
        }

        List<ActiveModuleInput> inputs = new ArrayList<>();
        Set<WeaveKey> addedSkillIds = new LinkedHashSet<>();

        for (LoomGridCompiler.ResolvedForm rf : board.formsBySkill().values()) {
            WeaveKey sid = rf.skill().id();
            addedSkillIds.add(sid);
            skillLevels.put(sid, rf.skillLevel());
            AttachmentSpec.Skill skAttr = rf.skill().asSkill();
            int dLv = skAttr != null ? discLevels.getOrDefault(skAttr.disciplineId(), 1) : 1;
            int modSlot = Math.max(0, snapshot.slots().modules().slotOf(sid.asString()));
            inputs.add(new ActiveModuleInput(rf.skill(), modSlot, rf.skillLevel(), dLv, rf.overloaded(), rf.appliedPatchRunes()));
            collectPreferences(rf.skill(), view.skills().get(sid), preferences);
        }

        for (FoldModule sk : snapshot.skills().values()) {
            if (addedSkillIds.contains(sk.id())) continue;
            int effLv = view.effectiveLevel(sk.id());
            if (effLv <= 0) continue;
            SkillProgress sp = view.skills().get(sk.id());
            if (sp != null && sp.learnedLevel() > 0 && !sp.equipped() && !view.tempSkills().containsKey(sk.id())) {
                continue;
            }
            if (Boolean.FALSE.equals(sp != null ? sp.preferences().get("enabled") : null)) continue;
            addedSkillIds.add(sk.id());
            skillLevels.put(sk.id(), effLv);
            AttachmentSpec.Skill skAttr = sk.asSkill();
            int dLv = skAttr != null ? discLevels.getOrDefault(skAttr.disciplineId(), 1) : 1;
            int modSlot = Math.max(0, snapshot.slots().modules().slotOf(sk.id().asString()));
            List<LoomPatchBinder.AppliedRune> socketed = new ArrayList<>();
            if (sp != null) {
                for (String rawRk : sp.socketedAugments()) {
                    WeaveKey rk = WeaveKey.tryParse(rawRk, "augment");
                    FoldModule rm = rk != null ? snapshot.rune(rk) : null;
                    if (rm != null) {
                        int rRank = view.runes().containsKey(rk) ? Math.max(1, view.runes().get(rk).rank()) : 1;
                        socketed.add(new LoomPatchBinder.AppliedRune(rm, rRank, false));
                    }
                }
            }
            inputs.add(new ActiveModuleInput(sk, modSlot, effLv, dLv, false, socketed));
            collectPreferences(sk, sp, preferences);
        }

        if (board.activeResonance() != null && addedSkillIds.add(board.activeResonance().id())) {
            FoldModule res = board.activeResonance();
            skillLevels.put(res.id(), 1);
            int modSlot = Math.max(0, snapshot.slots().modules().slotOf(res.id().asString()));
            inputs.add(new ActiveModuleInput(res, modSlot, 1, 1, false, List.of()));
        }

        for (FoldModule carrier : snapshot.passiveCarrierModules()) {
            int modSlot = Math.max(0, snapshot.slots().modules().slotOf(carrier.id().asString()));
            inputs.add(new ActiveModuleInput(carrier, modSlot, 1, 1, false, List.of()));
        }

        Set<String> activeTags = new LinkedHashSet<>();
        for (ActiveModuleInput inp : inputs) {
            for (var t : inp.module().baseTags()) activeTags.add(t.value());
        }
        ProfileFacts facts = new ProfileFacts(
                view.masterLevel(), 0, skillLevels, discLevels,
                Set.of(), activeTags, view.runes().keySet(), preferences, worldName);
        return new ResolvedInputs(board, inputs, facts);
    }

    public static List<PredicateNode> carrierImplicitGuards(FoldModule mod) {
        return switch (mod.attachment()) {
            case AttachmentSpec.Item it -> {
                String kind = switch (it.slot()) {
                    case OFF_HAND -> "offhand";
                    case ARMOR -> "wearing";
                    default -> "holding";
                };
                yield it.itemMatcher().isEmpty() ? List.of()
                        : List.of(new PredicateNode.BitmaskFact(kind, it.itemMatcher()));
            }
            case AttachmentSpec.ItemSet is -> is.itemGroupTag().isEmpty() ? List.of()
                    : List.of(new PredicateNode.BitmaskFact("wearing", is.itemGroupTag()));
            case AttachmentSpec.Status st -> st.statusTag().isEmpty() ? List.of()
                    : List.of(new PredicateNode.EntityCheck("actor_tag", st.statusTag()));
            case AttachmentSpec.Global g when !g.worlds().isEmpty() -> {
                List<PredicateNode> arms = g.worlds().stream()
                        .<PredicateNode>map(w -> new PredicateNode.BitmaskFact("in_world", w))
                        .toList();
                yield List.of(arms.size() == 1 ? arms.getFirst() : new PredicateNode.Or(arms));
            }
            default -> List.of();
        };
    }

    private static void collectPreferences(FoldModule mod, @Nullable SkillProgress sp, Map<String, Boolean> out) {
        Map<String, Object> rawPrefs = sp != null ? sp.preferences() : Map.of();
        for (StateDecl st : mod.states()) {
            if (st.ui() == null) continue;
            String k = st.key().toLowerCase(Locale.ROOT);
            if (rawPrefs.containsKey(st.key()) || rawPrefs.containsKey(k)) continue;
            if (st.ui().kind() == StateDecl.UiSpec.Kind.TOGGLE) {
                out.put(k, st.defaultValue() != 0.0);
            } else if (st.ui().kind() == StateDecl.UiSpec.Kind.CHOICE && !st.ui().options().isEmpty()) {
                int defIdx = (int) Math.round(st.defaultValue());
                StateDecl.UiOption chosen = st.ui().options().getFirst();
                for (StateDecl.UiOption opt : st.ui().options()) {
                    if (opt.value() == defIdx) { chosen = opt; break; }
                }
                out.put(k + "=" + chosen.id().toLowerCase(Locale.ROOT), true);
            }
        }
        for (var e : rawPrefs.entrySet()) {
            String k = e.getKey().toLowerCase(Locale.ROOT);
            Object v = e.getValue();
            if (v instanceof Boolean b) out.put(k, b);
            else if (v instanceof String s && !s.isBlank()) out.put(k + "=" + s.trim().toLowerCase(Locale.ROOT), true);
            else if (v instanceof Number n) {
                out.put(k + "=" + n.intValue(), true);
                out.put(k, n.doubleValue() != 0.0);
            }
        }
    }
}

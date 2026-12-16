package com.aether.weave.engine.loom;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Spatial 2D compiler for the Aether Loom Grid ({@code 以太织机矩阵}).
 *
 * <p>Runs strictly at edit / preview / loadout-switch time (never on combat hot paths).
 * Resolves tile ownership, progressive grid unlocks, spatial Rune topologies, HUB +1 reach anchors,
 * OVERLOAD +20% power / +1 load anchors, unique-group deduplication (highest rank wins), directed
 * Conduit Relay links, cross-aspect Resonance adjacency, and total Weave Load Capacity.
 */
public final class LoomGridCompiler {

    /** Synthetic +20% boost applied to Forms resting directly on an OVERLOAD corner cell. */
    private static final AugmentDefinition FORM_OVERLOAD_AUGMENT = new AugmentDefinition(
            WeaveKey.of("augment", "__loom_overload"),
            new DisplayMeta("Overload", "", List.of(), "NETHER_STAR", null, null, true),
            Set.of(), Set.of(), "__loom_overload",
            Map.of("damage_multiplier", 1.20, "radius_multiplier", 1.15, "duration_multiplier", 1.20),
            Map.of(), null, 1.0, List.of(), List.of(), List.of(), null
    );

    public record LinkedRune(
            GridPos sourcePos,
            AugmentDefinition rawDef,
            AugmentDefinition scaledDef,
            int rank,
            boolean overloaded
    ) {}

    public record LinkedConduit(
            GridPos conduitPos,
            ConduitDefinition definition,
            Direction direction,
            WeaveKey upstreamSkill,
            WeaveKey downstreamSkill,
            int rank
    ) {}

    public record ResolvedForm(
            GridPos pos,
            SkillDefinition skill,
            int skillLevel,
            boolean overloaded,
            int loadCost,
            List<LinkedRune> appliedRunes,
            List<LinkedConduit> outgoingConduits
    ) {
        public List<AugmentDefinition> effectiveAugments() {
            List<AugmentDefinition> list = new ArrayList<>(appliedRunes.size() + (overloaded ? 1 : 0));
            for (LinkedRune lr : appliedRunes) list.add(lr.scaledDef());
            if (overloaded) list.add(FORM_OVERLOAD_AUGMENT);
            return list;
        }
    }

    public record ResolvedRune(
            GridPos pos,
            AugmentDefinition rawDef,
            int rank,
            boolean onHub,
            boolean overloaded,
            int loadCost,
            List<GridPos> coveredCells,
            List<WeaveKey> empoweredForms
    ) {}

    public record ResolvedConduit(
            GridPos pos,
            ConduitDefinition definition,
            Direction direction,
            int rank,
            int loadCost,
            @Nullable WeaveKey upstreamForm,
            @Nullable WeaveKey downstreamForm,
            boolean linked
    ) {}

    public record CompiledBoard(
            Map<WeaveKey, ResolvedForm> formsBySkill,
            Map<GridPos, ResolvedForm> formsByPos,
            Map<GridPos, ResolvedRune> runesByPos,
            Map<GridPos, ResolvedConduit> conduitsByPos,
            List<SkillDefinition> eligibleResonances,
            @Nullable SkillDefinition activeResonance,
            int loadUsed,
            int maxLoad,
            boolean withinCapacity,
            List<String> diagnostics
    ) {
        public static final CompiledBoard EMPTY = new CompiledBoard(
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, 0, 6, true, List.of()
        );
    }

    private static final HierarchicalTag RESONANCE_TAG = HierarchicalTag.of("skill.resonance");
    private static final HierarchicalTag CENTER_HUB_SYNERGY_TAG = HierarchicalTag.of("synergy.center_hubs");

    private LoomGridCompiler() {}

    public static CompiledBoard compile(WeaveRegistrySnapshot snapshot, PlayerWeaveView profile) {
        return compile(snapshot, profile, profile.activeLoomBoard(), false);
    }

    public static CompiledBoard compile(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            LoomBoardSpec board,
            boolean bypassOwnership
    ) {
        int maxLoad = LearningTransactionEngine.maxCapacity(snapshot, profile, null);
        if (board == null || board.isEmpty()) {
            return new CompiledBoard(Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, 0, maxLoad, true, List.of());
        }

        int masterLv = profile.masterLevel();
        List<String> diag = new ArrayList<>();

        // Pass 1: validate placed Forms (unique per skill, unlocked cell, learned skill)
        Map<GridPos, SkillDefinition> validFormPos = new LinkedHashMap<>();
        Map<WeaveKey, GridPos> posBySkill = new LinkedHashMap<>();
        Map<WeaveKey, Integer> levelBySkill = new HashMap<>();

        List<Map.Entry<GridPos, LoomPlacement>> sortedEntries = new ArrayList<>(board.placements().entrySet());
        sortedEntries.sort(Map.Entry.comparingByKey());

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.FORM) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) {
                diag.add("locked_cell:" + pos.toKey());
                continue;
            }
            SkillDefinition skill = snapshot.skill(pl.tileId());
            if (skill == null) {
                diag.add("missing_skill:" + pl.tileId());
                continue;
            }
            int effLv = bypassOwnership ? Math.max(1, profile.effectiveLevel(skill.id())) : profile.effectiveLevel(skill.id());
            if (effLv <= 0) {
                diag.add("unlearned_skill:" + skill.id());
                continue;
            }
            if (posBySkill.containsKey(skill.id())) {
                diag.add("duplicate_form:" + skill.id());
                continue;
            }
            validFormPos.put(pos, skill);
            posBySkill.put(skill.id(), pos);
            levelBySkill.put(skill.id(), effLv);
        }

        // Pass 2: validate placed Conduits (directed upstream Form -> Conduit -> downstream Form)
        Map<GridPos, ResolvedConduit> resolvedConduits = new LinkedHashMap<>();
        Map<WeaveKey, List<LinkedConduit>> conduitsByUpstream = new HashMap<>();
        Set<String> connectedAspectPairs = new HashSet<>();

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.CONDUIT) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) {
                diag.add("locked_cell:" + pos.toKey());
                continue;
            }
            ConduitDefinition def = snapshot.conduit(pl.tileId());
            if (def == null) {
                diag.add("missing_conduit:" + pl.tileId());
                continue;
            }
            RuneProgress rp = profile.runes().get(def.id());
            if (rp == null && !bypassOwnership) {
                diag.add("locked_conduit:" + def.id());
                continue;
            }
            int rank = rp != null ? rp.rank() : 1;
            GridPos upPos = pl.direction().opposite().step(pos);
            GridPos downPos = pl.direction().step(pos);
            SkillDefinition upSkill = upPos != null ? validFormPos.get(upPos) : null;
            SkillDefinition downSkill = downPos != null ? validFormPos.get(downPos) : null;
            boolean linked = upSkill != null && downSkill != null && !upSkill.id().equals(downSkill.id());
            int load = def.loadCost() + (pos.cellKind() == CellKind.OVERLOAD ? 1 : 0);
            resolvedConduits.put(pos, new ResolvedConduit(
                    pos, def, pl.direction(), rank, load,
                    upSkill != null ? upSkill.id() : null,
                    downSkill != null ? downSkill.id() : null,
                    linked
            ));
            if (linked) {
                LinkedConduit lc = new LinkedConduit(pos, def, pl.direction(), upSkill.id(), downSkill.id(), rank);
                conduitsByUpstream.computeIfAbsent(upSkill.id(), _ -> new ArrayList<>()).add(lc);
                recordAspectPair(connectedAspectPairs, upSkill.disciplineId(), downSkill.disciplineId());
            } else {
                diag.add("dangling_conduit:" + pos.toKey());
            }
        }

        // Detect cross-aspect adjacency between any two placed Forms
        List<Map.Entry<GridPos, SkillDefinition>> formEntries = new ArrayList<>(validFormPos.entrySet());
        for (int i = 0; i < formEntries.size(); i++) {
            for (int j = i + 1; j < formEntries.size(); j++) {
                GridPos p1 = formEntries.get(i).getKey();
                GridPos p2 = formEntries.get(j).getKey();
                if (p1.isOrthogonallyAdjacent(p2)) {
                    recordAspectPair(connectedAspectPairs,
                            formEntries.get(i).getValue().disciplineId(),
                            formEntries.get(j).getValue().disciplineId());
                }
            }
        }

        // Determine eligible cross-aspect Resonances from topology adjacency + Conduit bridges
        List<SkillDefinition> eligibleResonances = findEligibleResonances(snapshot, profile, connectedAspectPairs, bypassOwnership);
        SkillDefinition activeResonance = selectActiveResonance(eligibleResonances, board.activeResonance());
        boolean centerAllHubs = activeResonance != null && activeResonance.tags().stream().anyMatch(t -> t.matches(CENTER_HUB_SYNERGY_TAG));
        boolean runeLoadDiscount = activeResonance != null && activeResonance.tags().stream().anyMatch(t -> t.matches(snapshot.augmentDiscountTag()));

        // Pass 3: evaluate placed Runes and project their Topology onto covered Forms
        Map<WeaveKey, List<LinkedRune>> candidateRunesBySkill = new HashMap<>();
        Map<GridPos, ResolvedRune> resolvedRunes = new LinkedHashMap<>();

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.RUNE) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) {
                diag.add("locked_cell:" + pos.toKey());
                continue;
            }
            AugmentDefinition rawDef = snapshot.augment(pl.tileId());
            if (rawDef == null) {
                diag.add("missing_rune:" + pl.tileId());
                continue;
            }
            RuneProgress rp = profile.runes().get(rawDef.id());
            if (rp == null && !bypassOwnership) {
                diag.add("locked_rune:" + rawDef.id());
                continue;
            }
            int rank = rp != null ? rp.rank() : 1;
            boolean onHub = pos.cellKind() == CellKind.HUB
                    || (centerAllHubs && pos.row() >= 1 && pos.row() <= 3 && pos.col() >= 2 && pos.col() <= 4);
            boolean overloaded = pos.cellKind() == CellKind.OVERLOAD;
            AugmentDefinition scaledDef = RuneRankScaler.scale(rawDef, rank, overloaded);
            List<GridPos> covered = rawDef.topology().coveredPositions(pos, onHub ? 1 : 0);

            List<WeaveKey> empowered = new ArrayList<>();
            for (GridPos targetPos : covered) {
                SkillDefinition targetSkill = validFormPos.get(targetPos);
                if (targetSkill == null) continue;
                if (!AugmentCompiler.checkCompatible(targetSkill, rawDef, List.of()).compatible()) continue;
                empowered.add(targetSkill.id());
                candidateRunesBySkill.computeIfAbsent(targetSkill.id(), _ -> new ArrayList<>())
                        .add(new LinkedRune(pos, rawDef, scaledDef, rank, overloaded));
            }
            int multiExtra = Math.max(0, (empowered.size() - 2) / 2);
            int rawLoad = rawDef.loadCost() + (overloaded ? 1 : 0) + multiExtra;
            int finalLoad = runeLoadDiscount ? Math.max(1, (int) Math.floor(rawLoad * 0.70)) : rawLoad;
            resolvedRunes.put(pos, new ResolvedRune(pos, rawDef, rank, onHub, overloaded, finalLoad, covered, List.copyOf(empowered)));
        }

        // Pass 4: deduplicate unique-group Runes per Form (highest rank / rarity wins) and compute total Load
        Map<WeaveKey, ResolvedForm> formsBySkill = new LinkedHashMap<>();
        Map<GridPos, ResolvedForm> formsByPos = new LinkedHashMap<>();
        int totalLoad = 0;

        for (var e : validFormPos.entrySet()) {
            GridPos pos = e.getKey();
            SkillDefinition skill = e.getValue();
            int lv = levelBySkill.getOrDefault(skill.id(), 1);
            boolean overloaded = pos.cellKind() == CellKind.OVERLOAD;
            int formLoad = LearningTransactionEngine.skillCapacityCost(skill, lv) + (overloaded ? 1 : 0);
            totalLoad += formLoad;

            List<LinkedRune> deduped = deduplicateRunes(candidateRunesBySkill.getOrDefault(skill.id(), List.of()));
            List<LinkedConduit> outgoing = List.copyOf(conduitsByUpstream.getOrDefault(skill.id(), List.of()));
            ResolvedForm rf = new ResolvedForm(pos, skill, lv, overloaded, formLoad, deduped, outgoing);
            formsBySkill.put(skill.id(), rf);
            formsByPos.put(pos, rf);
        }
        for (ResolvedRune rr : resolvedRunes.values()) totalLoad += rr.loadCost();
        for (ResolvedConduit rc : resolvedConduits.values()) totalLoad += rc.loadCost();

        boolean withinCap = totalLoad <= maxLoad;
        if (!withinCap) {
            diag.add("capacity_exceeded:" + totalLoad + "/" + maxLoad);
        }

        return new CompiledBoard(
                Map.copyOf(formsBySkill),
                Map.copyOf(formsByPos),
                Map.copyOf(resolvedRunes),
                Map.copyOf(resolvedConduits),
                List.copyOf(eligibleResonances),
                activeResonance,
                totalLoad,
                maxLoad,
                withinCap,
                List.copyOf(diag)
        );
    }

    /**
     * Injects directed Conduit Relay triggers into an upstream Form's {@link BehaviorSpec} at compile time.
     * Protected by {@code max-chain-depth: 1} inside {@code trigger_skill}.
     */
    public static BehaviorSpec applyConduits(BehaviorSpec base, List<LinkedConduit> outgoing) {
        if (outgoing == null || outgoing.isEmpty()) return base;
        List<EffectNode> injected = new ArrayList<>();
        for (LinkedConduit lc : outgoing) {
            if (!matchesConduitTrigger(base.trigger(), lc.definition().trigger())) continue;
            double chance = Math.min(1.0, lc.definition().procChance() * (1.0 + (lc.rank() - 1) * 0.08));
            Map<String, Object> trigParams = new LinkedHashMap<>();
            trigParams.put("skill", lc.downstreamSkill().asString());
            EffectNode callNode = new EffectNode(
                    "conduit_" + lc.conduitPos().slotIndex(),
                    "trigger_skill",
                    trigParams, null, List.of(), List.of(), List.of()
            );
            if (chance < 0.999) {
                Map<String, Object> ifParams = Map.of("when", List.of("chance(" + chance + ")"));
                injected.add(new EffectNode(
                        "conduit_if_" + lc.conduitPos().slotIndex(),
                        "if", ifParams, null, List.of(callNode), List.of(), List.of()
                ));
            } else {
                injected.add(callNode);
            }
        }
        if (injected.isEmpty()) return base;
        List<EffectNode> nextEffects = new ArrayList<>(base.effects().size() + injected.size());
        nextEffects.addAll(base.effects());
        nextEffects.addAll(injected);
        return new BehaviorSpec(
                base.id(), base.minLevel(), base.maxLevel(), base.priority(),
                base.maxChainDepth(), base.sourceTag(), base.allowSelfReentry(), base.module(), base.trigger(),
                base.when(), base.antiAbuse(), base.count(), base.cooldown(), base.cost(),
                base.modifiers(), base.delivery(), base.targeter(), nextEffects, base.cues(),
                base.onStart(), base.onTick(), base.onStop(), base.onCancel()
        );
    }

    /**
     * One-click beginner-friendly auto-placement ("一键推荐摆盘"):
     * places the player's top Runes on HUB cells, surrounds them with compatible learned Forms,
     * and stays strictly within Weave Load Capacity.
     */
    public static LoomBoardSpec recommendBoard(WeaveRegistrySnapshot snapshot, ProfileState state) {
        PlayerWeaveView view = state.toView();
        int masterLv = state.masterLevel();
        int maxLoad = LearningTransactionEngine.maxCapacity(snapshot, view, null);
        int usedLoad = 0;

        // Gather learned non-resonance skills sorted by level desc
        List<SkillDefinition> learnedForms = new ArrayList<>();
        for (var e : state.skills().entrySet()) {
            if (e.getValue().learnedLevel() <= 0) continue;
            SkillDefinition sd = snapshot.skill(e.getKey());
            if (sd == null) continue;
            if (sd.tags().stream().anyMatch(t -> t.matches(RESONANCE_TAG))) continue;
            learnedForms.add(sd);
        }
        learnedForms.sort(Comparator
                .comparingInt((SkillDefinition s) -> state.skills().get(s.id()).learnedLevel()).reversed()
                .thenComparing(SkillDefinition::id));

        // Gather unlocked Runes sorted by rank desc, rarity desc
        List<AugmentDefinition> ownedRunes = new ArrayList<>();
        for (var e : state.runes().entrySet()) {
            AugmentDefinition ad = snapshot.augment(e.getKey());
            if (ad != null) ownedRunes.add(ad);
        }
        ownedRunes.sort(Comparator
                .comparingInt((AugmentDefinition a) -> state.runeRank(a.id())).reversed()
                .thenComparingInt((AugmentDefinition a) -> a.rarity().ordinal()).reversed()
                .thenComparing(AugmentDefinition::id));

        Map<GridPos, LoomPlacement> placed = new LinkedHashMap<>();
        // Step 1: place up to 2 top Runes on the HUB cells (2,2) and (2,4)
        GridPos[] hubSlots = {new GridPos(2, 2), new GridPos(2, 4)};
        int runeIdx = 0;
        for (GridPos hub : hubSlots) {
            if (runeIdx >= ownedRunes.size() || !hub.isUnlocked(masterLv)) break;
            AugmentDefinition rune = ownedRunes.get(runeIdx);
            if (usedLoad + rune.loadCost() + 1 > maxLoad) break; // leave room for forms
            placed.put(hub, LoomPlacement.rune(rune.id()));
            usedLoad += rune.loadCost();
            runeIdx++;
        }

        // Step 2: greedily place Forms on unlocked cells maximizing Resonance pairing + actual Rune coverage
        List<GridPos> candidateCells = new ArrayList<>();
        for (int r = 0; r < com.aether.weave.api.model.LoomModels.GRID_ROWS; r++) {
            for (int c = 0; c < com.aether.weave.api.model.LoomModels.GRID_COLS; c++) {
                GridPos p = new GridPos(r, c);
                if (!p.isUnlocked(masterLv) || placed.containsKey(p)) continue;
                candidateCells.add(p);
            }
        }

        Map<GridPos, WeaveKey> placedFormAspects = new HashMap<>();
        Set<String> pairedAspects = new HashSet<>();
        for (SkillDefinition sd : learnedForms) {
            int lv = state.skills().get(sd.id()).learnedLevel();
            GridPos bestCell = null;
            int bestScore = Integer.MIN_VALUE;
            int bestCost = 0;
            for (GridPos cell : candidateCells) {
                if (placed.containsKey(cell)) continue;
                int cost = LearningTransactionEngine.skillCapacityCost(sd, lv) + (cell.cellKind() == CellKind.OVERLOAD ? 1 : 0);
                if (usedLoad + cost > maxLoad) continue;
                int score = scoreFormCell(snapshot, sd, cell, placed, placedFormAspects, pairedAspects);
                if (score > bestScore) {
                    bestScore = score;
                    bestCell = cell;
                    bestCost = cost;
                }
            }
            if (bestCell != null) {
                placed.put(bestCell, LoomPlacement.form(sd.id()));
                placedFormAspects.put(bestCell, sd.disciplineId());
                for (Direction d : Direction.values()) {
                    GridPos nb = d.step(bestCell);
                    if (nb != null && placedFormAspects.containsKey(nb)) {
                        recordAspectPair(pairedAspects, sd.disciplineId(), placedFormAspects.get(nb));
                    }
                }
                usedLoad += bestCost;
            }
        }

        // Step 3: fill any leftover budget with additional unlocked Runes touching placed Forms
        candidateCells.sort(Comparator
                .comparingInt((GridPos p) -> -adjacentFormCount(p, placed))
                .thenComparingInt(p -> p.cellKind() == CellKind.OVERLOAD ? 1 : 0)
                .thenComparingInt(p -> Math.abs(p.row() - 2) + Math.abs(p.col() - 3)));
        for (GridPos cell : candidateCells) {
            if (placed.containsKey(cell) || runeIdx >= ownedRunes.size()) continue;
            AugmentDefinition rune = ownedRunes.get(runeIdx);
            int cost = rune.loadCost() + (cell.cellKind() == CellKind.OVERLOAD ? 1 : 0);
            if (usedLoad + cost > maxLoad) break;
            placed.put(cell, LoomPlacement.rune(rune.id()));
            usedLoad += cost;
            runeIdx++;
        }

        LoomBoardSpec draft = new LoomBoardSpec(placed, null);
        CompiledBoard preview = compile(snapshot, view, draft, false);
        WeaveKey bestRes = preview.activeResonance() != null ? preview.activeResonance().id() : null;
        return draft.withActiveResonance(bestRes);
    }

    private static int scoreFormCell(
            WeaveRegistrySnapshot snapshot,
            SkillDefinition form,
            GridPos cell,
            Map<GridPos, LoomPlacement> placed,
            Map<GridPos, WeaveKey> placedFormAspects,
            Set<String> pairedAspects
    ) {
        int score = 0;
        // 1. Strongly reward creating a brand-new cross-aspect adjacency pair (awakens Resonances!)
        for (Direction d : Direction.values()) {
            GridPos nb = d.step(cell);
            if (nb != null && placedFormAspects.containsKey(nb)) {
                WeaveKey other = placedFormAspects.get(nb);
                if (!other.equals(form.disciplineId())) {
                    String pair = canonicalPair(form.disciplineId(), other);
                    score += pairedAspects.contains(pair) ? 4 : 40;
                }
            }
        }
        // 2. Reward being covered by compatible placed Runes (accounting for actual topology + Hub bonus)
        for (var e : placed.entrySet()) {
            if (e.getValue().kind() != TileKind.RUNE) continue;
            AugmentDefinition rune = snapshot.augment(e.getValue().tileId());
            if (rune == null || !AugmentCompiler.checkCompatible(form, rune, List.of()).compatible()) continue;
            int bonus = e.getKey().cellKind() == CellKind.HUB ? 1 : 0;
            if (rune.topology().coveredPositions(e.getKey(), bonus).contains(cell)) {
                score += 12;
            }
        }
        // 3. Mild preference for non-overload cells & center proximity
        if (cell.cellKind() == CellKind.OVERLOAD) score -= 5;
        score -= (Math.abs(cell.row() - 2) + Math.abs(cell.col() - 3));
        return score;
    }

    private static int adjacentFormCount(GridPos p, Map<GridPos, LoomPlacement> placed) {
        int count = 0;
        for (Direction d : Direction.values()) {
            GridPos n = d.step(p);
            if (n != null && placed.containsKey(n) && placed.get(n).kind() == TileKind.FORM) count++;
        }
        return count;
    }

    private static List<LinkedRune> deduplicateRunes(List<LinkedRune> raw) {
        if (raw.isEmpty()) return List.of();
        List<LinkedRune> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator
                .comparingInt(LinkedRune::rank).reversed()
                .thenComparingInt((LinkedRune r) -> r.rawDef().rarity().ordinal()).reversed()
                .thenComparing(r -> r.rawDef().id()));

        List<LinkedRune> accepted = new ArrayList<>();
        Set<WeaveKey> seenIds = new HashSet<>();
        Set<String> seenGroups = new HashSet<>();
        for (LinkedRune lr : sorted) {
            if (!seenIds.add(lr.rawDef().id())) continue;
            String grp = lr.rawDef().uniqueGroup();
            if (grp != null && !grp.isBlank() && !seenGroups.add(grp.toLowerCase(java.util.Locale.ROOT))) continue;
            accepted.add(lr);
        }
        return List.copyOf(accepted);
    }

    private static List<SkillDefinition> findEligibleResonances(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            Set<String> connectedPairs,
            boolean bypassLevels
    ) {
        if (connectedPairs.isEmpty()) return List.of();
        List<SkillDefinition> out = new ArrayList<>();
        for (SkillDefinition s : snapshot.skills().values()) {
            if (s.tags().stream().noneMatch(t -> t.matches(RESONANCE_TAG))) continue;
            Map<WeaveKey, Integer> reqDiscs = s.unlockGate().requiredDisciplines();
            if (reqDiscs.size() < 2) continue;
            List<WeaveKey> keys = new ArrayList<>(reqDiscs.keySet());
            String pair = canonicalPair(keys.get(0), keys.get(1));
            if (!connectedPairs.contains(pair)) continue;
            if (!bypassLevels) {
                boolean meetsLevels = true;
                for (var req : reqDiscs.entrySet()) {
                    DisciplineProgress dp = profile.disciplines().get(req.getKey());
                    int lv = dp != null ? dp.level() : 1;
                    if (lv < req.getValue()) { meetsLevels = false; break; }
                }
                if (!meetsLevels) continue;
            }
            out.add(s);
        }
        out.sort(Comparator.comparing(SkillDefinition::id));
        return out;
    }

    private static @Nullable SkillDefinition selectActiveResonance(
            List<SkillDefinition> eligible,
            @Nullable WeaveKey preferred
    ) {
        if (eligible.isEmpty()) return null;
        if (preferred != null) {
            for (SkillDefinition s : eligible) {
                if (s.id().equals(preferred)) return s;
            }
        }
        return eligible.getFirst();
    }

    private static void recordAspectPair(Set<String> pairs, WeaveKey a, WeaveKey b) {
        if (a != null && b != null && !a.equals(b)) {
            pairs.add(canonicalPair(a, b));
        }
    }

    private static String canonicalPair(WeaveKey a, WeaveKey b) {
        return a.asString().compareTo(b.asString()) <= 0
                ? a.asString() + "+" + b.asString()
                : b.asString() + "+" + a.asString();
    }

    private static boolean matchesConduitTrigger(TriggerSpec trigger, ConduitTrigger conduitTrigger) {
        return switch (conduitTrigger) {
            case ON_HIT -> trigger instanceof TriggerSpec.ActiveInput
                    || trigger instanceof TriggerSpec.Charge
                    || (trigger instanceof TriggerSpec.Reactive r && (r.eventId().contains("attack") || r.eventId().equals("projectile_hit")));
            case ON_CRIT -> trigger instanceof TriggerSpec.Reactive r && r.eventId().equals("crit");
            case ON_KILL -> trigger instanceof TriggerSpec.Reactive r && r.eventId().equals("kill");
            case ON_BLOCK_BREAK -> trigger instanceof TriggerSpec.Reactive r && r.eventId().equals("block_break");
            case ON_HARVEST -> trigger instanceof TriggerSpec.Reactive r && r.eventId().equals("harvest");
            case ON_CAST -> trigger instanceof TriggerSpec.ActiveInput || trigger instanceof TriggerSpec.Charge;
        };
    }
}

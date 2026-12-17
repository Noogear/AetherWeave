package com.aether.weave.engine.loom;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.LoomPatchBinder;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Spatial 2D compiler for the Aether Loom Grid ({@code 以太织机矩阵}) operating on {@link FoldModule}s.
 * Feeds directly into Pass 0 ({@link LoomPatchBinder}) so Runes &amp; Conduits compile with zero runtime overhead.
 */
public final class LoomGridCompiler {

    public record CompatVerdict(boolean compatible, String reasonKey, Map<String, String> params) {
        public static final CompatVerdict OK = new CompatVerdict(true, "", Map.of());
    }

    public record LinkedRune(GridPos sourcePos, FoldModule runeModule, int rank, boolean overloaded) {
        public LoomPatchBinder.AppliedRune toApplied() {
            return new LoomPatchBinder.AppliedRune(runeModule, rank, overloaded);
        }
    }

    public record LinkedConduit(
            GridPos conduitPos,
            FoldModule conduitModule,
            Direction direction,
            WeaveKey upstreamSkill,
            WeaveKey downstreamSkill,
            int rank,
            boolean overloaded
    ) {
        public LoomPatchBinder.ConduitLink toConduitLink() {
            return new LoomPatchBinder.ConduitLink(conduitModule, upstreamSkill, downstreamSkill, rank, overloaded);
        }
    }

    public record ResolvedForm(
            GridPos pos,
            FoldModule skill,
            int skillLevel,
            boolean overloaded,
            int loadCost,
            List<LinkedRune> appliedRunes,
            List<LinkedConduit> outgoingConduits
    ) {
        public List<LoomPatchBinder.AppliedRune> appliedPatchRunes() {
            return appliedRunes.stream().map(LinkedRune::toApplied).toList();
        }
    }

    public record ResolvedRune(
            GridPos pos,
            FoldModule runeModule,
            int rank,
            boolean onHub,
            boolean overloaded,
            int loadCost,
            List<GridPos> coveredCells,
            List<WeaveKey> empoweredForms
    ) {}

    public record ResolvedConduit(
            GridPos pos,
            FoldModule conduitModule,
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
            List<FoldModule> eligibleResonances,
            @Nullable FoldModule activeResonance,
            int loadUsed,
            int maxLoad,
            boolean withinCapacity,
            List<String> diagnostics
    ) {
        public static final CompiledBoard EMPTY = new CompiledBoard(
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, 0, 6, true, List.of());

        public List<LoomPatchBinder.ConduitLink> allConduitLinks() {
            List<LoomPatchBinder.ConduitLink> out = new ArrayList<>();
            for (ResolvedForm f : formsBySkill.values()) {
                for (LinkedConduit lc : f.outgoingConduits()) out.add(lc.toConduitLink());
            }
            return out;
        }
    }

    private static final HierarchicalTag RESONANCE_TAG = HierarchicalTag.of("skill.resonance");
    private static final HierarchicalTag CENTER_HUB_SYNERGY_TAG = HierarchicalTag.of("synergy.center_hubs");

    private LoomGridCompiler() {}

    public static CompatVerdict checkCompatible(FoldModule skill, FoldModule rune, List<FoldModule> existingRunes) {
        AttachmentSpec.Rune rs = rune.asRune();
        if (rs == null) return new CompatVerdict(false, "augment.not-found", Map.of("augment", rune.id().asString()));
        for (FoldModule ex : existingRunes) {
            if (ex.id().equals(rune.id())) {
                return new CompatVerdict(false, "augment.duplicate", Map.of("augment", rune.baseDisplay().name()));
            }
            AttachmentSpec.Rune exSpec = ex.asRune();
            if (rs.uniqueGroup() != null && exSpec != null && rs.uniqueGroup().equalsIgnoreCase(exSpec.uniqueGroup())) {
                return new CompatVerdict(false, "augment.unique-group", Map.of("group", rs.uniqueGroup()));
            }
        }
        if (!rs.compatibleTags().isEmpty()) {
            boolean matched = false;
            for (HierarchicalTag req : rs.compatibleTags()) {
                if (skill.baseTags().stream().anyMatch(t -> t.matches(req))) { matched = true; break; }
            }
            if (!matched) {
                return new CompatVerdict(false, "augment.incompatible-tags", Map.of("augment", rune.baseDisplay().name()));
            }
        }
        for (HierarchicalTag bad : rs.incompatibleTags()) {
            if (skill.baseTags().stream().anyMatch(t -> t.matches(bad))) {
                return new CompatVerdict(false, "augment.incompatible-tags", Map.of("augment", rune.baseDisplay().name()));
            }
        }
        return CompatVerdict.OK;
    }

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
        Map<GridPos, FoldModule> validFormPos = new LinkedHashMap<>();
        Map<WeaveKey, GridPos> posBySkill = new LinkedHashMap<>();
        Map<WeaveKey, Integer> levelBySkill = new HashMap<>();

        List<Map.Entry<GridPos, LoomPlacement>> sortedEntries = new ArrayList<>(board.placements().entrySet());
        sortedEntries.sort(Map.Entry.comparingByKey());

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.FORM) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) { diag.add("locked_cell:" + pos.toKey()); continue; }
            FoldModule skill = snapshot.skill(pl.tileId());
            if (skill == null) { diag.add("missing_skill:" + pl.tileId()); continue; }
            int effLv = bypassOwnership ? Math.max(1, profile.effectiveLevel(skill.id())) : profile.effectiveLevel(skill.id());
            if (effLv <= 0) { diag.add("unlearned_skill:" + skill.id()); continue; }
            if (posBySkill.containsKey(skill.id())) { diag.add("duplicate_form:" + skill.id()); continue; }
            validFormPos.put(pos, skill);
            posBySkill.put(skill.id(), pos);
            levelBySkill.put(skill.id(), effLv);
        }

        Map<GridPos, ResolvedConduit> resolvedConduits = new LinkedHashMap<>();
        Map<WeaveKey, List<LinkedConduit>> conduitsByUpstream = new HashMap<>();
        Set<String> connectedAspectPairs = new HashSet<>();

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.CONDUIT) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) { diag.add("locked_cell:" + pos.toKey()); continue; }
            FoldModule conduit = snapshot.conduit(pl.tileId());
            if (conduit == null || conduit.asConduit() == null) { diag.add("missing_conduit:" + pl.tileId()); continue; }
            RuneProgress rp = profile.runes().get(conduit.id());
            if (rp == null && !bypassOwnership) { diag.add("locked_conduit:" + conduit.id()); continue; }
            int rank = rp != null ? rp.rank() : 1;
            GridPos upPos = pl.direction().opposite().step(pos);
            GridPos downPos = pl.direction().step(pos);
            FoldModule upSkill = upPos != null ? validFormPos.get(upPos) : null;
            FoldModule downSkill = downPos != null ? validFormPos.get(downPos) : null;
            boolean linked = upSkill != null && downSkill != null && !upSkill.id().equals(downSkill.id());
            boolean overloaded = pos.cellKind() == CellKind.OVERLOAD;
            int load = conduit.asConduit().loadCost() + (overloaded ? 1 : 0);
            resolvedConduits.put(pos, new ResolvedConduit(
                    pos, conduit, pl.direction(), rank, load,
                    upSkill != null ? upSkill.id() : null,
                    downSkill != null ? downSkill.id() : null, linked));
            if (linked) {
                conduitsByUpstream.computeIfAbsent(upSkill.id(), _ -> new ArrayList<>())
                        .add(new LinkedConduit(pos, conduit, pl.direction(), upSkill.id(), downSkill.id(), rank, overloaded));
                recordAspectPair(connectedAspectPairs, upSkill.asSkill().disciplineId(), downSkill.asSkill().disciplineId());
            } else {
                diag.add("dangling_conduit:" + pos.toKey());
            }
        }

        List<Map.Entry<GridPos, FoldModule>> formEntries = new ArrayList<>(validFormPos.entrySet());
        for (int i = 0; i < formEntries.size(); i++) {
            for (int j = i + 1; j < formEntries.size(); j++) {
                if (formEntries.get(i).getKey().isOrthogonallyAdjacent(formEntries.get(j).getKey())) {
                    recordAspectPair(connectedAspectPairs,
                            formEntries.get(i).getValue().asSkill().disciplineId(),
                            formEntries.get(j).getValue().asSkill().disciplineId());
                }
            }
        }

        List<FoldModule> eligibleResonances = findEligibleResonances(snapshot, profile, connectedAspectPairs, bypassOwnership);
        FoldModule activeResonance = selectActiveResonance(eligibleResonances, board.activeResonance());
        boolean centerAllHubs = activeResonance != null && activeResonance.baseTags().stream().anyMatch(t -> t.matches(CENTER_HUB_SYNERGY_TAG));
        boolean runeLoadDiscount = activeResonance != null && activeResonance.baseTags().stream().anyMatch(t -> t.matches(snapshot.augmentDiscountTag()));

        Map<WeaveKey, List<LinkedRune>> candidateRunesBySkill = new HashMap<>();
        Map<GridPos, ResolvedRune> resolvedRunes = new LinkedHashMap<>();

        for (var e : sortedEntries) {
            GridPos pos = e.getKey();
            LoomPlacement pl = e.getValue();
            if (pl.kind() != TileKind.RUNE) continue;
            if (!pos.isUnlocked(masterLv) && !bypassOwnership) { diag.add("locked_cell:" + pos.toKey()); continue; }
            FoldModule rune = snapshot.rune(pl.tileId());
            if (rune == null || rune.asRune() == null) { diag.add("missing_rune:" + pl.tileId()); continue; }
            RuneProgress rp = profile.runes().get(rune.id());
            if (rp == null && !bypassOwnership) { diag.add("locked_rune:" + rune.id()); continue; }
            int rank = rp != null ? rp.rank() : 1;
            boolean onHub = pos.cellKind() == CellKind.HUB
                    || (centerAllHubs && pos.row() >= 1 && pos.row() <= 3 && pos.col() >= 2 && pos.col() <= 4);
            boolean overloaded = pos.cellKind() == CellKind.OVERLOAD;
            List<GridPos> covered = rune.asRune().topology().coveredPositions(pos, onHub ? 1 : 0);

            List<WeaveKey> empowered = new ArrayList<>();
            for (GridPos targetPos : covered) {
                FoldModule targetSkill = validFormPos.get(targetPos);
                if (targetSkill == null) continue;
                if (!checkCompatible(targetSkill, rune, List.of()).compatible()) continue;
                empowered.add(targetSkill.id());
                candidateRunesBySkill.computeIfAbsent(targetSkill.id(), _ -> new ArrayList<>())
                        .add(new LinkedRune(pos, rune, rank, overloaded));
            }
            int multiExtra = Math.max(0, (empowered.size() - 2) / 2);
            int rawLoad = rune.asRune().loadCost() + (overloaded ? 1 : 0) + multiExtra;
            int finalLoad = runeLoadDiscount ? Math.max(1, (int) Math.floor(rawLoad * 0.70)) : rawLoad;
            resolvedRunes.put(pos, new ResolvedRune(pos, rune, rank, onHub, overloaded, finalLoad, covered, List.copyOf(empowered)));
        }

        Map<WeaveKey, ResolvedForm> formsBySkill = new LinkedHashMap<>();
        Map<GridPos, ResolvedForm> formsByPos = new LinkedHashMap<>();
        int totalLoad = 0;

        for (var e : validFormPos.entrySet()) {
            GridPos pos = e.getKey();
            FoldModule skill = e.getValue();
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
        if (!withinCap) diag.add("capacity_exceeded:" + totalLoad + "/" + maxLoad);

        return new CompiledBoard(
                Map.copyOf(formsBySkill), Map.copyOf(formsByPos), Map.copyOf(resolvedRunes), Map.copyOf(resolvedConduits),
                List.copyOf(eligibleResonances), activeResonance, totalLoad, maxLoad, withinCap, List.copyOf(diag));
    }

    public static LoomBoardSpec recommendBoard(WeaveRegistrySnapshot snapshot, ProfileState state) {
        PlayerWeaveView view = state.toView();
        int masterLv = state.masterLevel();
        int maxLoad = LearningTransactionEngine.maxCapacity(snapshot, view, null);
        int usedLoad = 0;

        List<FoldModule> learnedForms = new ArrayList<>();
        for (var e : state.skills().entrySet()) {
            if (e.getValue().learnedLevel() <= 0) continue;
            FoldModule sd = snapshot.skill(e.getKey());
            if (sd == null || sd.baseTags().stream().anyMatch(t -> t.matches(RESONANCE_TAG))) continue;
            learnedForms.add(sd);
        }
        learnedForms.sort(Comparator.comparingInt((FoldModule s) -> state.skills().get(s.id()).learnedLevel()).reversed()
                .thenComparing(FoldModule::id));

        List<FoldModule> ownedRunes = new ArrayList<>();
        for (var e : state.runes().entrySet()) {
            FoldModule r = snapshot.rune(e.getKey());
            if (r != null && r.asRune() != null) ownedRunes.add(r);
        }
        ownedRunes.sort(Comparator.comparingInt((FoldModule r) -> state.runeRank(r.id())).reversed()
                .thenComparingInt((FoldModule r) -> r.asRune().rarity().ordinal()).reversed()
                .thenComparing(FoldModule::id));

        Map<GridPos, LoomPlacement> placed = new LinkedHashMap<>();
        GridPos[] hubSlots = {new GridPos(2, 2), new GridPos(2, 4)};
        int runeIdx = 0;
        for (GridPos hub : hubSlots) {
            if (runeIdx >= ownedRunes.size() || !hub.isUnlocked(masterLv)) break;
            FoldModule rune = ownedRunes.get(runeIdx);
            if (usedLoad + rune.asRune().loadCost() + 1 > maxLoad) break;
            placed.put(hub, LoomPlacement.rune(rune.id()));
            usedLoad += rune.asRune().loadCost();
            runeIdx++;
        }

        List<GridPos> candidateCells = new ArrayList<>();
        for (int r = 0; r < com.aether.weave.api.model.LoomModels.GRID_ROWS; r++) {
            for (int c = 0; c < com.aether.weave.api.model.LoomModels.GRID_COLS; c++) {
                GridPos p = new GridPos(r, c);
                if (p.isUnlocked(masterLv) && !placed.containsKey(p)) candidateCells.add(p);
            }
        }

        Map<GridPos, WeaveKey> placedFormAspects = new HashMap<>();
        Set<String> pairedAspects = new HashSet<>();
        for (FoldModule sd : learnedForms) {
            int lv = state.skills().get(sd.id()).learnedLevel();
            GridPos bestCell = null;
            int bestScore = Integer.MIN_VALUE;
            int bestCost = 0;
            for (GridPos cell : candidateCells) {
                if (placed.containsKey(cell)) continue;
                int cost = LearningTransactionEngine.skillCapacityCost(sd, lv) + (cell.cellKind() == CellKind.OVERLOAD ? 1 : 0);
                if (usedLoad + cost > maxLoad) continue;
                int score = scoreFormCell(snapshot, sd, cell, placed, placedFormAspects, pairedAspects);
                if (score > bestScore) { bestScore = score; bestCell = cell; bestCost = cost; }
            }
            if (bestCell != null) {
                placed.put(bestCell, LoomPlacement.form(sd.id()));
                WeaveKey discId = sd.asSkill().disciplineId();
                placedFormAspects.put(bestCell, discId);
                for (Direction d : Direction.values()) {
                    GridPos nb = d.step(bestCell);
                    if (nb != null && placedFormAspects.containsKey(nb)) recordAspectPair(pairedAspects, discId, placedFormAspects.get(nb));
                }
                usedLoad += bestCost;
            }
        }

        LoomBoardSpec draft = new LoomBoardSpec(placed, null);
        CompiledBoard preview = compile(snapshot, view, draft, false);
        WeaveKey bestRes = preview.activeResonance() != null ? preview.activeResonance().id() : null;
        return draft.withActiveResonance(bestRes);
    }

    private static int scoreFormCell(
            WeaveRegistrySnapshot snapshot, FoldModule form, GridPos cell,
            Map<GridPos, LoomPlacement> placed, Map<GridPos, WeaveKey> placedFormAspects, Set<String> pairedAspects
    ) {
        int score = 0;
        WeaveKey discId = form.asSkill().disciplineId();
        for (Direction d : Direction.values()) {
            GridPos nb = d.step(cell);
            if (nb != null && placedFormAspects.containsKey(nb)) {
                WeaveKey other = placedFormAspects.get(nb);
                if (!other.equals(discId)) score += pairedAspects.contains(canonicalPair(discId, other)) ? 4 : 40;
            }
        }
        for (var e : placed.entrySet()) {
            if (e.getValue().kind() != TileKind.RUNE) continue;
            FoldModule rune = snapshot.rune(e.getValue().tileId());
            if (rune == null || rune.asRune() == null || !checkCompatible(form, rune, List.of()).compatible()) continue;
            int bonus = e.getKey().cellKind() == CellKind.HUB ? 1 : 0;
            if (rune.asRune().topology().coveredPositions(e.getKey(), bonus).contains(cell)) score += 12;
        }
        if (cell.cellKind() == CellKind.OVERLOAD) score -= 5;
        score -= (Math.abs(cell.row() - 2) + Math.abs(cell.col() - 3));
        return score;
    }

    private static List<LinkedRune> deduplicateRunes(List<LinkedRune> raw) {
        if (raw.isEmpty()) return List.of();
        List<LinkedRune> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingInt(LinkedRune::rank).reversed()
                .thenComparingInt((LinkedRune r) -> r.runeModule().asRune().rarity().ordinal()).reversed()
                .thenComparing(r -> r.runeModule().id()));
        List<LinkedRune> accepted = new ArrayList<>();
        Set<WeaveKey> seenIds = new HashSet<>();
        Set<String> seenGroups = new HashSet<>();
        for (LinkedRune lr : sorted) {
            if (!seenIds.add(lr.runeModule().id())) continue;
            String grp = lr.runeModule().asRune().uniqueGroup();
            if (grp != null && !grp.isBlank() && !seenGroups.add(grp.toLowerCase(Locale.ROOT))) continue;
            accepted.add(lr);
        }
        return List.copyOf(accepted);
    }

    private static List<FoldModule> findEligibleResonances(
            WeaveRegistrySnapshot snapshot, PlayerWeaveView profile, Set<String> connectedPairs, boolean bypassLevels
    ) {
        if (connectedPairs.isEmpty()) return List.of();
        List<FoldModule> out = new ArrayList<>();
        for (FoldModule s : snapshot.skills().values()) {
            AttachmentSpec.Skill sk = s.asSkill();
            if (sk == null || s.baseTags().stream().noneMatch(t -> t.matches(RESONANCE_TAG))) continue;
            Map<WeaveKey, Integer> reqDiscs = sk.unlockGate().requiredDisciplines();
            if (reqDiscs.size() < 2) continue;
            List<WeaveKey> keys = new ArrayList<>(reqDiscs.keySet());
            if (!connectedPairs.contains(canonicalPair(keys.get(0), keys.get(1)))) continue;
            if (!bypassLevels) {
                boolean ok = true;
                for (var req : reqDiscs.entrySet()) {
                    DisciplineProgress dp = profile.disciplines().get(req.getKey());
                    if ((dp != null ? dp.level() : 1) < req.getValue()) { ok = false; break; }
                }
                if (!ok) continue;
            }
            out.add(s);
        }
        out.sort(Comparator.comparing(FoldModule::id));
        return out;
    }

    private static @Nullable FoldModule selectActiveResonance(List<FoldModule> eligible, @Nullable WeaveKey preferred) {
        if (eligible.isEmpty()) return null;
        if (preferred != null) {
            for (FoldModule s : eligible) if (s.id().equals(preferred)) return s;
        }
        return eligible.getFirst();
    }

    private static void recordAspectPair(Set<String> pairs, WeaveKey a, WeaveKey b) {
        if (a != null && b != null && !a.equals(b)) pairs.add(canonicalPair(a, b));
    }

    private static String canonicalPair(WeaveKey a, WeaveKey b) {
        return a.asString().compareTo(b.asString()) <= 0 ? a.asString() + "+" + b.asString() : b.asString() + "+" + a.asString();
    }
}

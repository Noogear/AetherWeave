package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldIr.*;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import com.aether.weave.engine.fold.FoldViewModels.*;
import com.aether.weave.engine.loom.LoomGridCompiler;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Top-level 10-pass AetherFold Compiler orchestrating Loom patching, View/Aura baking,
 * trigger/signal/pulse/cast-binding compilation, constant lifting, and Java 25 Hidden Class emission.
 */
public final class AetherFoldCompiler {

    public record ActiveModuleInput(
            FoldModule module,
            int moduleSlot,
            int activeLevel,
            int disciplineLevel,
            boolean formOverloaded,
            List<LoomPatchBinder.AppliedRune> connectedRunes
    ) {}

    public interface SlotLookup {
        int triggerSlot(String triggerKey);
        int triggerSlotCount();
        int signalSlot(String signalKey);
        int signalSlotCount();
        BitmaskRegistry bitmasks();
    }

    private AetherFoldCompiler() {}

    public static CompiledPlayerBrain compileBrain(
            long snapshotGeneration, long buildGeneration, @Nullable String worldName,
            List<ActiveModuleInput> activeModules, List<LoomPatchBinder.ConduitLink> conduitLinks,
            ProfileFacts profile, SlotLookup slots, FoldCompileSupport support
    ) {
        return compileBrain(snapshotGeneration, buildGeneration, worldName, activeModules, conduitLinks, null, profile, slots, support);
    }

    public static CompiledPlayerBrain compileBrain(
            long snapshotGeneration, long buildGeneration, @Nullable String worldName,
            List<ActiveModuleInput> activeModules, List<LoomPatchBinder.ConduitLink> conduitLinks,
            @Nullable LoomGridCompiler.CompiledBoard compiledBoard,
            ProfileFacts profile, SlotLookup slots, FoldCompileSupport support
    ) {
        Telemetry stats = new Telemetry();
        int inputRuleCount = 0, loomPatches = 0, conduitSignals = 0;

        Map<Integer, List<RuleInstance>> rulesByTrigger = new LinkedHashMap<>();
        Map<Integer, List<RuleInstance>> rulesBySignal = new LinkedHashMap<>();
        Map<WeaveKey, List<RuleInstance>> directCastRulesBySkill = new LinkedHashMap<>();
        List<RuleInstance> alwaysRules = new ArrayList<>();
        List<RuleInstance> tickRules = new ArrayList<>();
        Map<WeaveKey, List<String>> lockedLoreByModule = new LinkedHashMap<>();
        Map<WeaveKey, Integer> activeLevels = new LinkedHashMap<>();
        Map<WeaveKey, FoldModule> moduleById = new LinkedHashMap<>();
        boolean needsHistoryRewind = false;

        for (ActiveModuleInput input : activeModules) {
            FoldModule mod = input.module();
            if (worldName != null && mod.isWorldDisabled(worldName)) continue;
            activeLevels.put(mod.id(), input.activeLevel());
            moduleById.put(mod.id(), mod);

            LoomPatchBinder.BindOutcome bound = LoomPatchBinder.applyRunes(mod, input.formOverloaded(), input.connectedRunes(), support.foldRegistry());
            loomPatches += bound.patchesApplied();
            List<PredicateNode> carrierGuards = PlayerProfileInputs.carrierImplicitGuards(mod);
            Map<String, Double> t1Consts = ViewAndAuraBaker.buildT1Constants(mod, input.activeLevel(), input.disciplineLevel(), profile);

            for (FoldRule rawRule : bound.rules()) {
                inputRuleCount++;
                if (!needsHistoryRewind && ruleUsesHistoryRewind(rawRule)) needsHistoryRewind = true;
                FoldRule rule = carrierGuards.isEmpty() ? rawRule
                        : new FoldRule(rawRule.id(), rawRule.trigger(), rawRule.priority(),
                        concatPreds(carrierGuards, rawRule.predicates()),
                        rawRule.gate(), rawRule.lockedPreviewLore(), rawRule.mutations());
                RuleInstance ri = new RuleInstance(
                        mod.id(), input.moduleSlot(), input.activeLevel(), mod.maxLevel(),
                        input.disciplineLevel(), profile.masterLevel(), profile.prestige(),
                        input.formOverloaded() ? LoomPatchBinder.OVERLOAD_BONUS_MULTIPLIER : 1.0, rule, t1Consts);

                FoldTrigger trig = rule.trigger();
                if (trig instanceof FoldTrigger.ActiveInput || trig instanceof FoldTrigger.Toggle || trig instanceof FoldTrigger.Charge) {
                    directCastRulesBySkill.computeIfAbsent(mod.id(), _ -> new ArrayList<>()).add(ri);
                }
                if (trig instanceof FoldTrigger.Always) alwaysRules.add(ri);
                else if (trig instanceof FoldTrigger.Tick) tickRules.add(ri);
                else if (trig instanceof FoldTrigger.Signal(String sigKey)) {
                    int sSlot = slots.signalSlot(sigKey);
                    if (sSlot >= 0) rulesBySignal.computeIfAbsent(sSlot, _ -> new ArrayList<>()).add(ri);
                } else {
                    int tSlot = slots.triggerSlot(trig.triggerKey());
                    if (tSlot >= 0) rulesByTrigger.computeIfAbsent(tSlot, _ -> new ArrayList<>()).add(ri);
                }
            }
        }

        for (LoomPatchBinder.ConduitLink link : conduitLinks) {
            for (FoldRule cr : LoomPatchBinder.lowerConduitToSignalRules(link)) {
                conduitSignals++;
                inputRuleCount++;
                RuleInstance ri = new RuleInstance(
                        link.conduitModule().id(), 0, link.rank(), 5, 1, profile.masterLevel(), profile.prestige(),
                        link.overloaded() ? LoomPatchBinder.OVERLOAD_BONUS_MULTIPLIER : 1.0, cr,
                        Map.of("level", (double) link.rank(), "master_level", (double) profile.masterLevel()));
                int tSlot = slots.triggerSlot(cr.trigger().triggerKey());
                if (tSlot >= 0) rulesByTrigger.computeIfAbsent(tSlot, _ -> new ArrayList<>()).add(ri);
            }
        }

        List<StaticStatDelta> staticStats = new ArrayList<>();
        List<StaticAttributeDelta> staticAttrs = new ArrayList<>();
        List<ReactiveAuraEntry> reactiveAuras = new ArrayList<>();
        Map<WeaveKey, CompiledModuleView> moduleViews = ViewAndAuraBaker.bake(
                moduleById, alwaysRules, profile, slots.bitmasks(), support, staticStats, staticAttrs, reactiveAuras, stats);

        int[] hiddenCounts = new int[2]; // [0]=new, [1]=reused
        int trigCount = Math.max(0, slots.triggerSlotCount());
        BoundTrigger[] triggerTable = new BoundTrigger[trigCount];
        int activeWords = trigCount == 0 ? 0 : ((trigCount + 63) >>> 6);
        long[] activeTriggerMask = new long[activeWords];

        for (var e : rulesByTrigger.entrySet()) {
            List<String> locked = new ArrayList<>();
            BoundTrigger bt = compileDagTrigger(e.getValue(), profile, slots.bitmasks(), support, locked, stats, hiddenCounts);
            distributeLockedLore(e.getValue(), locked, lockedLoreByModule);
            if (bt != null) {
                int slot = e.getKey();
                triggerTable[slot] = bt;
                activeTriggerMask[slot >>> 6] |= (1L << (slot & 63));
            }
        }

        BoundTrigger[] signalTable = new BoundTrigger[Math.max(0, slots.signalSlotCount())];
        for (var e : rulesBySignal.entrySet()) {
            BoundTrigger bt = compileDagTrigger(e.getValue(), profile, slots.bitmasks(), support, new ArrayList<>(), stats, hiddenCounts);
            if (bt != null) signalTable[e.getKey()] = bt;
        }

        List<GatedPulseEntry> gatedPulses = compileGatedPulses(tickRules, profile, slots.bitmasks(), support, stats, hiddenCounts);
        Map<WeaveKey, SkillCastBinding> directSkillCasts = compileDirectCasts(
                directCastRulesBySkill, profile, slots.bitmasks(), support, stats, hiddenCounts);

        moduleViews = mergeLockedLore(moduleViews, lockedLoreByModule);

        FoldCompilationReport report = new FoldCompilationReport(
                activeModules.size(), inputRuleCount, loomPatches, conduitSignals,
                stats.deadRulesPruned, stats.staticPredicatesFolded, stats.vrpPredicatesEliminated,
                stats.bitmaskPredicatesCompressed, stats.switchesLowered, stats.spatialQueriesDeduplicated,
                stats.staticDamagesFused, stats.dynamicDamageCoalescingEnabled, stats.deadStoresEliminated,
                reactiveAuras.size(), gatedPulses.size(), hiddenCounts[0], hiddenCounts[1], stats.dagNodeCount, stats.diagnostics);

        return new CompiledPlayerBrain(
                snapshotGeneration, buildGeneration, worldName, activeWords, activeTriggerMask,
                triggerTable, signalTable, moduleViews, List.copyOf(staticStats), List.copyOf(staticAttrs),
                List.copyOf(reactiveAuras), List.copyOf(gatedPulses), Collections.unmodifiableMap(activeLevels),
                Collections.unmodifiableMap(directSkillCasts), compiledBoard, needsHistoryRewind, report);
    }

    public static CompiledPlayerBrain compilePlayer(
            WeaveRegistrySnapshot snapshot, PlayerWeaveView view, @Nullable String worldName,
            long buildGeneration, FoldCompileSupport support
    ) {
        PlayerProfileInputs.ResolvedInputs resolved = PlayerProfileInputs.resolve(snapshot, view, worldName);
        return compileBrain(
                snapshot.generation(), buildGeneration, worldName,
                resolved.modules(), resolved.board().allConduitLinks(), resolved.board(),
                resolved.facts(), snapshot.slots(), support);
    }

    public static CompiledModuleView evaluateModuleViewPreview(
            FoldModule module, int level, int disciplineLevel, int masterLevel,
            List<LoomPatchBinder.AppliedRune> appliedRunes, FoldCompileSupport support
    ) {
        int clamped = Math.max(0, Math.min(module.maxLevel(), level));
        AttachmentSpec.Skill skAttr = module.asSkill();
        ProfileFacts facts = new ProfileFacts(
                masterLevel, 0,
                clamped > 0 ? Map.of(module.id(), clamped) : Map.of(),
                skAttr != null ? Map.of(skAttr.disciplineId(), disciplineLevel) : Map.of(),
                Set.of(), Set.of(), Set.of(), Map.of());
        LoomPatchBinder.BindOutcome bound = LoomPatchBinder.applyRunes(module, false, appliedRunes, support.foldRegistry());
        Map<String, Double> t1 = ViewAndAuraBaker.buildT1Constants(module, Math.max(1, clamped), disciplineLevel, facts);
        List<RuleInstance> always = new ArrayList<>();
        List<String> lockedExtra = new ArrayList<>();
        for (FoldRule r : bound.rules()) {
            RuleInstance ri = new RuleInstance(module.id(), 0, clamped, module.maxLevel(), disciplineLevel, masterLevel, 0, 1.0, r, t1);
            if (r.trigger() instanceof FoldTrigger.Always) always.add(ri);
            else if (!r.lockedPreviewLore().isBlank()) {
                DagNode dag = FoldOptimizer.optimizeTrigger(List.of(ri), facts, BitmaskRegistry.EMPTY, support, new ArrayList<>(), new Telemetry());
                if (dag instanceof DagNode.Noop) lockedExtra.add(r.lockedPreviewLore());
            }
        }
        Map<WeaveKey, CompiledModuleView> views = ViewAndAuraBaker.bake(
                Map.of(module.id(), module), always, facts, BitmaskRegistry.EMPTY, support,
                new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new Telemetry());
        CompiledModuleView base = views.getOrDefault(module.id(), CompiledModuleView.fromBase(module.id(), module.baseDisplay()));
        if (lockedExtra.isEmpty()) return base;
        List<String> mergedLocked = new ArrayList<>(base.lockedPreviewLore());
        for (String line : lockedExtra) if (!mergedLocked.contains(line)) mergedLocked.add(line);
        return new CompiledModuleView(base.moduleId(), base.staticName(), base.staticIcon(), base.staticGlow(),
                base.staticLore(), mergedLocked, base.staticTags(), base.dynamicPatches());
    }

    private static @Nullable BoundTrigger compileDagTrigger(
            List<RuleInstance> rules, ProfileFacts profile, BitmaskRegistry bitmasks,
            FoldCompileSupport support, List<String> lockedOut, Telemetry stats, int[] hiddenCounts
    ) {
        DagNode dag = FoldOptimizer.optimizeTrigger(rules, profile, bitmasks, support, lockedOut, stats);
        if (dag instanceof DagNode.Noop) return null;
        return liftAndEmit(dag, support, hiddenCounts);
    }

    private static BoundTrigger liftAndEmit(DagNode dag, FoldCompileSupport support, int[] hiddenCounts) {
        LiftedProgram lifted = ConstantLifter.lift(dag, support.foldRegistry());
        FoldBytecodeCompiler.CompileOutcome compiled = FoldBytecodeCompiler.compile(lifted);
        if (compiled.cacheHit()) hiddenCounts[1]++; else hiddenCounts[0]++;
        return new BoundTrigger(compiled.handler(), lifted.dConsts(), lifted.iConsts(), lifted.shapeKey());
    }

    private static List<GatedPulseEntry> compileGatedPulses(
            List<RuleInstance> tickRules, ProfileFacts profile, BitmaskRegistry bitmasks,
            FoldCompileSupport support, Telemetry stats, int[] hiddenCounts
    ) {
        List<GatedPulseEntry> out = new ArrayList<>();
        Map<Long, List<RuleInstance>> byIv = new LinkedHashMap<>();
        for (RuleInstance ri : tickRules) {
            byIv.computeIfAbsent(((FoldTrigger.Tick) ri.rule().trigger()).intervalTicks(), _ -> new ArrayList<>()).add(ri);
        }
        int pulseBit = 0;
        for (var e : byIv.entrySet()) {
            DagNode dag = FoldOptimizer.optimizeTrigger(e.getValue(), profile, bitmasks, support, new ArrayList<>(), stats);
            if (dag instanceof DagNode.Noop) continue;
            BoundTrigger bt = liftAndEmit(dag, support, hiddenCounts);
            List<CompiledPred> guards = ViewAndAuraBaker.extractCommonTrackableGuards(dag);
            out.add(new GatedPulseEntry(pulseBit++, e.getKey(), ViewAndAuraBaker.computeDirtyChannelMask(guards), guards, bt));
        }
        return out;
    }

    private static Map<WeaveKey, SkillCastBinding> compileDirectCasts(
            Map<WeaveKey, List<RuleInstance>> bySkill, ProfileFacts profile, BitmaskRegistry bitmasks,
            FoldCompileSupport support, Telemetry stats, int[] hiddenCounts
    ) {
        Map<WeaveKey, SkillCastBinding> out = new LinkedHashMap<>();
        for (var e : bySkill.entrySet()) {
            BoundTrigger bt = compileDagTrigger(e.getValue(), profile, bitmasks, support, new ArrayList<>(), stats, hiddenCounts);
            if (bt == null) continue;
            RuleInstance primary = e.getValue().getFirst();
            FoldTrigger pt = primary.rule().trigger();
            String mode = "active", inputId = pt.triggerKey(), readyTarget = null;
            boolean twoStage = false;
            int readyWin = 0;
            long maxCharge = 40L, togInterval = 20L;
            if (pt instanceof FoldTrigger.ActiveInput ac) {
                inputId = ac.inputId(); twoStage = ac.isTwoStageReady();
                readyTarget = ac.readyTargetEvent(); readyWin = (int) ac.readyWindowTicks();
            } else if (pt instanceof FoldTrigger.Toggle tog) {
                mode = "toggle"; inputId = tog.gestureId(); togInterval = tog.intervalTicks();
            } else if (pt instanceof FoldTrigger.Charge ch) {
                mode = "charge"; inputId = ch.inputId(); maxCharge = ch.maxChargeTicks();
            }
            GateSpec gate = primary.rule().gate();
            String gateKey = (gate != null && gate.cooldown().group() != null && !gate.cooldown().group().isBlank())
                    ? "grp:" + gate.cooldown().group() : e.getKey().asString() + "#" + primary.rule().id();
            long cdMs = 0L;
            int maxCharges = 1;
            if (gate != null && gate.cooldown().durationFormula() != null && !gate.cooldown().durationFormula().isBlank()) {
                MathNode cdNode = FoldFormulaBinder.bindDurationMillis(gate.cooldown().durationFormula(), 0.0, primary.t1Constants(), Map.of(), support);
                if (cdNode instanceof MathNode.LiteralNode(double v)) cdMs = Math.max(0L, Math.round(v));
                if (gate.cooldown().chargesFormula() != null && !gate.cooldown().chargesFormula().isBlank()) {
                    MathNode chNode = FoldFormulaBinder.bindNumber(gate.cooldown().chargesFormula(), 1.0, primary.t1Constants(), Map.of(), support);
                    if (chNode instanceof MathNode.LiteralNode(double c)) maxCharges = Math.max(1, (int) Math.round(c));
                }
            }
            out.put(e.getKey(), new SkillCastBinding(
                    e.getKey(), mode, inputId, twoStage, readyTarget, readyWin, maxCharge, togInterval, gateKey, cdMs, maxCharges, bt));
        }
        return out;
    }

    private static Map<WeaveKey, CompiledModuleView> mergeLockedLore(
            Map<WeaveKey, CompiledModuleView> views, Map<WeaveKey, List<String>> lockedByMod
    ) {
        if (lockedByMod.isEmpty()) return views;
        Map<WeaveKey, CompiledModuleView> updated = new LinkedHashMap<>(views);
        for (var e : lockedByMod.entrySet()) {
            CompiledModuleView cur = updated.get(e.getKey());
            if (cur == null || e.getValue().isEmpty()) continue;
            List<String> merged = new ArrayList<>(cur.lockedPreviewLore());
            for (String line : e.getValue()) if (!merged.contains(line)) merged.add(line);
            updated.put(e.getKey(), new CompiledModuleView(cur.moduleId(), cur.staticName(), cur.staticIcon(),
                    cur.staticGlow(), cur.staticLore(), merged, cur.staticTags(), cur.dynamicPatches()));
        }
        return Collections.unmodifiableMap(updated);
    }

    private static boolean ruleUsesHistoryRewind(FoldRule rule) {
        for (MutationNode m : rule.mutations()) {
            if (m instanceof MutationNode.AtomicEffect ae && "history_rewind".equalsIgnoreCase(ae.effectId())) return true;
            if (m instanceof MutationNode.AtomicModule am && "history_rewind".equalsIgnoreCase(am.moduleId().key())) return true;
        }
        return false;
    }

    private static List<PredicateNode> concatPreds(List<PredicateNode> a, List<PredicateNode> b) {
        List<PredicateNode> out = new ArrayList<>(a.size() + b.size());
        out.addAll(a); out.addAll(b);
        return out;
    }

    private static void distributeLockedLore(List<RuleInstance> rules, List<String> locked, Map<WeaveKey, List<String>> out) {
        if (!locked.isEmpty() && !rules.isEmpty()) {
            out.computeIfAbsent(rules.getFirst().moduleId(), _ -> new ArrayList<>()).addAll(locked);
        }
    }
}

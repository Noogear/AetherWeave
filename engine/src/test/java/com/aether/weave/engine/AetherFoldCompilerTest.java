package com.aether.weave.engine;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.engine.fold.builtin.BuiltinMetrics;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.spi.BoundValues;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.fold.*;
import com.aether.weave.engine.fold.FoldIr.RuleInstance;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification gate for the 10-pass AetherFold optimizing compiler &amp; Java 25 Hidden Class backend:
 * <ul>
 *   <li>Horrible/redundant config folding (VRP, T1 pruning, Bitmask compression, Spatial Query CSE, Two-Tier Damage Fusion, LICM);</li>
 *   <li>Shared Hidden Class archetype reuse across different player skill levels;</li>
 *   <li>O(1) {@code tableswitch} state-machine + Anchor lifecycle + Signal Bus;</li>
 *   <li>Pass 0 Loom Rune compile-time patching + OVERLOAD + Conduit signal lowering;</li>
 *   <li>Pass 2 ALWAYS ViewBaker + Reactive Auras + TICK Gate-Driven Pulses;</li>
 *   <li>4,000-execution randomized messy-config equivalence property test against {@link FoldReferenceInterpreter}.</li>
 * </ul>
 */
class AetherFoldCompilerTest {

    @BeforeEach
    void clearBytecodeCache() {
        FoldBytecodeCompiler.clearCache();
    }

    // ==================== Test Harness: Pure-Java Zero-Bukkit FoldRuntimeContext ====================

    static final class TestSupport implements FoldCompileSupport {
        final SlotTables slots;
        TestSupport(SlotTables slots) { this.slots = slots; }

        @Override public int statSlot(String statId) { return slots.stats().slotOf(statId); }
        @Override public int resourceSlot(String resourceId) { return slots.resources().slotOf(resourceId); }
        @Override public int stateSlot(StateDecl.Scope scope, String key) { return slots.states(scope).slotOf(key); }
        @Override public boolean isStateDouble(StateDecl.Scope scope, String key) { return slots.isStateDouble(scope, key); }
        @Override public int anchorSlot(String key) { return slots.anchors().slotOf(key); }
        @Override public int signalSlot(String key) { return slots.signals().slotOf(key); }
    }

    static final class RecordingCtx implements FoldRuntimeContext {
        final long[] bitmasks = new long[4];
        final int[] playerInts = new int[16];
        final double[] playerDoubles = new double[16];
        final double[] frameDoubles = new double[16];
        final boolean[] anchorsAlive = new boolean[8];
        final double[] metrics = new double[24];
        final double[] stats = new double[16];
        final int[] bufCounts = new int[16];
        int activeBuf = -1;
        int activeIdx = 0;

        int spatialQueryCalls = 0;
        int damageDispatchCalls = 0;
        int metricReadCalls = 0;
        int bitmaskWordReads = 0;
        int signalsEmitted = 0;
        double lastSignalArg0 = 0.0;
        final List<String> anchorOps = new ArrayList<>();
        final Map<String, Double> totalDamageByTargetElem = new LinkedHashMap<>();
        final Map<String, Double> stagedDamageByTargetElem = new LinkedHashMap<>();
        final Map<String, Double> totalHealByTarget = new LinkedHashMap<>();
        final Map<String, Integer> maxPotionAmpByTarget = new LinkedHashMap<>();
        final Map<Integer, Double> eventMods = new LinkedHashMap<>();
        int sphereTargetCount = 3;
        boolean gateAlwaysAllow = true;
        int signalBudget = 6;
        @Nullable CompiledPlayerBrain brainForSignals;

        @Override public long bitmaskWord(int wordIndex) { bitmaskWordReads++; return bitmasks[wordIndex]; }
        @Override public int readPlayerInt(int slot) { return playerInts[slot]; }
        @Override public double readPlayerDouble(int slot) { return playerDoubles[slot]; }
        @Override public void writePlayerInt(int slot, int v) { playerInts[slot] = v; }
        @Override public void writePlayerDouble(int slot, double v) { playerDoubles[slot] = v; }
        @Override public int readEntityInt(int b, int idx, int s) { return 0; }
        @Override public double readEntityDouble(int b, int idx, int s) { return 0; }
        @Override public void writeEntityInt(int b, int idx, int s, int v, int d) {}
        @Override public void writeEntityDouble(int b, int idx, int s, double v, int d) {}
        @Override public double readFrameDouble(int s) { return frameDoubles[s]; }
        @Override public void writeFrameDouble(int s, double v) { frameDoubles[s] = v; }
        @Override public boolean anchorExists(int slot) { return anchorsAlive[slot]; }
        @Override public void spawnAnchor(int slot, int ok, int os, int ttl, double taunt) {
            anchorsAlive[slot] = true;
            anchorOps.add("spawn:" + slot + ":ttl=" + ttl);
        }
        @Override public void clearAnchor(int slot) { anchorsAlive[slot] = false; anchorOps.add("clear:" + slot); }
        @Override public void swapWithAnchor(int slot) { anchorOps.add("swap:" + slot); }
        @Override public void teleportToAnchor(int slot) { anchorOps.add("tp:" + slot); }
        @Override public double readMetric(int metricId) { metricReadCalls++; return metrics[metricId]; }
        @Override public double readResource(int s) { return 100.0; }
        @Override public double readMaxResource(int s) { return 100.0; }
        @Override public double readStat(int s) { return stats[s]; }
        @Override public double readTargetStat(int s) { return 0.0; }
        @Override public double distanceBetween(int a, int b, int c, int d) { return 4.0; }
        @Override public boolean checkEntity(int kind, int argId, @Nullable Object condyArg) { return true; }
        @Override public boolean rollChance(double probability) { return probability >= 0.5; }
        @Override public double readPapiDouble(int papiSlot) { return 0.0; }
        @Override public @Nullable String readPapiString(int papiSlot) { return ""; }
        @Override public boolean checkCustomCond(Object compiledCondition) { return true; }
        @Override public boolean tryGate(int gateId, double cdMs, int maxCharges, @Nullable Object gateHandle) { return gateAlwaysAllow; }
        @Override public boolean checkBudget() { return signalBudget-- > 0; }

        @Override public int querySelf(int bufSlot) { bufCounts[bufSlot] = 1; return 1; }
        @Override public int queryVictim(int bufSlot) { bufCounts[bufSlot] = 1; return 1; }
        @Override public int queryEventBlock(int bufSlot) { bufCounts[bufSlot] = 1; return 1; }
        @Override public int queryAnchorPoint(int bufSlot, int anc) { bufCounts[bufSlot] = 1; return 1; }
        @Override public int querySphere(int bufSlot, int ok, int os, double r, int t, boolean ex, int max, int sort) {
            spatialQueryCalls++;
            int c = Math.min(sphereTargetCount, Math.max(0, max));
            bufCounts[bufSlot] = c;
            metrics[BuiltinMetrics.SLOT_TARGET_COUNT] = c;
            return c;
        }
        @Override public int queryLine(int bufSlot, int fk, int fs, int tk, int ts, double len, double wid, int t, boolean ex, int max) {
            spatialQueryCalls++;
            int c = Math.min(sphereTargetCount, Math.max(0, max));
            bufCounts[bufSlot] = c;
            metrics[BuiltinMetrics.SLOT_TARGET_COUNT] = c;
            return c;
        }
        @Override public int queryCone(int bufSlot, int ok, int os, double rng, double ang, int t, boolean ex, int max) {
            spatialQueryCalls++;
            bufCounts[bufSlot] = sphereTargetCount;
            return sphereTargetCount;
        }
        @Override public int queryChain(int bufSlot, int sk, int ss, int b, double r, int t, boolean ex) {
            spatialQueryCalls++;
            bufCounts[bufSlot] = sphereTargetCount;
            return sphereTargetCount;
        }
        @Override public int queryRaycast(int bufSlot, double r, boolean s, int t, boolean ex) {
            spatialQueryCalls++;
            bufCounts[bufSlot] = 1;
            return 1;
        }
        @Override public int queryCustom(int bufSlot, Object ct) { bufCounts[bufSlot] = 1; return 1; }
        @Override public int targetCount(int bufSlot) { return bufCounts[bufSlot]; }
        @Override public void bindCurrentTarget(int bufSlot, int entityIdx) {
            activeBuf = bufSlot;
            activeIdx = entityIdx;
            metrics[BuiltinMetrics.SLOT_TARGET_INDEX] = entityIdx;
        }

        @Override
        public void dealDamageDirect(int bufSlot, int entityIdx, int pElem, int sElem, double ratio, double amount, int modSlot) {
            damageDispatchCalls++;
            String key = "e" + entityIdx + "|el" + pElem + (sElem >= 0 ? ("/" + sElem + "@" + ratio) : "");
            totalDamageByTargetElem.merge(key, amount, Double::sum);
        }

        @Override
        public void stageDamage(int bufSlot, int entityIdx, int pElem, int sElem, double ratio, double amount, int modSlot) {
            String key = "e" + entityIdx + "|el" + pElem + (sElem >= 0 ? ("/" + sElem + "@" + ratio) : "");
            stagedDamageByTargetElem.merge(key, amount, Double::sum);
        }

        @Override
        public void flushStagedDamage() {
            for (var e : stagedDamageByTargetElem.entrySet()) {
                damageDispatchCalls++;
                totalDamageByTargetElem.merge(e.getKey(), e.getValue(), Double::sum);
            }
            stagedDamageByTargetElem.clear();
        }

        @Override
        public void applyPotion(int bufSlot, int entityIdx, @Nullable Object potionType, int amp, int dur) {
            String key = "e" + entityIdx + "|" + potionType;
            maxPotionAmpByTarget.merge(key, amp, Math::max);
        }

        @Override
        public void heal(int bufSlot, int entityIdx, double amount) {
            totalHealByTarget.merge("e" + entityIdx, amount, Double::sum);
        }

        @Override public void shield(int b, int idx, double amt, int dur) {}
        @Override public void ignite(int b, int idx, int dur) {}
        @Override public void velocity(int b, int idx, int mode, double p, double y) {}
        @Override public void cleanse(int b, int idx, boolean d, boolean c) {}
        @Override public void entityTag(int b, int idx, Object tag, boolean rem, int dur) {}
        @Override public void applyEventModifier(int fieldId, int opOrd, double value) {
            double cur = eventMods.getOrDefault(fieldId, 0.0);
            ModifierOp op = ModifierOp.values()[opOrd];
            eventMods.put(fieldId, op.apply(cur, value));
        }
        @Override public void playCue(int bufSlot, Object cueBatch) {}
        @Override public void invokeAtomicEffect(int bufSlot, Object compiledEffect) {}
        @Override public void emitSignal(int signalSlot, double a0, double a1, double a2, double a3) {
            signalsEmitted++;
            lastSignalArg0 = a0;
            if (brainForSignals != null) {
                var bt = brainForSignals.signalAt(signalSlot);
                if (bt != null) {
                    metrics[BuiltinMetrics.SLOT_SIGNAL_ARG0] = a0;
                    metrics[BuiltinMetrics.SLOT_SIGNAL_ARG1] = a1;
                    bt.execute(this);
                }
            }
        }
    }

    // ==================== Test 1: Horribly Written Config Crushed by 10 Passes ====================

    @Test
    void messyRedundantConfigFoldsToSingleQuerySingleFusedDamageAndPrunesDeadRules() {
        var sphere5 = new TargetExpr.Sphere(TargetExpr.Origin.Victim.INSTANCE, "3 + 2", BoundValues.TeamFilter.ENEMY, true, "8", BoundValues.TargetSort.NEAREST);
        var sphere5Dup = new TargetExpr.Sphere(TargetExpr.Origin.Victim.INSTANCE, "5", BoundValues.TeamFilter.ENEMY, true, "8", BoundValues.TargetSort.NEAREST);

        // User writes 8 fragmented, messy, contradictory, redundant rules on `attack`!
        List<FoldRule> messyRules = List.of(
                // Rule 1: sets base var `dmg = 10 + level * 2` (= 16 at Lv.3)
                new FoldRule("r1_base", new FoldTrigger.Event("attack"), 0,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.VarMutation("dmg", MutationNode.VarMutation.Op.SET, "10 + level * 2"))),
                // Rule 2: adds +4 unconditionally while holding #axes (= 20)
                new FoldRule("r2_add", new FoldTrigger.Event("attack"), 1,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.VarMutation("dmg", MutationNode.VarMutation.Op.ADD, "4"))),
                // Rule 3: multiplies *1.25 when hp_pct <= 0.35 (= 25)
                new FoldRule("r3_mul", new FoldTrigger.Event("attack"), 2,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.35")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.VarMutation("dmg", MutationNode.VarMutation.Op.MUL, "1.25"))),
                // Rule 4: deals fire damage to sphere(victim, 3+2)
                new FoldRule("r4_dmg1", new FoldTrigger.Event("attack"), 3,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.35")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.DealDamage(sphere5, "fire", null, 0.0, "dmg"))),
                // Rule 5: REDUNDANT predicate `hp_pct <= 0.50` (VRP tautology under <= 0.35!) + DUPLICATE sphere query + SAME fire element -> MUST CSE + FUSE!
                new FoldRule("r5_dmg2_redundant", new FoldTrigger.Event("attack"), 4,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.35"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.50")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.DealDamage(sphere5Dup, "fire", null, 0.0, "5 + 0 * 1"))),
                // Rule 6: CONTRADICTORY predicate `hp_pct <= 0.35` AND `hp_pct >= 0.80` -> VRP DEAD!
                new FoldRule("r6_impossible", new FoldTrigger.Event("attack"), 5,
                        List.of(new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.35"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.GTE, "0.80")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.DealDamage(sphere5, "fire", null, 0.0, "9999"))),
                // Rule 7: T1 dead rule `level >= 5` for Lv.3 player (with lockedPreviewLore!)
                new FoldRule("r7_lv5_locked", new FoldTrigger.Event("attack"), 6,
                        List.of(new PredicateNode.ProfileCompare("level", CompareOp.GTE, 5)),
                        GateSpec.NONE, "<dark_gray>🔒 Lv.5 解锁炎爆终结</dark_gray>",
                        List.of(new MutationNode.DealDamage(sphere5, "fire", null, 0.0, "500")))
        );

        FoldModule mod = new FoldModule(
                WeaveKey.of("kinetic", "messy_axe"),
                new AttachmentSpec.Global(Set.of()),
                DisplayMeta.minimal("Messy Axe"),
                Set.of(HierarchicalTag.of("skill.active")),
                5, 0, Set.of(), List.of(), List.of(), messyRules, null);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("attack"), List.of(), List.of(mod));
        ProfileFacts profile = new ProfileFacts(10, 0, Map.of(mod.id(), 3), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        CompiledPlayerBrain brain = FoldReferenceInterpreter.compileStandalone(List.of(mod), profile, slots, new TestSupport(slots));

        FoldCompilationReport rep = brain.report();
        assertTrue(rep.deadRulesPruned() >= 1, "Lv.5 rule must be statically pruned");
        assertTrue(rep.vrpPredicatesEliminated() >= 2, "VRP must fold hp<=0.50 tautology and hp>=0.80 contradiction: " + rep);
        assertTrue(rep.spatialQueriesDeduplicated() >= 1, "Duplicate sphere(victim, 3+2) & sphere(victim, 5) must CSE deduplicate: " + rep);
        assertTrue(rep.staticDamagesFused() >= 1, "Two same-element fire damages in same block must statically fuse: " + rep);

        // Execute generated Java 25 Hidden Class!
        RecordingCtx ctx = new RecordingCtx();
        int axeBit = slots.bitmasks().bitIndexOf(new PredicateNode.BitmaskFact("holding", "#axes"));
        ctx.bitmasks[BitmaskRegistry.wordOf(axeBit)] |= BitmaskRegistry.maskOf(axeBit);
        ctx.metrics[BuiltinMetrics.SLOT_HP_PCT] = 0.25; // <= 0.35 -> dmg = (16+4)*1.25 + 5 = 30.0!
        ctx.sphereTargetCount = 3;

        int attackSlot = slots.triggerSlot("attack");
        assertNotNull(brain.triggerAt(attackSlot));
        brain.triggerAt(attackSlot).execute(ctx);

        assertEquals(1, ctx.spatialQueryCalls, "Spatial Query CSE must execute ONLY 1 sphere scan instead of 2!");
        assertEquals(3, ctx.damageDispatchCalls, "Fused damage must hit each of the 3 targets EXACTLY ONCE (no MC i-frame loss)!");
        assertEquals(30.0, ctx.totalDamageByTargetElem.get("e0|el1"), 1e-6);
        assertEquals(30.0, ctx.totalDamageByTargetElem.get("e1|el1"), 1e-6);
        assertEquals(30.0, ctx.totalDamageByTargetElem.get("e2|el1"), 1e-6);

        // Verify locked preview lore was extracted into ViewBaker!
        var view = brain.moduleViews().get(mod.id());
        assertNotNull(view);
        assertTrue(view.lockedPreviewLore().contains("<dark_gray>🔒 Lv.5 解锁炎爆终结</dark_gray>"));
    }

    // ==================== Test 2: Shared Hidden Class Across Different Skill Levels ====================

    @Test
    void playersAtDifferentSkillLevelsShareExactSameHiddenClassArchetype() {
        FoldRule dmgRule = new FoldRule("hit", new FoldTrigger.Event("attack"), 0,
                List.of(new PredicateNode.BitmaskFact("holding", "#swords")),
                GateSpec.NONE, null,
                List.of(new MutationNode.DealDamage(TargetExpr.Victim.INSTANCE, "physical", null, 0.0, "10 + level * 4")));

        FoldModule mod = new FoldModule(
                WeaveKey.of("kinetic", "blade_strike"),
                new AttachmentSpec.Global(Set.of()),
                DisplayMeta.minimal("Blade"), Set.of(), 5, 0, Set.of(), List.of(), List.of(), List.of(dmgRule), null);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("attack"), List.of(), List.of(mod));
        TestSupport support = new TestSupport(slots);

        ProfileFacts pLv1 = new ProfileFacts(1, 0, Map.of(mod.id(), 1), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        ProfileFacts pLv5 = new ProfileFacts(1, 0, Map.of(mod.id(), 5), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());

        CompiledPlayerBrain brain1 = FoldReferenceInterpreter.compileStandalone(List.of(mod), pLv1, slots, support);
        CompiledPlayerBrain brain5 = FoldReferenceInterpreter.compileStandalone(List.of(mod), pLv5, slots, support);

        int slot = slots.triggerSlot("attack");
        assertSame(brain1.triggerAt(slot).handler(), brain5.triggerAt(slot).handler(),
                "Lv.1 and Lv.5 players MUST share the EXACT SAME Java 25 Hidden Class instance!");
        assertEquals(1, brain1.report().hiddenClassesCompiled());
        assertEquals(1, brain5.report().hiddenClassesReused());

        int swordBit = slots.bitmasks().bitIndexOf(new PredicateNode.BitmaskFact("holding", "#swords"));
        RecordingCtx ctx1 = new RecordingCtx();
        ctx1.bitmasks[BitmaskRegistry.wordOf(swordBit)] = BitmaskRegistry.maskOf(swordBit);
        brain1.triggerAt(slot).execute(ctx1);
        assertEquals(14.0, ctx1.totalDamageByTargetElem.get("e0|el0"), 1e-6);

        RecordingCtx ctx5 = new RecordingCtx();
        ctx5.bitmasks[BitmaskRegistry.wordOf(swordBit)] = BitmaskRegistry.maskOf(swordBit);
        brain5.triggerAt(slot).execute(ctx5);
        assertEquals(30.0, ctx5.totalDamageByTargetElem.get("e0|el0"), 1e-6);
    }

    // ==================== Test 3: Two-Stage Shadow Anchor + O(1) tableswitch + Typed Signal ====================

    @Test
    void shadowDecoyStateMachineWithAnchorAndSignalBusExecutesEndToEnd() {
        var lineBetween = new TargetExpr.Line(
                new TargetExpr.Origin.NamedAnchor("shadow"), TargetExpr.Origin.Self.INSTANCE,
                "16", "3", BoundValues.TeamFilter.ENEMY, true, "8");

        List<FoldRule> rules = List.of(
                new FoldRule("phase0_spawn", new FoldTrigger.ActiveInput("slot_cast", null, 0L), 0,
                        List.of(new PredicateNode.StateCompare(StateDecl.Scope.PLAYER, "phase", CompareOp.EQ, "0")),
                        GateSpec.NONE, null,
                        List.of(
                                new MutationNode.AnchorOp("shadow", MutationNode.AnchorOp.Action.SPAWN, TargetExpr.Self.INSTANCE, "6s", "6"),
                                new MutationNode.StateWrite(StateDecl.Scope.PLAYER, "phase", MutationNode.StateWrite.Op.SET, "1", null, null)
                        )),
                new FoldRule("phase1_detonate", new FoldTrigger.ActiveInput("slot_cast", null, 0L), 1,
                        List.of(
                                new PredicateNode.StateCompare(StateDecl.Scope.PLAYER, "phase", CompareOp.EQ, "1"),
                                new PredicateNode.AnchorExists("shadow")
                        ),
                        GateSpec.NONE, null,
                        List.of(
                                new MutationNode.DealDamage(lineBetween, "void", null, 0.0, "20"),
                                new MutationNode.AnchorOp("shadow", MutationNode.AnchorOp.Action.SWAP_SELF, null, null, null),
                                new MutationNode.AnchorOp("shadow", MutationNode.AnchorOp.Action.CLEAR, null, null, null),
                                new MutationNode.StateWrite(StateDecl.Scope.PLAYER, "phase", MutationNode.StateWrite.Op.SET, "0", null, null),
                                new MutationNode.EmitSignal("astral.detonate", Map.of("hits", "target.count"))
                        )),
                new FoldRule("on_detonate_heal", new FoldTrigger.Signal("astral.detonate"), 0,
                        List.of(), GateSpec.NONE, null,
                        List.of(new MutationNode.Heal(TargetExpr.Self.INSTANCE, "signal.arg0 * 2")))
        );

        FoldModule mod = new FoldModule(
                WeaveKey.of("arcanum", "astral_shadow"),
                new AttachmentSpec.Global(Set.of()),
                DisplayMeta.minimal("Astral Shadow"), Set.of(), 4, 0, Set.of(),
                List.of(FoldReferenceInterpreter.playerInt("phase", 0, 0, 1, false)),
                List.of(new AnchorDecl("shadow", 1, "6s", AnchorDecl.VisualKind.VIRTUAL_DECOY, Map.of())),
                rules, null);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("slot_cast"), List.of(), List.of(mod));
        CompiledPlayerBrain brain = FoldReferenceInterpreter.compileStandalone(List.of(mod), ProfileFacts.EMPTY, slots, new TestSupport(slots));

        RecordingCtx ctx = new RecordingCtx();
        ctx.brainForSignals = brain;
        ctx.sphereTargetCount = 3;
        int castSlot = slots.triggerSlot("slot_cast");
        int phaseSlot = slots.states(StateDecl.Scope.PLAYER).slotOf("phase");

        // Cast 1: phase 0 -> spawns shadow anchor & transitions phase -> 1!
        brain.triggerAt(castSlot).execute(ctx);
        assertEquals(1, ctx.playerInts[phaseSlot]);
        assertTrue(ctx.anchorsAlive[0]);
        assertEquals(0, ctx.signalsEmitted);

        // Cast 2: phase 1 && anchor exists -> line damage (3 enemies x 20 void), swap, clear, phase -> 0, emit signal -> heals 3*2 = 6!
        brain.triggerAt(castSlot).execute(ctx);
        assertEquals(0, ctx.playerInts[phaseSlot]);
        assertFalse(ctx.anchorsAlive[0]);
        assertEquals(1, ctx.signalsEmitted);
        assertEquals(20.0, ctx.totalDamageByTargetElem.get("e0|el5"), 1e-6);
        assertEquals(6.0, ctx.totalHealByTarget.get("e0"), 1e-6);
    }

    // ==================== Test 4: Pass 0 Loom Rune Patching + Overload + Conduit Signal Lowering ====================

    @Test
    void loomRunePatchAndOverloadFoldStaticallyIntoBytecode() {
        FoldRule strike = new FoldRule("strike", new FoldTrigger.ActiveInput("slot_cast", null, 0L), 0,
                List.of(), GateSpec.NONE, null,
                List.of(new MutationNode.DealDamage(TargetExpr.Victim.INSTANCE, "physical", null, 0.0, "10")));
        FoldModule skill = new FoldModule(
                WeaveKey.of("kinetic", "spark"),
                new AttachmentSpec.Global(Set.of()),
                DisplayMeta.minimal("Spark"), Set.of(HierarchicalTag.of("skill.active")),
                5, 0, Set.of(), List.of(), List.of(), List.of(strike), null);

        FoldModule fireRune = new FoldModule(
                WeaveKey.of("augment", "convert_fire"),
                new AttachmentSpec.Rune(LoomModels.RuneRarity.UNCOMMON, LoomModels.RuneTopology.ROW, 1, 0.15,
                        Set.of(HierarchicalTag.of("skill.active")), Set.of(), "element", null, null),
                DisplayMeta.minimal("Fire Rune"), Set.of(), 5, 0, Set.of(), List.of(), List.of(),
                List.of(new FoldRule("p", FoldTrigger.Always.INSTANCE, 0, List.of(), GateSpec.NONE, null,
                        List.of(
                                new MutationNode.PatchMutation(MutationNode.PatchMutation.Kind.DAMAGE_MULT, 1.25, null, Map.of()),
                                new MutationNode.PatchMutation(MutationNode.PatchMutation.Kind.CONVERT_DAMAGE_TYPE, 1.0, "fire", Map.of())
                        ))), null);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("slot_cast"), List.of(), List.of(skill, fireRune));
        var activeInput = new AetherFoldCompiler.ActiveModuleInput(
                skill, 0, 1, 1, true, // Form on OVERLOAD cell (+20%) + Fire Rune Lv.1 (+25% dmg, convert -> fire)
                List.of(new LoomPatchBinder.AppliedRune(fireRune, 1, false)));

        CompiledPlayerBrain brain = AetherFoldCompiler.compileBrain(
                1L, 1L, null, List.of(activeInput), List.of(), ProfileFacts.EMPTY, slots, new TestSupport(slots));

        assertTrue(brain.report().loomPatchesApplied() >= 3);
        RecordingCtx ctx = new RecordingCtx();
        brain.triggerAt(slots.triggerSlot("slot_cast")).execute(ctx);

        // 10 * 1.20 (OVERLOAD) * 1.25 (Fire Rune) = 15.0 FIRE damage (el1), ZERO physical (el0)!
        assertNull(ctx.totalDamageByTargetElem.get("e0|el0"));
        assertEquals(15.0, ctx.totalDamageByTargetElem.get("e0|el1"), 1e-6);
    }

    // ==================== Test 5: Pass 2 ALWAYS ViewBaker, Reactive Aura & Gate-Driven TICK Pulse ====================

    @Test
    void alwaysViewBakerReactiveAurasAndGatedTickPulsesCompileCleanly() {
        List<FoldRule> rules = List.of(
                new FoldRule("lv3_view", FoldTrigger.Always.INSTANCE, 0,
                        List.of(new PredicateNode.ProfileCompare("level", CompareOp.GTE, 3)),
                        GateSpec.NONE, "<gray>Lv.3 解锁新图标</gray>",
                        List.of(
                                new MutationNode.ViewMutation(MutationNode.ViewMutation.Field.ICON, "NETHERITE_AXE"),
                                new MutationNode.ViewMutation(MutationNode.ViewMutation.Field.GLOW, "true"),
                                new MutationNode.ViewMutation(MutationNode.ViewMutation.Field.APPEND_LORE, "<gold>觉醒形态</gold>")
                        )),
                new FoldRule("low_hp_aura", FoldTrigger.Always.INSTANCE, 1,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes"),
                                new PredicateNode.MetricCompare("hp_pct", CompareOp.LTE, "0.35")),
                        GateSpec.NONE, null,
                        List.of(
                                new MutationNode.AuraMutation(MutationNode.AuraMutation.Kind.ATTRIBUTE, "generic.movement_speed", ModifierOp.MUL, "0.20"),
                                new MutationNode.ViewMutation(MutationNode.ViewMutation.Field.NAME, "<red>血怒狂斧</red>")
                        )),
                new FoldRule("regen_tick", new FoldTrigger.Tick(20L), 0,
                        List.of(new PredicateNode.BitmaskFact("holding", "#axes")),
                        GateSpec.NONE, null,
                        List.of(new MutationNode.Heal(TargetExpr.Self.INSTANCE, "1.5")))
        );

        FoldModule mod = new FoldModule(
                WeaveKey.of("sanguine", "blood_axe"),
                new AttachmentSpec.Global(Set.of()),
                DisplayMeta.minimal("Blood Axe"), Set.of(), 5, 0, Set.of(), List.of(), List.of(), rules, null);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("tick"), List.of(), List.of(mod));
        ProfileFacts pLv3 = new ProfileFacts(1, 0, Map.of(mod.id(), 3), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        CompiledPlayerBrain brain = FoldReferenceInterpreter.compileStandalone(List.of(mod), pLv3, slots, new TestSupport(slots));

        var view = brain.moduleViews().get(mod.id());
        assertEquals("NETHERITE_AXE", view.staticIcon());
        assertTrue(view.staticGlow());
        assertTrue(view.staticLore().contains("<gold>觉醒形态</gold>"));
        assertEquals(1, view.dynamicPatches().size(), "Low-HP name change becomes lazy dynamic patch");

        assertEquals(1, brain.reactiveAuras().size(), "Low-HP speed aura compiles to event-driven reactive aura (0 tick!)");
        assertEquals(FoldViewModels.ReactiveAuraEntry.CHANNEL_BITMASK | FoldViewModels.ReactiveAuraEntry.CHANNEL_HP,
                brain.reactiveAuras().getFirst().dirtyChannelMask());

        assertEquals(1, brain.gatedPulses().size(), "TICK rule extracts holding:#axes activation gate");
        assertEquals(1, brain.gatedPulses().getFirst().activationGuards().size());
    }

    // ==================== Test 6: End-to-End YAML Parsing & WeaveCompiler ====================

    @Test
    void v3YamlParsesValidatesAndCompilesToExecutableHiddenClass(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("disciplines"));
        Files.createDirectories(dir.resolve("skills/kinetic"));
        Files.writeString(dir.resolve("disciplines/kinetic.yml"), """
                id: kinetic
                name: "<red>狂战</red>"
                icon: IRON_SWORD
                max-level: 50
                """);
        Files.writeString(dir.resolve("skills/kinetic/cleave.yml"), """
                skills:
                  fury_cleave:
                    name: "<red>狂怒顺劈</red>"
                    icon: DIAMOND_AXE
                    max-level: 5
                    tags: [skill.active, skill.kinetic]
                    rules:
                      - id: base_dmg
                        on: attack
                        when: ["holding:#axes", "level >= 2"]
                        do:
                          - var.set: { name: dmg, expr: "8 + level * 3" }
                          - damage: { target: victim, element: physical, amount: dmg }
                      - id: bonus_water
                        on: attack
                        when: ["holding:#axes", "in_water"]
                        do:
                          - damage: { target: victim, element: physical, amount: "4" }
                """);

        WeaveCompiler compiler = new WeaveCompiler(new DefaultStrandRegistry());
        var res = compiler.compile(dir);
        assertTrue(res.isSuccess(), () -> "Errors: " + res.diagnostics().entries());
        var snap = res.snapshot();
        FoldModule mod = snap.skill(WeaveKey.of("kinetic", "fury_cleave"));
        assertNotNull(mod);

        ProfileFacts profile = new ProfileFacts(5, 0, Map.of(mod.id(), 3), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        CompiledPlayerBrain brain = FoldReferenceInterpreter.compileStandalone(List.of(mod), profile, snap.slots(), new TestSupport(snap.slots()));

        RecordingCtx ctx = new RecordingCtx();
        int axeBit = snap.slots().bitmasks().bitIndexOf(new PredicateNode.BitmaskFact("holding", "#axes"));
        int waterBit = snap.slots().bitmasks().bitIndexOf(new PredicateNode.BitmaskFact("in_water", ""));
        ctx.bitmasks[BitmaskRegistry.wordOf(axeBit)] |= BitmaskRegistry.maskOf(axeBit) | BitmaskRegistry.maskOf(waterBit);
        brain.triggerAt(snap.slots().triggerSlot("attack")).execute(ctx);

        // Lv.3 -> (8 + 3*3) + 4 = 21.0 fused into 1 single damage call!
        assertEquals(1, ctx.damageDispatchCalls, () -> "mod.rules=" + mod.rules() + " report=" + brain.report());
        assertEquals(21.0, ctx.totalDamageByTargetElem.get("e0|el0"), 1e-6, () -> "mod.rules=" + mod.rules() + " report=" + brain.report());
    }

    // ==================== Test 7: 4,000-Case Randomized Horrible-Config Equivalence Property Test ====================

    @Test
    void randomizedHorribleConfigsAreMathematicallyEquivalentToNaiveReferenceInterpreter() {
        Random rng = new Random(20261217L);
        String[] elements = {"physical", "fire", "frost"};
        String[] t2Kinds = {"holding:#axes", "holding:#swords", "in_water", "sneaking", "in_world:world", "in_world:world_nether"};
        double[] hpThresholds = {0.20, 0.35, 0.50, 0.70, 0.85};

        int totalExecutions = 0;
        for (int suite = 0; suite < 200; suite++) {
            int ruleCount = 4 + rng.nextInt(10); // 4..13 messy overlapping rules
            List<FoldRule> rules = new ArrayList<>(ruleCount);
            var sphereA = new TargetExpr.Sphere(TargetExpr.Origin.Victim.INSTANCE, "5", BoundValues.TeamFilter.ENEMY, true, "6", BoundValues.TargetSort.NEAREST);
            var sphereB = new TargetExpr.Sphere(TargetExpr.Origin.Victim.INSTANCE, "3 + 2", BoundValues.TeamFilter.ENEMY, true, "6", BoundValues.TargetSort.NEAREST);

            for (int r = 0; r < ruleCount; r++) {
                List<PredicateNode> preds = new ArrayList<>();
                int predCount = rng.nextInt(4);
                for (int p = 0; p < predCount; p++) {
                    int kind = rng.nextInt(5);
                    if (kind == 0) {
                        preds.add(new PredicateNode.ProfileCompare("level", rng.nextBoolean() ? CompareOp.GTE : CompareOp.LTE, 1 + rng.nextInt(5)));
                    } else if (kind == 1) {
                        String raw = t2Kinds[rng.nextInt(t2Kinds.length)];
                        int colon = raw.indexOf(':');
                        PredicateNode bf = colon > 0
                                ? new PredicateNode.BitmaskFact(raw.substring(0, colon), raw.substring(colon + 1))
                                : new PredicateNode.BitmaskFact(raw, "");
                        preds.add(rng.nextInt(4) == 0 ? new PredicateNode.Not(bf) : bf);
                    } else if (kind == 2) {
                        double th = hpThresholds[rng.nextInt(hpThresholds.length)];
                        CompareOp op = rng.nextBoolean() ? CompareOp.LTE : CompareOp.GTE;
                        preds.add(new PredicateNode.MetricCompare("hp_pct", op, Double.toString(th)));
                    } else if (kind == 3) {
                        preds.add(new PredicateNode.StateCompare(StateDecl.Scope.PLAYER, "phase", CompareOp.EQ, Integer.toString(rng.nextInt(3))));
                    } else {
                        // OR condition (tests disjoint-OR single-execution equivalence!)
                        preds.add(new PredicateNode.Or(List.of(
                                new PredicateNode.BitmaskFact("in_water", ""),
                                new PredicateNode.BitmaskFact("sneaking", "")
                        )));
                    }
                }

                List<MutationNode> muts = new ArrayList<>();
                int actionKind = rng.nextInt(4);
                if (actionKind == 0) {
                    TargetExpr target = rng.nextBoolean() ? TargetExpr.Victim.INSTANCE : (rng.nextBoolean() ? sphereA : sphereB);
                    String el = elements[rng.nextInt(elements.length)];
                    String expr = (2 + rng.nextInt(10)) + " + level * " + (1 + rng.nextInt(3));
                    muts.add(new MutationNode.DealDamage(target, el, null, 0.0, expr));
                } else if (actionKind == 1) {
                    muts.add(new MutationNode.Heal(TargetExpr.Self.INSTANCE, Integer.toString(1 + rng.nextInt(5))));
                } else if (actionKind == 2) {
                    muts.add(new MutationNode.ApplyPotion(TargetExpr.Victim.INSTANCE, "slowness", Integer.toString(rng.nextInt(3)), "4s"));
                } else {
                    muts.add(new MutationNode.EventModifier("event_damage", ModifierOp.ADD, Integer.toString(1 + rng.nextInt(4))));
                }
                rules.add(new FoldRule("r" + r, new FoldTrigger.Event("attack"), r, preds, GateSpec.NONE, null, muts));
            }

            FoldModule mod = new FoldModule(
                    WeaveKey.of("prop", "suite_" + suite),
                    new AttachmentSpec.Global(Set.of()),
                    DisplayMeta.minimal("S" + suite), Set.of(), 5, 0, Set.of(),
                    List.of(FoldReferenceInterpreter.playerInt("phase", 0, 0, 2, false)),
                    List.of(), rules, null);

            SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("attack"), List.of(), List.of(mod));
            TestSupport support = new TestSupport(slots);
            int level = 1 + rng.nextInt(5);
            ProfileFacts profile = new ProfileFacts(10, 0, Map.of(mod.id(), level), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());

            CompiledPlayerBrain brain = FoldReferenceInterpreter.compileStandalone(List.of(mod), profile, slots, support);
            var bt = brain.triggerAt(slots.triggerSlot("attack"));

            Map<String, Double> t1 = Map.of("level", (double) level, "skill_level", (double) level, "max_level", 5.0,
                    "discipline_level", 1.0, "master_level", 10.0, "prestige", 0.0);
            List<RuleInstance> rawInstances = rules.stream()
                    .map(ru -> new RuleInstance(mod.id(), 0, level, 5, 1, 10, 0, 1.0, ru, t1)).toList();

            // Test 20 randomized runtime states per suite!
            for (int run = 0; run < 20; run++) {
                long bmWord = 0L;
                // Set legal T2 bits (respecting world mutex: at most 1 world bit set!)
                int worldChoice = rng.nextInt(3); // 0=none, 1=world, 2=nether
                for (int b = 0; b < slots.bitmasks().bitCount(); b++) {
                    var fact = slots.bitmasks().factAt(b);
                    boolean on = switch (fact.canonicalKey()) {
                        case "t2:in_world:world" -> worldChoice == 1;
                        case "t2:in_world:world_nether" -> worldChoice == 2;
                        default -> rng.nextBoolean();
                    };
                    if (on) bmWord |= BitmaskRegistry.maskOf(b);
                }
                double hpPct = Math.round(rng.nextDouble() * 100.0) / 100.0;
                int phase = rng.nextInt(3);

                RecordingCtx refCtx = new RecordingCtx();
                refCtx.bitmasks[0] = bmWord;
                refCtx.metrics[BuiltinMetrics.SLOT_HP_PCT] = hpPct;
                refCtx.playerInts[0] = phase;
                FoldReferenceInterpreter.executeRaw(rawInstances, profile, slots.bitmasks(), support, refCtx);

                RecordingCtx optCtx = new RecordingCtx();
                optCtx.bitmasks[0] = bmWord;
                optCtx.metrics[BuiltinMetrics.SLOT_HP_PCT] = hpPct;
                optCtx.playerInts[0] = phase;
                if (bt != null) bt.execute(optCtx);

                assertEquals(refCtx.totalDamageByTargetElem.keySet(), optCtx.totalDamageByTargetElem.keySet(),
                        "Damage target/element keys diverged on suite=" + suite + " run=" + run);
                for (var e : refCtx.totalDamageByTargetElem.entrySet()) {
                    assertEquals(e.getValue(), optCtx.totalDamageByTargetElem.get(e.getKey()), 1e-6,
                            "Damage amount diverged for " + e.getKey() + " on suite=" + suite + " run=" + run);
                }
                assertEquals(refCtx.totalHealByTarget, optCtx.totalHealByTarget, "Heals diverged on suite=" + suite);
                assertEquals(refCtx.maxPotionAmpByTarget, optCtx.maxPotionAmpByTarget, "Potions diverged on suite=" + suite);
                assertEquals(refCtx.eventMods, optCtx.eventMods, "Event modifiers diverged on suite=" + suite);
                totalExecutions++;
            }
        }
        assertEquals(4000, totalExecutions);
    }
}

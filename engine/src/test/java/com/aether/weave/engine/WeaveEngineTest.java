package com.aether.weave.engine;

import com.aether.common.cooldown.ChargeCooldownStore;
import com.aether.common.cooldown.CostTransaction;
import com.aether.math.MathEngine;
import com.aether.math.bound.BoundNumber;
import com.aether.math.bound.UnitParser;
import com.aether.packet.fx.FxBudget;
import com.aether.protection.combat.DamagePipeline;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.runtime.tag.TagIndex;
import com.aether.text.CuePriority;
import com.aether.trigger.filter.BatchCounterTracker;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.api.model.ProgressionMode;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.StrandRuntime;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.FormulaBinder;
import com.aether.weave.engine.compile.SchemaExporter;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.*;
import com.aether.weave.engine.trace.WeaveTrace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WeaveEngineTest {

    @Test
    void unitParserHandlesTimePercentRangesAndCalls() {
        assertEquals(10L, UnitParser.parseTicks("500ms", 0, false));
        assertEquals(80L, UnitParser.parseTicks("4s", 0, false));
        assertEquals(2400L, UnitParser.parseTicks("2m", 0, false));
        assertEquals(3000L, UnitParser.parseMillis("3s", 0));

        assertEquals("rand(6, 9) + level * 2.5", FormulaBinder.normalizeWeaveFormula("6~9 + level * 2.5", false));
        assertEquals("min(0.6, 0.15 + level * 0.08)", FormulaBinder.normalizeWeaveFormula("min(60%, 15% + level * 8%)", false));
        assertEquals("8 + __stat_elemental_power * 0.5", FormulaBinder.normalizeWeaveFormula("8 + stat(elemental-power) * 0.5", false));
        assertEquals("max(80.0, 200.0 - level * 20.0)", FormulaBinder.normalizeWeaveFormula("max(4s, 10s - level * 1s)", true));
    }

    @Test
    void compilesInheritanceTombstonesCyclesAndExportsSchema(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/arcane.yml", """
                id: arcane
                name: "<aqua>Arcane</aqua>"
                budget-mode: HYBRID
                capacity-formula: "3"
                """);
        write(dir, "stats.yml", """
                stats:
                  elemental_power: { name: Power, base: 0, min: 0 }
                """);
        write(dir, "resources.yml", """
                resources:
                  mana: { name: Mana, max: "100", regen: "5", regen-interval: 1s }
                """);
        write(dir, "skills/_templates/base.yml", """
                abstract: true
                tags: [skill.active, state.marked.frostbite]
                on-attack#mark:
                  do: [{ tag: "+state.marked.frostbite 5s" }]
                on-attack#extra:
                  do: [{ heal: "1" }]
                """);
        write(dir, "skills/arcane/root_a.yml", """
                name: "Root A"
                max-level: 3
                vars: { p: "4 * level" }
                on-passive:
                  do: [{ stat: { id: elemental_power, add: p } }]
                """);
        write(dir, "skills/arcane/root_b.yml", """
                name: "Root B"
                max-level: 1
                """);
        write(dir, "skills/arcane/combo.yml", """
                extends: _templates/base
                name: "Combo"
                parents: [root_a, root_b]
                conflicts: [alt]
                max-level: 5
                capacity-cost: 2
                on-attack#extra: null
                on-shift-right-click#burst:
                  min-level: 2
                  cd: { time: "max(4s, 10s - level * 1s)", charges: "level >= 5 ? 2 : 1" }
                  cost: { mana: 20, refund-on-miss: true }
                  do: [{ damage: { amount: "10 + level * 2", element: fire } }]
                """);
        write(dir, "skills/arcane/alt.yml", """
                name: "Alt"
                parents: [root_a]
                capacity-cost: 2
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        WeaveCompiler compiler = new WeaveCompiler(reg);
        var res = compiler.compile(dir);
        assertTrue(res.isSuccess(), () -> res.diagnostics().formatAll());

        WeaveRegistrySnapshot snap = res.snapshot();
        SkillDefinition combo = snap.skill(WeaveKey.of("arcane", "combo"));
        assertNotNull(combo);
        assertEquals(ProgressionMode.TIERED, combo.progression().mode());
        // on-attack#extra was deleted via null tombstone; #mark inherited + #burst declared
        assertEquals(2, combo.behaviors().size());

        // Graph projection handles multi-parent DAG & symmetric conflicts
        var trees = GraphCompiler.compileAll(snap);
        var tree = trees.get(WeaveKey.of("weave", "arcane"));
        assertNotNull(tree);
        var comboNode = tree.skillNodes().get(WeaveKey.of("arcane", "combo"));
        assertEquals(List.of(WeaveKey.of("arcane", "root_b")), comboNode.extraParents());
        assertTrue(comboNode.allConflicts().contains(WeaveKey.of("arcane", "alt")));
        assertTrue(tree.skillNodes().get(WeaveKey.of("arcane", "alt")).allConflicts().contains(WeaveKey.of("arcane", "combo")));

        // Schema export works dynamically
        List<Path> schemas = SchemaExporter.exportAll(dir.resolve(".schema"), reg, snap);
        assertEquals(4, schemas.size());
        String skillSchema = Files.readString(dir.resolve(".schema/skill.schema.json"), StandardCharsets.UTF_8);
        assertTrue(skillSchema.contains("on-shift-right-click"));

        // Learning / unlearning transactions & HYBRID capacity check
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        LearningTransactionEngine.grantDisciplineXp(snap, st, snap.discipline(WeaveKey.of("weave", "arcane")), 10_000, 1L);
        assertTrue(st.disciplines().get(WeaveKey.of("weave", "arcane")).spendablePoints() >= 5);

        // Cannot learn combo before parents
        var miss = LearningTransactionEngine.learnOrUpgrade(snap, st, combo.id(), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L);
        assertEquals(TransactionResult.Code.MISSING_PARENT, miss.result().code());

        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "root_a"), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "root_b"), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        // root_a(1) + root_b(1) = 2/3 cap -> learning combo(2) in HYBRID succeeds but auto-unequips!
        var learnCombo = LearningTransactionEngine.learnOrUpgrade(snap, st, combo.id(), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L);
        assertTrue(learnCombo.result().success());
        assertFalse(st.skills().get(combo.id()).equipped());

        // Conflict with alt is blocked
        var conf = LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "alt"), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L);
        assertEquals(TransactionResult.Code.CONFLICT_ACTIVE, conf.result().code());

        // Unequip root_b -> now combo equips cleanly (1 + 2 = 3/3)
        assertTrue(LearningTransactionEngine.setEquipped(snap, st, WeaveKey.of("arcane", "root_b"), false).result().success());
        assertTrue(LearningTransactionEngine.setEquipped(snap, st, combo.id(), true).result().success());

        // CompiledPlayerWeave dead-branch elimination: at Lv.1, #burst (min-level: 2) is omitted
        int burstSlot = snap.slots().triggers().slotOf("shift_right_click");
        CompiledPlayerWeave w1 = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L);
        assertEquals(0, w1.behaviorsForTriggerSlot(burstSlot).length);

        // Upgrade combo to Lv.2 -> #burst appears with constant-folded cooldown (10s - 2s = 8s = 160t)
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, combo.id(), LearningTransactionEngine.GateChecks.ALLOW_ALL, 2L).result().success());
        CompiledPlayerWeave w2 = CompiledPlayerWeave.compile(snap, st.toView(), "world", 2L);
        assertEquals(1, w2.behaviorsForTriggerSlot(burstSlot).length);
        assertEquals(160.0, w2.behaviorsForTriggerSlot(burstSlot)[0].cooldownTicks().constantValue(), 1e-9);

        // Blocking unlearn rejects root_a because combo depends on it; cascade removes both & refunds points!
        int ptsBefore = st.disciplines().get(WeaveKey.of("weave", "arcane")).spendablePoints();
        var blocked = LearningTransactionEngine.unlearn(snap, st, WeaveKey.of("arcane", "root_a"), false, LearningTransactionEngine.GateChecks.ALLOW_ALL, 3L);
        assertEquals(TransactionResult.Code.HAS_DEPENDENTS, blocked.result().code());
        var cascaded = LearningTransactionEngine.unlearn(snap, st, WeaveKey.of("arcane", "root_a"), true, LearningTransactionEngine.GateChecks.ALLOW_ALL, 3L);
        assertTrue(cascaded.result().success());
        assertEquals(ptsBefore + 3, st.disciplines().get(WeaveKey.of("weave", "arcane")).spendablePoints());

        // Reject parent cycle cleanly (returning null snapshot for atomic rollback)
        write(dir, "skills/arcane/cyc1.yml", "name: C1\nparents: [cyc2]\n");
        write(dir, "skills/arcane/cyc2.yml", "name: C2\nparents: [cyc1]\n");
        var bad = compiler.compile(dir);
        assertFalse(bad.isSuccess());
        assertNull(bad.snapshot());
    }

    @Test
    void tagBitmasksCountersStateStatsAndDeferredCostTransaction() {
        var tagIdx = TagIndex.build(List.of(HierarchicalTag.of("state.marked.frostbite")));
        EntityTagContainer tc = new EntityTagContainer(tagIdx);
        tc.add(HierarchicalTag.of("state.marked.frostbite"), 1, 5, 100L, 10L, "test");
        assertTrue(tc.hasTagSlot(tagIdx.slotOf("state")));
        assertTrue(tc.hasTagSlot(tagIdx.slotOf("state.marked")));
        assertTrue(tc.hasTagSlot(tagIdx.slotOf("state.marked.frostbite")));
        assertTrue(tc.purgeExpired(110L));
        assertFalse(tc.hasTagSlot(tagIdx.slotOf("state")));

        BatchCounterTracker bct = new BatchCounterTracker();
        assertFalse(bct.record("sprint", 6.5, 10.0, true).triggered());
        var step = bct.record("sprint", 7.0, 10.0, true);
        assertEquals(1, step.triggers());
        assertEquals(3.5, step.remainder(), 1e-9);

        StateMachineStore sms = new StateMachineStore();
        for (int i = 0; i < 4; i++) {
            assertFalse(sms.mutate("marks", null, true, null, 1, 5, 80, 5, true, false, 10).triggered());
        }
        var boom = sms.mutate("marks", null, true, null, 1, 5, 80, 5, true, false, 20);
        assertTrue(boom.triggered());
        assertEquals(0.0, boom.current(), 1e-9);

        // Deferred cost refund-on-miss restores BOTH mana and cooldown charge!
        Map<String, Double> pool = new LinkedHashMap<>(Map.of("mana", 50.0));
        var cds = new ChargeCooldownStore();
        var tx1 = CostTransaction.reserve(pool, Map.of("mana", 20.0), cds, "fireball", 2, 5000L, 1000L, true);
        assertTrue(tx1.ok());
        assertEquals(30.0, pool.get("mana"), 1e-9);
        assertEquals(1, cds.availableCharges("fireball", 2, 5000L, 1000L));
        assertEquals(CostTransaction.Status.REFUNDED, tx1.transaction().complete(0, false));
        assertEquals(50.0, pool.get("mana"), 1e-9);
        assertEquals(2, cds.availableCharges("fireball", 2, 5000L, 1000L));

        // Settled hit deducts charge and recharges over time
        var tx2 = CostTransaction.reserve(pool, Map.of("mana", 20.0), cds, "fireball", 1, 5000L, 1000L, true);
        tx2.transaction().complete(3, false);
        assertEquals(CostTransaction.Status.SETTLED, tx2.transaction().status());
        assertEquals(30.0, pool.get("mana"), 1e-9);
        assertFalse(CostTransaction.reserve(pool, Map.of("mana", 20.0), cds, "fireball", 1, 5000L, 3000L, true).ok());
        assertTrue(CostTransaction.reserve(pool, Map.of("mana", 20.0), cds, "fireball", 1, 5000L, 6000L, true).ok());

        // Metaspace guard: privilege multiplier picks lowest granted
        assertEquals(0.8, CostTransaction.privilegeMultiplier(Map.of("vip.1", 0.9, "vip.2", 0.8), p -> true), 1e-9);
    }

    @Test
    void compiledPlayerWeaveDoesNotGrowMathHiddenClassCachePerPlayer(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/blade.yml", "id: blade\nname: Blade\n");
        write(dir, "skills/blade/slash.yml", """
                name: Slash
                max-level: 5
                vars: { dmg: "10 + level * 4" }
                on-melee-attack:
                  cd: "max(2s, 8s - level * 1s)"
                  do: [{ damage: { amount: dmg, element: physical } }]
                """);
        var snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        MathEngine.clearCache();
        int afterFirstPlayer = -1;
        for (int i = 0; i < 50; i++) {
            ProfileState st = new ProfileState(UUID.randomUUID(), i + 1L);
            LearningTransactionEngine.grantDisciplineXp(snap, st, snap.discipline(WeaveKey.of("weave", "blade")), 5000, 1L);
            LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("blade", "slash"), LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L);
            CompiledPlayerWeave.compile(snap, st.toView(), "world", i + 1L);
            if (i == 0) afterFirstPlayer = MathEngine.cacheSize();
        }
        assertEquals(afterFirstPlayer, MathEngine.cacheSize());
        assertTrue(MathEngine.cacheSize() <= 3, "Expected constant shared formula cache across 50 players, got " + MathEngine.cacheSize());
    }

    @Test
    void augmentCompilerTransactionsAndSynergyTags(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/codex.yml", "id: codex\nname: Codex\n");
        write(dir, "disciplines/arcane.yml", "id: arcane\nname: Arcane\n");
        write(dir, "resources.yml", "resources:\n  mana: { name: Mana, max: '100', regen: '5', regen-interval: 1s }\n");
        write(dir, "skills/arcane/bolt.yml", """
                name: Bolt
                max-level: 5
                sockets: 1
                tags: [skill.active, delivery.projectile, element.magic]
                milestones:
                  cast_ten: { type: counter, counter: casts, target: 10, frame: GOAL }
                  first_hit: { type: event, frame: TASK }
                on-shift-right-click#fire:
                  cd: "10s"
                  cost: { mana: 20 }
                  delivery: { type: projectile, speed: 1.5 }
                  target: { type: entity_hit, radius: 3 }
                  do:
                    - damage: { amount: "10", element: magic }
                  vfx:
                    - particle: { type: CRIT, count: 5 }
                """);
        write(dir, "skills/codex/architect_res.yml", """
                name: Aether Architect
                tree: codex
                max-level: 1
                tags: [skill.resonance, synergy.bonus_socket, synergy.augment_discount]
                """);
        write(dir, "augments/pack.yml", """
                augments:
                  split_fire:
                    name: Split Fire
                    compatible-tags: [skill.active, delivery.projectile]
                    incompatible-tags: [skill.passive]
                    unique-group: element_conv
                    multipliers:
                      damage_multiplier: 1.25
                      cost_multiplier: 1.5
                      cooldown_multiplier: 0.8
                      radius_multiplier: 1.5
                      charge_bonus: 1
                    split-projectile: 2
                    pierce: 1
                    homing: true
                    chain-entities: 2
                    echo-delay: 10t
                    echo-power: 0.5
                    convert-damage-type: fire
                    convert-ratio: 0.5
                    append-effects:
                      - heal: "2"
                    override-cues:
                      - particle: { type: FLAME, count: 8 }
                  alt_ice:
                    name: Alt Ice
                    compatible-tags: [skill.active]
                    unique-group: element_conv
                    convert-damage-type: frost
                  bad_tag:
                    name: Bad Tag
                    compatible-tags: [skill.melee]
                  ban_proj:
                    name: Ban Proj
                    incompatible-tags: [delivery.projectile]
                  echo_skin:
                    name: Echo Skin
                    compatible-tags: [skill.active]
                    append-cues:
                      - particle: { type: SOUL_FIRE_FLAME, count: 4 }
                """);

        var res = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir);
        assertTrue(res.isSuccess(), () -> res.diagnostics().formatAll());
        var snap = res.snapshot();

        WeaveKey boltId = WeaveKey.of("arcane", "bolt");
        WeaveKey resId = WeaveKey.of("codex", "architect_res");
        WeaveKey splitId = WeaveKey.of("augment", "split_fire");
        WeaveKey iceId = WeaveKey.of("augment", "alt_ice");
        WeaveKey badId = WeaveKey.of("augment", "bad_tag");
        WeaveKey banId = WeaveKey.of("augment", "ban_proj");
        WeaveKey skinId = WeaveKey.of("augment", "echo_skin");

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(10);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, boltId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        // Base socket count is 1; locked augment fails when catalog unlock required
        assertEquals(1, LearningTransactionEngine.maxSocketsFor(snap, st, snap.skill(boltId), 1));
        assertEquals("augment.locked", LearningTransactionEngine.socketAugment(snap, st, boltId, splitId, true).result().messageKey());

        // Tag & forbidden-tag checks
        assertEquals("augment.incompatible-tag", LearningTransactionEngine.socketAugment(snap, st, boltId, badId, false).result().messageKey());
        assertEquals("augment.forbidden-tag", LearningTransactionEngine.socketAugment(snap, st, boltId, banId, false).result().messageKey());

        // Unlock & socket split_fire
        st.runes().put(splitId, new com.aether.weave.api.model.LoomModels.RuneProgress(splitId, 1, 0, 1L));
        assertTrue(LearningTransactionEngine.socketAugment(snap, st, boltId, splitId, true).result().success());
        assertEquals("augment.no-free-socket", LearningTransactionEngine.socketAugment(snap, st, boltId, skinId, false).result().messageKey());

        // Equip resonance with synergy.bonus_socket + synergy.augment_discount -> max sockets becomes 2
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, resId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 2L).result().success());
        assertEquals(2, LearningTransactionEngine.maxSocketsFor(snap, st, snap.skill(boltId), 1));

        // Duplicate & unique-group exclusivity checks
        assertEquals("augment.duplicate", LearningTransactionEngine.socketAugment(snap, st, boltId, splitId, false).result().messageKey());
        assertEquals("augment.unique-group", LearningTransactionEngine.socketAugment(snap, st, boltId, iceId, false).result().messageKey());

        // Socket second compatible augment
        assertTrue(LearningTransactionEngine.socketAugment(snap, st, boltId, skinId, false).result().success());

        // Summary honors augment_discount: cost_multiplier 1.5 -> 1 + 0.5 * 0.8 = 1.4
        var sum = AugmentCompiler.summarize(List.of(snap.augment(splitId), snap.augment(skinId)), true);
        assertEquals(1.25, sum.damageMultiplier(), 1e-6);
        assertEquals(1.4, sum.costMultiplier(), 1e-6);
        assertEquals(0.8, sum.cooldownMultiplier(), 1e-6);
        assertEquals("fire", sum.convertedElement());
        assertEquals(0.5, sum.convertRatio(), 1e-6);
        assertEquals(2, sum.splitProjectiles());
        assertEquals(1, sum.pierceBonus());
        assertTrue(sum.homing());
        assertEquals(2, sum.chainBounces());
        assertEquals(10L, sum.echoDelayTicks());
        assertEquals(0.5, sum.echoPower(), 1e-6);

        // Compile-time rewrite applied inside CompiledPlayerWeave: cooldown folded 10s(200t)*0.8=160t, charges=2, echo + append effect + overridden+appended cues
        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L);
        var bound = weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("shift_right_click"))[0];
        assertEquals(160.0, bound.cooldownTicks().constantValue(), 1e-6);
        assertEquals(2, bound.charges());
        assertEquals(3, bound.spec().effects().size()); // rewritten damage + appended heal + echo delay
        assertEquals("delay", bound.spec().effects().get(2).type());
        assertEquals(2, bound.spec().cues().size()); // overridden FLAME + appended SOUL_FIRE_FLAME

        // Unsocket works cleanly
        assertTrue(LearningTransactionEngine.unsocketAugment(st, boltId, skinId).result().success());
        assertEquals("augment.not-socketed", LearningTransactionEngine.unsocketAugment(st, boltId, skinId).result().messageKey());

        // Counter & Event milestones
        assertTrue(LearningTransactionEngine.incrementCounter(snap.skill(boltId), st, "casts", 6.0, 10L).isEmpty());
        var unlocked = LearningTransactionEngine.incrementCounter(snap.skill(boltId), st, "casts", 4.0, 20L);
        assertEquals(1, unlocked.size());
        assertEquals("cast_ten", unlocked.getFirst().id());
        assertNotNull(LearningTransactionEngine.grantMilestone(snap.skill(boltId), st, "first_hit", 30L));
        assertNull(LearningTransactionEngine.grantMilestone(snap.skill(boltId), st, "first_hit", 40L));
    }

    @Test
    void damagePipelineNineStagesScopedValueAndBypassArmor() {
        UUID actor = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        Map<String, DamageTypeDefinition> types = Map.of(
                "physical", new DamageTypeDefinition("physical", "Physical", "<white>", false, null),
                "void", new DamageTypeDefinition("void", "Void", "<dark_purple>", true, null),
                "true", new DamageTypeDefinition("true", "True", "<gold>", true, null)
        );
        DamagePipeline.EvEStatSource eve = (_, _, key, mode) -> switch (key) {
            case "damage_flat" -> mode == DamagePipeline.EvalMode.CONSUME ? 5.0 : 0.0;
            case "crit_chance" -> 0.5;
            case "damage_multiplier" -> 0.2;
            default -> 0.0;
        };

        // base=10, addBase=5, eveFlat=5 -> 20; crit (roll 0.2 < 0.5) * 1.5 -> 30; +addCombined 10 -> 40; *1.0*(1+0.2) -> 48
        // Split 50% physical (mitigated by 50% armor -> 12) + 50% void (bypasses armor -> 24) = 36 total
        // Shield absorbs 6 -> final 30
        var req = new DamagePipeline.DamageRequest(
                actor, target, 10.0, 5.0, "physical", "void", 0.5,
                0.0, 1.5, 0.2, 10.0, 1.0,
                0.5, 0.0, 6.0, 0.1, 0.25, "skill.arcane.nova", DamagePipeline.EvalMode.CONSUME
        );
        var res = DamagePipeline.evaluate(req, el -> types.containsKey(el) && types.get(el).bypassArmor(), eve);
        assertTrue(res.critical());
        assertEquals("physical", res.primaryElement());
        assertEquals("void", res.secondaryElement());
        assertEquals(12.0, res.primaryDamage(), 1e-6);
        assertEquals(24.0, res.secondaryDamage(), 1e-6);
        assertEquals(6.0, res.absorbedByShield(), 1e-6);
        assertEquals(30.0, res.finalDamage(), 1e-6);
        assertEquals(3.0, res.lifestealHeal(), 1e-6);
        assertEquals(9.0, res.reflectedDamage(), 1e-6); // post-mitigation 36 * 0.25 (pre-shield thorns)

        // TRUE element bypasses BOTH armor and element resistance
        var trueReq = new DamagePipeline.DamageRequest(
                actor, target, 20.0, 0.0, "true", null, 0.0,
                0.0, 1.5, 1.0, 0.0, 1.0, 0.8, 0.9, 0.0, 0.0, 0.0, null, DamagePipeline.EvalMode.PREVIEW
        );
        var trueRes = DamagePipeline.evaluate(trueReq, el -> types.containsKey(el) && types.get(el).bypassArmor(), DamagePipeline.EvEStatSource.NONE);
        assertEquals(20.0, trueRes.finalDamage(), 1e-6);

        // Java 25 ScopedValue re-entrancy, prefix source-tag, and chainDepth
        assertFalse(DamagePipeline.isInsideSkillDamage());
        assertEquals(0, DamagePipeline.currentChainDepth());
        DamagePipeline.runWithOrigin(actor, "arcane:nova", "skill.arcane.nova", () -> {
            assertTrue(DamagePipeline.isInsideSkillDamage());
            assertEquals(1, DamagePipeline.currentChainDepth());
            assertTrue(DamagePipeline.currentHasSourceTag("skill"));
            assertTrue(DamagePipeline.currentHasSourceTag("skill.arcane"));
            assertTrue(DamagePipeline.currentHasSourceTag("skill.arcane.nova"));
            assertFalse(DamagePipeline.currentHasSourceTag("skill.blade"));
            DamagePipeline.runWithOrigin(actor, "arcane:echo", "skill.arcane.echo", () ->
                    assertEquals(2, DamagePipeline.currentChainDepth()));
            assertEquals(1, DamagePipeline.currentChainDepth());
        });
        assertFalse(DamagePipeline.isInsideSkillDamage());
    }

    @Test
    void fxBudgetAntiExploitAndTraceRecorderBehaveCorrectly() {
        FxBudget fx = new FxBudget();
        fx.updateFromTps(20.0);
        assertEquals(FxBudget.LoadTier.FULL, fx.tier());
        assertEquals(20, fx.allocatePoints(CuePriority.LOW, 20, 1L));

        fx.updateFromTps(14.0);
        assertEquals(FxBudget.LoadTier.LOW, fx.tier());
        assertEquals(0, fx.allocatePoints(CuePriority.NORMAL, 20, 2L));
        assertTrue(fx.allocatePoints(CuePriority.ESSENTIAL, 10, 2L) >= 1);

        fx.updateFromTps(10.0);
        assertEquals(FxBudget.LoadTier.CRITICAL, fx.tier());

        // PressureDecayTracker: minute cap, pressure threshold, per-target cooldown
        var tracker = new PressureDecayTracker();
        tracker.configure(0.0, 1.0, 0, 1.0); // isolate minute cap & pressure
        UUID pid = UUID.randomUUID();
        UUID mob = UUID.randomUUID();
        assertTrue(tracker.tryTargetCooldown(pid, "blade:slash#hit", mob, 1000L, 1000L));
        assertFalse(tracker.tryTargetCooldown(pid, "blade:slash#hit", mob, 1000L, 1500L));
        assertTrue(tracker.tryTargetCooldown(pid, "blade:slash#hit", mob, 1000L, 2100L));

        var rule = new PressureDecayTracker.PressureRule(50.0, 60_000L, 0.5);
        double xp1 = tracker.filterXp(pid, "mining", 60.0, 100.0, rule, 10_000L);
        assertEquals(60.0, xp1, 1e-6);
        double xp2 = tracker.filterXp(pid, "mining", 40.0, 100.0, rule, 10_500L);
        assertEquals(20.0, xp2, 1e-6); // over pressure threshold 50 -> 0.5x
        double xp3 = tracker.filterXp(pid, "mining", 100.0, 100.0, rule, 11_000L);
        assertEquals(20.0, xp3, 1e-6); // clamped by remaining 20 of 100/min cap

        // ExecutionTraceRecorder zero-alloc inactive & live filtered fan-out
        var tracer = WeaveTrace.newRecorder(16);
        assertFalse(tracer.isAnyActive());
        assertFalse(tracer.isTracing(pid));
        List<WeaveTrace.Entry> seen = new java.util.ArrayList<>();
        UUID obs = UUID.randomUUID();
        WeaveKey targetSkill = WeaveKey.of("blade", "whirlwind");
        tracer.subscribe(obs, pid, targetSkill, seen::add);
        assertTrue(tracer.isTracing(pid));
        tracer.record(new WeaveTrace.Entry(1L, pid, WeaveKey.of("blade", "other"), "a", "attack", null, 0,
                WeaveTrace.Outcome.OK, WeaveTrace.CostStatus.SETTLED, 1, 12, ""));
        tracer.record(new WeaveTrace.Entry(2L, pid, targetSkill, "spin", "shift_right_click", "skill.blade", 1,
                WeaveTrace.Outcome.OK, WeaveTrace.CostStatus.SETTLED, 3, 25, "ok"));
        assertEquals(1, seen.size());
        assertTrue(seen.getFirst().formatCompact().contains("blade:whirlwind"));
        assertTrue(tracer.unsubscribe(obs));
        assertFalse(tracer.isAnyActive());
    }

    @Test
    void compiledPlayerWeaveIndexesChargeAndLifecycleTriggers(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/kinetics.yml", "id: kinetics\nname: Kinetics\n");
        write(dir, "skills/kinetics/lance.yml", """
                name: Charge Lance
                max-level: 3
                on-charge:
                  input: drop-key
                  max-duration: 2s
                  interval: 4t
                  on-release:
                    do: [{ heal: "2" }]
                on-learn:
                  do: [{ heal: "4" }]
                """);
        var res = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir);
        assertTrue(res.isSuccess(), () -> res.diagnostics().formatAll());
        var snap = res.snapshot();
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(5);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("kinetics", "lance"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L);
        assertEquals(1, weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("charge:drop_key")).length);
        assertEquals(1, weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("drop_key")).length);
        assertEquals(1, weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("lifecycle:learn")).length);
    }

    @Test
    void openRegistryAotBindingDynamicVarsAndXpIndexing(@TempDir Path dir) throws Exception {
        write(dir, "config.yml", """
                runtime:
                  combat-timeout-ms: 8000
                  stats:
                    dodge-chance: evasion
                    max-dodge-chance: 0.6
                  status-aliases:
                    bleed: wither
                  block-cycles:
                    copper_oxidation: [COPPER_BLOCK, EXPOSED_COPPER]
                  block-groups:
                    ores: ["suffix:_ORE", ANCIENT_DEBRIS]
                """);
        write(dir, "disciplines/arcane.yml", "id: arcane\nname: Arcane\n");
        write(dir, "stats.yml", """
                stats:
                  elemental_power: { name: Power, base: 0, min: 0 }
                  evasion: { name: Evasion, base: 0, min: 0 }
                """);
        write(dir, "resources.yml", """
                resources:
                  mana: { name: Mana, max: "100 + master_level * 10", regen: "4 + master_level", regen-interval: 1s }
                """);
        write(dir, "sources/arcane.yml", """
                discipline: arcane
                sources:
                  cast_xp: { on: skill_cast, xp: "8" }
                  move_xp: { on: move, xp: "2" }
                """);
        write(dir, "skills/arcane/flare.yml", """
                name: Flare
                max-level: 5
                vars:
                  dmg: "8 + level * 3.5 + stat(elemental_power) * 0.5"
                on-shift-right-click#cast:
                  when: ["custom_flag"]
                  do:
                    - custom_hit: { amount: dmg }
                on-toggle#aura:
                  gesture: double-sneak
                  interval: 1s
                  on-start: [{ custom_hit: { amount: "1" } }]
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        double[] recorded = {0.0};
        AutoCloseable condHandle = reg.registerCondition(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.CONDITION, "custom_flag", "test", true),
                (_, _) -> (_, _) -> true
        );
        AutoCloseable effHandle = reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "custom_hit", "test", true),
                (node, cctx) -> {
                    BoundNumber<StrandRuntime.VarScope> amt = cctx.number(node.params().get("amount"), 0.0);
                    return (ctx, _) -> {
                        recorded[0] = amt.eval(ctx.vars());
                        return 1;
                    };
                }
        );

        var res = new WeaveCompiler(reg).compile(dir);
        assertTrue(res.isSuccess(), () -> res.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = res.snapshot();
        assertEquals(8000L, snap.runtimeRules().combatTimeoutMs());
        assertEquals("evasion", snap.runtimeRules().dodgeStat());
        assertEquals(0.6, snap.runtimeRules().maxDodgeChance(), 1e-9);
        assertEquals(snap.slots().stats().slotOf("evasion"), snap.dodgeStatSlot());
        assertEquals(List.of("COPPER_BLOCK", "EXPOSED_COPPER"), snap.runtimeRules().blockCycles().get("copper_oxidation"));

        int manaSlot = snap.slots().resources().slotOf("mana");
        assertEquals(130.0, snap.evalResourceMax(manaSlot, 3, new double[2]), 1e-9);
        assertEquals(7.0, snap.evalResourceRegen(manaSlot, 3, new double[2]), 1e-9);

        assertEquals(1, snap.xpSourcesForTriggerSlot(snap.slots().triggers().slotOf("skill_cast")).length);
        assertEquals(1, snap.xpSourcesForTriggerSlot(snap.slots().triggers().slotOf("move")).length);
        assertEquals(0, snap.xpSourcesForTriggerSlot(snap.slots().triggers().slotOf("fish")).length);

        int elemSlot = snap.slots().stats().slotOf("elemental_power");
        MathEngine.clearCache();
        CompiledPlayerWeave last = null;
        for (int i = 0; i < 40; i++) {
            ProfileState st = new ProfileState(UUID.randomUUID(), i + 1L);
            st.setGlobalPoints(10);
            WeaveKey flare = WeaveKey.of("arcane", "flare");
            LearningTransactionEngine.learnOrUpgrade(snap, st, flare, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L);
            LearningTransactionEngine.learnOrUpgrade(snap, st, flare, LearningTransactionEngine.GateChecks.ALLOW_ALL, 2L);
            last = CompiledPlayerWeave.compile(snap, st.toView(), "world", i + 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        }
        assertNotNull(last);
        // All 40 players share the exact same dynamic MathEngine shape (zero per-player hidden class growth)
        assertTrue(MathEngine.cacheSize() <= 2, "Expected bounded shared shape cache, got " + MathEngine.cacheSize());

        var castBound = last.primaryActiveBehavior(WeaveKey.of("arcane", "flare"));
        assertNotNull(castBound);
        assertNotNull(castBound.plan());
        assertNotNull(last.toggleByKey("arcane:flare#toggle#aura"));

        // Evaluate compiled custom_hit with stat(elemental_power) = 20 at Lv.2 -> 8 + 7 + 10 = 25
        StrandRuntime.VarScope scope = new StrandRuntime.VarScope() {
            @Override
            public double statAt(int slot) {
                return slot == elemSlot ? 20.0 : 0.0;
            }
        };
        StrandRuntime.InvocationContext stubCtx = (StrandRuntime.InvocationContext) java.lang.reflect.Proxy.newProxyInstance(
                StrandRuntime.InvocationContext.class.getClassLoader(),
                new Class<?>[]{StrandRuntime.InvocationContext.class},
                (_, method, _) -> "vars".equals(method.getName()) ? scope : null
        );
        assertEquals(1, castBound.plan().effects()[0].execute(stubCtx, new StrandRuntime.TargetSet()));
        assertEquals(25.0, recorded[0], 1e-9);

        // AutoCloseable handle unregisters cleanly for hot-reload LIFO isolation
        condHandle.close();
        effHandle.close();
        assertNull(reg.conditionCompiler("custom_flag"));
        assertNull(reg.effectCompiler("custom_hit"));
    }

    @Test
    void auditRegressionsLoadoutCapBudgetAndSecondaryResistance(@TempDir Path dir) throws IOException {
        write(dir, "config.yml", """
                locale: en_US
                runtime:
                  limits:
                    max-master-level: 25
                    augment-penalty-discount: 0.70
                """);
        write(dir, "stats.yml", """
                damage-types:
                  physical:
                    display-name: Physical
                    bypass-armor: false
                    resistance-stat: phys_res
                  fire:
                    display-name: Fire
                    bypass-armor: false
                    resistance-stat: fire_res
                  true_dmg:
                    display-name: True
                    bypass-armor: true
                """);
        write(dir, "disciplines/war.yml", """
                name: War
                icon: IRON_SWORD
                max-level: 50
                xp-formula: "10"
                points-per-level: "1"
                """);
        write(dir, "skills/war/alpha.yml", """
                name: Alpha
                icon: STONE
                max-level: 1
                on-right-click:
                  do: []
                """);
        write(dir, "skills/war/beta.yml", """
                name: Beta
                icon: STONE
                max-level: 1
                on-right-click:
                  do: []
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        var compiled = new WeaveCompiler(reg).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();
        assertEquals(25, snap.runtimeRules().maxMasterLevel());
        assertEquals(0.70, snap.runtimeRules().augmentPenaltyDiscount(), 1e-9);

        WeaveKey alpha = WeaveKey.of("war", "alpha");
        WeaveKey beta = WeaveKey.of("war", "beta");
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(10);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, alpha, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        LearningTransactionEngine.saveLoadout(st, "default", "Default");
        LearningTransactionEngine.saveLoadout(st, "alt", "Alt");
        LearningTransactionEngine.switchLoadout(snap, st, "alt");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, beta, LearningTransactionEngine.GateChecks.ALLOW_ALL, 2L).result().success());
        LearningTransactionEngine.setEquipped(snap, st, alpha, false);
        LearningTransactionEngine.setEquipped(snap, st, beta, true);

        // Switching back to "default" must retain alpha and unequip beta
        var switched = LearningTransactionEngine.switchLoadout(snap, st, "default");
        assertTrue(switched.result().success());
        assertTrue(st.skills().get(alpha).equipped());
        assertFalse(st.skills().get(beta).equipped());

        // Huge XP grant must cap master level cleanly at runtime.limits.max-master-level
        var disc = snap.discipline(WeaveKey.of("weave", "war"));
        if (disc == null) disc = snap.disciplines().values().iterator().next();
        var xpOut = LearningTransactionEngine.grantDisciplineXp(snap, st, disc, 1e12, 3L);
        assertEquals(25, st.masterLevel());
        assertTrue(xpOut.anyLevelUp());

        // Stale backward tick stamps must never reset FxBudget
        FxBudget budget = new FxBudget();
        assertEquals(240, budget.allocatePoints(CuePriority.LOW, 240, 100L));
        assertEquals(0, budget.allocatePoints(CuePriority.LOW, 8, 50L));
        assertEquals(8, budget.allocatePoints(CuePriority.LOW, 8, 101L));

        // Secondary element resistance and armor-bypass flags propagate accurately
        var req = new DamagePipeline.DamageRequest(
                UUID.randomUUID(), UUID.randomUUID(), 100.0, 0.0,
                "physical", "fire", 0.5,
                0.0, 1.5, 1.0,
                0.0, 1.0, 0.0, 0.2, 0.5, 0.0,
                0.0, 0.0, "test", DamagePipeline.EvalMode.CONSUME
        );
        var dmgRes = DamagePipeline.evaluate(req, el -> snap.damageTypes().containsKey(el) && snap.damageTypes().get(el).bypassArmor(), DamagePipeline.EvEStatSource.NONE);
        assertEquals(65.0, dmgRes.finalDamage(), 1e-6);
        assertFalse(dmgRes.primaryBypassArmor());
        assertFalse(dmgRes.secondaryBypassArmor());

        var trueReq = new DamagePipeline.DamageRequest(
                UUID.randomUUID(), UUID.randomUUID(), 100.0, 0.0,
                "physical", "true_dmg", 0.5,
                0.0, 1.5, 1.0,
                0.0, 1.0, 0.0, 0.0, 0.9, 0.0,
                0.0, 0.0, "test", DamagePipeline.EvalMode.CONSUME
        );
        var trueRes = DamagePipeline.evaluate(trueReq, el -> snap.damageTypes().containsKey(el) && snap.damageTypes().get(el).bypassArmor(), DamagePipeline.EvEStatSource.NONE);
        assertFalse(trueRes.primaryBypassArmor());
        assertTrue(trueRes.secondaryBypassArmor());
    }

    @Test
    void formulaBinderSpecializesAffineAndPreservesPapiAndNormalizer(@TempDir Path dir) throws IOException {
        write(dir, "stats.yml", """
                stats:
                  power: { name: Power, base: 0, min: 0 }
                  crit: { name: Crit, base: 0, min: 0 }
                """);
        write(dir, "disciplines/arcane.yml", "id: arcane\nname: Arcane\n");
        write(dir, "skills/arcane/papi_bolt.yml", """
                name: Papi Bolt
                max-level: 3
                vars:
                  bonus: "%mock_power:-5%"
                on-shift-right-click#fire:
                  when:
                    - '%mock_name% == "hero"'
                  do:
                    - probe: { amount: "10 + bonus * 2", mat: "%mock_mat%", static_mat: "DIAMOND" }
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        @SuppressWarnings("unchecked")
        BoundNumber<StrandRuntime.VarScope>[] capturedAmount = (BoundNumber<StrandRuntime.VarScope>[]) new BoundNumber[1];
        @SuppressWarnings("unchecked")
        com.aether.weave.api.spi.BoundValues.BoundValue<org.bukkit.Material>[] capturedMat = new com.aether.weave.api.spi.BoundValues.BoundValue[1];
        @SuppressWarnings("unchecked")
        com.aether.weave.api.spi.BoundValues.BoundValue<org.bukkit.Material>[] capturedStaticMat = new com.aether.weave.api.spi.BoundValues.BoundValue[1];
        reg.registerEffect(PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "probe", "test", false), (node, ctx) -> {
            capturedAmount[0] = ctx.number(node.params().get("amount"), 0.0);
            capturedMat[0] = ctx.value(node.params().get("mat"), org.bukkit.Material.STONE, org.bukkit.Material::matchMaterial);
            capturedStaticMat[0] = ctx.value(node.params().get("static_mat"), org.bukkit.Material.STONE, org.bukkit.Material::matchMaterial);
            return (_, _) -> 1;
        });

        var compiled = new WeaveCompiler(reg).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();
        int powerSlot = snap.slots().stats().slotOf("power");
        int critSlot = snap.slots().stats().slotOf("crit");

        // Affine1, ClampAffine1, Affine2 and scaledBy folding generate zero MathEngine bytecode cache entries
        MathEngine.clearCache();
        var emptyPrefs = IndexTable.EMPTY;
        BoundNumber<StrandRuntime.VarScope> affine1 = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "10 + stat(power) * 2", 0.0, false, Map.of(), Map.of(), snap.slots(), emptyPrefs);
        BoundNumber<StrandRuntime.VarScope> clamped = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "clamp(10 + stat(power) * 2, 0, 50)", 0.0, false, Map.of(), Map.of(), snap.slots(), emptyPrefs);
        BoundNumber<StrandRuntime.VarScope> affine2 = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "stat(power) * 2 + stat(crit) * 3 + 5", 0.0, false, Map.of(), Map.of(), snap.slots(), emptyPrefs);
        BoundNumber<StrandRuntime.VarScope> scaled = affine1.scaledBy(1.5).scaledBy(2.0);
        BoundNumber<StrandRuntime.VarScope> modulo = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "10 % 3", 0.0, false, Map.of(), Map.of(), snap.slots(), emptyPrefs);
        assertEquals(0, MathEngine.cacheSize(), "Affine/clamped/constant expressions must not emit hidden classes");
        assertInstanceOf(BoundNumber.Affine1.class, affine1);
        assertInstanceOf(BoundNumber.ClampAffine1.class, clamped);
        assertInstanceOf(BoundNumber.Affine2.class, affine2);
        assertInstanceOf(BoundNumber.Affine1.class, scaled);
        assertTrue(modulo.isConstant());
        assertEquals(1.0, modulo.constantValue(), 1e-9);

        StrandRuntime.VarScope statScope = new StrandRuntime.VarScope() {
            @Override public double statAt(int slot) { return slot == powerSlot ? 12.0 : (slot == critSlot ? 4.0 : 0.0); }
        };
        assertEquals(34.0, affine1.eval(statScope), 1e-9);
        assertEquals(34.0, clamped.eval(statScope), 1e-9);
        assertEquals(41.0, affine2.eval(statScope), 1e-9);
        assertEquals(102.0, scaled.eval(statScope), 1e-9);
        assertEquals(50.0, clamped.eval(new StrandRuntime.VarScope() {
            @Override public double statAt(int slot) { return 100.0; }
        }), 1e-9);

        // WeaveNormalizer preserves %mock_power:-5% default syntax inside skill vars & string condition in when:
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(5);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "papi_bolt"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        var bound = weave.primaryActiveBehavior(WeaveKey.of("arcane", "papi_bolt"));
        assertNotNull(bound);
        assertNotNull(bound.plan());
        var papiSlots = bound.plan().papiSlots();
        assertEquals(1, papiSlots.length, "Expected numeric actor power PAPI slot");
        assertInstanceOf(BoundNumber.Affine1.class, capturedAmount[0]);
        assertTrue(capturedStaticMat[0].isConstant());
        assertEquals(org.bukkit.Material.DIAMOND, capturedStaticMat[0].constantValue());
        assertFalse(capturedMat[0].isConstant());

        Map<String, String> values = new LinkedHashMap<>();
        com.aether.text.placeholder.ExternalPlaceholderBackend backend = (_, id, params) -> values.get(id + "_" + params);
        StrandRuntime.VarScope papiScope = new StrandRuntime.VarScope() {
            @Override public double papiDouble(int slot) { return papiSlots[slot].evaluateDouble(null, null); }
            @Override public String papiString(int slot) { return papiSlots[slot].evaluateString(null, null); }
        };
        StrandRuntime.InvocationContext ctx = (StrandRuntime.InvocationContext) java.lang.reflect.Proxy.newProxyInstance(
                StrandRuntime.InvocationContext.class.getClassLoader(),
                new Class<?>[]{StrandRuntime.InvocationContext.class},
                (_, method, _) -> "vars".equals(method.getName()) ? papiScope : null
        );
        com.aether.text.AetherText.withPlaceholderBackend(backend, () -> {
            // Missing value falls back to :-5 -> 10 + 5 * 2 = 20
            assertEquals(20.0, capturedAmount[0].eval(papiScope), 1e-9);
            assertFalse(bound.plan().when()[0].test(ctx, null));
            assertEquals(org.bukkit.Material.STONE, capturedMat[0].resolve(ctx));

            values.put("mock_power", "15");
            values.put("mock_name", "hero");
            values.put("mock_mat", "EMERALD");
            assertEquals(40.0, capturedAmount[0].eval(papiScope), 1e-9);
            assertTrue(bound.plan().when()[0].test(ctx, null));
            assertEquals(org.bukkit.Material.EMERALD, capturedMat[0].resolve(ctx));
            return null;
        });
    }

    @Test
    void formulaVarsAndCountEverySpecializeWithoutHiddenClasses(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/enchanting.yml", "id: enchanting\nname: Enchanting\n");
        write(dir, "skills/enchanting/xp_siphon.yml", """
                name: XP Siphon
                max-level: 5
                vars:
                  xp_step: "max(12, 32 - level * 4)"
                on-skill-xp-gain:
                  count: xp
                  count-every: xp_step
                  do: []
                """);
        var compiled = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();

        MathEngine.clearCache();
        var emptyPrefs = IndexTable.EMPTY;
        BoundNumber<StrandRuntime.VarScope> heldDmg = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "held_enchant_count * (0.4 + level * 0.25)", 0.0, false,
                Map.of("level", 4.0), Map.of(), snap.slots(), emptyPrefs);
        BoundNumber<StrandRuntime.VarScope> fxPower = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "active_effect_count * (1.2 + level * 0.6)", 0.0, false,
                Map.of("level", 3.0), Map.of(), snap.slots(), emptyPrefs);
        BoundNumber<StrandRuntime.VarScope> bowForce = com.aether.weave.engine.compile.FormulaBinder.bindObject(
                "bow_force", 0.0, false, Map.of(), Map.of(), snap.slots(), emptyPrefs);

        assertEquals(0, MathEngine.cacheSize(), "held_enchant_count, active_effect_count, and bow_force must not generate MathEngine hidden classes");
        assertInstanceOf(BoundNumber.Affine1.class, heldDmg);
        assertInstanceOf(BoundNumber.Affine1.class, fxPower);
        assertInstanceOf(BoundNumber.DirectVar.class, bowForce);
        assertEquals(StrandRuntime.VarScope.VAR_CHARGE_PCT, StrandRuntime.VarScope.builtinSlot("bow_force"));
        assertEquals(StrandRuntime.VarScope.VAR_HELD_ENCHANT_COUNT, StrandRuntime.VarScope.builtinSlot("held_enchant_count"));
        assertEquals(StrandRuntime.VarScope.VAR_ACTIVE_EFFECT_COUNT, StrandRuntime.VarScope.builtinSlot("active_effect_count"));

        StrandRuntime.VarScope scope = new StrandRuntime.VarScope() {
            @Override
            public double builtin(int varSlot) {
                return switch (varSlot) {
                    case StrandRuntime.VarScope.VAR_HELD_ENCHANT_COUNT -> 5.0;
                    case StrandRuntime.VarScope.VAR_ACTIVE_EFFECT_COUNT -> 3.0;
                    case StrandRuntime.VarScope.VAR_CHARGE_PCT -> 0.75;
                    default -> 0.0;
                };
            }
        };
        assertEquals(7.0, heldDmg.eval(scope), 1e-9);
        assertEquals(9.0, fxPower.eval(scope), 1e-9);
        assertEquals(0.75, bowForce.eval(scope), 1e-9);

        // Verify formula-based count-every folds to constant at Lv.1 (28) and Lv.5 (12)
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(10);
        WeaveKey siphonId = WeaveKey.of("enchanting", "xp_siphon");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, siphonId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        CompiledPlayerWeave w1 = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, new DefaultStrandRegistry(), BehaviorPlanCompiler.Support.EMPTY);
        int xpSlot = snap.slots().triggers().slotOf("skill_xp_gain");
        assertEquals(28.0, w1.behaviorsForTriggerSlot(xpSlot)[0].plan().countEvery().constantValue(), 1e-9);
        for (int lv = 2; lv <= 5; lv++) {
            assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, siphonId, LearningTransactionEngine.GateChecks.ALLOW_ALL, lv).result().success());
        }
        CompiledPlayerWeave w5 = CompiledPlayerWeave.compile(snap, st.toView(), "world", 2L, new DefaultStrandRegistry(), BehaviorPlanCompiler.Support.EMPTY);
        assertEquals(12.0, w5.behaviorsForTriggerSlot(xpSlot)[0].plan().countEvery().constantValue(), 1e-9);
    }

    @Test
    void normalizerHandlesInlineTargetStateAliasesListModifiersChoicePrefsAndArmWhen(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/test.yml", "id: test\nname: Test\n");
        write(dir, "skills/test/combo.yml", """
                name: Combo Test
                max-level: 3
                preferences:
                  mode:
                    type: CHOICE
                    default: safe
                    label: Mode
                    options:
                      - { id: safe, label: Safe, min-level: 1 }
                      - { id: air, label: Air, min-level: 1 }
                on-kill#self_default:
                  do:
                    - custom_probe: true
                    - target: self
                      do: [{ custom_probe: true }]
                on-melee-attack#state_alias:
                  modifiers:
                    - cancel: true
                  cost: { health: 3, food: 2, exp: 5 }
                  do:
                    - state:
                        key: hits
                        add: 1
                        max: 3
                        timeout: 4s
                        trigger-at: 3
                        reset-on-trigger: true
                        do:
                          - custom_probe: true
                on-ready(right-click -> block-break, 4s)#ready_test:
                  when: ["always_actor_ok", "block:STONE", "chance(50%)"]
                  anti-abuse: { ignore-placed: true }
                  do: [{ negate-fall: 2s }]
                on-shift-right-click#managed:
                  when: ["standing-on:managed:lift"]
                  do: [{ mark-block: lift }]
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        String[] observedMode = {null};
        boolean[] observedIgnorePlaced = {false};
        reg.registerCondition(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.CONDITION, "always_actor_ok", "test", true),
                (_, _) -> (_, _) -> true);
        reg.registerCondition(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.CONDITION, "block", "test", true),
                (_, _) -> (_, _) -> false);
        reg.registerCondition(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.CONDITION, "chance", "test", true),
                (_, _) -> (_, _) -> true);
        reg.registerCondition(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.CONDITION, "standing_on", "test", true),
                (_, _) -> (_, _) -> true);
        reg.registerModifier(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.MODIFIER, "cancel", "test", true),
                (ctx, _, v) -> ctx.setCancelled(v != 0.0));
        reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "custom_probe", "test", true),
                (_, cctx) -> {
                    observedMode[0] = cctx.preferenceChoice("mode", "missing");
                    return (_, _) -> 1;
                });
        reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "negate_fall", "test", true),
                (_, cctx) -> {
                    observedIgnorePlaced[0] = cctx.ignorePlacedBlocks();
                    return (_, _) -> 1;
                });
        reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "mark_block", "test", true),
                (_, _) -> (_, _) -> 1);
        reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "state", "test", true),
                (node, _) -> (_, _) -> node.children().size());
        reg.registerEffect(
                PrimitiveMetadata.simple(PrimitiveMetadata.Category.EFFECT, "target_group", "test", true),
                (node, _) -> (_, _) -> node.children().size());

        var compiled = new WeaveCompiler(reg).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();
        assertTrue(snap.usesNegateFall());
        assertTrue(snap.hasManagedBlocks());

        WeaveKey skillId = WeaveKey.of("test", "combo");
        var skill = snap.skill(skillId);
        assertNotNull(skill);
        var killBehavior = skill.behaviors().stream().filter(b -> b.id().contains("self_default")).findFirst().orElseThrow();
        assertEquals("target_group", killBehavior.effects().get(1).type());
        assertEquals(1, killBehavior.effects().get(1).children().size());

        var stateBehavior = skill.behaviors().stream().filter(b -> b.id().contains("state_alias")).findFirst().orElseThrow();
        assertEquals(1, stateBehavior.modifiers().size());
        assertEquals("cancel", stateBehavior.modifiers().getFirst().field());
        assertEquals(1, stateBehavior.effects().getFirst().children().size());

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(5);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId,
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        // Default CHOICE preference -> "safe"
        CompiledPlayerWeave weaveSafe = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        assertEquals("safe", observedMode[0]);
        assertTrue(observedIgnorePlaced[0]);

        // Direct costs compiled on melee_attack behavior
        var meleePlan = weaveSafe.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("melee_attack"))[0].plan();
        assertTrue(meleePlan.hasCost());
        assertEquals(3.0, meleePlan.healthCost().constantValue(), 1e-9);
        assertEquals(2.0, meleePlan.foodCost().constantValue(), 1e-9);
        assertEquals(5.0, meleePlan.expCost().constantValue(), 1e-9);

        // Stage-1 armWhen retains actor condition only (excludes block: and chance())
        var readyPlan = weaveSafe.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("right_click"))[0].plan();
        assertEquals(1, readyPlan.armWhen().length, "Only actor condition should be checked during stage-1 arming");

        // Untargeted on-kill defaults to actor (self), NOT dead primaryEntity
        var killPlan = weaveSafe.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("kill"))[0].plan();
        org.bukkit.entity.Player stubActor = (org.bukkit.entity.Player) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.entity.Player.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Player.class},
                (_, method, _) -> "getLocation".equals(method.getName()) ? null : null);
        org.bukkit.entity.LivingEntity stubDead = (org.bukkit.entity.LivingEntity) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.entity.LivingEntity.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.LivingEntity.class},
                (_, method, _) -> "getLocation".equals(method.getName()) ? null : null);
        StrandRuntime.TargetSet scratch = new StrandRuntime.TargetSet();
        StrandRuntime.InvocationContext mockCtx = (StrandRuntime.InvocationContext) java.lang.reflect.Proxy.newProxyInstance(
                StrandRuntime.InvocationContext.class.getClassLoader(), new Class<?>[]{StrandRuntime.InvocationContext.class},
                (_, method, _) -> switch (method.getName()) {
                    case "actor" -> stubActor;
                    case "primaryEntity" -> stubDead;
                    case "scratchTargets" -> scratch;
                    default -> null;
                });
        StrandRuntime.TargetSet resolved = killPlan.targeter().resolve(mockCtx, null);
        assertSame(stubActor, resolved.singleEntity, "Untargeted on-kill must default to actor, not dead victim");

        // Saved CHOICE preference override -> "air"
        var oldSp = st.skills().get(skillId);
        st.skills().put(skillId, new com.aether.weave.api.profile.ProfileModels.SkillProgress(
                oldSp.skillId(), oldSp.learnedLevel(), oldSp.masteryXp(), oldSp.masteryLevel(), oldSp.equipped(),
                oldSp.socketedAugments(), Map.of("mode", "air"), oldSp.counters(), oldSp.refundReceipt(), oldSp.unlockedAtMs()));
        CompiledPlayerWeave.compile(snap, st.toView(), "world", 2L, reg, BehaviorPlanCompiler.Support.EMPTY);
        assertEquals("air", observedMode[0]);
    }

    @Test
    void hybridCapacityIgnoresSkillPointsDisciplinesRefundsGlobalPointsAndSyncsAugments(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/blade.yml", """
                id: blade
                name: Blade
                budget-mode: SKILL_POINTS
                """);
        write(dir, "disciplines/arcane.yml", """
                id: arcane
                name: Arcane
                budget-mode: HYBRID
                capacity-formula: "2"
                """);
        write(dir, "skills/blade/slash.yml", """
                name: Slash
                max-level: 3
                capacity-cost: 5
                """);
        write(dir, "skills/arcane/bolt.yml", """
                name: Bolt
                max-level: 3
                sockets: 1
                capacity-cost: 2
                tags: [skill.active, delivery.projectile]
                on-right-click:
                  delivery: { type: projectile, speed: 1.5, range: 20 }
                  do:
                    - damage: { amount: "10", element: frost }
                    - potion: "slowness 1 2s"
                    - ignite: "3s"
                """);
        write(dir, "augments/test_augs.yml", """
                augments:
                  starter:
                    name: Starter
                    unlock: default
                    compatible-tags: [skill.active]
                    duration-multiplier: 1.5
                  chain_aug:
                    name: Chain
                    unlock: { discipline: arcane, level: 5 }
                    compatible-tags: [delivery.projectile]
                    chain-entities: 3
                    expand-aoe: true
                """);

        var res = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir);
        assertTrue(res.isSuccess(), () -> res.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = res.snapshot();

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(3);

        // Learn blade:slash (SKILL_POINTS discipline with capacity-cost: 5) using global points
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("blade", "slash"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertEquals(2, st.globalPoints());
        assertEquals(1, st.skills().get(WeaveKey.of("blade", "slash")).refundReceipt().globalPointsSpent());

        // Learn arcane:bolt (HYBRID cap = 2, cost = 2): must equip cleanly because blade:slash is SKILL_POINTS!
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "bolt"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(st.skills().get(WeaveKey.of("arcane", "bolt")).equipped(),
                "SKILL_POINTS discipline must not consume HYBRID capacity");

        // Unlearning blade:slash must refund the spent global point back to globalPoints
        var unlearn = LearningTransactionEngine.unlearn(snap, st, WeaveKey.of("blade", "slash"), false,
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 2L);
        assertTrue(unlearn.result().success());
        assertEquals(2, st.globalPoints(), "Global point spent on blade:slash must be refunded to globalPoints");

        // Auto-unlock augments: starter unlocks immediately, chain_aug unlocks after arcane reaches Lv.5
        var newly0 = LearningTransactionEngine.syncAutoUnlockedAugments(snap, st);
        assertEquals(List.of(WeaveKey.of("augment", "starter")), newly0.stream().map(a -> a.id()).toList());
        LearningTransactionEngine.grantDisciplineXp(snap, st, snap.discipline(WeaveKey.of("weave", "arcane")), 10_000, 2L);
        var newly1 = LearningTransactionEngine.syncAutoUnlockedAugments(snap, st);
        assertEquals(List.of(WeaveKey.of("augment", "chain_aug")), newly1.stream().map(a -> a.id()).toList());

        // AugmentCompiler propagates duration_multiplier to shorthand potion/ignite and delivery mods to projectile
        var boltSkill = snap.skill(WeaveKey.of("arcane", "bolt"));
        var behavior = AugmentCompiler.applyAll(
                boltSkill.behaviors().getFirst(),
                List.of(snap.augment(WeaveKey.of("augment", "starter")), snap.augment(WeaveKey.of("augment", "chain_aug"))),
                false);
        assertEquals(3, behavior.delivery().params().get("augment_chain_bounces"));
        assertEquals(true, behavior.delivery().params().get("expand_aoe"));
        assertEquals(1.5, ((Number) behavior.effects().get(1).params().get("duration_multiplier")).doubleValue(), 1e-9);
        assertEquals(1.5, ((Number) behavior.effects().get(2).params().get("duration_multiplier")).doubleValue(), 1e-9);

        // Loadout deletion tracks deletedLoadouts and blocks deleting active/default loadout
        LearningTransactionEngine.saveLoadout(st, "raid", "Raid");
        assertTrue(LearningTransactionEngine.deleteLoadout(st, "raid").result().success());
        assertFalse(st.loadouts().containsKey("raid"));
        assertTrue(st.deletedLoadouts().contains("raid"));
        assertFalse(LearningTransactionEngine.deleteLoadout(st, "default").result().success());
    }

    @Test
    void loomGridCompilesTopologiesHubAnchorsConduitsResonancesAndNoveltyXp(@TempDir Path dir) throws IOException {
        write(dir, "config.yml", """
                budget-mode: HYBRID
                capacity-formula: "12 + floor(master_level / 2)"
                """);
        write(dir, "disciplines/conduit.yml", "id: conduit\nname: Conduit\nbudget-mode: HYBRID\n");
        write(dir, "disciplines/kinetic.yml", "id: kinetic\nname: Kinetic\nbudget-mode: HYBRID\n");
        write(dir, "disciplines/codex.yml", "id: codex\nname: Codex\n");
        write(dir, "skills/conduit/frost_bolt.yml", """
                name: Frost Bolt
                max-level: 5
                capacity-cost: 2
                tags: [skill.active, delivery.projectile]
                on-right-click:
                  cd: 4s
                  delivery: { type: projectile, speed: 1.5, range: 20 }
                  do: [{ damage: { amount: "10", element: frost } }]
                """);
        write(dir, "skills/conduit/ember_ring.yml", """
                name: Ember Ring
                max-level: 5
                capacity-cost: 2
                tags: [skill.active, delivery.aoe]
                on-right-click:
                  cd: 6s
                  do: [{ damage: { amount: "12", element: fire } }]
                """);
        write(dir, "skills/kinetic/crescent_slash.yml", """
                name: Crescent Slash
                max-level: 5
                capacity-cost: 2
                tags: [skill.active, delivery.aoe]
                on-shift-right-click:
                  cd: 5s
                  do: [{ damage: { amount: "14", element: physical } }]
                """);
        write(dir, "skills/codex/spellblade.yml", """
                name: Spellblade Resonance
                tree: codex
                require:
                  disciplines: { conduit: 1, kinetic: 1 }
                tags: [skill.resonance, skill.passive]
                on-passive:
                  do: [{ attribute: { id: attack_damage, add: 3 } }]
                """);
        write(dir, "augments/loom_runes.yml", """
                augments:
                  quicken:
                    name: Quicken Rune
                    rarity: RARE
                    topology: CROSS
                    load-cost: 1
                    rank-scale: 0.20
                    item: "ce:rune_quicken"
                    unlock: default
                    compatible-tags: [skill.active]
                    unique-group: cd_mod
                    cooldown-multiplier: 0.80
                  split:
                    name: Split Rune
                    rarity: EPIC
                    topology: CROSS
                    load-cost: 1
                    unlock: default
                    compatible-tags: [delivery.projectile]
                    unique-group: split
                    split-projectile: 2
                    cost-multiplier: 1.25
                """);
        write(dir, "conduits/core_conduits.yml", """
                conduits:
                  hit_relay:
                    name: Hit Relay
                    trigger: on-hit
                    rarity: EPIC
                    load-cost: 2
                    cooldown: 2.0
                    chance: 1.0
                    unlock: default
                """);
        write(dir, "recipes/core_recipes.yml", """
                recipes:
                  craft_split:
                    name: Forge Split Rune
                    result: augment:split
                    result-kind: RUNE
                    amount: 1
                    exp-levels: 5
                    dust: 4
                    ingredients:
                      AMETHYST_SHARD: 4
                      "ce:aether_crystal": 1
                """);

        var compiledRes = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir);
        assertTrue(compiledRes.isSuccess(), () -> compiledRes.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiledRes.snapshot();
        assertEquals(1, snap.conduits().size());
        assertEquals(1, snap.recipes().size());
        assertEquals("ce:rune_quicken", snap.augment(WeaveKey.of("augment", "quicken")).itemId());
        assertEquals(com.aether.weave.api.model.LoomModels.RuneRarity.RARE,
                snap.augment(WeaveKey.of("augment", "quicken")).rarity());

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setMasterLevel(15);
        st.setGlobalPoints(10);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("conduit", "frost_bolt"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("conduit", "ember_ring"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("kinetic", "crescent_slash"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        LearningTransactionEngine.syncAutoUnlockedAugments(snap, st);
        LearningTransactionEngine.syncAutoUnlockedConduits(snap, st);

        // Upgrade quicken rune to Rank 5 via duplicate absorption
        var absorbOut = LearningTransactionEngine.absorbRuneCopies(
                st, WeaveKey.of("augment", "quicken"),
                com.aether.weave.api.model.LoomModels.RuneRarity.RARE, 12, 2L);
        assertEquals(5, absorbOut.updated().rank());
        assertTrue(st.loomDust() > 0);

        // Place on 2D Loom Board:
        // (1,2) Split Rune -> empowers (2,2)? No, put Quicken Rune on HUB (2,2) so its CROSS reach extends to 2!
        // Put Frost Bolt at (1,2) (adjacent to HUB (2,2)), Crescent Slash at (2,3) (adjacent to HUB (2,2) AND Frost Bolt? No, adjacent to (2,2) & (1,3)),
        // Put Hit Relay (DOWN) at (2,3)? Let's wire Frost Bolt (1,3) -> [DOWN Hit Relay at (2,3)] -> Ember Ring (3,3),
        // and put Quicken Rune on HUB (2,2) (covers (2,3) & reach 2 covers (2,4)=Crescent Slash, plus (1,2)=Frost Bolt? Let's place Frost Bolt at (1,2), Hit Relay RIGHT at (1,3), Ember Ring at (1,4), Crescent Slash at (2,1)!)
        var G = com.aether.weave.api.model.LoomModels.GridPos.class;
        var board = com.aether.weave.api.model.LoomModels.LoomBoardSpec.EMPTY
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 2),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.rune(WeaveKey.of("augment", "quicken"))) // HUB! reach=2
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(1, 2),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.form(WeaveKey.of("conduit", "frost_bolt")))
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(1, 3),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.conduit(
                                WeaveKey.of("conduit", "hit_relay"), com.aether.weave.api.model.LoomModels.Direction.RIGHT))
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(1, 4),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.form(WeaveKey.of("conduit", "ember_ring")))
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 4),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.form(WeaveKey.of("kinetic", "crescent_slash")));

        var applyOut = LearningTransactionEngine.applyLoomBoard(snap, st, board, false);
        assertTrue(applyOut.result().success(), () -> "Apply failed: " + applyOut.result());

        CompiledPlayerWeave compiled = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L);
        var cb = compiled.compiledBoard();
        assertNotNull(cb);
        assertTrue(cb.withinCapacity());
        // HUB at (2,2) gave Quicken Rune reach=2 -> empowers BOTH Frost Bolt (1,2, dist 1) AND Crescent Slash (2,4, dist 2)!
        var quickenResolved = cb.runesByPos().get(new com.aether.weave.api.model.LoomModels.GridPos(2, 2));
        assertTrue(quickenResolved.onHub());
        assertTrue(quickenResolved.empoweredForms().contains(WeaveKey.of("conduit", "frost_bolt")));
        assertTrue(quickenResolved.empoweredForms().contains(WeaveKey.of("kinetic", "crescent_slash")));

        // Adjacent Ember Ring (1,4, conduit) & Crescent Slash (2,4, kinetic) auto-activated Spellblade Resonance!
        assertNotNull(cb.activeResonance());
        assertEquals(WeaveKey.of("codex", "spellblade"), cb.activeResonance().id());
        assertEquals(1, compiled.activeLevel(WeaveKey.of("codex", "spellblade")));

        // Conduit Relay (1,3 RIGHT) injected trigger_skill(conduit:ember_ring) into Frost Bolt's compiled behavior!
        var frostBound = compiled.primaryActiveBehavior(WeaveKey.of("conduit", "frost_bolt"));
        assertNotNull(frostBound);
        assertTrue(frostBound.spec().effects().stream().anyMatch(e -> "trigger_skill".equals(e.type())
                && "conduit:ember_ring".equals(e.params().get("skill"))));
        // Rank 5 Quicken Rune: 0.80 base -> 1 - 0.20 * (1 + 4*0.20) = 0.64 -> 4s(80t) * 0.64 = 51.2t!
        assertEquals(51.2, frostBound.cooldownTicks().constantValue(), 0.2);

        // One-click recommendBoard produces a valid within-capacity board
        var recommended = com.aether.weave.engine.loom.LoomGridCompiler.recommendBoard(snap, st);
        assertFalse(recommended.isEmpty());
        assertTrue(com.aether.weave.engine.loom.LoomGridCompiler.compile(snap, st.toView(), recommended, false).withinCapacity());

        // NoveltyXpTracker rewards alternating aspects/chunks and cools on repeats
        var novelty = new com.aether.trigger.filter.NoveltyXpTracker();
        UUID pid = st.playerId();
        double m1 = novelty.recordAndScale(pid, "conduit", "attack", 1L, 1000L);
        double m2 = novelty.recordAndScale(pid, "kinetic", "kill", 2L, 2000L);
        double m3 = novelty.recordAndScale(pid, "architect", "block_place", 3L, 3000L);
        assertTrue(m3 > m2 && m2 > m1, "Alternating aspects/chunks must raise Inspiration multiplier");
        double cooled = m3;
        for (int i = 0; i < 15; i++) cooled = novelty.recordAndScale(pid, "architect", "block_place", 3L, 4000L + i * 500L);
        assertTrue(cooled < m3, "Repeating identical chunk+aspect+trigger must cool Inspiration");
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }
}

package com.aether.weave.engine;

import com.aether.common.cooldown.ChargeCooldownStore;
import com.aether.common.cooldown.CostTransaction;
import com.aether.math.bound.BoundNumber;
import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.ResourceCost;
import com.aether.weave.engine.runtime.CoreEffect;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DamageReentrancyTest {
    @Test void selfDamageIsScopedAndOptIn() {
        var id = WeaveKey.parse("chronos:borrowed_time");
        DamagePipeline.runWithOrigin(UUID.randomUUID(), id.asString(), "custom", () -> {
            assertTrue(DamagePipeline.blocksReentry(id.namespace(), id.key(), false));
            assertFalse(DamagePipeline.blocksReentry(id.namespace(), id.key(), true));
            assertFalse(DamagePipeline.blocksReentry("other", "borrowed_time", false));
        });
        assertFalse(DamagePipeline.blocksReentry(id.namespace(), id.key(), false));
    }

    @Test void mixedDispatchKeepsCounts() {
        CompiledEffect extension = (_, _) -> 3;
        var effect = new CoreEffect.Branch(new CompiledCondition[0],
                new CompiledEffect[]{extension}, new CompiledEffect[0]);
        var targets = new TargetSet();
        var context = (InvocationContext) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{InvocationContext.class}, (_, _, _) -> null);
        assertEquals(3, effect.execute(context, targets));
        assertEquals(6, BehaviorPlanCompiler.executeAll(new CompiledEffect[]{effect, extension}, context, targets));
    }

    @Test void coreEffectsMatchCompiledEffectSemantics() {
        var cancelled = new boolean[]{false};
        var eventDmg = new double[]{10.0};
        var statApplied = new double[]{0.0};
        var services = (WeaveServices) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{WeaveServices.class}, (_, method, args) -> {
                    if (method.getName().equals("applyTimedStat")) {
                        statApplied[0] += (double) args[4];
                    }
                    return null;
                });
        var context = (InvocationContext) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{InvocationContext.class}, (_, method, args) -> switch (method.getName()) {
                    case "eventDamage" -> eventDmg[0];
                    case "setEventDamage" -> { eventDmg[0] = (double) args[0]; yield null; }
                    case "setCancelled" -> { cancelled[0] = (boolean) args[0]; yield null; }
                    case "vars" -> (VarScope) java.lang.reflect.Proxy.newProxyInstance(
                            getClass().getClassLoader(), new Class[]{VarScope.class}, (_, _, _) -> 0.0);
                    case "services" -> services;
                    default -> null;
                });
        var targets = new TargetSet();

        var dmgMod = new CoreEffect.DamageMod(BoundNumber.constant(1.5));
        var cancel = new CoreEffect.Cancel();
        var stat = new CoreEffect.Stat(0, "test", StatOperation.ADD_FLAT,
                BoundNumber.constant(4.0), BoundNumber.constant(20.0));
        var zeroDmg = CoreEffect.Damage.bind(BoundNumber.zero(), 0,
                com.aether.weave.api.spi.BoundValues.BoundValue.constant(0),
                com.aether.weave.api.spi.BoundValues.BoundValue.constant(1),
                BoundNumber.constant(0.5), "test:skill");

        assertEquals(0, CoreEffect.dispatch(zeroDmg, context, targets));
        assertEquals(1, CoreEffect.dispatch(dmgMod, context, targets));
        assertEquals(15.0, eventDmg[0], 1e-9);
        assertEquals(1, CoreEffect.dispatch(cancel, context, targets));
        assertTrue(cancelled[0]);
        assertEquals(1, CoreEffect.dispatch(stat, context, targets));
        assertEquals(4.0, statApplied[0], 1e-9);
        assertEquals(1, zeroDmg.secondarySlot());
        assertNull(zeroDmg.dynamicSecondary());
    }

    @Test void blocksExecutionMatchesReentryAndDepth() {
        var selfId = WeaveKey.parse("chronos:borrowed_time");
        var otherId = WeaveKey.parse("chronos:other_skill");
        assertFalse(DamagePipeline.blocksExecution(selfId.namespace(), selfId.key(), false, 0));
        DamagePipeline.runWithOrigin(UUID.randomUUID(), selfId.asString(), "skill", () -> {
            assertTrue(DamagePipeline.blocksExecution(selfId.namespace(), selfId.key(), false, 3));
            assertFalse(DamagePipeline.blocksExecution(selfId.namespace(), selfId.key(), true, 3));
            assertFalse(DamagePipeline.blocksExecution(otherId.namespace(), otherId.key(), false, 1));
            assertTrue(DamagePipeline.blocksExecution(otherId.namespace(), otherId.key(), false, 0));
            DamagePipeline.runWithOrigin(UUID.randomUUID(), otherId.asString(), "skill", () -> {
                assertTrue(DamagePipeline.blocksExecution(selfId.namespace(), selfId.key(), false, 1));
                assertFalse(DamagePipeline.blocksExecution(selfId.namespace(), selfId.key(), false, 2));
            });
        });
    }

    @Test void evaluateCompiledMatchesEvaluateBitForBit() {
        Map<String, DamageTypeDefinition> reg = Map.of(
                "physical", new DamageTypeDefinition("physical", "Physical", "#ffffff", false, "armor_res"),
                "fire", new DamageTypeDefinition("fire", "Fire", "#ff6600", true, "fire_res"),
                "true", new DamageTypeDefinition("true", "True", "#ff00ff", true, null)
        );
        CompiledDamageType phys = new CompiledDamageType(0, "physical", false, 0, false);
        CompiledDamageType fire = new CompiledDamageType(1, "fire", true, 1, false);
        CompiledDamageType trueDt = new CompiledDamageType(2, "true", true, -1, true);
        UUID actor = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        DamagePipeline.CompiledEvalOut out = new DamagePipeline.CompiledEvalOut();

        // Case 1: partial conversion physical -> fire with crit, resistance, shield, lifesteal, EvE bonuses
        DamagePipeline.EvEStatSource eve = (_, _, key, _) -> switch (key) {
            case "damage_flat" -> 3.0;
            case "crit_chance" -> 0.25;
            case "damage_multiplier" -> 0.30;
            default -> 0.0;
        };
        var req1 = new DamagePipeline.DamageRequest(
                actor, target, 20.0, 2.0, "physical", "fire", 0.4,
                0.20, 1.75, 0.30, 4.0, 1.1, 0.25, 0.10, 0.20, 6.0, 0.15, 0.10, "skill.fire", DamagePipeline.EvalMode.CONSUME);
        var expected1 = DamagePipeline.evaluate(req1, el -> reg.containsKey(el) && reg.get(el).bypassArmor(), eve);
        DamagePipeline.evaluateCompiled(
                20.0, 2.0, phys, fire, 0.4,
                0.20, 1.75, 0.30, 4.0, 1.1, 0.25, 0.10, 0.20, 6.0, 0.15, 0.10,
                3.0, 0.25, 0.30, out);
        assertEquals(expected1.finalDamage(), out.finalDamage, 1e-12);
        assertEquals(expected1.absorbedByShield(), out.absorbedByShield, 1e-12);
        assertEquals(expected1.primaryDamage(), out.primaryDamage, 1e-12);
        assertEquals(expected1.primaryBypassArmor(), out.primaryBypassArmor);
        assertEquals(expected1.secondaryDamage(), out.secondaryDamage, 1e-12);
        assertEquals(expected1.secondaryBypassArmor(), out.secondaryBypassArmor);
        assertEquals(expected1.critical(), out.critical);
        assertEquals(expected1.lifestealHeal(), out.lifestealHeal, 1e-12);
        assertEquals(expected1.reflectedDamage(), out.reflectedDamage, 1e-12);

        // Case 2: 100% conversion to true damage (ignores armor and resistance)
        var req2 = new DamagePipeline.DamageRequest(
                actor, target, 18.0, 0.0, "physical", "true", 1.0,
                0.0, 1.5, 0.99, 0.0, 1.0, 0.80, 0.90, 0.90, 0.0, 0.20, 0.0, "skill.true", DamagePipeline.EvalMode.CONSUME);
        var expected2 = DamagePipeline.evaluate(req2, el -> reg.containsKey(el) && reg.get(el).bypassArmor(), DamagePipeline.EvEStatSource.NONE);
        DamagePipeline.evaluateCompiled(
                18.0, 0.0, phys, trueDt, 1.0,
                0.0, 1.5, 0.99, 0.0, 1.0, 0.80, 0.90, 0.90, 0.0, 0.20, 0.0,
                0.0, 0.0, 0.0, out);
        assertEquals(expected2.finalDamage(), out.finalDamage, 1e-12);
        assertEquals(18.0, out.finalDamage, 1e-12);
        assertTrue(out.primaryBypassArmor);
        assertEquals(expected2.lifestealHeal(), out.lifestealHeal, 1e-12);
    }

    @Test void slotReservationMatchesCostTransactionAndSupportsNesting() {
        double[] pool = {100.0, 50.0, 20.0};
        var cds = new ChargeCooldownStore();
        ResourceCost[] twoCosts = {
                new ResourceCost(0, "mana", BoundNumber.constant(30.0)),
                new ResourceCost(1, "stamina", BoundNumber.constant(20.0))
        };
        ResourceCost[] threeCosts = {
                new ResourceCost(0, "mana", BoundNumber.constant(10.0)),
                new ResourceCost(1, "stamina", BoundNumber.constant(10.0)),
                new ResourceCost(2, "focus", BoundNumber.constant(25.0)) // exceeds 20.0 -> must fail atomically
        };

        // 1. Atomic fail with 3 resources leaves pool & cooldown untouched
        var rFail = CostTransaction.SlotReservation.borrow();
        try {
            assertFalse(rFail.reserve(pool, threeCosts, VarScope.EMPTY, cds, "sk#a", 2, 5000L, 1000L, true));
            assertEquals(CostTransaction.ReserveFailure.Reason.INSUFFICIENT_RESOURCE, rFail.failReason());
            assertEquals("focus", rFail.failDetail());
            assertEquals(100.0, pool[0], 1e-9);
            assertEquals(50.0, pool[1], 1e-9);
            assertEquals(20.0, pool[2], 1e-9);
            assertEquals(2, cds.availableCharges("sk#a", 2, 5000L, 1000L));
        } finally {
            rFail.release();
        }

        // 2. Synchronous nested reservations (outer + inner) without clobbering
        var outer = CostTransaction.SlotReservation.borrow();
        try {
            assertTrue(outer.reserve(pool, twoCosts, VarScope.EMPTY, cds, "sk#outer", 1, 4000L, 1000L, true));
            assertEquals(70.0, pool[0], 1e-9);
            assertEquals(30.0, pool[1], 1e-9);
            assertEquals(0, cds.availableCharges("sk#outer", 1, 4000L, 1000L));

            var inner = CostTransaction.SlotReservation.borrow();
            try {
                assertNotSame(outer, inner);
                ResourceCost[] oneCost = {new ResourceCost(2, "focus", BoundNumber.constant(5.0))};
                assertTrue(inner.reserve(pool, oneCost, VarScope.EMPTY, cds, "sk#inner", 2, 2000L, 1000L, true));
                assertEquals(15.0, pool[2], 1e-9);
                // Inner settles
                assertEquals(CostTransaction.Status.SETTLED, inner.complete(1, false));
            } finally {
                inner.release();
            }

            // Outer whiffs -> refunds outer resources & cooldown without disturbing inner's settled state
            assertEquals(CostTransaction.Status.REFUNDED, outer.complete(0, false));
            assertEquals(100.0, pool[0], 1e-9);
            assertEquals(50.0, pool[1], 1e-9);
            assertEquals(15.0, pool[2], 1e-9);
            assertEquals(1, cds.availableCharges("sk#outer", 1, 4000L, 1000L));
            assertEquals(1, cds.availableCharges("sk#inner", 2, 2000L, 1000L));
        } finally {
            outer.release();
        }

        // 3. Cooldown exhaustion reports exact remainingMs
        var cd1 = CostTransaction.SlotReservation.borrow();
        try {
            assertTrue(cd1.reserve(pool, new ResourceCost[0], VarScope.EMPTY, cds, "sk#cd", 1, 5000L, 2000L, false));
            cd1.settle();
        } finally {
            cd1.release();
        }
        var cd2 = CostTransaction.SlotReservation.borrow();
        try {
            assertFalse(cd2.reserve(pool, new ResourceCost[0], VarScope.EMPTY, cds, "sk#cd", 1, 5000L, 3500L, false));
            assertEquals(CostTransaction.ReserveFailure.Reason.ON_COOLDOWN, cd2.failReason());
            assertEquals(3500L, cd2.failRemainingMs());
        } finally {
            cd2.release();
        }
    }

    @Test void conditionCombinatorsAndOrNotFoldConstants() {
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        boolean[] dynFlag = {false};
        CompiledCondition dynCond = (_, _) -> dynFlag[0];
        reg.condition("dyn").bind((_, _) -> dynCond);

        SlotTables slots = SlotTables.build(List.of(), List.of(), List.of("attack"), List.of(), List.of());
        WeaveRegistrySnapshot snap = new WeaveRegistrySnapshot(
                1L, WeaveRegistrySnapshot.GlobalSettings.DEFAULTS, WeaveRegistrySnapshot.RuntimeRules.DEFAULTS,
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(), Map.of(),
                WeaveRegistrySnapshot.StrandLibrary.EMPTY, slots, Set.of());
        CompileContext cctx = BehaviorPlanCompiler.newContext(snap, reg, BehaviorPlanCompiler.Support.EMPTY,
                null, "b1", 1, 1L, Map.of(), Map.of());

        assertSame(CompiledCondition.ALWAYS_TRUE, cctx.condition("or(1, dyn)"));
        assertSame(CompiledCondition.ALWAYS_FALSE, cctx.condition("or(0, 0)"));
        assertSame(dynCond, cctx.condition("or(0, dyn)"));
        assertSame(dynCond, cctx.condition("and(1, dyn)"));
        assertSame(CompiledCondition.ALWAYS_FALSE, cctx.condition("and(0, dyn)"));
        assertSame(CompiledCondition.ALWAYS_TRUE, cctx.condition("and(1, 1)"));
        assertSame(CompiledCondition.ALWAYS_TRUE, cctx.condition("not(0)"));
        assertSame(CompiledCondition.ALWAYS_FALSE, cctx.condition("not(1)"));

        CompiledCondition notDyn = cctx.condition("not(dyn)");
        dynFlag[0] = false;
        assertTrue(notDyn.test(null, null));
        dynFlag[0] = true;
        assertFalse(notDyn.test(null, null));
    }
}

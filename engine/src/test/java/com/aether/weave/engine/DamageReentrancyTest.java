package com.aether.weave.engine;

import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import org.junit.jupiter.api.Test;

import java.util.Map;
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
        assertEquals(expected1.primaryDamage(), out.primaryDamage, 1e-12);
        assertEquals(expected1.secondaryDamage(), out.secondaryDamage, 1e-12);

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
    }
}

package com.aether.weave.plugin.runtime;

import com.aether.math.bound.BoundNumber;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.engine.compile.FormulaBinder;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.runtime.primitives.BuiltinModifiers;
import com.aether.weave.plugin.runtime.primitives.CombatEffects;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WeaveRuntimeRefactorTest {

    @Test
    void eventSubscriptionHubDeduplicatesChannelsAndTracksOnlineDemand(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/arcane.yml", "id: arcane\nname: Arcane\n");
        write(dir, "skills/arcane/pulse.yml", """
                name: Pulse
                max-level: 1
                on-shift-right-click:
                  do: []
                """);
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);
        int slot = snap.slots().triggers().slotOf("shift_right_click");

        try (EventSubscriptionHub hub = new EventSubscriptionHub(null, LoggerFactory.getLogger("test"))) {
            hub.beginRebind(snap);
            hub.subscribe(PlayerInteractEvent.class, EventPriority.NORMAL, true, _ -> {});
            hub.subscribe(PlayerInteractEvent.class, EventPriority.NORMAL, true, _ -> {});
            assertEquals(1, hub.channelCount(), "Identical (eventClass, priority, ignoreCancelled) must collapse to 1 channel");
            hub.subscribe(PlayerInteractEvent.class, EventPriority.HIGH, true, _ -> {});
            assertEquals(2, hub.commit());

            ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
            st.setGlobalPoints(2);
            assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("arcane", "pulse"),
                    LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
            CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L);

            assertFalse(hub.hasDemand(slot));
            hub.updatePlayerDemand(null, weave);
            assertEquals(1, hub.demandOf(slot));
            assertTrue(hub.hasDemand(slot));
            hub.updatePlayerDemand(weave, weave);
            assertEquals(1, hub.demandOf(slot));
            hub.updatePlayerDemand(weave, null);
            assertEquals(0, hub.demandOf(slot));
            assertFalse(hub.hasDemand(slot));
        }
    }

    @Test
    void runtimeInvocationMemoizesPapiSlotPerCast(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/war.yml", "id: war\nname: War\n");
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);

        PapiSlotCollector collector = new PapiSlotCollector();
        BoundNumber<VarScope> expr = FormulaBinder.bindObject(
                "%mock_power:-5% + %mock_power:-5% * 2 + 1",
                0.0, false, Map.of(), Map.of(),
                snap.slots(), IndexTable.EMPTY, 0L, null, collector);
        assertEquals(1, collector.size(), "Identical PAPI tokens must share one compiled slot");
        CompiledPapiSlot[] slots = collector.toArray();

        AtomicInteger calls = new AtomicInteger();
        ExternalPlaceholderBackend backend = (_, id, params) -> {
            calls.incrementAndGet();
            return "mock".equals(id) && "power".equals(params) ? "10" : null;
        };
        WeavePlayerManager.Session session = new WeavePlayerManager.Session(
                new ProfileState(UUID.randomUUID(), 1L), new EntityTagContainer(snap.slots().tags()));
        TriggerPayload payload = new TriggerPayload(null, "shift_right_click", null);

        AetherText.withPlaceholderBackend(backend, () -> {
            RuntimeInvocation first = RuntimeInvocation.acquire(payload, session, snap, null, slots, null, _ -> null);
            try {
                assertEquals(31.0, expr.eval(first.vars()), 1e-9);
                assertEquals(31.0, expr.eval(first.vars()), 1e-9);
                assertEquals(1, calls.get(), "PAPI slot must evaluate at most once per invocation");
            } finally {
                first.release();
            }

            RuntimeInvocation second = RuntimeInvocation.acquire(payload, session, snap, null, slots, null, _ -> null);
            try {
                assertSame(first, second, "Released synchronous invocation frame should be reused from ThreadLocal pool");
                assertEquals(31.0, expr.eval(second.vars()), 1e-9);
                assertEquals(2, calls.get(), "Subsequent invocation must clear memoization mask and re-read freshly");
            } finally {
                second.release();
            }
            return null;
        });
    }

    @Test
    void sessionDenseResourcesLoadAndSyncWithProfileState(@TempDir Path dir) throws IOException {
        write(dir, "resources.yml", """
                resources:
                  mana: { name: Mana, max: "100", regen: "5", regen-interval: 1s, start-full: true }
                  rage: { name: Rage, max: "100", regen: "0", regen-interval: 1s, start-full: false }
                """);
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);
        int manaSlot = snap.slots().resources().slotOf("mana");
        int rageSlot = snap.slots().resources().slotOf("rage");

        ProfileState state = new ProfileState(UUID.randomUUID(), 1L);
        WeavePlayerManager.Session session = new WeavePlayerManager.Session(state, new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);

        assertEquals(100.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(0.0, session.resourceValues()[rageSlot], 1e-9);
        assertEquals(100.0, session.resourceValueAt(manaSlot), 1e-9);

        session.resourceValues()[manaSlot] = 42.5;
        session.resourceValues()[rageSlot] = 18.0;
        session.syncResourcesToState(snap);
        assertEquals(42.5, state.resources().get("mana"), 1e-9);
        assertEquals(18.0, state.resources().get("rage"), 1e-9);
    }

    @Test
    void absorptionDamageScalesOnlyGoldenHeartSegment() {
        // 10 damage hitting 4 golden hearts with 32% absorption reduction (* 0.68):
        // 4 absorbed -> 2.72, 6 overflow untouched -> 8.72 total
        assertEquals(8.72, BuiltinModifiers.scaleAbsorptionDamage(10.0, 4.0, com.aether.weave.api.model.ModifierOp.MUL, 0.68), 1e-9);
        // Full absorption (damage <= absorption): entire 3 damage scaled to 2.04
        assertEquals(2.04, BuiltinModifiers.scaleAbsorptionDamage(3.0, 4.0, com.aether.weave.api.model.ModifierOp.MUL, 0.68), 1e-9);
        // Zero absorption leaves damage strictly unchanged
        assertEquals(10.0, BuiltinModifiers.scaleAbsorptionDamage(10.0, 0.0, com.aether.weave.api.model.ModifierOp.MUL, 0.5), 1e-9);
        // ModifierOp arithmetic semantics
        assertEquals(12.5, com.aether.weave.api.model.ModifierOp.ADD.apply(10.0, 2.5), 1e-9);
        assertEquals(7.5, com.aether.weave.api.model.ModifierOp.SUB.apply(10.0, 2.5), 1e-9);
        assertEquals(3.0, com.aether.weave.api.model.ModifierOp.SET.apply(10.0, 3.0), 1e-9);
    }

    @Test
    void sessionResourceRegenPauseSkipsPausedSlotUntilExpiry(@TempDir Path dir) throws IOException {
        write(dir, "resources.yml", """
                resources:
                  mana: { name: Mana, max: "100", regen: "5", regen-interval: 1s, start-full: true }
                  stamina: { name: Stamina, max: "100", regen: "8", regen-interval: 1s, start-full: true }
                """);
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);
        int manaSlot = snap.slots().resources().slotOf("mana");
        int staminaSlot = snap.slots().resources().slotOf("stamina");

        WeavePlayerManager.Session session = new WeavePlayerManager.Session(
                new ProfileState(UUID.randomUUID(), 1L), new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);
        session.refreshResourceMax(snap);
        session.resourceValues()[manaSlot] = 50.0;
        session.resourceValues()[staminaSlot] = 50.0;

        session.pauseResourceRegen(manaSlot, 2000L, 10_000L);
        assertTrue(session.isResourceRegenPaused(manaSlot, 11_000L));
        assertFalse(session.isResourceRegenPaused(staminaSlot, 11_000L));

        WeavePlayerManager.regenerateResources(session, snap, 20L, 11_000L, 0L, 0L);
        assertEquals(50.0, session.resourceValues()[manaSlot], 1e-9, "Paused mana slot must not regenerate before expiry");
        assertEquals(58.0, session.resourceValues()[staminaSlot], 1e-9, "Unpaused stamina slot must regenerate normally");

        assertFalse(session.isResourceRegenPaused(manaSlot, 12_000L));
        WeavePlayerManager.regenerateResources(session, snap, 40L, 12_000L, 0L, 0L);
        assertEquals(55.0, session.resourceValues()[manaSlot], 1e-9, "Mana slot must resume regeneration once pause expires");
        assertEquals(66.0, session.resourceValues()[staminaSlot], 1e-9);
    }

    @Test
    void absorbWithResourceAndBoostProjectileByResourceConsumeDenseSlots(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/arcane.yml", "id: arcane\nname: Arcane\n");
        write(dir, "resources.yml", """
                resources:
                  mana: { name: Mana, max: "100", regen: "5", regen-interval: 1s, start-full: true }
                """);
        write(dir, "skills/arcane/mana_shield.yml", """
                name: Mana Shield
                max-level: 4
                on-damaged#absorb:
                  do:
                    - absorb-with-resource: { resource: mana, ratio: 2.0, pause-regen: 2s, clear-tag: state.mana_shield, stop-toggle-if-empty: true }
                on-shoot-bow#boost:
                  do:
                    - boost-projectile-by-resource: { resource: mana, max-cost: 20, bonus-per-unit: 0.05 }
                """);
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        CombatEffects.registerAll(reg);
        WeaveRegistrySnapshot snap = new WeaveCompiler(reg).compile(dir).snapshot();
        assertNotNull(snap);
        int manaSlot = snap.slots().resources().slotOf("mana");

        UUID playerId = UUID.randomUUID();
        ProfileState st = new ProfileState(playerId, 1L);
        st.setGlobalPoints(5);
        WeaveKey skillId = WeaveKey.of("arcane", "mana_shield");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        WeavePlayerManager.Session session = new WeavePlayerManager.Session(st, new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);
        session.resourceValues()[manaSlot] = 50.0;

        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        var absorbBound = weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("damaged"))[0];
        var boostBound = weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("shoot_bow"))[0];

        AtomicBoolean clearedTag = new AtomicBoolean(false);
        AtomicInteger stoppedToggles = new AtomicInteger(0);
        WeaveServices testServices = new WeaveServices() {
            @Override
            public double consumeResource(UUID pid, int slot, double maxAmount, long pauseRegenMs) {
                if (!pid.equals(playerId) || slot != manaSlot || maxAmount <= 0.0) return 0.0;
                double have = session.resourceValues()[slot];
                double spent = Math.min(have, maxAmount);
                session.resourceValues()[slot] = Math.max(0.0, have - spent);
                if (pauseRegenMs > 0L) session.pauseResourceRegen(slot, pauseRegenMs, 10_000L);
                return spent;
            }
            @Override
            public double resourceBalance(UUID pid, int slot) {
                return pid.equals(playerId) && slot == manaSlot ? session.resourceValues()[slot] : 0.0;
            }
            @Override
            public boolean removeEntityTag(LivingEntity target, CompiledTag tag) {
                clearedTag.set(true);
                return true;
            }
            @Override
            public int stopSkillToggles(Player actor, WeaveKey sid, String behaviorFilter) {
                stoppedToggles.incrementAndGet();
                return 1;
            }
        };
        Player stubPlayer = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (_, method, _) -> "getUniqueId".equals(method.getName()) ? playerId : null
        );

        // Full absorption: 10 dmg * 2.0 = 20 mana spent -> 0 dmg remaining, 30 mana left, regen paused
        TriggerPayload dmgPayload = new TriggerPayload(stubPlayer, "damaged", null);
        dmgPayload.eventDamage = 10.0;
        RuntimeInvocation inv1 = new RuntimeInvocation(dmgPayload, session, snap, absorbBound, testServices, _ -> session);
        assertEquals(1, absorbBound.plan().effects()[0].execute(inv1, new TargetSet()));
        assertEquals(30.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(0.0, dmgPayload.eventDamage, 1e-9);
        assertTrue(session.isResourceRegenPaused(manaSlot, 11_000L));
        assertFalse(clearedTag.get());
        assertEquals(0, stoppedToggles.get());

        // Partial absorption draining mana to 0: 10 mana left against 20 needed -> 50% dmg reduced, clears tag & stops toggle
        session.resourceValues()[manaSlot] = 10.0;
        dmgPayload.eventDamage = 10.0;
        RuntimeInvocation inv2 = new RuntimeInvocation(dmgPayload, session, snap, absorbBound, testServices, _ -> session);
        assertEquals(1, absorbBound.plan().effects()[0].execute(inv2, new TargetSet()));
        assertEquals(0.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(5.0, dmgPayload.eventDamage, 1e-9);
        assertTrue(clearedTag.get());
        assertEquals(1, stoppedToggles.get());

        // Boost projectile by resource: charge=0.5 * maxCost=20 -> spends 10 mana -> damage * (1 + 10 * 0.05) = 1.5x
        session.resourceValues()[manaSlot] = 50.0;
        double[] arrowDamage = {10.0};
        AbstractArrow stubArrow = (AbstractArrow) Proxy.newProxyInstance(
                AbstractArrow.class.getClassLoader(), new Class<?>[]{AbstractArrow.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getDamage" -> arrowDamage[0];
                    case "setDamage" -> { arrowDamage[0] = (Double) args[0]; yield null; }
                    default -> null;
                }
        );
        EntityShootBowEvent bowEvent = new EntityShootBowEvent(stubPlayer, null, null, stubArrow, EquipmentSlot.HAND, 0.5f, true);
        TriggerPayload bowPayload = new TriggerPayload(stubPlayer, "shoot_bow", null);
        bowPayload.chargePct = 0.5;
        bowPayload.rawEvent = bowEvent;
        RuntimeInvocation inv3 = new RuntimeInvocation(bowPayload, session, snap, boostBound, testServices, _ -> session);
        assertEquals(1, boostBound.plan().effects()[0].execute(inv3, new TargetSet()));
        assertEquals(40.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(15.0, arrowDamage[0], 1e-9);

        // Partial mana boost: 4 mana left < 10 requested -> spends 4, scales 10 * (1 + 4 * 0.05) = 12.0
        session.resourceValues()[manaSlot] = 4.0;
        arrowDamage[0] = 10.0;
        RuntimeInvocation inv4 = new RuntimeInvocation(bowPayload, session, snap, boostBound, testServices, _ -> session);
        assertEquals(1, boostBound.plan().effects()[0].execute(inv4, new TargetSet()));
        assertEquals(0.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(12.0, arrowDamage[0], 1e-9);
    }

    @Test
    void skillXpGainReentrancyGuardPreventsRecursiveLoops() {
        AtomicInteger dispatched = new AtomicInteger(0);
        AtomicBoolean innerAttemptResult = new AtomicBoolean(true);
        double[] seenExp = {0.0};
        double[] seenDelta = {0.0};
        AtomicReference<TriggerSink> sinkRef = new AtomicReference<>();
        sinkRef.set(new TriggerSink() {
            @Override
            public void dispatch(Player actor, String triggerKey, TriggerPayload payload) {
                dispatchSlot(actor, 0, payload);
            }
            @Override
            public void dispatchSlot(Player actor, int triggerSlot, TriggerPayload payload) {
                dispatched.incrementAndGet();
                seenExp[0] = payload.expAmount;
                seenDelta[0] = payload.countDelta;
                // Re-entrant dispatch must be suppressed by ThreadLocal guard
                innerAttemptResult.set(WeavePlayerManager.dispatchSkillXpGainGuarded(actor, triggerSlot, sinkRef.get(), 10.0));
            }
        });

        assertTrue(WeavePlayerManager.dispatchSkillXpGainGuarded(null, 0, sinkRef.get(), 25.0));
        assertEquals(1, dispatched.get(), "Recursive skill_xp_gain dispatch must not re-enter");
        assertFalse(innerAttemptResult.get(), "Inner re-entrant call must return false");
        assertEquals(25.0, seenExp[0], 1e-9);
        assertEquals(25.0, seenDelta[0], 1e-9);

        // Subsequent top-level call must succeed cleanly after guard resets in finally
        assertTrue(WeavePlayerManager.dispatchSkillXpGainGuarded(null, 0, sinkRef.get(), 12.0));
        assertEquals(2, dispatched.get());
    }

    @Test
    void shieldDurationRollLootExcludePassiveAndPrefChoiceWorkCorrectly(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/test.yml", "id: test\nname: Test\n");
        write(dir, "loot/gathering.yml", """
                pools:
                  pickpocket_bonus:
                    rolls: 1
                    entries:
                      - { item: EMERALD, min: 1, max: 1, weight: 10, chance: 1.0 }
                """);
        write(dir, "skills/test/guards.yml", """
                name: Guard Checks
                max-level: 2
                preferences:
                  mode:
                    type: CHOICE
                    default: safe
                    label: Mode
                    options:
                      - { id: safe, label: Safe, min-level: 1 }
                      - { id: air, label: Air, min-level: 1 }
                on-interact-entity#steal:
                  do:
                    - roll-loot: { pool: "gathering:pickpocket_bonus", direct: true, exclude-players: true, exclude-passive: true }
                on-damaged#temp_shield:
                  when: ["pref:mode=safe"]
                  do:
                    - shield: { amount: 6, duration: 4s }
                """);
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        com.aether.weave.plugin.runtime.primitives.BuiltinConditions.registerAll(reg);
        CombatEffects.registerAll(reg);
        com.aether.weave.plugin.runtime.primitives.UtilityEffects.registerAll(reg);

        var compiled = new WeaveCompiler(reg).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();

        UUID playerId = UUID.randomUUID();
        ProfileState st = new ProfileState(playerId, 1L);
        st.setGlobalPoints(5);
        WeaveKey skillId = WeaveKey.of("test", "guards");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        // 1. CHOICE pref:mode=safe compiles active; mode=air constant-folds behavior away
        CompiledPlayerWeave weaveSafe = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        int dmgSlot = snap.slots().triggers().slotOf("damaged");
        assertEquals(1, weaveSafe.behaviorsForTriggerSlot(dmgSlot).length, "pref:mode=safe should be active by default");

        // 2. Shield with duration grants absorption and schedules exact decay back to prior absorption
        WeavePlayerManager.Session session = new WeavePlayerManager.Session(st, new EntityTagContainer(snap.slots().tags()));
        double[] abs = {2.0}; // pre-existing absorption (e.g. from golden apple)
        AtomicReference<Runnable> scheduledDecay = new AtomicReference<>();
        long[] scheduledDelay = {0L};
        Player stubPlayer = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (_, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> playerId;
                    case "getAbsorptionAmount" -> abs[0];
                    case "setAbsorptionAmount" -> { abs[0] = (Double) args[0]; yield null; }
                    case "isValid" -> true;
                    case "isDead" -> false;
                    case "getLocation" -> null;
                    default -> null;
                });
        AtomicInteger lootRolls = new AtomicInteger(0);
        boolean[] passiveTarget = {true};
        WeaveServices svc = new WeaveServices() {
            @Override
            public boolean isPassiveEntity(LivingEntity entity) {
                return passiveTarget[0];
            }
            @Override
            public int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, org.bukkit.Location loc, boolean directInventory) {
                return lootRolls.incrementAndGet();
            }
            @Override
            public int forEachEntity(TargetSet targets, java.util.function.Predicate<LivingEntity> action) {
                if (targets.singleEntity != null) return action.test(targets.singleEntity) ? 1 : 0;
                return 0;
            }
            @Override
            public void scheduleEntityLater(org.bukkit.entity.Entity entity, long delayTicks, Runnable task, Runnable retired) {
                scheduledDelay[0] = delayTicks;
                scheduledDecay.set(task);
            }
        };

        var shieldBound = weaveSafe.behaviorsForTriggerSlot(dmgSlot)[0];
        TriggerPayload dmgPayload = new TriggerPayload(stubPlayer, "damaged", null);
        RuntimeInvocation shieldInv = new RuntimeInvocation(dmgPayload, session, snap, shieldBound, svc, _ -> session);
        assertEquals(1, shieldBound.plan().effects()[0].execute(shieldInv, TargetSet.ofEntity(stubPlayer)));
        assertEquals(6.0, abs[0], 1e-9);
        assertEquals(80L, scheduledDelay[0], "4s shield duration must schedule 80-tick expiry");
        assertNotNull(scheduledDecay.get());
        scheduledDecay.get().run();
        assertEquals(2.0, abs[0], 1e-9, "Expiring weave shield must preserve pre-existing 2.0 golden-apple absorption");

        // 3. roll_loot exclude-passive skips passive mobs and runs on hostile mobs
        LivingEntity stubMob = (LivingEntity) Proxy.newProxyInstance(
                LivingEntity.class.getClassLoader(), new Class<?>[]{LivingEntity.class},
                (_, method, _) -> "getLocation".equals(method.getName()) ? null : null);
        var stealBound = weaveSafe.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("interact_entity"))[0];
        TriggerPayload stealPayload = new TriggerPayload(stubPlayer, "interact_entity", null);
        stealPayload.primaryEntity = stubMob;
        passiveTarget[0] = true;
        RuntimeInvocation stealPassive = new RuntimeInvocation(stealPayload, session, snap, stealBound, svc, _ -> session);
        assertEquals(0, stealBound.plan().effects()[0].execute(stealPassive, new TargetSet()));
        assertEquals(0, lootRolls.get(), "Passive mob must be skipped when exclude-passive=true");

        passiveTarget[0] = false;
        RuntimeInvocation stealHostile = new RuntimeInvocation(stealPayload, session, snap, stealBound, svc, _ -> session);
        assertEquals(1, stealBound.plan().effects()[0].execute(stealHostile, new TargetSet()));
        assertEquals(1, lootRolls.get(), "Hostile mob must roll loot when exclude-passive=true");

        // 4. Switching CHOICE preference to "air" eliminates pref:mode=safe behavior at compile time
        var oldSp = st.skills().get(skillId);
        st.skills().put(skillId, new com.aether.weave.api.profile.ProfileModels.SkillProgress(
                oldSp.skillId(), oldSp.learnedLevel(), oldSp.masteryXp(), oldSp.masteryLevel(), oldSp.equipped(),
                oldSp.socketedAugments(), Map.of("mode", "air"), oldSp.counters(), oldSp.refundReceipt(), oldSp.unlockedAtMs()));
        CompiledPlayerWeave weaveAir = CompiledPlayerWeave.compile(snap, st.toView(), "world", 2L, reg, BehaviorPlanCompiler.Support.EMPTY);
        assertEquals(0, weaveAir.behaviorsForTriggerSlot(dmgSlot).length, "pref:mode=safe must be dead-eliminated when mode=air");
    }

    @Test
    void delayAndRepeatRemainSafeAfterPooledInvocationRelease(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/chronos.yml", "id: chronos\nname: Chronos\n");
        write(dir, "skills/chronos/echo.yml", """
                name: Echo
                max-level: 1
                on-shift-right-click#delayed:
                  target: self
                  do:
                    - delay:
                        ticks: 10
                        do: [{ probe: true }]
                    - repeat:
                        times: 2
                        interval: 5t
                        do: [{ probe: true }]
                """);
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        com.aether.weave.plugin.runtime.primitives.ControlFlowEffects.registerAll(reg);
        AtomicInteger probeHits = new AtomicInteger(0);
        reg.registerEffect(
                com.aether.weave.api.spi.PrimitiveMetadata.simple(
                        com.aether.weave.api.spi.PrimitiveMetadata.Category.EFFECT, "probe", "test", true),
                (_, _) -> (ctx, targets) -> {
                    assertNotNull(ctx.actor(), "Frozen delayed context must retain actor after pool release");
                    assertNotNull(targets.singleEntity, "Snapshotted TargetSet must retain target after pool release");
                    return probeHits.incrementAndGet();
                });

        WeaveRegistrySnapshot snap = new WeaveCompiler(reg).compile(dir).snapshot();
        assertNotNull(snap);
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(2);
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, WeaveKey.of("chronos", "echo"),
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        WeavePlayerManager.Session session = new WeavePlayerManager.Session(st, new EntityTagContainer(snap.slots().tags()));

        Player stubPlayer = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (_, method, _) -> switch (method.getName()) {
                    case "isOnline" -> true;
                    case "getUniqueId" -> st.playerId();
                    case "getHealth" -> 20.0;
                    case "getFoodLevel" -> 20;
                    case "getFallDistance" -> 0.0f;
                    case "getActivePotionEffects" -> java.util.List.of();
                    case "getLocation" -> null;
                    default -> null;
                });
        java.util.List<Runnable> scheduled = new java.util.ArrayList<>();
        WeaveServices svc = new WeaveServices() {
            @Override
            public void scheduleEntityLater(org.bukkit.entity.Entity entity, long delayTicks, Runnable task) {
                scheduled.add(task);
            }
            @Override
            public void scheduleEntityLater(org.bukkit.entity.Entity entity, long delayTicks, Runnable task, Runnable retired) {
                scheduled.add(task);
            }
        };

        var bound = weave.behaviorsForTriggerSlot(snap.slots().triggers().slotOf("shift_right_click"))[0];
        TriggerPayload payload = new TriggerPayload(stubPlayer, "shift_right_click", null);
        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, CompiledPapiSlot.EMPTY_ARRAY, svc, _ -> session);
        TargetSet scratch = inv.scratchTargets();
        scratch.singleEntity = stubPlayer;
        try {
            assertEquals(1, bound.plan().effects()[0].execute(inv, scratch));
            assertEquals(1, bound.plan().effects()[1].execute(inv, scratch));
        } finally {
            // Reset scratch & release pooled frame BEFORE scheduled lambdas run!
            scratch.clear();
            inv.release();
        }
        assertEquals(3, scheduled.size(), "Expected 1 delay + 2 repeat scheduled callbacks");
        for (Runnable r : scheduled) r.run();
        assertEquals(3, probeHits.get(), "All delayed/repeated callbacks must execute safely after invocation release");
    }

    @Test
    void loomBoardStanceDisplayStripTagsAndCompiledConduitWorkEndToEnd(@TempDir Path dir) throws IOException {
        assertEquals(com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.ACTIONBAR,
                com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.parse("actionbar"));
        assertEquals(com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.BOSSBAR,
                com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.parse("bossbar"));
        assertEquals(com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.EXTERNAL,
                com.aether.weave.plugin.loom.CastingStanceManager.StanceDisplayMode.parse("external"));
        assertEquals("霜寒箭", com.aether.weave.plugin.ui.WeaveTextHelper.stripTags("<gradient:#38bdf8:#c084fc><b>霜寒箭</b></gradient>"));

        // Verify 5x5 Rune topology diagrams (normal vs HUB +1 reach) and 5x7 board minimap rendering
        var crossBase = com.aether.weave.plugin.loom.RuneItemService.renderTopologyDiagram(
                com.aether.weave.api.model.LoomModels.RuneTopology.CROSS, false);
        var crossHub = com.aether.weave.plugin.loom.RuneItemService.renderTopologyDiagram(
                com.aether.weave.api.model.LoomModels.RuneTopology.CROSS, true);
        assertEquals(5, crossBase.size());
        assertEquals(5, crossHub.size());
        assertTrue(crossBase.get(2).contains("◈"));
        assertFalse(crossBase.get(0).contains("▣"), "Normal CROSS reaches 1 cell (row 0 unlit)");
        assertTrue(crossHub.get(0).contains("▣"), "HUB-extended CROSS reaches 2 cells (row 0 lit)");
        var boardMap = com.aether.weave.plugin.loom.RuneItemService.renderBoardCoverageDiagram(
                new com.aether.weave.api.model.LoomModels.GridPos(2, 2),
                com.aether.weave.api.model.LoomModels.RuneTopology.CROSS.coveredPositions(
                        new com.aether.weave.api.model.LoomModels.GridPos(2, 2), 1),
                java.util.Set.of(new com.aether.weave.api.model.LoomModels.GridPos(2, 3)));
        assertEquals(5, boardMap.size());
        assertTrue(boardMap.get(2).contains("◈") && boardMap.get(2).contains("★") && boardMap.get(2).contains("▣"));

        write(dir, "disciplines/conduit.yml", "id: conduit\nname: Conduit\n");
        write(dir, "disciplines/kinetic.yml", "id: kinetic\nname: Kinetic\n");
        write(dir, "skills/conduit/bolt.yml", """
                name: Frost Bolt
                max-level: 3
                tags: [skill.active]
                on-slot-cast:
                  target: self
                  do: [{ probe: true }]
                """);
        write(dir, "skills/kinetic/spark.yml", """
                name: Ember Followup
                max-level: 3
                tags: [skill.active]
                on-slot-cast:
                  target: self
                  do: [{ probe: true }]
                """);
        write(dir, "conduits/relays.yml", """
                conduits:
                  cast_relay:
                    name: Cast Relay
                    trigger: on-cast
                    rarity: MASTERWORK
                    load-cost: 2
                    chance: 1.0
                    unlock: default
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        com.aether.weave.plugin.runtime.primitives.ControlFlowEffects.registerAll(reg);
        AtomicInteger probeHits = new AtomicInteger(0);
        reg.registerEffect(
                com.aether.weave.api.spi.PrimitiveMetadata.simple(
                        com.aether.weave.api.spi.PrimitiveMetadata.Category.EFFECT, "probe", "test", true),
                (_, _) -> (_, _) -> probeHits.incrementAndGet());

        WeaveRegistrySnapshot snap = new WeaveCompiler(reg).compile(dir).snapshot();
        assertNotNull(snap);

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setMasterLevel(10);
        st.setGlobalPoints(6);
        WeaveKey boltId = WeaveKey.of("conduit", "bolt");
        WeaveKey sparkId = WeaveKey.of("kinetic", "spark");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, boltId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, sparkId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        LearningTransactionEngine.syncAutoUnlockedConduits(snap, st);

        // Place bolt at (2,2), cast_relay RIGHT at (2,3), spark at (2,4)
        var board = com.aether.weave.api.model.LoomModels.LoomBoardSpec.EMPTY
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 2),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.form(boltId))
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 3),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.conduit(
                                WeaveKey.of("conduit", "cast_relay"), com.aether.weave.api.model.LoomModels.Direction.RIGHT))
                .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 4),
                        com.aether.weave.api.model.LoomModels.LoomPlacement.form(sparkId));
        var tx = LearningTransactionEngine.applyLoomBoard(snap, st, board, false);
        assertTrue(tx.result().success(), () -> tx.result().messageKey());

        CompiledPlayerWeave weave = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        var boltBound = weave.primaryActiveBehavior(boltId);
        assertNotNull(boltBound, "Active on-slot-cast Form must register in primaryActiveBehavior");
        assertEquals(2, boltBound.plan().effects().length, "Conduit must inject trigger_skill as second effect");

        java.util.List<WeaveKey> triggered = new java.util.ArrayList<>();
        WeaveServices svc = new WeaveServices() {
            @Override
            public int triggerSkill(Player actor, WeaveKey skillId, com.aether.weave.api.spi.StrandRuntime.InvocationContext parentCtx) {
                triggered.add(skillId);
                return 1;
            }
        };
        WeavePlayerManager.Session session = new WeavePlayerManager.Session(st, new EntityTagContainer(snap.slots().tags()));
        TriggerPayload payload = new TriggerPayload(null, "slot_cast", null);
        RuntimeInvocation inv = new RuntimeInvocation(payload, session, snap, boltBound, svc, _ -> session);
        assertEquals(1, boltBound.plan().effects()[0].execute(inv, new TargetSet()));
        assertEquals(1, boltBound.plan().effects()[1].execute(inv, new TargetSet()));
        assertEquals(1, probeHits.get());
        assertEquals(java.util.List.of(sparkId), triggered, "Directed cast_relay must trigger downstream Form spark");
    }

    @Test
    void worldFoldingConstantIfAndLazyTargetSetOptimizeHotPath(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/kinetic.yml", "id: kinetic\nname: Kinetic\n");
        write(dir, "skills/kinetic/world_folded.yml", """
                name: World Folded
                max-level: 1
                on-attack#nether_only:
                  when: ["world:boss_arena"]
                  do:
                    - if:
                        when: ["1"]
                        do: [{ probe: true }]
                        else: [{ cancel: true }]
                    - if:
                        when: ["0"]
                        do: [{ cancel: true }]
                        else: [{ probe: true }]
                """);

        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        com.aether.weave.plugin.runtime.primitives.BuiltinConditions.registerAll(reg);
        com.aether.weave.plugin.runtime.primitives.ControlFlowEffects.registerAll(reg);
        com.aether.weave.plugin.runtime.primitives.CombatEffects.registerAll(reg);
        AtomicInteger probeHits = new AtomicInteger(0);
        reg.registerEffect(
                com.aether.weave.api.spi.PrimitiveMetadata.simple(
                        com.aether.weave.api.spi.PrimitiveMetadata.Category.EFFECT, "probe", "test", true),
                (_, _) -> (_, _) -> probeHits.incrementAndGet());

        WeaveRegistrySnapshot snap = new WeaveCompiler(reg).compile(dir).snapshot();
        assertNotNull(snap);
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(2);
        WeaveKey skillId = WeaveKey.of("kinetic", "world_folded");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId,
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        int attackSlot = snap.slots().triggers().slotOf("attack");
        // In "world", world:boss_arena folds to ALWAYS_FALSE -> dead-eliminated from dispatchByTrigger!
        CompiledPlayerWeave wrongWorld = CompiledPlayerWeave.compile(snap, st.toView(), "world", 1L, reg, BehaviorPlanCompiler.Support.EMPTY);
        assertEquals(0, wrongWorld.behaviorsForTriggerSlot(attackSlot).length,
                "world:boss_arena must dead-eliminate behavior when compiled in 'world'");

        // In "boss_arena", world:boss_arena folds to ALWAYS_TRUE (when.length == 0), and constant if() branches inline directly
        CompiledPlayerWeave rightWorld = CompiledPlayerWeave.compile(snap, st.toView(), "boss_arena", 2L, reg, BehaviorPlanCompiler.Support.EMPTY);
        var behaviors = rightWorld.behaviorsForTriggerSlot(attackSlot);
        assertEquals(1, behaviors.length);
        var plan = behaviors[0].plan();
        assertNotNull(plan);
        assertEquals(0, plan.when().length, "world:boss_arena must fold away in matching world");
        assertEquals(2, plan.effects().length);
        assertFalse(plan.effects()[0] instanceof com.aether.weave.engine.runtime.CoreEffect.Branch,
                "Constant-true if must inline then-branch without Branch wrapper");
        assertFalse(plan.effects()[1] instanceof com.aether.weave.engine.runtime.CoreEffect.Branch,
                "Constant-false if must inline else-branch without Branch wrapper");

        // Verify TargetSet.setEntityLazy avoids eager getLocation() allocation until resolvedLocation() is queried
        AtomicInteger locCalls = new AtomicInteger(0);
        org.bukkit.Location stubLoc = new org.bukkit.Location(null, 1, 2, 3);
        org.bukkit.entity.LivingEntity mockMob = (org.bukkit.entity.LivingEntity) Proxy.newProxyInstance(
                org.bukkit.entity.LivingEntity.class.getClassLoader(),
                new Class<?>[]{org.bukkit.entity.LivingEntity.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getLocation" -> { locCalls.incrementAndGet(); yield stubLoc; }
                    case "getScoreboardTags" -> java.util.Set.of("aw_tag:state.marked.sunder");
                    default -> null;
                });
        TargetSet ts = new TargetSet();
        ts.setEntityLazy(mockMob);
        assertEquals(0, locCalls.get(), "setEntityLazy must not eagerly call getLocation()");
        assertSame(mockMob, ts.singleEntity);
        assertSame(stubLoc, ts.resolvedLocation());
        assertEquals(1, locCalls.get(), "resolvedLocation() must materialize location lazily once");
        assertSame(stubLoc, ts.resolvedLocation());
        assertEquals(1, locCalls.get(), "resolvedLocation() must cache materialized location");

        // Verify HostWeaveServices.hasEntityTag zero-alloc hierarchical matching on non-player mobs
        var services = new HostWeaveServices(
                null, null, null, null, null, null, null, null, null, null, null, null,
                new com.aether.weave.plugin.sandbox.CuePlayer(new com.aether.packet.fx.FxBudget(), null),
                null, () -> snap, () -> null);
        var exactSunder = snap.sunderTag();
        var parentMarked = com.aether.weave.api.spi.BoundValues.CompiledTag.compile("state.marked", -1, snap.runtimeRules().entityTagPrefix());
        var partialPrefix = com.aether.weave.api.spi.BoundValues.CompiledTag.compile("state.mark", -1, snap.runtimeRules().entityTagPrefix());
        assertTrue(services.hasEntityTag(mockMob, exactSunder));
        assertTrue(services.hasEntityTag(mockMob, parentMarked));
        assertFalse(services.hasEntityTag(mockMob, partialPrefix), "Partial prefix without '.' boundary must not match");
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }
}

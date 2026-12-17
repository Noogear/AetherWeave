package com.aether.weave.plugin.runtime;

import com.aether.math.bound.BoundNumber;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.FormulaBinder;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.combat.EntityTagService;
import com.aether.weave.plugin.combat.ShieldTokenTracker;
import com.aether.weave.plugin.content.FoldRegistryBootstrap;
import com.aether.weave.plugin.fold.FoldActionExecutor;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.mechanic.modifier.PaperEventModifiers;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerStatsAndPulseService;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import com.aether.weave.plugin.ui.WeaveTextHelper;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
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
                rules:
                  - id: cast
                    on: shift_right_click
                    do:
                      - heal: 1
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
            CompiledPlayerBrain brain = AetherFoldCompiler.compilePlayer(snap, st.toView(), "world", 1L, FoldCompileSupport.HEADLESS);

            assertFalse(hub.hasDemand(slot));
            hub.updatePlayerDemand(null, brain);
            assertEquals(1, hub.demandOf(slot));
            assertTrue(hub.hasDemand(slot));
            hub.updatePlayerDemand(brain, brain);
            assertEquals(1, hub.demandOf(slot));
            hub.updatePlayerDemand(brain, null);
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
        PlayerSession session = new PlayerSession(
                new ProfileState(UUID.randomUUID(), 1L), new EntityTagContainer(snap.slots().tags()));
        TriggerPayload payload = new TriggerPayload(null, "shift_right_click", null);

        AetherText.withPlaceholderBackend(backend, () -> {
            RuntimeInvocation first = RuntimeInvocation.acquire(payload, session, snap, slots, null, _ -> null);
            try {
                assertEquals(31.0, expr.eval(first.vars()), 1e-9);
                assertEquals(31.0, expr.eval(first.vars()), 1e-9);
                assertEquals(1, calls.get(), "PAPI slot must evaluate at most once per invocation");
            } finally {
                first.release();
            }

            RuntimeInvocation second = RuntimeInvocation.acquire(payload, session, snap, slots, null, _ -> null);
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
        PlayerSession session = new PlayerSession(state, new EntityTagContainer(snap.slots().tags()));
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
        assertEquals(8.72, PaperEventModifiers.scaleAbsorptionDamage(10.0, 4.0, ModifierOp.MUL, 0.68), 1e-9);
        assertEquals(2.04, PaperEventModifiers.scaleAbsorptionDamage(3.0, 4.0, ModifierOp.MUL, 0.68), 1e-9);
        assertEquals(10.0, PaperEventModifiers.scaleAbsorptionDamage(10.0, 0.0, ModifierOp.MUL, 0.5), 1e-9);
        assertEquals(12.5, ModifierOp.ADD.apply(10.0, 2.5), 1e-9);
        assertEquals(7.5, ModifierOp.SUB.apply(10.0, 2.5), 1e-9);
        assertEquals(3.0, ModifierOp.SET.apply(10.0, 3.0), 1e-9);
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

        PlayerSession session = new PlayerSession(
                new ProfileState(UUID.randomUUID(), 1L), new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);
        session.refreshResourceMax(snap);
        session.resourceValues()[manaSlot] = 50.0;
        session.resourceValues()[staminaSlot] = 50.0;

        session.pauseResourceRegen(manaSlot, 2000L, 10_000L);
        assertTrue(session.isResourceRegenPaused(manaSlot, 11_000L));
        assertFalse(session.isResourceRegenPaused(staminaSlot, 11_000L));

        PlayerStatsAndPulseService.regenerateResources(session, snap, 20L, 11_000L, 0L, 0L);
        assertEquals(50.0, session.resourceValues()[manaSlot], 1e-9, "Paused mana slot must not regenerate before expiry");
        assertEquals(58.0, session.resourceValues()[staminaSlot], 1e-9, "Unpaused stamina slot must regenerate normally");

        assertFalse(session.isResourceRegenPaused(manaSlot, 12_000L));
        PlayerStatsAndPulseService.regenerateResources(session, snap, 40L, 12_000L, 0L, 0L);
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
        FoldRegistry foldReg = new FoldRegistry();
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldReg, reg);
        WeaveRegistrySnapshot snap = new WeaveCompiler(reg, foldReg).compile(dir).snapshot();
        assertNotNull(snap);
        int manaSlot = snap.slots().resources().slotOf("mana");

        UUID playerId = UUID.randomUUID();
        ProfileState st = new ProfileState(playerId, 1L);
        PlayerSession session = new PlayerSession(st, new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);
        session.resourceValues()[manaSlot] = 50.0;

        PaperFoldCompileSupport support = new PaperFoldCompileSupport(snap, reg, foldReg, null, null, null);
        CompiledEffect absorbEff = (CompiledEffect) support.compileAtomicEffect(
                WeaveKey.of("arcane", "mana_shield"),
                "absorb_with_resource",
                Map.of("resource", "mana", "ratio", 2.0, "pause-regen", "2s",
                        "clear-tag", "state.mana_shield", "stop-toggle-if-empty", true),
                Map.of("level", 1.0));
        CompiledEffect boostEff = (CompiledEffect) support.compileAtomicEffect(
                "boost_projectile_by_resource",
                Map.of("resource", "mana", "max-cost", 20, "bonus-per-unit", 0.05),
                Map.of("level", 1.0));
        assertNotNull(absorbEff);
        assertNotNull(boostEff);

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

        TriggerPayload dmgPayload = new TriggerPayload(stubPlayer, "damaged", null);
        dmgPayload.eventDamage = 10.0;
        RuntimeInvocation inv1 = new RuntimeInvocation(dmgPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, testServices, _ -> session);
        assertEquals(1, absorbEff.execute(inv1, new TargetSet()));
        assertEquals(30.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(0.0, dmgPayload.eventDamage, 1e-9);
        assertTrue(session.isResourceRegenPaused(manaSlot, 11_000L));
        assertFalse(clearedTag.get());
        assertEquals(0, stoppedToggles.get());

        session.resourceValues()[manaSlot] = 10.0;
        dmgPayload.eventDamage = 10.0;
        RuntimeInvocation inv2 = new RuntimeInvocation(dmgPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, testServices, _ -> session);
        assertEquals(1, absorbEff.execute(inv2, new TargetSet()));
        assertEquals(0.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(5.0, dmgPayload.eventDamage, 1e-9);
        assertTrue(clearedTag.get());
        assertEquals(1, stoppedToggles.get());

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
        RuntimeInvocation inv3 = new RuntimeInvocation(bowPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, testServices, _ -> session);
        assertEquals(1, boostEff.execute(inv3, new TargetSet()));
        assertEquals(40.0, session.resourceValues()[manaSlot], 1e-9);
        assertEquals(15.0, arrowDamage[0], 1e-9);

        session.resourceValues()[manaSlot] = 4.0;
        arrowDamage[0] = 10.0;
        RuntimeInvocation inv4 = new RuntimeInvocation(bowPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, testServices, _ -> session);
        assertEquals(1, boostEff.execute(inv4, new TargetSet()));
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
                innerAttemptResult.set(ProgressionService.dispatchSkillXpGainGuarded(actor, triggerSlot, sinkRef.get(), 10.0));
            }
        });

        assertTrue(ProgressionService.dispatchSkillXpGainGuarded(null, 0, sinkRef.get(), 25.0));
        assertEquals(1, dispatched.get(), "Recursive skill_xp_gain dispatch must not re-enter");
        assertFalse(innerAttemptResult.get(), "Inner re-entrant call must return false");
        assertEquals(25.0, seenExp[0], 1e-9);
        assertEquals(25.0, seenDelta[0], 1e-9);

        assertTrue(ProgressionService.dispatchSkillXpGainGuarded(null, 0, sinkRef.get(), 12.0));
        assertEquals(2, dispatched.get());
    }

    @Test
    void shieldTokenTrackerRollLootExcludePassiveAndPrefChoiceWorkCorrectly(@TempDir Path dir) throws IOException {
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
                states:
                  mode:
                    scope: PLAYER
                    kind: INT
                    default: 0
                    ui:
                      kind: CHOICE
                      label: Mode
                      options:
                        - { value: 0, id: safe, label: Safe, min-level: 1 }
                        - { value: 1, id: air, label: Air, min-level: 1 }
                rules:
                  - id: steal
                    on: interact_entity
                    do:
                      - roll-loot: { pool: "gathering:pickpocket_bonus", direct: true, exclude-players: true, exclude-passive: true }
                  - id: temp_shield
                    on: damaged
                    when: ["pref:mode=safe"]
                    do:
                      - shield: { target: self, amount: 6, duration: 4s }
                """);
        FoldRegistry foldReg = new FoldRegistry();
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldReg, reg);

        var compiled = new WeaveCompiler(reg, foldReg).compile(dir);
        assertTrue(compiled.isSuccess(), () -> compiled.diagnostics().formatAll());
        WeaveRegistrySnapshot snap = compiled.snapshot();
        PaperFoldCompileSupport support = new PaperFoldCompileSupport(snap, reg, foldReg, null, null, null);

        UUID playerId = UUID.randomUUID();
        ProfileState st = new ProfileState(playerId, 1L);
        st.setGlobalPoints(5);
        WeaveKey skillId = WeaveKey.of("test", "guards");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        int dmgSlot = snap.slots().triggers().slotOf("damaged");
        CompiledPlayerBrain brainSafe = AetherFoldCompiler.compilePlayer(snap, st.toView(), "world", 1L, support);
        assertNotNull(brainSafe.triggerAt(dmgSlot), "pref:mode=safe should be active by default");

        // Fold-native ShieldAction backed by ShieldTokenTracker preserves pre-existing absorption
        PlayerSession session = new PlayerSession(st, new EntityTagContainer(snap.slots().tags()));
        double[] abs = {2.0};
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
            @Override public boolean isPassiveEntity(LivingEntity entity) { return passiveTarget[0]; }
            @Override public int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, org.bukkit.Location loc, boolean directInventory) {
                return lootRolls.incrementAndGet();
            }
            @Override public void scheduleEntityLater(org.bukkit.entity.Entity entity, long delayTicks, Runnable task, Runnable retired) {
                scheduledDelay[0] = delayTicks;
                scheduledDecay.set(task);
            }
        };

        try (ShieldTokenTracker shieldTracker = new ShieldTokenTracker()) {
            assertTrue(FoldActionExecutor.shield(svc, shieldTracker, stubPlayer, 6.0, 80));
            assertEquals(6.0, abs[0], 1e-9);
            assertEquals(80L, scheduledDelay[0], "4s shield duration must schedule 80-tick expiry");
            assertNotNull(scheduledDecay.get());
            scheduledDecay.get().run();
            assertEquals(2.0, abs[0], 1e-9, "Expiring weave shield must preserve pre-existing 2.0 golden-apple absorption");
        }

        CompiledEffect lootEff = (CompiledEffect) support.compileAtomicEffect(
                "roll_loot",
                Map.of("pool", "gathering:pickpocket_bonus", "direct", true, "exclude-players", true, "exclude-passive", true),
                Map.of("level", 1.0));
        assertNotNull(lootEff);
        LivingEntity stubMob = (LivingEntity) Proxy.newProxyInstance(
                LivingEntity.class.getClassLoader(), new Class<?>[]{LivingEntity.class},
                (_, method, _) -> "getLocation".equals(method.getName()) ? null : null);
        TriggerPayload stealPayload = new TriggerPayload(stubPlayer, "interact_entity", null);
        stealPayload.primaryEntity = stubMob;
        passiveTarget[0] = true;
        RuntimeInvocation stealPassive = new RuntimeInvocation(stealPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, svc, _ -> session);
        assertEquals(0, lootEff.execute(stealPassive, new TargetSet()));
        assertEquals(0, lootRolls.get(), "Passive mob must be skipped when exclude-passive=true");

        passiveTarget[0] = false;
        RuntimeInvocation stealHostile = new RuntimeInvocation(stealPayload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, svc, _ -> session);
        assertEquals(1, lootEff.execute(stealHostile, new TargetSet()));
        assertEquals(1, lootRolls.get(), "Hostile mob must roll loot when exclude-passive=true");

        var oldSp = st.skills().get(skillId);
        st.skills().put(skillId, new SkillProgress(
                oldSp.skillId(), oldSp.learnedLevel(), oldSp.masteryXp(), oldSp.masteryLevel(), oldSp.equipped(),
                oldSp.socketedAugments(), Map.of("mode", "air"), oldSp.counters(), oldSp.refundReceipt(), oldSp.unlockedAtMs()));
        CompiledPlayerBrain brainAir = AetherFoldCompiler.compilePlayer(snap, st.toView(), "world", 2L, support);
        assertNull(brainAir.triggerAt(dmgSlot), "pref:mode=safe must be dead-eliminated when mode=air");
        assertTrue(brainAir.report().deadRulesPruned() >= 1);
    }

    @Test
    void frozenInvocationAndTargetSnapshotRemainSafeAfterPoolRelease(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/chronos.yml", "id: chronos\nname: Chronos\n");
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        PlayerSession session = new PlayerSession(st, new EntityTagContainer(snap.slots().tags()));

        Player stubPlayer = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (_, method, _) -> switch (method.getName()) {
                    case "isOnline" -> true;
                    case "getUniqueId" -> st.playerId();
                    case "getHealth" -> 20.0;
                    case "getFoodLevel" -> 20;
                    case "getFallDistance" -> 0.0f;
                    case "getActivePotionEffects" -> List.of();
                    default -> null;
                });

        TriggerPayload payload = new TriggerPayload(stubPlayer, "shift_right_click", null);
        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, null, _ -> session);
        TargetSet scratch = inv.scratchTargets();
        scratch.singleEntity = stubPlayer;
        InvocationContext frozen;
        TargetSet snapshotTargets;
        try {
            frozen = inv.fork(payload.triggerKey, payload.primaryEntity, payload.origin, true);
            snapshotTargets = scratch.snapshot();
        } finally {
            scratch.clear();
            inv.release();
        }
        assertSame(stubPlayer, frozen.actor(), "Frozen invocation must retain actor after pool release");
        assertSame(stubPlayer, snapshotTargets.singleEntity, "Snapshotted TargetSet must retain target after pool release");
    }

    @Test
    void loomBoardStanceDisplayStripTagsAndConduitSignalLoweringWorkEndToEnd(@TempDir Path dir) throws IOException {
        assertEquals(CastingStanceManager.StanceDisplayMode.ACTIONBAR, CastingStanceManager.StanceDisplayMode.parse("actionbar"));
        assertEquals(CastingStanceManager.StanceDisplayMode.BOSSBAR, CastingStanceManager.StanceDisplayMode.parse("bossbar"));
        assertEquals(CastingStanceManager.StanceDisplayMode.EXTERNAL, CastingStanceManager.StanceDisplayMode.parse("external"));
        assertEquals("霜寒箭", WeaveTextHelper.stripTags("<gradient:#38bdf8:#c084fc><b>霜寒箭</b></gradient>"));

        var crossBase = RuneItemService.renderTopologyDiagram(LoomModels.RuneTopology.CROSS, false);
        var crossHub = RuneItemService.renderTopologyDiagram(LoomModels.RuneTopology.CROSS, true);
        assertEquals(5, crossBase.size());
        assertEquals(5, crossHub.size());
        assertTrue(crossBase.get(2).contains("◈"));
        assertFalse(crossBase.get(0).contains("▣"), "Normal CROSS reaches 1 cell (row 0 unlit)");
        assertTrue(crossHub.get(0).contains("▣"), "HUB-extended CROSS reaches 2 cells (row 0 lit)");
        var boardMap = RuneItemService.renderBoardCoverageDiagram(
                new LoomModels.GridPos(2, 2),
                LoomModels.RuneTopology.CROSS.coveredPositions(new LoomModels.GridPos(2, 2), 1),
                Set.of(new LoomModels.GridPos(2, 3)));
        assertEquals(5, boardMap.size());
        assertTrue(boardMap.get(2).contains("◈") && boardMap.get(2).contains("★") && boardMap.get(2).contains("▣"));

        write(dir, "disciplines/conduit.yml", "id: conduit\nname: Conduit\n");
        write(dir, "disciplines/kinetic.yml", "id: kinetic\nname: Kinetic\n");
        write(dir, "skills/conduit/bolt.yml", """
                name: Frost Bolt
                max-level: 3
                tags: [skill.active]
                rules:
                  - id: cast
                    on: slot_cast
                    do:
                      - damage: { target: victim, amount: "6" }
                """);
        write(dir, "skills/kinetic/spark.yml", """
                name: Ember Followup
                max-level: 3
                tags: [skill.active]
                rules:
                  - id: cast
                    on: slot_cast
                    do:
                      - damage: { target: victim, amount: "4" }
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

        FoldRegistry foldReg = new FoldRegistry();
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldReg, reg);
        WeaveRegistrySnapshot snap = new WeaveCompiler(reg, foldReg).compile(dir).snapshot();
        assertNotNull(snap);

        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setMasterLevel(10);
        st.setGlobalPoints(6);
        WeaveKey boltId = WeaveKey.of("conduit", "bolt");
        WeaveKey sparkId = WeaveKey.of("kinetic", "spark");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, boltId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, sparkId, LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());
        LearningTransactionEngine.syncAutoUnlockedConduits(snap, st);

        var board = LoomModels.LoomBoardSpec.EMPTY
                .withPlacement(new LoomModels.GridPos(2, 2), LoomModels.LoomPlacement.form(boltId))
                .withPlacement(new LoomModels.GridPos(2, 3), LoomModels.LoomPlacement.conduit(WeaveKey.of("conduit", "cast_relay"), LoomModels.Direction.RIGHT))
                .withPlacement(new LoomModels.GridPos(2, 4), LoomModels.LoomPlacement.form(sparkId));
        var tx = LearningTransactionEngine.applyLoomBoard(snap, st, board, false);
        assertTrue(tx.result().success(), () -> tx.result().messageKey());

        PaperFoldCompileSupport support = new PaperFoldCompileSupport(snap, reg, foldReg, null, null, null);
        CompiledPlayerBrain brain = AetherFoldCompiler.compilePlayer(snap, st.toView(), "world", 1L, support);
        assertNotNull(brain.directSkillCast(boltId), "Active on-slot-cast Form must register in directSkillCasts");
        assertNotNull(brain.directSkillCast(sparkId));
        assertTrue(brain.report().conduitSignalsLowered() >= 1, "Directed cast_relay must lower into a native AetherFold Signal");
    }

    @Test
    void worldFoldingBitmaskAndLazyTargetSetOptimizeHotPath(@TempDir Path dir) throws IOException {
        write(dir, "disciplines/kinetic.yml", "id: kinetic\nname: Kinetic\n");
        write(dir, "skills/kinetic/world_folded.yml", """
                name: World Folded
                max-level: 1
                rules:
                  - id: nether_only
                    on: attack
                    when:
                      - "world:boss_arena"
                      - "holding:#swords"
                      - "sneaking"
                    do:
                      - damage: { target: victim, amount: "8 + level * 2" }
                """);

        FoldRegistry foldReg = new FoldRegistry();
        DefaultStrandRegistry reg = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldReg, reg);
        WeaveRegistrySnapshot snap = new WeaveCompiler(reg, foldReg).compile(dir).snapshot();
        assertNotNull(snap);
        ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
        st.setGlobalPoints(2);
        WeaveKey skillId = WeaveKey.of("kinetic", "world_folded");
        assertTrue(LearningTransactionEngine.learnOrUpgrade(snap, st, skillId,
                LearningTransactionEngine.GateChecks.ALLOW_ALL, 1L).result().success());

        PaperFoldCompileSupport support = new PaperFoldCompileSupport(snap, reg, foldReg, null, null, null);
        int attackSlot = snap.slots().triggers().slotOf("attack");

        CompiledPlayerBrain wrongWorld = AetherFoldCompiler.compilePlayer(snap, st.toView(), "world", 1L, support);
        assertNull(wrongWorld.triggerAt(attackSlot),
                "world:boss_arena must dead-eliminate rule when compiled in 'world'");
        assertTrue(wrongWorld.report().deadRulesPruned() >= 1);

        CompiledPlayerBrain rightWorld = AetherFoldCompiler.compilePlayer(snap, st.toView(), "boss_arena", 2L, support);
        assertNotNull(rightWorld.triggerAt(attackSlot));
        assertTrue(rightWorld.report().staticPredicatesFolded() >= 1);
        assertTrue(rightWorld.report().bitmaskPredicatesCompressed() >= 1);

        AtomicInteger locCalls = new AtomicInteger(0);
        org.bukkit.Location stubLoc = new org.bukkit.Location(null, 1, 2, 3);
        LivingEntity mockMob = (LivingEntity) Proxy.newProxyInstance(
                LivingEntity.class.getClassLoader(),
                new Class<?>[]{LivingEntity.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getLocation" -> { locCalls.incrementAndGet(); yield stubLoc; }
                    case "getScoreboardTags" -> Set.of("aw_tag:state.marked.sunder");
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

        var entityTags = new EntityTagService(null, _ -> null, () -> snap);
        var exactSunder = snap.sunderTag();
        var parentMarked = CompiledTag.compile("state.marked", -1, snap.runtimeRules().entityTagPrefix());
        var partialPrefix = CompiledTag.compile("state.mark", -1, snap.runtimeRules().entityTagPrefix());
        assertTrue(entityTags.hasEntityTag(mockMob, exactSunder));
        assertTrue(entityTags.hasEntityTag(mockMob, parentMarked));
        assertFalse(entityTags.hasEntityTag(mockMob, partialPrefix), "Partial prefix without '.' boundary must not match");
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }
}

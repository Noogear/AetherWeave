package com.aether.weave.plugin.runtime;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.runtime.scheduler.OwnerPulseCoordinator;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.stat.AttributeSyncService;
import com.aether.runtime.stat.StatAggregator;
import com.aether.runtime.stat.StatOperation;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.runtime.tx.TransactionGate;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.runtime.PlayerSessionFence;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Coordinates player persistent {@link ProfileState} and derived {@link CompiledPlayerWeave}
 * snapshots with {@link PlayerSessionFence}, {@link AttributeSyncService}, {@link OwnerPulseCoordinator},
 * {@link WeaveProjectionProvider}, and {@link HudCompositor} — strictly Folia entity-thread safe.
 */
public final class WeavePlayerManager implements Listener, AutoCloseable {

    public static final class Session {
        private final ProfileState state;
        private final EntityTagContainer tags;
        private final AtomicReference<CompiledPlayerWeave> compiled = new AtomicReference<>();
        private final AtomicLong tickCounter = new AtomicLong(0L);
        private double[] resourceValues = new double[0];
        private long[] resourceRegenPausedUntilMs = new long[0];
        private volatile double[] statValues = new double[0];
        private volatile double[] resourceMaxValues = new double[0];
        private volatile double[] resourceSnapshot = new double[0];
        private volatile @Nullable PlayerWeaveView viewSnapshot;
        private volatile int cachedCapUsed;
        private volatile int cachedCapMax;
        private volatile boolean advSyncPending;
        private volatile long lastAdvSyncTick;

        Session(ProfileState state, EntityTagContainer tags) {
            this.state = state;
            this.tags = tags;
        }

        public ProfileState state() { return state; }
        public EntityTagContainer tags() { return tags; }
        public @Nullable CompiledPlayerWeave compiled() { return compiled.get(); }
        public double[] statValues() { return statValues; }
        /** Entity-thread dense mutable resource slot array (zero HashMap lookups during combat/casts). */
        public double[] resourceValues() { return resourceValues; }
        public long[] resourceRegenPausedUntilMs() { return resourceRegenPausedUntilMs; }
        public double[] resourceMaxValues() { return resourceMaxValues; }

        public void pauseResourceRegen(int slot, long durationMs) {
            pauseResourceRegen(slot, durationMs, System.currentTimeMillis());
        }

        public void pauseResourceRegen(int slot, long durationMs, long nowMs) {
            if (slot < 0 || durationMs <= 0L) return;
            if (slot >= resourceRegenPausedUntilMs.length) {
                resourceRegenPausedUntilMs = Arrays.copyOf(resourceRegenPausedUntilMs, Math.max(slot + 1, resourceValues.length));
            }
            long until = nowMs + durationMs;
            if (until > resourceRegenPausedUntilMs[slot]) {
                resourceRegenPausedUntilMs[slot] = until;
            }
        }

        public boolean isResourceRegenPaused(int slot, long nowMs) {
            return slot >= 0 && slot < resourceRegenPausedUntilMs.length && nowMs < resourceRegenPausedUntilMs[slot];
        }
        public long currentTick() { return tickCounter.get(); }
        public int cachedCapUsed() { return cachedCapUsed; }
        public int cachedCapMax() { return cachedCapMax; }

        /** Thread-safe immutable snapshot safe to read from async PlaceholderAPI threads. */
        public PlayerWeaveView viewSnapshot() {
            PlayerWeaveView snap = this.viewSnapshot;
            return snap != null ? snap : state.toView();
        }

        /** Lock-free async-safe resource balance lookup by dense slot index. */
        public double resourceValueAt(int slot) {
            double[] snap = this.resourceSnapshot;
            return (slot >= 0 && slot < snap.length) ? snap[slot] : 0.0;
        }

        public double resourceMax(int slot, WeaveRegistrySnapshot snap) {
            double[] cache = this.resourceMaxValues;
            if (slot >= 0 && slot < cache.length) return cache[slot];
            return snap.evalResourceMax(slot, state.masterLevel(), statValues);
        }

        public void loadResourcesFromState(WeaveRegistrySnapshot snap) {
            ResourceDefinition[] defs = snap.resourcesBySlot();
            double[] next = new double[defs.length];
            int masterLv = state.masterLevel();
            double[] stats = this.statValues;
            for (int i = 0; i < defs.length; i++) {
                ResourceDefinition r = defs[i];
                if (r == null) continue;
                Double stored = state.resources().get(r.id());
                if (stored != null) {
                    next[i] = stored;
                } else {
                    double init = r.startFull() ? snap.evalResourceMax(i, masterLv, stats) : 0.0;
                    state.resources().put(r.id(), init);
                    next[i] = init;
                }
            }
            this.resourceValues = next;
            long[] prevPaused = this.resourceRegenPausedUntilMs;
            long[] nextPaused = new long[defs.length];
            System.arraycopy(prevPaused, 0, nextPaused, 0, Math.min(prevPaused.length, nextPaused.length));
            this.resourceRegenPausedUntilMs = nextPaused;
            this.resourceSnapshot = next.clone();
        }

        public void syncResourcesToState(@Nullable WeaveRegistrySnapshot snap) {
            if (snap == null) return;
            ResourceDefinition[] defs = snap.resourcesBySlot();
            double[] vals = this.resourceValues;
            int len = Math.min(defs.length, vals.length);
            for (int i = 0; i < len; i++) {
                ResourceDefinition r = defs[i];
                if (r != null) state.resources().put(r.id(), vals[i]);
            }
        }

        PlayerWeaveView refreshViewSnapshot(WeaveRegistrySnapshot snap) {
            syncResourcesToState(snap);
            PlayerWeaveView view = state.toView();
            this.viewSnapshot = view;
            this.cachedCapUsed = LearningTransactionEngine.usedCapacity(snap, state, null);
            this.cachedCapMax = LearningTransactionEngine.maxCapacity(snap, state, null);
            this.resourceSnapshot = this.resourceValues.clone();
            return view;
        }

        public void refreshResourceSnapshot() {
            this.resourceSnapshot = this.resourceValues.clone();
        }

        void refreshResourceMax(WeaveRegistrySnapshot snap) {
            int count = snap.resourcesBySlot().length;
            double[] next = new double[count];
            int masterLv = state.masterLevel();
            double[] stats = this.statValues;
            for (int i = 0; i < count; i++) {
                next[i] = snap.evalResourceMax(i, masterLv, stats);
            }
            this.resourceMaxValues = next;
        }
    }

    private final WeaveStorage storage;
    private final PlayerSessionFence claimFence = new PlayerSessionFence();
    private final AttributeSyncService attributeSync = new AttributeSyncService("aetherweave");
    private final OwnerPulseCoordinator pulseCoordinator;
    private final TransactionGate txGate = new TransactionGate();
    private final AetherScheduler scheduler;
    private final HudCompositor hud;
    private final WeaveProjectionProvider advTracker;
    private WeaveAdvancementSignals advancementSignals;

    public void setAdvancementSignals(WeaveAdvancementSignals signals) {
        advancementSignals = signals;
    }
    private final StrandRegistry strandRegistry;
    private final Supplier<BehaviorPlanCompiler.Support> compileSupportSupplier;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final Consumer<UUID> onUiRefresh;
    private final Consumer<UUID> onUiForget;
    private final Logger logger;

    private static final ThreadLocal<Boolean> IN_XP_GAIN_DISPATCH = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @FunctionalInterface
    public interface ToggleCleanupHook {
        void stopUnequipped(Player player, Session session, @Nullable CompiledPlayerWeave prevWeave, @Nullable CompiledPlayerWeave nextWeave);
    }

    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, WeaveKey> recentAspects = new ConcurrentHashMap<>();
    private final AtomicLong buildGen = new AtomicLong(0L);
    private volatile @Nullable BiConsumer<Player, Session> pulseHook;
    private volatile @Nullable Consumer<Player> unloadHook;
    private volatile @Nullable BiConsumer<Player, String> lifecycleHook;
    private volatile @Nullable TriggerSink skillXpGainSink;
    private volatile @Nullable BiConsumer<@Nullable CompiledPlayerWeave, @Nullable CompiledPlayerWeave> compiledChangeHook;
    private volatile @Nullable Predicate<UUID> combatCheckHook;
    private volatile @Nullable Consumer<UUID> rewindClearHook;
    private volatile @Nullable ToggleCleanupHook toggleCleanupHook;

    public WeavePlayerManager(
            WeaveStorage storage,
            AetherScheduler scheduler,
            HudCompositor hud,
            WeaveProjectionProvider advTracker,
            StrandRegistry strandRegistry,
            Supplier<BehaviorPlanCompiler.Support> compileSupportSupplier,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier,
            Consumer<UUID> onUiRefresh,
            Consumer<UUID> onUiForget,
            Logger logger
    ) {
        this.storage = storage;
        this.scheduler = scheduler;
        this.hud = hud;
        this.advTracker = advTracker;
        this.strandRegistry = strandRegistry;
        this.compileSupportSupplier = compileSupportSupplier;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        this.onUiRefresh = onUiRefresh;
        this.onUiForget = onUiForget;
        this.logger = logger;
        WeaveRegistrySnapshot initial = snapshotSupplier != null ? snapshotSupplier.get() : null;
        long period = initial != null ? initial.runtimeRules().pulsePeriodTicks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.pulsePeriodTicks();
        this.pulseCoordinator = new OwnerPulseCoordinator(scheduler, period);
    }

    /** Optional per-player pulse callback executed on the owning Folia entity thread (zero extra tasks). */
    public void setPulseHook(@Nullable BiConsumer<Player, Session> pulseHook) {
        this.pulseHook = pulseHook;
    }

    /** Optional cleanup hook invoked before the player's session is removed on disconnect. */
    public void setUnloadHook(@Nullable Consumer<Player> unloadHook) {
        this.unloadHook = unloadHook;
    }

    /** Optional lifecycle hook receiving {@code learn}/{@code upgrade}/{@code unlearn}/{@code equip}/{@code unequip}/{@code respawn}. */
    public void setLifecycleHook(@Nullable BiConsumer<Player, String> lifecycleHook) {
        this.lifecycleHook = lifecycleHook;
    }

    /** Notifies listeners (e.g. {@link EventSubscriptionHub}) whenever an online player's compiled trigger bitset changes. */
    public void setCompiledChangeHook(@Nullable BiConsumer<@Nullable CompiledPlayerWeave, @Nullable CompiledPlayerWeave> hook) {
        this.compiledChangeHook = hook;
    }

    public void setCombatCheckHook(@Nullable Predicate<UUID> hook) {
        this.combatCheckHook = hook;
    }

    public void setRewindClearHook(@Nullable Consumer<UUID> hook) {
        this.rewindClearHook = hook;
    }

    public void setToggleCleanupHook(@Nullable ToggleCleanupHook hook) {
        this.toggleCleanupHook = hook;
    }

    /** Optional reactive sink receiving {@code skill_xp_gain} after {@link #grantDisciplineXp} settles. */
    public void setSkillXpGainSink(@Nullable TriggerSink sink) {
        this.skillXpGainSink = sink;
    }

    private void fireLifecycle(@Nullable Player player, String phase) {
        if (player == null || !player.isOnline()) return;
        BiConsumer<Player, String> lh = lifecycleHook;
        if (lh != null) lh.accept(player, phase);
    }

    public void markDirty(UUID playerId, int dirtyMask) {
        if (dirtyMask != 0) {
            storage.markDirty(playerId, dirtyMask);
        }
    }

    public void syncAdvancements(Player player, boolean showToasts) {
        Session session = sessions.get(player.getUniqueId());
        if (session != null && player.isOnline()) {
            advTracker.syncPlayer(player, showToasts);
        }
    }

    public boolean hasAugmentDiscount(WeaveRegistrySnapshot snap, ProfileState state) {
        return LearningTransactionEngine.hasSynergyTag(snap, state, snap.augmentDiscountTag());
    }

    public void loadOnlinePlayer(Player player) {
        UUID pid = player.getUniqueId();
        PlayerSessionFence.Claim claim = claimFence.claim(pid);
        claim.waitBeforeLoad()
                .thenCompose(_ -> storage.loadAsync(pid, claim.epoch()))
                .whenComplete((state, err) -> {
                    if (err != null) {
                        claimFence.invalidate(pid, claim.epoch());
                        logger.error("Failed loading AetherWeave profile for {}", pid, err);
                        return;
                    }
                    if (!claimFence.isCurrent(pid, claim.epoch())) return;
                    scheduler.runForEntity(player, () -> {
                        if (!player.isOnline() || !claimFence.isCurrent(pid, claim.epoch())) {
                            claimFence.invalidate(pid, claim.epoch());
                            return;
                        }
                        WeaveRegistrySnapshot snap = snapshotSupplier.get();
                        boolean isNewPlayer = state.version() == 0L && state.disciplines().isEmpty() && state.skills().isEmpty();
                        if (isNewPlayer && state.globalPoints() == 0) {
                            state.setGlobalPoints(2);
                            storage.markDirty(pid, ProfileState.DIRTY_PLAYER);
                        }
                        var autoAugs = LearningTransactionEngine.syncAutoUnlockedAugments(snap, state);
                        var autoConduits = LearningTransactionEngine.syncAutoUnlockedConduits(snap, state);
                        if (!autoAugs.isEmpty() || !autoConduits.isEmpty()) {
                            storage.markDirty(pid, ProfileState.DIRTY_AUGMENTS);
                        }
                        Session session = new Session(state, new EntityTagContainer(snap.slots().tags()));
                        session.loadResourcesFromState(snap);
                        sessions.put(pid, session);
                        rebuildPlayer(player, session, snap, false);
                        if (advancementSignals != null) advancementSignals.scan(player);
                        if (isNewPlayer) {
                            scheduler.runForEntityLater(player, () -> {
                                if (player.isOnline()) {
                                    messagesSupplier.get().send(player, "cmd.welcome-hint");
                                }
                            }, null, 40L);
                        }
                    }, () -> claimFence.invalidate(pid, claim.epoch()));
                });
    }

    public void unloadPlayer(Player player) {
        UUID pid = player.getUniqueId();
        pulseCoordinator.stop(pid);
        Consumer<Player> uh = unloadHook;
        if (uh != null) {
            try {
                uh.accept(player);
            } catch (Throwable ex) {
                logger.warn("Unload hook failed for {}", pid, ex);
            }
        }
        hud.clearPlayer(player);
        attributeSync.clearPlayer(player);
        advTracker.forgetPlayer(pid);
        onUiForget.accept(pid);
        Session session = sessions.remove(pid);
        if (session == null) {
            claimFence.invalidate(pid);
            return;
        }
        CompiledPlayerWeave prevCompiled = session.compiled.getAndSet(null);
        var cch = this.compiledChangeHook;
        if (cch != null && prevCompiled != null) cch.accept(prevCompiled, null);
        session.syncResourcesToState(snapshotSupplier.get());
        session.state().purgeSessionTempSkills();
        int mask = storage.removeDirtyMask(pid) | ProfileState.DIRTY_PLAYER;
        WeaveStorage.FlushSnapshot snap = storage.captureSnapshot(session.state(), mask, session.currentTick());
        CompletableFuture<Void> save = storage.writeSnapshotsAsync(List.of(snap))
                .thenAccept(ok -> {
                    if (Boolean.TRUE.equals(ok)) {
                        storage.acknowledgeCommitted(session.state(), snap);
                    }
                });
        claimFence.release(pid, session.state().sessionEpoch(), save);
    }

    public void rebuildAllOnline(WeaveRegistrySnapshot snapshot) {
        pulseCoordinator.setPeriodTicks(snapshot.runtimeRules().pulsePeriodTicks());
        for (Player player : Bukkit.getOnlinePlayers()) {
            Session session = sessions.get(player.getUniqueId());
            if (session == null) continue;
            scheduler.runForEntity(player, () -> {
                if (!player.isOnline()) return;
                session.syncResourcesToState(snapshotSupplier.get());
                session.tags().reindex(snapshot.slots().tags());
                session.loadResourcesFromState(snapshot);
                rebuildPlayer(player, session, snapshot, false);
                onUiRefresh.accept(player.getUniqueId());
            }, null);
        }
    }

    public void rebuildPlayer(Player player, Session session, WeaveRegistrySnapshot snapshot, boolean showAdvToasts) {
        long gen = buildGen.incrementAndGet();
        long attrGen = attributeSync.nextGeneration(player.getUniqueId());
        PlayerWeaveView view = session.refreshViewSnapshot(snapshot);
        CompiledPlayerWeave compiled = CompiledPlayerWeave.compile(
                snapshot, view, player.getWorld().getName(), gen, strandRegistry, compileSupportSupplier.get());
        CompiledPlayerWeave prevCompiled = session.compiled.getAndSet(compiled);
        var cch = this.compiledChangeHook;
        if (cch != null) cch.accept(prevCompiled, compiled);

        session.state().statAggregator().setPassiveModifiers(compiled.passiveStatModifiers());
        double[] nextStats = computeStats(session, snapshot, session.currentTick());
        session.statValues = nextStats;
        session.refreshResourceMax(snapshot);
        syncAttributes(player, attrGen, snapshot, compiled, nextStats);
        advTracker.syncPlayer(player, showAdvToasts);
        session.advSyncPending = false;
        session.lastAdvSyncTick = session.currentTick();

        boolean needsPulse = compiled.needsPulseTask()
                || session.tags().hasTimedTags()
                || session.state().statAggregator().hasTimedModifiers()
                || session.state().stateStore().hasTimedEntries()
                || session.advSyncPending
                || !snapshot.resources().isEmpty()
                || hud.isIdleActionBarEnabled()
                || hud.hasActiveOverlays(player.getUniqueId());
        pulseCoordinator.updateDemand(player, needsPulse, p -> onPulseTick(p, session));
    }

    private void onPulseTick(Player player, Session session) {
        long tick = session.tickCounter.addAndGet(pulseCoordinator.periodTicks());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null) return;
        long startNs = System.nanoTime();
        long budgetNs = snap.settings().pulseTickBudgetMicros() * 1000L;

        // 1. Purge expired temp skills
        if (session.state().purgeExpiredTempSkills(System.currentTimeMillis())) {
            rebuildPlayer(player, session, snap, false);
            return;
        }
        // 2. Purge expired timed tags, state entries & stat modifiers
        session.tags().purgeExpired(tick);
        session.state().stateStore().purgeExpired(tick);
        if (session.state().statAggregator().purgeExpired(tick)) {
            double[] nextStats = computeStats(session, snap, tick);
            session.statValues = nextStats;
            session.refreshResourceMax(snap);
            syncAttributes(player, attributeSync.nextGeneration(player.getUniqueId()), snap, session.compiled(), nextStats);
        }
        // 3. Resource regeneration using AOT-bound formulas (honoring per-slot regen pause timestamps)
        regenerateResources(session, snap, tick, System.currentTimeMillis(), startNs, budgetNs);
        // 4. Unified runtime pulse (conditional history rewind recording, periodic & toggle skills)
        BiConsumer<Player, Session> ph = pulseHook;
        if (ph != null && System.nanoTime() - startNs <= budgetNs) {
            ph.accept(player, session);
        }
        // 5. Debounced packet advancement sync for non-levelup XP updates
        if (session.advSyncPending && (tick - session.lastAdvSyncTick) >= snap.runtimeRules().advSyncDebounceTicks()
                && System.nanoTime() - startNs <= budgetNs) {
            session.advSyncPending = false;
            session.lastAdvSyncTick = tick;
            advTracker.syncPlayer(player, false);
        }
        // 6. Priority HUD tick
        hud.tickPlayer(player, snap, session, messagesSupplier.get());
    }

    /** Regenerates all due non-paused resource slots for {@code session}; exposed package-private for unit tests. */
    static boolean regenerateResources(
            Session session,
            WeaveRegistrySnapshot snap,
            long tick,
            long nowMs,
            long startNs,
            long budgetNs
    ) {
        ResourceDefinition[] resArr = snap.resourcesBySlot();
        double[] resVals = session.resourceValues;
        if (resVals.length != resArr.length) {
            session.loadResourcesFromState(snap);
            resVals = session.resourceValues;
        }
        int masterLv = session.state().masterLevel();
        double[] stats = session.statValues;
        boolean resChanged = false;
        for (int i = 0; i < resArr.length; i++) {
            ResourceDefinition r = resArr[i];
            if (r == null || tick % r.regenIntervalTicks() != 0L) continue;
            if (session.isResourceRegenPaused(i, nowMs)) continue;
            double max = session.resourceMax(i, snap);
            double regen = snap.evalResourceRegen(i, masterLv, stats);
            double cur = resVals[i];
            if (cur < max) {
                resVals[i] = Math.min(max, cur + regen);
                resChanged = true;
            }
            if (budgetNs > 0L && System.nanoTime() - startNs > budgetNs) break;
        }
        if (resChanged) {
            session.refreshResourceSnapshot();
        }
        return resChanged;
    }

    public void applyTimedStat(Player player, String sourceId, int statSlot, StatOperation operation, double amount, long durationTicks) {
        Session session = sessions.get(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null || statSlot < 0 || durationTicks <= 0L) return;
        StatOperation op = operation != null ? operation : StatOperation.ADD_FLAT;
        long tick = session.currentTick();
        session.state().statAggregator().applyTimed(new StatAggregator.StatModifier(
                sourceId, statSlot, op, amount, 1, 1, StatAggregator.StackingPolicy.REFRESH, tick + durationTicks
        ), tick);
        double[] nextStats = computeStats(session, snap, tick);
        session.statValues = nextStats;
        session.refreshResourceMax(snap);
        if (player.isOnline()) {
            syncAttributes(player, attributeSync.nextGeneration(player.getUniqueId()), snap, session.compiled(), nextStats);
        }
    }

    private static double[] computeStats(Session session, WeaveRegistrySnapshot snap, long tick) {
        var slots = snap.slots();
        return session.state().statAggregator().compute(slots.statBaseValues(), slots.statMinValues(), slots.statMaxValues(), tick);
    }

    private void syncAttributes(
            Player player,
            long generation,
            WeaveRegistrySnapshot snapshot,
            @Nullable CompiledPlayerWeave weave,
            double[] statValues
    ) {
        attributeSync.sync(player, generation, out -> {
            if (weave != null) {
                for (CompiledPlayerWeave.AttributeDelta delta : weave.passiveAttributes()) {
                    out.add(delta.modifierKey(), delta.attributeId(), delta.operation(), delta.amount());
                }
            }
            IndexTable statTable = snapshot.slots().stats();
            for (int i = 0; i < statTable.size() && i < statValues.length; i++) {
                StatDefinition def = snapshot.stats().get(statTable.keyAt(i));
                if (def == null || def.vanillaAttribute() == null || def.vanillaAttribute().isBlank()) continue;
                out.add("stat_" + def.id(), def.vanillaAttribute(), def.attributeOperation(), statValues[i] - def.baseValue());
            }
        });
    }

    public @Nullable Session session(UUID playerId) {
        return sessions.get(playerId);
    }

    public Optional<PlayerWeaveView> profileView(UUID playerId) {
        Session s = sessions.get(playerId);
        return s != null ? Optional.of(s.viewSnapshot()) : Optional.empty();
    }

    private TransactionResult withTxGate(UUID playerId, Supplier<TransactionResult> action) {
        var permitOpt = txGate.tryAcquire("weave_tx", playerId.toString(), Duration.ofSeconds(3));
        if (permitOpt.isEmpty()) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.busy", Map.of());
        }
        try (var _ = permitOpt.get()) {
            return action.get();
        }
    }

    public TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        var permitOpt = txGate.tryAcquire("weave_tx", playerId.toString(), Duration.ofSeconds(3));
        if (permitOpt.isEmpty()) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.busy", Map.of());
        }
        try (var _ = permitOpt.get()) {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            Player player = Bukkit.getPlayer(playerId);
            SkillProgress before = session.state().skills().get(skillId);
            int oldLv = before != null ? before.learnedLevel() : 0;
            var outcome = LearningTransactionEngine.learnOrUpgrade(
                    snap, session.state(), skillId, gateChecksFor(player), System.currentTimeMillis());
            if (!outcome.result().success()) {
                return outcome.result();
            }
            WeaveEvents.SkillLearnEvent evt = new WeaveEvents.SkillLearnEvent(playerId, skillId, oldLv, outcome.result().newLevel());
            Bukkit.getPluginManager().callEvent(evt);
            storage.markDirty(playerId, outcome.dirtyMask());
            if (player != null && player.isOnline()) {
                rebuildPlayer(player, session, snap, false);
                SkillDefinition def = snap.skill(skillId);
                if (def != null) {
                    advTracker.sendSkillToast(player, def, outcome.result().newLevel());
                    if (advancementSignals != null) advancementSignals.level(player, def, outcome.result().newLevel());
                }
                fireLifecycle(player, oldLv == 0 ? "learn" : "upgrade");
            }
            onUiRefresh.accept(playerId);
            return outcome.result();
        }
    }

    public TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        if (combatCheckHook != null && combatCheckHook.test(playerId)) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        }
        var permitOpt = txGate.tryAcquire("weave_tx", playerId.toString(), Duration.ofSeconds(3));
        if (permitOpt.isEmpty()) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.busy", Map.of());
        }
        try (var _ = permitOpt.get()) {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            Player player = Bukkit.getPlayer(playerId);
            CompiledPlayerWeave prevCompiled = session.compiled();
            SkillProgress before = session.state().skills().get(skillId);
            int oldLv = before != null ? before.learnedLevel() : 0;
            var outcome = LearningTransactionEngine.unlearn(
                    snap, session.state(), skillId, cascade, gateChecksFor(player), System.currentTimeMillis());
            if (!outcome.result().success()) {
                return outcome.result();
            }
            Bukkit.getPluginManager().callEvent(new WeaveEvents.SkillUnlearnEvent(
                    playerId, skillId, oldLv, 0, outcome.result().pointsDelta()));
            storage.markDirty(playerId, outcome.dirtyMask());
            if (player != null && player.isOnline()) {
                fireLifecycle(player, "unlearn");
                rebuildPlayer(player, session, snap, false);
                if (toggleCleanupHook != null) toggleCleanupHook.stopUnequipped(player, session, prevCompiled, session.compiled());
            }
            onUiRefresh.accept(playerId);
            return outcome.result();
        }
    }

    public TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        if (combatCheckHook != null && combatCheckHook.test(playerId)) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        }
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            CompiledPlayerWeave prevCompiled = session.compiled();
            var outcome = LearningTransactionEngine.setEquipped(snap, session.state(), skillId, equipped);
            if (outcome.result().success() && outcome.dirtyMask() != 0) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    if (!equipped) fireLifecycle(player, "unequip");
                    rebuildPlayer(player, session, snap, false);
                    if (!equipped && toggleCleanupHook != null) {
                        toggleCleanupHook.stopUnequipped(player, session, prevCompiled, session.compiled());
                    }
                    if (equipped) fireLifecycle(player, "equip");
                }
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    public void saveLoadout(UUID playerId, String loadoutId, String displayName) {
        Session session = sessions.get(playerId);
        if (session == null) return;
        int dirty = LearningTransactionEngine.saveLoadout(session.state(), loadoutId, displayName);
        storage.markDirty(playerId, dirty);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        onUiRefresh.accept(playerId);
    }

    public TransactionResult deleteLoadout(UUID playerId, String loadoutId) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        return withTxGate(playerId, () -> {
            var outcome = LearningTransactionEngine.deleteLoadout(session.state(), loadoutId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                WeaveRegistrySnapshot snap = snapshotSupplier.get();
                if (snap != null) session.refreshViewSnapshot(snap);
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    public TransactionResult switchLoadout(UUID playerId, String loadoutId) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        if (combatCheckHook != null && combatCheckHook.test(playerId)) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        }
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            CompiledPlayerWeave prevCompiled = session.compiled();
            Player player = Bukkit.getPlayer(playerId);
            var outcome = LearningTransactionEngine.switchLoadout(snap, session.state(), loadoutId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                if (player != null && player.isOnline()) {
                    fireLifecycle(player, "unequip");
                    rebuildPlayer(player, session, snap, false);
                    if (toggleCleanupHook != null) toggleCleanupHook.stopUnequipped(player, session, prevCompiled, session.compiled());
                    fireLifecycle(player, "equip");
                }
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    public void bindSlot(UUID playerId, String slotName, @Nullable WeaveKey skillId) {
        Session session = sessions.get(playerId);
        if (session == null) return;
        storage.markDirty(playerId, LearningTransactionEngine.bindSlot(session.state(), slotName, skillId));
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        onUiRefresh.accept(playerId);
    }

    public void updatePreference(UUID playerId, WeaveKey skillId, String key, Object value) {
        updatePreferences(playerId, skillId, Map.of(key, value));
    }

    public void updatePreferences(UUID playerId, WeaveKey skillId, Map<String, Object> updates) {
        Session session = sessions.get(playerId);
        if (session == null || updates.isEmpty()) return;
        int dirty = LearningTransactionEngine.updatePreferences(session.state(), skillId, updates);
        if (dirty != 0) {
            storage.markDirty(playerId, dirty);
            Player player = Bukkit.getPlayer(playerId);
            if (player != null && player.isOnline()) {
                rebuildPlayer(player, session, snapshotSupplier.get(), false);
            }
            onUiRefresh.accept(playerId);
        }
    }

    public void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source) {
        Session session = sessions.get(playerId);
        if (session == null) return;
        long expires = (duration != null && !duration.isZero() && !duration.isNegative())
                ? System.currentTimeMillis() + duration.toMillis() : 0L;
        session.state().tempSkills().put(skillId, new TempSkillGrant(skillId, Math.max(1, level), remember, expires, source));
        if (remember) storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            rebuildPlayer(player, session, snapshotSupplier.get(), false);
        }
        onUiRefresh.accept(playerId);
    }

    public boolean revokeTempSkill(UUID playerId, WeaveKey skillId) {
        Session session = sessions.get(playerId);
        if (session == null) return false;
        TempSkillGrant removed = session.state().tempSkills().remove(skillId);
        if (removed == null) return false;
        if (removed.remember()) storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            rebuildPlayer(player, session, snapshotSupplier.get(), false);
        }
        onUiRefresh.accept(playerId);
        return true;
    }

    public @Nullable LearningTransactionEngine.XpGainOutcome grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount) {
        Session session = sessions.get(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return null;
        DisciplineDefinition disc = snap.discipline(disciplineId);
        if (disc == null) return null;
        var out = LearningTransactionEngine.grantDisciplineXp(snap, session.state(), disc, amount, System.currentTimeMillis());
        storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES | ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            hud.showXpBossBar(player, messagesSupplier.get(), disc, amount, out);
            if (out.leveledUp()) {
                Bukkit.getPluginManager().callEvent(new WeaveEvents.DisciplineLevelUpEvent(
                        playerId, disciplineId, out.oldLevel(), out.newLevel(), out.pointsGranted()));
                advTracker.sendDisciplineLevelUpToast(player, disc, out.newLevel(), out.pointsGranted());
            }
            if (out.anyLevelUp()) {
                List<AugmentDefinition> unlockedAugs = LearningTransactionEngine.syncAutoUnlockedAugments(snap, session.state());
                var unlockedConduits = LearningTransactionEngine.syncAutoUnlockedConduits(snap, session.state());
                if (!unlockedAugs.isEmpty() || !unlockedConduits.isEmpty()) {
                    storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS);
                    var msgs = messagesSupplier.get();
                    var loc = msgs.resolveLocale(player);
                    for (AugmentDefinition ad : unlockedAugs) {
                        msgs.sendArgs(player, "augment.auto-unlocked",
                                "augment", WeaveTextHelper.resolveMarkup(msgs, loc, ad.display().name()));
                    }
                    for (var cd : unlockedConduits) {
                        msgs.sendArgs(player, "augment.auto-unlocked",
                                "augment", WeaveTextHelper.resolveMarkup(msgs, loc, cd.display().name()));
                    }
                    if (advancementSignals != null) {
                        advancementSignals.runes(player, session.state().runes().size());
                    }
                }
                rebuildPlayer(player, session, snap, false);
            } else {
                session.refreshViewSnapshot(snap);
                session.advSyncPending = true;
            }
            dispatchSkillXpGain(player, snap, amount);
        } else {
            session.refreshViewSnapshot(snap);
        }
        onUiRefresh.accept(playerId);
        return out;
    }

    void dispatchSkillXpGain(Player player, WeaveRegistrySnapshot snap, double gain) {
        TriggerSink sink = this.skillXpGainSink;
        int slot = snap.skillXpGainTriggerSlot();
        if (sink == null || gain <= 0.0 || slot < 0) return;
        if (Bukkit.getServer() == null || !com.aether.weave.engine.runtime.CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(player)) {
            dispatchSkillXpGainGuarded(player, slot, sink, gain);
        } else {
            scheduler.runForEntity(player, () -> {
                if (player.isOnline()) dispatchSkillXpGainGuarded(player, slot, sink, gain);
            }, null);
        }
    }

    /** Executes {@code skill_xp_gain} with ThreadLocal re-entrancy guard preventing recursive XP loops. */
    static boolean dispatchSkillXpGainGuarded(Player player, int slot, TriggerSink sink, double gain) {
        if (gain <= 0.0 || Boolean.TRUE.equals(IN_XP_GAIN_DISPATCH.get())) return false;
        IN_XP_GAIN_DISPATCH.set(Boolean.TRUE);
        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(player, "skill_xp_gain", null);
        try {
            ctx.expAmount = gain;
            ctx.countDelta = gain;
            sink.dispatchSlot(player, slot, ctx);
            return true;
        } finally {
            EventSubscriptionHub.releasePayload(ctx);
            IN_XP_GAIN_DISPATCH.set(Boolean.FALSE);
        }
    }

    /** Distributes {@code totalXp} evenly across all enabled gameplay disciplines (for {@code discovery:unity}). */
    public void grantAllDisciplinesXp(UUID playerId, double totalXp) {
        if (totalXp <= 0.01) return;
        Session session = sessions.get(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return;
        var excluded = snap.runtimeRules().excludedShareXpDisciplines();
        List<DisciplineDefinition> gameplay = new ArrayList<>();
        for (DisciplineDefinition d : snap.disciplines().values()) {
            if (d.enabled() && !excluded.contains(d.id().key())) gameplay.add(d);
        }
        if (gameplay.isEmpty()) return;
        double share = totalXp / gameplay.size();
        long now = System.currentTimeMillis();
        boolean anyLevelUp = false;
        for (DisciplineDefinition disc : gameplay) {
            var out = LearningTransactionEngine.grantDisciplineXp(snap, session.state(), disc, share, now);
            if (out.anyLevelUp()) anyLevelUp = true;
        }
        storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES | ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (anyLevelUp && player != null && player.isOnline()) {
            rebuildPlayer(player, session, snap, false);
        } else {
            session.refreshViewSnapshot(snap);
            session.advSyncPending = true;
        }
        onUiRefresh.accept(playerId);
    }

    public boolean grantPoints(UUID playerId, int amount, @Nullable WeaveKey disciplineId) {
        Session session = sessions.get(playerId);
        if (session == null || amount <= 0) return false;
        if (disciplineId == null) {
            session.state().setGlobalPoints(session.state().globalPoints() + amount);
            storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        } else {
            DisciplineProgress cur = session.state().disciplines().computeIfAbsent(
                    disciplineId, id -> new DisciplineProgress(id, 0.0, 1, 0, System.currentTimeMillis()));
            session.state().disciplines().put(disciplineId, new DisciplineProgress(
                    disciplineId, cur.xp(), cur.level(), cur.spendablePoints() + amount, cur.unlockedAtMs()));
            storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES);
        }
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            advTracker.syncPlayer(player, false);
            session.advSyncPending = false;
            session.lastAdvSyncTick = session.currentTick();
        }
        onUiRefresh.accept(playerId);
        return true;
    }

    public TransactionResult socketAugment(UUID playerId, WeaveKey skillId, WeaveKey augmentId, boolean requireCatalogUnlock) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var outcome = LearningTransactionEngine.socketAugment(snap, session.state(), skillId, augmentId, requireCatalogUnlock);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    rebuildPlayer(player, session, snap, false);
                }
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    public TransactionResult unsocketAugment(UUID playerId, WeaveKey skillId, WeaveKey augmentId) {
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var outcome = LearningTransactionEngine.unsocketAugment(session.state(), skillId, augmentId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    rebuildPlayer(player, session, snap, false);
                }
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    public boolean unlockAugment(UUID playerId, WeaveKey augmentId, int tier) {
        Session session = sessions.get(playerId);
        if (session == null) return false;
        var existing = session.state().runes().get(augmentId);
        int nextRank = Math.max(existing != null ? existing.rank() : 0, Math.max(1, tier));
        session.state().runes().put(augmentId, new com.aether.weave.api.model.LoomModels.RuneProgress(
                augmentId, nextRank, existing != null ? existing.copies() : 0,
                existing != null ? existing.unlockedAtMs() : System.currentTimeMillis()));
        storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        Player online = Bukkit.getPlayer(playerId);
        if (advancementSignals != null && online != null && online.isOnline()) {
            advancementSignals.runes(online, session.state().runes().size());
        }
        onUiRefresh.accept(playerId);
        return true;
    }

    public void markDirtyAndRefresh(UUID playerId, int dirtyMask) {
        Session session = sessions.get(playerId);
        if (session == null) return;
        storage.markDirty(playerId, dirtyMask);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        onUiRefresh.accept(playerId);
    }

    public @Nullable WeaveKey recentAspect(UUID playerId) {
        return recentAspects.get(playerId);
    }

    /** Records the player's latest XP-active Aspect and triggers progressive discovery notification on first touch. */
    public void recordAspectActivity(Player player, WeaveKey aspectId) {
        UUID pid = player.getUniqueId();
        recentAspects.put(pid, aspectId);
        Session session = sessions.get(pid);
        if (session == null) return;
        if (session.state().discoveredAspects().add(aspectId)) {
            storage.markDirty(pid, ProfileState.DIRTY_PLAYER);
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var disc = snap != null ? snap.discipline(aspectId) : null;
            if (disc != null && player.isOnline()) {
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.7f, 1.3f);
                MessageBundle msgs = messagesSupplier.get();
                java.util.Locale loc = msgs.resolveLocale(player);
                String titleRaw = msgs.raw(loc, "hud.aspect-discovered-title");
                if (titleRaw == null || titleRaw.isBlank()) titleRaw = "<#c084fc>✦ New Aether Aspect Sensed</#c084fc>";
                hud.showTitle(player,
                        WeaveTextHelper.renderForPlayer(msgs, player, titleRaw),
                        WeaveTextHelper.renderForPlayer(msgs, player, disc.display().name()),
                        8, 36, 12);
            }
        }
    }

    /** Validates and applies a new 2D Loom Board to the player's active loadout (blocked in combat). */
    public TransactionResult applyLoomBoard(
            Player player,
            com.aether.weave.api.model.LoomModels.LoomBoardSpec nextBoard,
            boolean bypassOwnership
    ) {
        UUID playerId = player.getUniqueId();
        if (combatCheckHook != null && combatCheckHook.test(playerId)) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        }
        Session session = sessions.get(playerId);
        if (session == null) {
            return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        }
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var previousResonance = session.state().activeLoomBoard().activeResonance();
            var outcome = LearningTransactionEngine.applyLoomBoard(snap, session.state(), nextBoard, bypassOwnership);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                CompiledPlayerWeave prevCompiled = session.compiled();
                rebuildPlayer(player, session, snap, false);
                var resonance = session.state().activeLoomBoard().activeResonance();
                if (advancementSignals != null && resonance != null && !resonance.equals(previousResonance)) {
                    advancementSignals.resonance(player, resonance);
                }
                if (toggleCleanupHook != null) {
                    toggleCleanupHook.stopUnequipped(player, session, prevCompiled, session.compiled());
                }
                onUiRefresh.accept(playerId);
            }
            return outcome.result();
        });
    }

    /** Absorbs duplicate copies of a Rune or Conduit into virtual catalog progression (Lv.1..Lv.5). */
    public @Nullable com.aether.weave.api.model.LoomModels.AbsorbOutcome absorbRune(UUID playerId, WeaveKey tileId, int copies) {
        Session session = sessions.get(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return null;
        var aug = snap.augment(tileId);
        var con = aug == null ? snap.conduit(tileId) : null;
        if (aug == null && con == null) return null;
        var rarity = aug != null ? aug.rarity() : con.rarity();
        var out = LearningTransactionEngine.absorbRuneCopies(session.state(), tileId, rarity, copies, System.currentTimeMillis());
        storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS | (out.gainedDust() > 0 ? ProfileState.DIRTY_PLAYER : 0));
        Player player = Bukkit.getPlayer(playerId);
        if (out.rankUps() > 0 && player != null && player.isOnline()) {
            rebuildPlayer(player, session, snap, false);
        } else {
            session.refreshViewSnapshot(snap);
        }
        if (advancementSignals != null && player != null && player.isOnline()) {
            advancementSignals.runes(player, session.state().runes().size());
        }
        onUiRefresh.accept(playerId);
        return out;
    }

    /**
     * Folia-safe batched auto-save: captures immutable snapshots on each online player's owning entity thread,
     * commits them in a single async SQL transaction, and clears tombstones only after commit succeeds.
     */
    public CompletableFuture<Integer> flushDirtyBatchAsync(int maxBatch) {
        Map<UUID, Integer> drained = storage.drainDirty(maxBatch);
        if (drained.isEmpty()) return CompletableFuture.completedFuture(0);
        List<CompletableFuture<WeaveStorage.FlushSnapshot>> captures = new ArrayList<>(drained.size());
        Map<UUID, Integer> requeue = new ConcurrentHashMap<>();
        for (var entry : drained.entrySet()) {
            UUID pid = entry.getKey();
            int mask = entry.getValue();
            Session session = sessions.get(pid);
            Player player = Bukkit.getPlayer(pid);
            if (session == null || player == null || !player.isOnline()) continue;
            CompletableFuture<WeaveStorage.FlushSnapshot> cf = new CompletableFuture<>();
            scheduler.runHereOrForEntity(player, () -> {
                Session live = sessions.get(pid);
                if (live != session) {
                    cf.complete(null);
                    return;
                }
                try {
                    live.syncResourcesToState(snapshotSupplier.get());
                    cf.complete(storage.captureSnapshot(live.state(), mask, live.currentTick()));
                } catch (Throwable ex) {
                    logger.error("Failed capturing profile snapshot for {}", pid, ex);
                    requeue.merge(pid, mask, (a, b) -> a | b);
                    cf.complete(null);
                }
            }, () -> cf.complete(null));
            captures.add(cf.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).exceptionally(_ -> {
                requeue.merge(pid, mask, (a, b) -> a | b);
                return null;
            }));
        }
        if (captures.isEmpty()) {
            if (!requeue.isEmpty()) storage.requeueDirty(requeue);
            return CompletableFuture.completedFuture(0);
        }
        return CompletableFuture.allOf(captures.toArray(CompletableFuture[]::new))
                .thenCompose(_ -> {
                    if (!requeue.isEmpty()) storage.requeueDirty(requeue);
                    List<WeaveStorage.FlushSnapshot> snaps = new ArrayList<>(captures.size());
                    for (var cf : captures) {
                        WeaveStorage.FlushSnapshot snap = cf.join();
                        if (snap != null) snaps.add(snap);
                    }
                    if (snaps.isEmpty()) return CompletableFuture.completedFuture(0);
                    return storage.writeSnapshotsAsync(snaps).thenApply(ok -> {
                        if (!Boolean.TRUE.equals(ok)) return 0;
                        for (WeaveStorage.FlushSnapshot snap : snaps) {
                            if (snap.deletedSkillKeys().isEmpty() && snap.deletedLoadoutIds().isEmpty()) continue;
                            Player p = Bukkit.getPlayer(snap.playerId());
                            Session live = sessions.get(snap.playerId());
                            if (p != null && live != null) {
                                scheduler.runHereOrForEntity(p, () -> storage.acknowledgeCommitted(live.state(), snap), null);
                            }
                        }
                        return snaps.size();
                    });
                });
    }

    public void flushAllShutdown() {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        for (Session s : sessions.values()) {
            s.syncResourcesToState(snap);
            s.state().purgeSessionTempSkills();
            try {
                storage.flushPlayerSync(s.state(), ProfileState.DIRTY_ALL, s.currentTick());
            } catch (Exception ex) {
                logger.error("Shutdown save failed for {}", s.state().playerId(), ex);
            }
        }
        try {
            claimFence.awaitAllPendingSaves().join();
        } catch (Exception ignored) {
        }
    }

    private static LearningTransactionEngine.GateChecks gateChecksFor(@Nullable Player player) {
        if (player == null) return LearningTransactionEngine.GateChecks.ALLOW_ALL;
        return new LearningTransactionEngine.GateChecks() {
            @Override
            public boolean hasPermission(String permission) {
                return player.hasPermission(permission);
            }
            @Override
            public boolean hasAdvancement(String advancementKey) {
                NamespacedKey key = NamespacedKey.fromString(advancementKey);
                if (key == null) return true;
                var adv = Bukkit.getAdvancement(key);
                return adv != null && player.getAdvancementProgress(adv).isDone();
            }
        };
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        loadOnlinePlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        unloadPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player p = event.getPlayer();
        if (rewindClearHook != null) rewindClearHook.accept(p.getUniqueId());
        Session s = sessions.get(p.getUniqueId());
        if (s != null) {
            rebuildPlayer(p, s, snapshotSupplier.get(), false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (rewindClearHook != null) rewindClearHook.accept(p.getUniqueId());
        Session s = sessions.get(p.getUniqueId());
        if (s != null) {
            scheduler.runForEntityLater(p, () -> {
                if (p.isOnline()) {
                    rebuildPlayer(p, s, snapshotSupplier.get(), false);
                    fireLifecycle(p, "respawn");
                }
            }, null, 1L);
        }
    }

    public void clearAttributeCache() {
        attributeSync.clearAttributeCache();
    }

    @Override
    public void close() {
        pulseCoordinator.close();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (Bukkit.isOwnedByCurrentRegion(p)) {
                attributeSync.clearPlayer(p);
                hud.clearPlayer(p);
                advTracker.clearPlayerOnline(p);
            } else {
                hud.forgetPlayer(p.getUniqueId());
                advTracker.forgetPlayer(p.getUniqueId());
            }
        }
        flushAllShutdown();
        sessions.clear();
        attributeSync.close();
        txGate.close();
    }
}

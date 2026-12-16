package com.aether.weave.plugin.runtime;

import com.aether.trigger.bus.DynamicEventMapper;
import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.TriggerAdapter;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.plugin.runtime.triggers.BuiltinTriggerChannels;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Coordinates snapshot-gated single-event bindings via {@link EventSubscriptionHub} (built-in
 * {@link BuiltinTriggerChannels}, {@code event-mapping.yml}, and third-party addon {@link TriggerAdapter}s)
 * and fans each {@link TriggerPayload} straight by pre-resolved integer trigger slot.
 */
public final class TriggerDispatcher implements TriggerSink, AutoCloseable {

    public record BindSummary(int bukkitChannels, int mappedEvents, int addonAdapters) {}

    private final Plugin plugin;
    private final StrandRegistry strandRegistry;
    private final WeavePlayerManager players;
    private final PipelineRunner runner;
    private final ReadyWindowTracker readyTracker;
    private final ChargeStateMachine chargeMachine;
    private final ToggleController toggles;
    private final MidairJumpGuard midairGuard;
    private final XpSourceRouter xpRouter;
    private final WorldSandboxService worldSandbox;
    private final EventSubscriptionHub hub;
    private final BuiltinTriggerChannels builtinChannels;
    private final DynamicEventMapper eventMapper;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private volatile int cachedTickSlot = -1;

    public TriggerDispatcher(
            Plugin plugin,
            StrandRegistry strandRegistry,
            WeavePlayerManager players,
            PipelineRunner runner,
            ReadyWindowTracker readyTracker,
            ChargeStateMachine chargeMachine,
            ToggleController toggles,
            MidairJumpGuard midairGuard,
            XpSourceRouter xpRouter,
            WorldSandboxService worldSandbox,
            EventSubscriptionHub hub,
            BuiltinTriggerChannels builtinChannels,
            DynamicEventMapper eventMapper,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier
    ) {
        this.plugin = plugin;
        this.strandRegistry = strandRegistry;
        this.players = players;
        this.runner = runner;
        this.readyTracker = readyTracker;
        this.chargeMachine = chargeMachine;
        this.toggles = toggles;
        this.midairGuard = midairGuard;
        this.xpRouter = xpRouter;
        this.worldSandbox = worldSandbox;
        this.hub = hub;
        this.builtinChannels = builtinChannels;
        this.eventMapper = eventMapper;
        this.snapshotSupplier = snapshotSupplier;
        this.runner.setSkillCastSink(this);
        this.runner.services().setEventSink(this);
    }

    public EventSubscriptionHub hub() {
        return hub;
    }

    public void recompileXp(WeaveRegistrySnapshot snapshot, PluginCompileSupport support) {
        xpRouter.recompile(snapshot, support);
    }

    public synchronized BindSummary rebindAll(WeaveRegistrySnapshot snapshot, PluginCompileSupport support) {
        this.cachedTickSlot = snapshot.slots().triggers().slotOf("tick");
        xpRouter.recompile(snapshot, support);
        hub.beginRebind(snapshot);
        builtinChannels.stageInto(hub, snapshot, this);
        int mapped = bindMappedEvents(snapshot);
        int channels = hub.commit();
        int addons = 0;
        Set<String> active = snapshot.activeTriggerKeys();
        for (TriggerAdapter adapter : strandRegistry.triggerAdapters()) {
            if (adapter.matchesActiveTriggers(active)) {
                hub.trackAuxiliary(adapter.bind(plugin, this));
                addons++;
            }
        }
        return new BindSummary(channels, mapped, addons);
    }

    private int bindMappedEvents(WeaveRegistrySnapshot snapshot) {
        var mappings = snapshot.eventMappings();
        if (mappings.isEmpty()) return 0;
        Set<String> active = snapshot.activeTriggerKeys();
        List<DynamicEventMapper.MappingSpec> specs = new ArrayList<>(mappings.size());
        for (EventMappingSpec spec : mappings.values()) {
            if (active.contains(spec.alias())) {
                specs.add(new DynamicEventMapper.MappingSpec(
                        spec.alias(), spec.eventClassName(), spec.playerGetter(),
                        spec.targetGetter(), spec.damageGetter(), spec.priority(), spec.ignoreCancelled()));
            }
        }
        if (specs.isEmpty()) return 0;
        return eventMapper.bindAll(specs, snapshot.slots().triggers()::slotOf, hub::subscribe, hub::hasDemand, this::dispatchMappedEvent);
    }

    public void dispatchLifecycle(Player player, String phase) {
        if (player == null || !player.isOnline()) return;
        String key = "lifecycle:" + phase;
        dispatch(player, key, new TriggerPayload(player, key));
        midairGuard.sync(player);
    }

    public void dispatchMappedEvent(String alias, int triggerSlot, Player player, @Nullable Entity target, double damage, Event raw) {
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, alias, null);
        try {
            if (target instanceof LivingEntity le) payload.primaryEntity = le;
            payload.eventDamage = damage;
            payload.rawEvent = raw;
            dispatchSlot(player, triggerSlot, payload);
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
    }

    public void tickPeriodicAndToggles(Player player, WeavePlayerManager.Session session, WeaveRegistrySnapshot snap) {
        CompiledPlayerWeave weave = session.compiled();
        if (weave == null) return;
        long tick = session.currentTick();

        int tickSlot = this.cachedTickSlot;
        CompiledPlayerWeave.BoundBehavior[] periodic = weave.behaviorsForTriggerSlot(tickSlot);
        if (periodic.length > 0) {
            TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "tick", null);
            try {
                for (CompiledPlayerWeave.BoundBehavior bb : periodic) {
                    if (bb.spec().trigger() instanceof TriggerSpec.Periodic per && tick % per.intervalTicks() == 0L) {
                        runner.execute(bb, session, payload);
                    }
                }
            } finally {
                EventSubscriptionHub.releasePayload(payload);
            }
        }
        if (worldSandbox.hasSnares()) {
            double r = snap.runtimeRules().snareScanRadius();
            double ry = snap.runtimeRules().snareScanVerticalRadius();
            for (Entity near : player.getNearbyEntities(r, ry, r)) {
                if (near instanceof LivingEntity le && (!CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(le))) {
                    worldSandbox.triggerSnaresNear(le);
                }
            }
        }
        toggles.tick(player, session, weave, snap, tick);
    }

    public void forgetPlayer(Player player) {
        builtinChannels.forgetPlayer(player.getUniqueId());
        readyTracker.forgetPlayer(player.getUniqueId());
        chargeMachine.cancel(player, false);
        midairGuard.forgetPlayer(player);
        worldSandbox.returnAllEscrow(player);
        toggles.forgetPlayer(player);
    }

    @Override
    public void dispatch(Player player, String triggerKey, TriggerPayload payload) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null) return;
        int slot = snap.slots().triggers().slotOf(triggerKey);
        if (slot < 0) return;
        dispatchSlot(player, slot, payload);
    }

    public void stopUnequippedToggles(Player player, WeavePlayerManager.Session session, @Nullable CompiledPlayerWeave prevWeave, @Nullable CompiledPlayerWeave nextWeave) {
        toggles.stopUnequipped(player, session, prevWeave, nextWeave);
    }

    /** Routes a manual bound-slot cast ({@code /weave cast <slot>}) through the exact Toggle/Charge/Active pipelines. */
    public boolean dispatchBoundSlot(Player player, WeavePlayerManager.Session session, CompiledPlayerWeave.BoundBehavior bound) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || bound == null || bound.plan() == null) return false;
        CompiledBehaviorPlan plan = bound.plan();
        String bKey = plan.behaviorKey();
        byte kind = plan.triggerKind();
        if (kind == CompiledBehaviorPlan.TRIGGER_TOGGLE) {
            return toggles.toggle(player, session, snap, bound, bKey, this);
        }
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "slot_cast", null);
        try {
            if (kind == CompiledBehaviorPlan.TRIGGER_CHARGE && bound.spec().trigger() instanceof TriggerSpec.Charge ch) {
                return chargeMachine.handleInput(player, session, snap, bound, ch, bKey, payload);
            }
            return runner.execute(bound, session, payload);
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
    }

    @Override
    public void dispatchSlot(Player player, int slot, TriggerPayload payload) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || slot < 0) return;
        var session = players.session(player.getUniqueId());
        if (session == null) return;

        CompiledPlayerWeave weave = session.compiled();
        if (weave != null) {
            CompiledPlayerWeave.BoundBehavior[] list = weave.behaviorsForTriggerSlot(slot);
            if (list.length > 0) {
                long now = 0L;
                int trigFlags = snap.triggerFlags(slot);
                boolean isBindInput = (trigFlags & WeaveRegistrySnapshot.TRIGGER_FLAG_BIND_INPUT) != 0;
                boolean isExclusiveActiveInput = (trigFlags & WeaveRegistrySnapshot.TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT) != 0;
                boolean activeConsumed = false;
                for (int i = 0; i < list.length; i++) {
                    CompiledPlayerWeave.BoundBehavior bb = list[i];
                    CompiledBehaviorPlan plan = bb.plan();
                    String bKey = plan != null ? plan.behaviorKey() : (bb.skill().id() + "#" + bb.spec().id());
                    byte kind = plan != null ? plan.triggerKind() : triggerKindFallback(bb.spec().trigger());
                    boolean isActiveKind = kind == CompiledBehaviorPlan.TRIGGER_ACTIVE_INPUT
                            || kind == CompiledBehaviorPlan.TRIGGER_TOGGLE
                            || kind == CompiledBehaviorPlan.TRIGGER_CHARGE;
                    if (isExclusiveActiveInput && activeConsumed && isActiveKind) {
                        continue;
                    }
                    if (kind == CompiledBehaviorPlan.TRIGGER_TOGGLE) {
                        boolean matched = isBindInput && runner.matchesWhen(bb, session, payload);
                        if (toggles.toggle(player, session, snap, bb, bKey, this)) {
                            if (isBindInput) payload.cancelled = true;
                            activeConsumed = true;
                        } else if (matched) {
                            payload.cancelled = true;
                            activeConsumed = true;
                        }
                        continue;
                    }
                    if (kind == CompiledBehaviorPlan.TRIGGER_CHARGE) {
                        TriggerSpec.Charge ch = (TriggerSpec.Charge) bb.spec().trigger();
                        boolean matched = isBindInput && runner.matchesWhen(bb, session, payload);
                        if (chargeMachine.handleInput(player, session, snap, bb, ch, bKey, payload)) {
                            if (isBindInput) payload.cancelled = true;
                            activeConsumed = true;
                        } else if (matched) {
                            payload.cancelled = true;
                            activeConsumed = true;
                        }
                        continue;
                    }
                    if (kind == CompiledBehaviorPlan.TRIGGER_ACTIVE_INPUT) {
                        TriggerSpec.ActiveInput ai = (TriggerSpec.ActiveInput) bb.spec().trigger();
                        if (ai.isTwoStageReady()) {
                            if (now == 0L) now = System.currentTimeMillis();
                            if (ai.inputId().equals(payload.triggerKey) && !runner.canArmReady(bb, session, payload, now)) {
                                continue;
                            }
                            var decision = readyTracker.evaluate(player, bb, ai, bKey, payload.triggerKey, now);
                            if (decision == ReadyWindowTracker.Decision.ARMED) {
                                if (isBindInput) payload.cancelled = true;
                                activeConsumed = true;
                            }
                            if (decision != ReadyWindowTracker.Decision.PROCEED) continue;
                        }
                    }
                    boolean matchedBind = isBindInput && kind == CompiledBehaviorPlan.TRIGGER_ACTIVE_INPUT && runner.matchesWhen(bb, session, payload);
                    boolean executed = runner.execute(bb, session, payload);
                    if (executed && isActiveKind) {
                        if (isBindInput) payload.cancelled = true;
                        activeConsumed = true;
                    } else if (matchedBind) {
                        // Fail-closed: prevent dropping or swapping bound weapon while skill is on cooldown / low resource
                        payload.cancelled = true;
                        activeConsumed = true;
                    }
                }
            }
        }
        xpRouter.evaluate(player, session, snap, slot, payload);
    }

    private static byte triggerKindFallback(TriggerSpec trig) {
        if (trig instanceof TriggerSpec.ActiveInput) return CompiledBehaviorPlan.TRIGGER_ACTIVE_INPUT;
        if (trig instanceof TriggerSpec.Toggle) return CompiledBehaviorPlan.TRIGGER_TOGGLE;
        if (trig instanceof TriggerSpec.Charge) return CompiledBehaviorPlan.TRIGGER_CHARGE;
        if (trig instanceof TriggerSpec.Periodic) return CompiledBehaviorPlan.TRIGGER_PERIODIC;
        return CompiledBehaviorPlan.TRIGGER_EVENT;
    }

    @Override
    public void close() {
        hub.close();
        builtinChannels.clearTransientState();
        chargeMachine.clearAll();
        midairGuard.clearAll();
        readyTracker.clearAll();
        toggles.clearAll();
    }
}

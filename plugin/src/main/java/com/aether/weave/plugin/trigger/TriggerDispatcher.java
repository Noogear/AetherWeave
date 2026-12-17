package com.aether.weave.plugin.trigger;

import com.aether.trigger.bus.DynamicEventMapper;
import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.TriggerAdapter;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.BoundTrigger;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.PlayerBitmaskUpdater;
import com.aether.weave.plugin.fold.ReactiveAuraManager;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.aether.weave.plugin.trigger.channel.BuiltinTriggerChannels;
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
 * Snapshot-gated single-event trigger dispatcher routing Bukkit/mapped/addon events straight into
 * Java 25 Hidden Classes via {@link FoldRuntime}.
 */
public final class TriggerDispatcher implements TriggerSink, AutoCloseable {

    public record BindSummary(int bukkitChannels, int mappedEvents, int addonAdapters) {}

    private final Plugin plugin;
    private final StrandRegistry strandRegistry;
    private final PlayerSessionStore sessions;
    private final FoldRuntime foldRuntime;
    private final ReactiveAuraManager auraManager;
    private final PlayerBitmaskUpdater bitmaskUpdater;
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

    public TriggerDispatcher(
            Plugin plugin,
            StrandRegistry strandRegistry,
            PlayerSessionStore sessions,
            FoldRuntime foldRuntime,
            ReactiveAuraManager auraManager,
            PlayerBitmaskUpdater bitmaskUpdater,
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
        this.sessions = sessions;
        this.foldRuntime = foldRuntime;
        this.auraManager = auraManager;
        this.bitmaskUpdater = bitmaskUpdater;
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
    }

    public EventSubscriptionHub hub() { return hub; }

    public synchronized BindSummary rebindAll(WeaveRegistrySnapshot snapshot, PaperFoldCompileSupport support) {
        bitmaskUpdater.recompile(snapshot, support);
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
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, key, null);
        try {
            dispatch(player, key, payload);
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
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

    /** Pulse tick: syncs environmental bitmasks, ticks active anchors, gate-driven pulses, snares, and toggles. */
    public void tickPeriodicAndToggles(Player player, PlayerSession session, WeaveRegistrySnapshot snap) {
        CompiledPlayerBrain brain = session.compiled();
        if (brain == null) return;
        long tick = session.currentTick();

        bitmaskUpdater.syncEnvironmentalBits(player, session);
        foldRuntime.anchors().tickPlayer(player, session, snap, tick);
        auraManager.tickActivePulses(player, session, snap, tick);

        if (worldSandbox.hasSnares()) {
            double r = snap.runtimeRules().snareScanRadius();
            double ry = snap.runtimeRules().snareScanVerticalRadius();
            for (Entity near : player.getNearbyEntities(r, ry, r)) {
                if (near instanceof LivingEntity le && (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(le))) {
                    worldSandbox.triggerSnaresNear(le);
                }
            }
        }
        toggles.tick(player, session, brain, snap, tick);
    }

    public void forgetPlayer(Player player) {
        builtinChannels.forgetPlayer(player.getUniqueId());
        readyTracker.forgetPlayer(player.getUniqueId());
        chargeMachine.cancel(player);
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

    public void stopUnequippedToggles(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain, @Nullable CompiledPlayerBrain nextBrain) {
        toggles.stopUnequipped(player, session, prevBrain, nextBrain);
    }

    /** Routes a direct per-skill cast ({@code /weave cast <slot>}, Casting Stance 1..6, API {@code castSkill}). */
    public boolean dispatchBoundSlot(Player player, PlayerSession session, SkillCastBinding cast) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || cast == null) return false;
        if ("toggle".equals(cast.mode())) {
            return toggles.toggle(player, session, snap, cast);
        }
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "slot_cast", null);
        try {
            if ("charge".equals(cast.mode())) {
                return chargeMachine.handleInput(player, session, snap, cast, payload);
            }
            return foldRuntime.executeTrigger(player, session, snap, cast.trigger(), payload);
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
    }

    @Override
    public void dispatchSlot(Player player, int slot, TriggerPayload payload) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || slot < 0) return;
        var session = sessions.session(player.getUniqueId());
        if (session == null) return;

        CompiledPlayerBrain brain = session.compiled();
        if (brain != null) {
            BoundTrigger trigger = brain.triggerAt(slot);
            if (trigger != null) {
                int trigFlags = snap.triggerFlags(slot);
                boolean isBindInput = (trigFlags & WeaveRegistrySnapshot.TRIGGER_FLAG_BIND_INPUT) != 0;
                boolean executed = foldRuntime.executeTrigger(player, session, snap, trigger, payload);
                if (executed && isBindInput) {
                    payload.cancelled = true;
                }
            }
        }
        xpRouter.evaluate(player, session, snap, slot, payload);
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

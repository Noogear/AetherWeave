package com.aether.weave.plugin.fold;

import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.combat.*;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.player.*;
import com.aether.weave.plugin.sandbox.SandboxServices;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Autonomous component owning the single {@link PaperFoldCompileSupport}, {@link SpiWeaveServicesAdapter},
 * {@link AnchorRuntime}, {@link ReactiveAuraManager}, {@link PlayerBitmaskUpdater}, and {@link FoldRuntime}.
 */
public final class WeaveFoldComponent
        implements ComponentLifecycle.Enableable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService content;
    private SandboxServices sandbox;
    private SpiWeaveServicesAdapter spiServices;
    private final AtomicReference<PaperFoldCompileSupport> compileSupportRef = new AtomicReference<>();

    public WeaveFoldComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    public PaperFoldCompileSupport compileSupport() {
        return compileSupportRef.get();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void enable(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        this.sandbox = ctx.get(SandboxServices.class);
        PlayerSessionStore sessions = ctx.get(PlayerSessionStore.class);
        PlayerStatsAndPulseService statsAndPulse = ctx.get(PlayerStatsAndPulseService.class);
        ProgressionService progression = ctx.get(ProgressionService.class);
        PlayerLifecycleBus bus = ctx.get(PlayerLifecycleBus.class);
        CombatStateTracker combatState = ctx.get(CombatStateTracker.class);
        CombatDamageService damageService = ctx.get(CombatDamageService.class);
        EntityTagService entityTags = ctx.get(EntityTagService.class);
        SpatialQueryService spatialQueries = ctx.get(SpatialQueryService.class);
        LootRollerService lootRoller = ctx.get(LootRollerService.class);
        ShieldTokenTracker shieldTracker = ctx.get(ShieldTokenTracker.class);
        PressureDecayTracker antiExploit = ctx.get(PressureDecayTracker.class);
        ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer = ctx.get(ExecutionTraceRecorder.class);

        this.spiServices = new SpiWeaveServicesAdapter(
                plugin, content.scheduler(), sessions, statsAndPulse, progression,
                sandbox, combatState, damageService, entityTags, spatialQueries, lootRoller,
                content.hud(), content::snapshot, content::messages
        );

        // Single boot PaperFoldCompileSupport construction (eliminates double-instance waste!)
        PaperFoldCompileSupport initialSupport = new PaperFoldCompileSupport(
                content.snapshot(), content.strandRegistry(), content.foldRegistry(),
                sandbox.cuePlayer(), spiServices, content::messages
        );
        compileSupportRef.set(initialSupport);
        sessions.bindCompileSupport(compileSupportRef::get);

        AtomicReference<AuraDirtySink> auraSinkRef = new AtomicReference<>();
        AtomicReference<TriggerInvoker> invokerRef = new AtomicReference<>();

        AnchorRuntime anchorRuntime = new AnchorRuntime(sandbox.decoyService(), auraSinkRef::get, invokerRef::get);
        ReactiveAuraManager auraManager = new ReactiveAuraManager(
                statsAndPulse, anchorRuntime::exists, content::snapshot, compileSupportRef::get, invokerRef::get
        );
        auraSinkRef.set(auraManager);

        PlayerBitmaskUpdater bitmaskUpdater = new PlayerBitmaskUpdater(
                sessions, content.foldRegistry(), auraManager, content::snapshot, compileSupportRef::get
        );
        ctx.registerListener(bitmaskUpdater);

        FoldRuntime foldRuntime = new FoldRuntime(
                content.strandRegistry(), sessions::session, spiServices, shieldTracker,
                anchorRuntime, auraManager, antiExploit, tracer,
                content::snapshot, compileSupportRef::get,
                _ -> {}
        );
        invokerRef.set(foldRuntime);
        spiServices.bindSkillTriggerHandler(foldRuntime::triggerSkillById);

        // Subscribe cleanly via PlayerLifecycleBus (zero circular attach hooks!)
        ctx.track(bus.onBrainRevoke(auraManager::revokeAll));
        ctx.track(bus.onBrainMounted((player, session, _, _) -> {
            bitmaskUpdater.refreshAll(player, session);
            auraManager.syncAll(player, session);
        }));
        ctx.track(bus.registerDynamicStats(auraManager::collectActiveStats));
        ctx.track(bus.registerDynamicAttributes(auraManager::collectActiveAttributes));
        ctx.track(bus.registerPulseDemandProbe(anchorRuntime::hasAnyActive));
        ctx.track(bus.onUnload(p -> foldRuntime.forgetPlayer(p.getUniqueId())));

        ctx.onClose(anchorRuntime::clearAll);

        ctx.register(SpiWeaveServicesAdapter.class, spiServices);
        ctx.register(WeaveFoldComponent.class, this);
        ctx.register(AnchorRuntime.class, anchorRuntime);
        ctx.register(ReactiveAuraManager.class, auraManager);
        ctx.register(PlayerBitmaskUpdater.class, bitmaskUpdater);
        ctx.register(FoldRuntime.class, foldRuntime);
    }

    @Override
    public ReloadPrepared prepareReload() {
        var staged = content.stagedReload();
        if (staged == null) return ReloadPrepared.NOOP;
        PaperFoldCompileSupport nextSupport = new PaperFoldCompileSupport(
                staged.snapshot(), content.strandRegistry(), content.foldRegistry(),
                sandbox.cuePlayer(), spiServices, content::messages
        );
        PaperFoldCompileSupport previous = compileSupportRef.get();
        return ReloadPrepared.of(
                () -> compileSupportRef.set(nextSupport),
                () -> compileSupportRef.set(previous),
                () -> {}
        );
    }
}

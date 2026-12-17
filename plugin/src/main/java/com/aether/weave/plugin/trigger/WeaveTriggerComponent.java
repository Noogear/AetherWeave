package com.aether.weave.plugin.trigger;

import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.trigger.bus.DynamicEventMapper;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.combat.CombatDamageService;
import com.aether.weave.plugin.combat.CombatStateTracker;
import com.aether.weave.plugin.combat.EntityTagService;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PlayerBitmaskUpdater;
import com.aether.weave.plugin.fold.ReactiveAuraManager;
import com.aether.weave.plugin.fold.SpiWeaveServicesAdapter;
import com.aether.weave.plugin.fold.WeaveFoldComponent;
import com.aether.weave.plugin.player.PlayerLifecycleBus;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.sandbox.SandboxServices;
import com.aether.weave.plugin.trigger.channel.BuiltinTriggerChannels;
import org.bukkit.plugin.Plugin;

/**
 * Autonomous component owning event subscription hub, trigger channels, charge/toggle/ready/midair
 * state machines, XP source router, and {@link TriggerDispatcher}.
 */
public final class WeaveTriggerComponent
        implements ComponentLifecycle.Enableable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService content;
    private WeaveFoldComponent foldComponent;
    private TriggerDispatcher triggerDispatcher;
    private TriggerDispatcher.BindSummary bootBindSummary = new TriggerDispatcher.BindSummary(0, 0, 0);

    public WeaveTriggerComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    public TriggerDispatcher.BindSummary bootBindSummary() {
        return bootBindSummary;
    }

    @Override
    public void enable(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        this.foldComponent = ctx.get(WeaveFoldComponent.class);
        SandboxServices sandbox = ctx.get(SandboxServices.class);
        PlayerSessionStore sessions = ctx.get(PlayerSessionStore.class);
        ProgressionService progression = ctx.get(ProgressionService.class);
        PlayerLifecycleBus bus = ctx.get(PlayerLifecycleBus.class);
        CombatStateTracker combatState = ctx.get(CombatStateTracker.class);
        EntityTagService entityTags = ctx.get(EntityTagService.class);
        PressureDecayTracker antiExploit = ctx.get(PressureDecayTracker.class);
        NoveltyXpTracker noveltyXp = ctx.get(NoveltyXpTracker.class);
        SpiWeaveServicesAdapter spiServices = ctx.get(SpiWeaveServicesAdapter.class);
        FoldRuntime foldRuntime = ctx.get(FoldRuntime.class);
        ReactiveAuraManager auraManager = ctx.get(ReactiveAuraManager.class);
        PlayerBitmaskUpdater bitmaskUpdater = ctx.get(PlayerBitmaskUpdater.class);

        DynamicEventMapper eventMapper = new DynamicEventMapper(plugin, plugin.getSLF4JLogger());
        ReadyWindowTracker readyTracker = new ReadyWindowTracker(content.hud(), content::messages);
        ChargeStateMachine chargeMachine = new ChargeStateMachine(
                content.scheduler(), sessions, foldRuntime, content.hud(), content::snapshot, content::messages);
        ToggleController toggleController = new ToggleController(foldRuntime);
        spiServices.bindToggleStopHandler(toggleController::stopTogglesForSkill);

        MidairJumpGuard midairGuard = new MidairJumpGuard(sessions, content::snapshot);
        XpSourceRouter xpRouter = new XpSourceRouter(sessions, progression, spiServices, antiExploit, noveltyXp);
        EventSubscriptionHub eventHub = new EventSubscriptionHub(plugin, plugin.getSLF4JLogger());
        BuiltinTriggerChannels builtinChannels = new BuiltinTriggerChannels(
                plugin, content.scheduler(), sessions, combatState, entityTags, sandbox,
                content.smeltResolver(), chargeMachine, midairGuard, content::snapshot);

        this.triggerDispatcher = ctx.track(new TriggerDispatcher(
                plugin, content.strandRegistry(), sessions, foldRuntime, auraManager, bitmaskUpdater,
                readyTracker, chargeMachine, toggleController, midairGuard, xpRouter,
                sandbox.worldSandbox(), eventHub, builtinChannels, eventMapper, content::snapshot));
        ctx.get(CombatDamageService.class).bindCritSink(triggerDispatcher);
        ctx.onClose(() -> ctx.get(CombatDamageService.class).bindCritSink(null));

        this.bootBindSummary = triggerDispatcher.rebindAll(content.snapshot(), foldComponent.compileSupport());

        // Subscribe cleanly via PlayerLifecycleBus (zero circular setters!)
        ctx.track(bus.onBrainDemandChanged(eventHub::updatePlayerDemand));
        ctx.track(bus.bindSkillXpGainSink(triggerDispatcher));
        ctx.track(bus.onToggleCleanup(triggerDispatcher::stopUnequippedToggles));
        ctx.track(bus.onPulse((player, session) -> {
            WeaveRegistrySnapshot cur = content.snapshot();
            if (cur != null) triggerDispatcher.tickPeriodicAndToggles(player, session, cur);
        }));
        ctx.track(bus.onLifecycle(triggerDispatcher::dispatchLifecycle));
        ctx.track(bus.onUnload(triggerDispatcher::forgetPlayer));

        ctx.register(WeaveTriggerComponent.class, this);
        ctx.register(EventSubscriptionHub.class, eventHub);
        ctx.register(ChargeStateMachine.class, chargeMachine);
        ctx.register(TriggerDispatcher.class, triggerDispatcher);
    }

    @Override
    public ReloadPrepared prepareReload() {
        return () -> {
            var staged = content.stagedReload();
            if (staged != null) {
                triggerDispatcher.rebindAll(staged.snapshot(), foldComponent.compileSupport());
            }
        };
    }
}

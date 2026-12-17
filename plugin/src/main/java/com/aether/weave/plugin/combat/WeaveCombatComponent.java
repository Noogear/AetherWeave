package com.aether.weave.plugin.combat;

import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.player.PlayerLifecycleBus;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.sandbox.SandboxServices;
import org.bukkit.plugin.Plugin;

/** Autonomous component owning combat state, damage pipeline, entity tags, spatial queries, loot, and tracing. */
public final class WeaveCombatComponent
        implements ComponentLifecycle.Loadable, ComponentLifecycle.Enableable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService content;
    private CombatStateTracker combatState;
    private PressureDecayTracker antiExploit;
    private NoveltyXpTracker noveltyXp;
    private ShieldTokenTracker shields;

    public WeaveCombatComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void load(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        SandboxServices sandbox = ctx.get(SandboxServices.class);

        this.combatState = new CombatStateTracker(content::snapshot);
        this.antiExploit = new PressureDecayTracker();
        content.bootConfig().applyAntiExploit(antiExploit);
        this.noveltyXp = new NoveltyXpTracker();
        this.shields = ctx.track(new ShieldTokenTracker());
        ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer = WeaveTrace.newRecorder(256);
        ctx.onClose(tracer::clearAll);

        SpatialQueryService spatialQueries = new SpatialQueryService(sandbox.combatProtection());
        LootRollerService lootRoller = new LootRollerService(content::snapshot);

        ctx.register(CombatStateTracker.class, combatState);
        ctx.register(PressureDecayTracker.class, antiExploit);
        ctx.register(NoveltyXpTracker.class, noveltyXp);
        ctx.register(ShieldTokenTracker.class, shields);
        ctx.register(ExecutionTraceRecorder.class, tracer);
        ctx.register(SpatialQueryService.class, spatialQueries);
        ctx.register(LootRollerService.class, lootRoller);
    }

    @Override
    public void enable(ComponentContext ctx) {
        PlayerSessionStore sessions = ctx.get(PlayerSessionStore.class);
        PlayerLifecycleBus bus = ctx.get(PlayerLifecycleBus.class);

        EntityTagService entityTags = new EntityTagService(content.scheduler(), sessions::session, content::snapshot);
        CombatDamageService damageService = new CombatDamageService(
                plugin, content.scheduler(), sessions::session, entityTags, content::snapshot);

        ctx.register(EntityTagService.class, entityTags);
        ctx.register(CombatDamageService.class, damageService);

        ctx.track(bus.onUnload(player -> {
            combatState.forgetPlayer(player.getUniqueId());
            noveltyXp.forgetPlayer(player.getUniqueId());
            shields.forgetEntity(player.getUniqueId());
            antiExploit.clearPlayer(player.getUniqueId());
        }));
    }

    @Override
    public ReloadPrepared prepareReload() {
        return () -> {
            shields.clear();
            var staged = content.stagedReload();
            if (staged != null) staged.config().applyAntiExploit(antiExploit);
        };
    }
}

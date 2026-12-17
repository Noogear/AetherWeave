package com.aether.weave.plugin.player;

import com.aether.advancement.AdvancementService;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.packet.advancement.LKeyProjectionHub;
import com.aether.weave.plugin.combat.CombatStateTracker;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.plugin.Plugin;

/** Autonomous component owning player sessions, lifecycle bus, brain compiler, stats/pulse, transactions, and progression. */
public final class WeavePlayerComponent
        implements ComponentLifecycle.Loadable, ComponentLifecycle.Enableable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService content;
    private PlayerLifecycleBus lifecycleBus;
    private WeaveProjectionProvider advTracker;
    private PlayerStatsAndPulseService pulseAndStats;
    private PlayerSessionStore sessionStore;
    private ProgressionService progression;
    private AdvancementSignalService advancementSignals;

    public WeavePlayerComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void load(ComponentContext ctx) {
        this.content = ctx.get(ContentRegistryService.class);
        WeaveStorage storage = ctx.get(WeaveStorage.class);

        this.lifecycleBus = new PlayerLifecycleBus();
        this.advTracker = ctx.track(new WeaveProjectionProvider(
                plugin, content.scheduler(), content.hud(),
                content::snapshot, content::trees, content::messages, content.iconCache()
        ));
        advTracker.rebuildRootIndex(content.trees());
        advTracker.attachTabListener();
        LKeyProjectionHub.sharedOrLocal(plugin).register(plugin, advTracker);

        this.pulseAndStats = new PlayerStatsAndPulseService(
                content.scheduler(), lifecycleBus, content.hud(), advTracker,
                content::snapshot, content::messages
        );
        this.sessionStore = ctx.track(new PlayerSessionStore(
                storage, content.scheduler(), content.hud(), advTracker,
                lifecycleBus, pulseAndStats,
                content::snapshot, content::messages, plugin.getSLF4JLogger()
        ));
        pulseAndStats.bindRebuildCallback(sessionStore::rebuildPlayer);
        advTracker.bindProfiles(id -> sessionStore.profileView(id).orElse(null));
        ctx.registerListener(sessionStore);

        ctx.register(PlayerLifecycleBus.class, lifecycleBus);
        ctx.register(WeaveProjectionProvider.class, advTracker);
        ctx.register(PlayerStatsAndPulseService.class, pulseAndStats);
        ctx.register(PlayerSessionStore.class, sessionStore);
    }

    @Override
    public void enable(ComponentContext ctx) {
        WeaveStorage storage = ctx.get(WeaveStorage.class);
        CombatStateTracker combatState = ctx.get(CombatStateTracker.class);

        var advancements = AdvancementService.find(plugin);
        this.advancementSignals = new AdvancementSignalService(
                plugin, content, advancements, sessionStore,
                () -> ctx.container().find(RuneItemService.class).orElse(null)
        );
        sessionStore.bindAdvancementScanner(advancementSignals::scan);
        advancementSignals.reload();

        SkillTransactionService skillTx = ctx.track(new SkillTransactionService(
                sessionStore, lifecycleBus, combatState, storage, advTracker,
                content::snapshot, () -> advancementSignals
        ));
        this.progression = new ProgressionService(
                sessionStore, lifecycleBus, skillTx, combatState, storage,
                content.scheduler(), content.hud(), advTracker,
                content::snapshot, content::messages, () -> advancementSignals
        );
        ctx.track(lifecycleBus.onUnload(p -> progression.forgetPlayer(p.getUniqueId())));

        ctx.register(AdvancementSignalService.class, advancementSignals);
        ctx.register(SkillTransactionService.class, skillTx);
        ctx.register(ProgressionService.class, progression);
    }

    @Override
    public ReloadPrepared prepareReload() {
        return ReloadPrepared.of(
                () -> {
                    var staged = content.stagedReload();
                    if (staged == null) return;
                    advTracker.rebuildRootIndex(staged.trees());
                    if (advancementSignals != null) advancementSignals.reload();
                    pulseAndStats.clearAttributeCache();
                },
                () -> {
                    var staged = content.stagedReload();
                    if (staged != null) sessionStore.rebuildAllOnline(staged.snapshot());
                }
        );
    }
}

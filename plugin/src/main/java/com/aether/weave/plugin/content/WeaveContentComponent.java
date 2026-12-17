package com.aether.weave.plugin.content;

import com.aether.item.IconPrototypeCache;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.plugin.hook.WeaveAddonLoader;
import com.aether.weave.plugin.ui.HudCompositor;
import org.bukkit.plugin.Plugin;

/**
 * Autonomous component owning YAML compilation, {@link FoldRegistry}, {@link StrandRegistry},
 * addons, messages, scheduler, HUD compositor, and two-phase hot reload staging.
 */
public final class WeaveContentComponent
        implements ComponentLifecycle.Loadable, ComponentLifecycle.ReloadableComponent {

    private final Plugin plugin;
    private ContentRegistryService service;

    public WeaveContentComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void load(ComponentContext ctx) {
        this.service = new ContentRegistryService(plugin);
        service.initialize(ctx);

        ctx.register(ContentRegistryService.class, service);
        ctx.register(FoldRegistry.class, service.foldRegistry());
        ctx.register(StrandRegistry.class, service.strandRegistry());
        ctx.register(DefaultStrandRegistry.class, service.strandRegistry());
        ctx.register(AetherScheduler.class, service.scheduler());
        ctx.register(HudCompositor.class, service.hud());
        ctx.register(IconPrototypeCache.class, service.iconCache());
        ctx.register(WeaveAddonLoader.class, service.addonLoader());
    }

    @Override
    public ReloadPrepared prepareReload() {
        return service.prepareReload();
    }
}

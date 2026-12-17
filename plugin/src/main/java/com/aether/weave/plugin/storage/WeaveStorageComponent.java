package com.aether.weave.plugin.storage;

import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.weave.plugin.content.ContentRegistryService;
import org.bukkit.plugin.Plugin;

/** Autonomous component owning SQLite/MySQL profile persistence ({@link WeaveStorage}). */
public final class WeaveStorageComponent implements ComponentLifecycle.Loadable {

    private final Plugin plugin;

    public WeaveStorageComponent(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void load(ComponentContext ctx) throws Exception {
        ContentRegistryService content = ctx.get(ContentRegistryService.class);
        WeaveStorage storage = ctx.track(new WeaveStorage(
                plugin.getDataFolder().toPath(),
                content.bootConfig().database(),
                plugin.getSLF4JLogger()
        ));
        storage.initialize();
        ctx.register(WeaveStorage.class, storage);
    }
}

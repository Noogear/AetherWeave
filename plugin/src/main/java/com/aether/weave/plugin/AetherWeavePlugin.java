package com.aether.weave.plugin;

import com.aether.command.Reply;
import com.aether.config.paper.MessageBundle;
import com.aether.kernel.AetherPlugin;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.combat.WeaveCombatComponent;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.content.WeaveContentComponent;
import com.aether.weave.plugin.fold.WeaveFoldComponent;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.loom.WeaveLoomAndUiComponent;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.WeavePlayerComponent;
import com.aether.weave.plugin.sandbox.WeaveSandboxComponent;
import com.aether.weave.plugin.storage.WeaveStorageComponent;
import com.aether.weave.plugin.trigger.WeaveTriggerComponent;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Pure component-driven {@link AetherPlugin} entrypoint for AetherWeave (Paper / Folia 26.3+).
 */
public final class AetherWeavePlugin extends AetherPlugin {

    public record ReloadReport(
            boolean success,
            int disciplines,
            int skills,
            int augments,
            int warnings,
            int errors,
            long elapsedMs,
            String summary
    ) {}

    @Override
    protected List<Object> components() {
        return List.of(
                new WeaveContentComponent(this),
                new WeaveStorageComponent(this),
                new WeaveSandboxComponent(this),
                new WeaveCombatComponent(this),
                new WeavePlayerComponent(this),
                new WeaveFoldComponent(this),
                new WeaveTriggerComponent(this),
                new WeaveLoomAndUiComponent(this)
        );
    }

    public AetherWeaveApi api() { return get(AetherWeaveApi.class); }
    public ReloadReport reloadAll() { return get(ContentRegistryService.class).reloadAll(); }
    public List<Path> exportSchemas() throws IOException { return get(ContentRegistryService.class).exportSchemas(); }
    public Reply castBoundSlot(Player player, String slot) { return get(WeaveLoomAndUiComponent.class).castBoundSlot(player, slot); }

    public WeaveRegistrySnapshot snapshot() { return get(ContentRegistryService.class).snapshot(); }
    public AetherScheduler scheduler() { return get(AetherScheduler.class); }
    public PlayerSessionStore sessions() { return get(PlayerSessionStore.class); }
    public ProgressionService progression() { return get(ProgressionService.class); }
    public WeaveProjectionProvider advancements() { return get(WeaveProjectionProvider.class); }
    public WeaveMenuAndDialogHost ui() { return get(WeaveMenuAndDialogHost.class); }
    public MessageBundle messages() { return get(ContentRegistryService.class).messages(); }

    @SuppressWarnings("unchecked")
    public ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer() { return get(ExecutionTraceRecorder.class); }

    public CastingStanceManager castingStance() { return get(CastingStanceManager.class); }
    public RuneItemService runeItems() { return get(RuneItemService.class); }
}

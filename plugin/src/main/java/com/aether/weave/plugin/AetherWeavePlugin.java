package com.aether.weave.plugin;

import com.aether.command.Reply;
import com.aether.config.paper.MessageBundle;
import com.aether.kernel.AetherPlugin;
import com.aether.kernel.ModuleGraph;
import com.aether.packet.fx.FxBudget;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.hook.WeaveAddonLoader;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneForgeService;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.PipelineRunner;
import com.aether.weave.plugin.runtime.TriggerDispatcher;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Thin {@link AetherPlugin} microkernel entrypoint for AetherWeave (Paper / Folia 26.3+).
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

    private final WeaveRuntimeBootstrap rt = new WeaveRuntimeBootstrap(this);
    private final com.aether.weave.api.AetherWeaveApi api = new WeaveApiImpl(rt);

    public com.aether.weave.api.AetherWeaveApi api() { return api; }

    @Override
    protected void installModules(ModuleGraph graph) {
        graph.addModule("content", rt::startContent);
        graph.addModule("storage", rt::startStorage, "content");
        graph.addModule("runtime", rt::startRuntime, "storage");
        graph.addModule("loom", rt::startLoom, "runtime");
    }

    public ReloadReport reloadAll() { return rt.reloadAll(); }
    public List<Path> exportSchemas() throws IOException { return rt.exportSchemas(); }
    public Reply castBoundSlot(Player player, String slot) { return rt.castBoundSlot(player, slot); }

    public WeaveRegistrySnapshot snapshot() { return rt.snapshotRef.get(); }
    public Map<WeaveKey, CompiledTree> trees() { return rt.treesRef.get(); }
    public AetherScheduler scheduler() { return rt.scheduler; }
    public WeavePlayerManager players() { return rt.playerManager; }
    public WeaveProjectionProvider advancements() { return rt.advTracker; }
    public WeaveMenuAndDialogHost ui() { return rt.uiHost; }
    public MessageBundle messages() { return rt.messages; }
    public ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer() { return rt.tracer; }
    public PipelineRunner pipelineRunner() { return rt.pipelineRunner; }
    public TriggerDispatcher triggerDispatcher() { return rt.triggerDispatcher; }
    public FxBudget fxBudget() { return rt.fxBudget; }
    public WeaveAddonLoader addonLoader() { return rt.addonLoader; }
    public CastingStanceManager castingStance() { return rt.castingStance; }
    public RuneItemService runeItems() { return rt.runeItems; }
    public RuneForgeService runeForge() { return rt.runeForge; }
}

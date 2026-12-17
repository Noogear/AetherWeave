package com.aether.weave.plugin.content;

import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.diagnostic.DiagnosticEntry;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.item.IconPrototypeCache;
import com.aether.item.VanillaSmeltResolver;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ReloadCoordinator;
import com.aether.kernel.ReloadPrepared;
import com.aether.packet.hud.HudArbitrator;
import com.aether.registry.RegistrationHandle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.weave.engine.compile.SchemaExporter;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.builtin.ModuleActionAdapter;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.plugin.AetherWeavePlugin;
import com.aether.weave.plugin.hook.WeaveAddonLoader;
import com.aether.weave.plugin.ui.HudCompositor;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cohesive content &amp; registry service owning {@link FoldRegistry}, {@link DefaultStrandRegistry},
 * compiled {@link WeaveRegistrySnapshot} / skill trees, {@link MessageBundle}, {@link AetherScheduler},
 * {@link HudCompositor}, {@link IconPrototypeCache}, {@link VanillaSmeltResolver}, and two-phase hot reload.
 */
public final class ContentRegistryService {

    public record StagedReload(
            WeaveRegistrySnapshot snapshot,
            Map<WeaveKey, CompiledTree> trees,
            WeaveConfig.LoadedConfig config,
            int warnings,
            long startMs
    ) {}

    private static final class ReloadAbortException extends RuntimeException {
        final AetherWeavePlugin.ReloadReport report;

        ReloadAbortException(AetherWeavePlugin.ReloadReport report) {
            super(report.summary());
            this.report = report;
        }
    }

    private final Plugin plugin;
    private final DefaultStrandRegistry strandRegistry = new DefaultStrandRegistry();
    private final FoldRegistry foldRegistry = new FoldRegistry();
    private final BuiltinContentPack builtinPack = new BuiltinContentPack();
    private final WeaveCompiler compiler = new WeaveCompiler(strandRegistry, foldRegistry);
    private final VanillaSmeltResolver smeltResolver = new VanillaSmeltResolver();

    private final AtomicReference<WeaveRegistrySnapshot> snapshotRef = new AtomicReference<>();
    private final AtomicReference<Map<WeaveKey, CompiledTree>> treesRef = new AtomicReference<>(Map.of());
    private final AtomicReference<@Nullable StagedReload> stagedReload = new AtomicReference<>();
    private final AtomicReference<AetherWeavePlugin.@Nullable ReloadReport> lastReloadReport = new AtomicReference<>();
    private final Set<WeaveKey> coreModuleIds = new HashSet<>();
    private final List<RegistrationHandle> addonModuleHandles = new ArrayList<>();

    private volatile ReloadCoordinator reloadCoordinator;
    private volatile WeaveConfig.LoadedConfig bootConfig = WeaveConfig.LoadedConfig.DEFAULTS;
    private ConfigManager configManager;
    private volatile MessageBundle messages;
    private AetherScheduler scheduler;
    private HudCompositor hud;
    private IconPrototypeCache iconCache;
    private WeaveAddonLoader addonLoader;
    private int bootAddonPacks;

    public ContentRegistryService(Plugin plugin) {
        this.plugin = plugin;
    }

    void initialize(ComponentContext ctx) {
        this.reloadCoordinator = ctx.reloader();
        Path dataDir = plugin.getDataFolder().toPath();

        FoldRegistryBootstrap.registerPaperDefaults(foldRegistry, strandRegistry, builtinPack);
        for (MechanicModule mod : strandRegistry.allModules()) {
            coreModuleIds.add(mod.id());
        }

        this.iconCache = ctx.track(new IconPrototypeCache());
        WeaveConfig.extractMissingDefaults(
                dataDir, builtinPack.defaultYamlResources(), this::openDefaultResource, plugin.getSLF4JLogger());

        this.addonLoader = ctx.track(new WeaveAddonLoader(
                dataDir, plugin.getClass().getClassLoader(), ctx.container(), strandRegistry, plugin.getSLF4JLogger()));
        this.bootAddonPacks = addonLoader.reloadAddons();
        syncAddonModules();
        ctx.onClose(this::clearAddonModuleHandles);

        this.configManager = ConfigManager.builder().format(YamlFormat.create()).build();
        ResourceProvider defaultsProvider = this::openDefaultResource;
        this.bootConfig = WeaveConfig.load(dataDir.resolve("config.yml"));

        WeaveCompiler.CompileResult initial = compiler.compile(dataDir);
        if (!initial.isSuccess()) {
            throw new IllegalStateException("Failed to compile AetherWeave YAML definitions:\n" + initial.diagnostics().formatAll());
        }
        if (initial.diagnostics().hasWarnings()) {
            plugin.getSLF4JLogger().warn("AetherWeave config warnings:\n{}", initial.diagnostics().formatAll());
        }
        WeaveRegistrySnapshot snap = initial.snapshot();
        Map<WeaveKey, CompiledTree> trees = GraphCompiler.compileAll(snap);
        snapshotRef.set(snap);
        treesRef.set(trees);

        this.messages = MessageBundle.builder(configManager, dataDir.resolve("lang"))
                .defaultLocale(WeaveConfig.parseLocale(snap.settings().locale()))
                .plugin(plugin)
                .defaults(defaultsProvider, "lang/zh_CN.yml", "lang/en_US.yml")
                .load();

        this.scheduler = ctx.track(new AetherScheduler(plugin));
        this.hud = ctx.track(new HudCompositor());
        this.hud.attachArbitrator(HudArbitrator.sharedOrLocal(plugin));
    }

    public DefaultStrandRegistry strandRegistry() { return strandRegistry; }
    public FoldRegistry foldRegistry() { return foldRegistry; }
    public WeaveRegistrySnapshot snapshot() { return snapshotRef.get(); }
    public Map<WeaveKey, CompiledTree> trees() { return treesRef.get(); }
    public WeaveConfig.LoadedConfig bootConfig() { return bootConfig; }
    public ConfigManager configManager() { return configManager; }
    public MessageBundle messages() { return messages; }
    public AetherScheduler scheduler() { return scheduler; }
    public HudCompositor hud() { return hud; }
    public IconPrototypeCache iconCache() { return iconCache; }
    public VanillaSmeltResolver smeltResolver() { return smeltResolver; }
    public WeaveAddonLoader addonLoader() { return addonLoader; }
    public int bootAddonPacks() { return bootAddonPacks; }
    public @Nullable StagedReload stagedReload() { return stagedReload.get(); }

    public void recordReloadReport(AetherWeavePlugin.ReloadReport report) {
        lastReloadReport.set(report);
    }

    public @Nullable InputStream openDefaultResource(String relPath) {
        String clean = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        if (!clean.startsWith("defaults/")) clean = "defaults/" + clean;
        return plugin.getClass().getClassLoader().getResourceAsStream(clean);
    }

    public List<Path> exportSchemas() throws IOException {
        return SchemaExporter.exportAll(plugin.getDataFolder().toPath().resolve(".schema"), strandRegistry, snapshotRef.get());
    }

    public AetherWeavePlugin.ReloadReport reloadAll() {
        ReloadCoordinator coordinator = this.reloadCoordinator;
        if (coordinator == null) {
            return new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, 0L, "Reload coordinator unavailable");
        }
        lastReloadReport.set(null);
        try {
            com.aether.kernel.ReloadReport report = coordinator.reloadSync();
            return switch (report) {
                case com.aether.kernel.ReloadReport.AlreadyRunning _ ->
                        new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, 0L, "Reload already in progress");
                case com.aether.kernel.ReloadReport.Failure f -> {
                    if (f.cause() instanceof ReloadAbortException aborted) yield aborted.report;
                    yield new AetherWeavePlugin.ReloadReport(false, 0, 0, 0, 0, 1, f.durationMillis(), f.message());
                }
                case com.aether.kernel.ReloadReport.Success s -> {
                    AetherWeavePlugin.ReloadReport detailed = lastReloadReport.get();
                    if (detailed != null) yield detailed;
                    WeaveRegistrySnapshot cur = snapshotRef.get();
                    yield new AetherWeavePlugin.ReloadReport(true,
                            cur != null ? cur.disciplines().size() : 0,
                            cur != null ? cur.skills().size() : 0,
                            cur != null ? cur.runes().size() : 0,
                            0, 0, s.durationMillis(), "");
                }
            };
        } finally {
            stagedReload.set(null);
        }
    }

    ReloadPrepared prepareReload() {
        long start = System.currentTimeMillis();
        Path dataDir = plugin.getDataFolder().toPath();
        if (addonLoader != null) {
            addonLoader.reloadAddons();
            syncAddonModules();
        }
        WeaveCompiler.CompileResult res = compiler.compile(dataDir);
        if (!res.isSuccess()) {
            plugin.getSLF4JLogger().error("AetherWeave reload aborted (old snapshot preserved):\n{}", res.diagnostics().formatAll());
            String firstLine = res.diagnostics().entries().stream()
                    .filter(e -> e.severity() == DiagnosticSeverity.ERROR)
                    .findFirst().map(DiagnosticEntry::format).orElse("see console");
            throw new ReloadAbortException(new AetherWeavePlugin.ReloadReport(
                    false, 0, 0, 0, (int) res.diagnostics().warningCount(),
                    (int) res.diagnostics().errorCount(), System.currentTimeMillis() - start, firstLine));
        }
        if (res.diagnostics().hasWarnings()) {
            plugin.getSLF4JLogger().warn("AetherWeave reload warnings:\n{}", res.diagnostics().formatAll());
        }
        WeaveRegistrySnapshot next = res.snapshot();
        Map<WeaveKey, CompiledTree> nextTrees = GraphCompiler.compileAll(next);
        WeaveConfig.LoadedConfig nextConfig = WeaveConfig.load(dataDir.resolve("config.yml"));
        StagedReload staged = new StagedReload(next, nextTrees, nextConfig, (int) res.diagnostics().warningCount(), start);
        stagedReload.set(staged);

        WeaveRegistrySnapshot prevSnap = snapshotRef.get();
        Map<WeaveKey, CompiledTree> prevTrees = treesRef.get();
        WeaveConfig.LoadedConfig prevConfig = bootConfig;

        return ReloadPrepared.of(
                () -> {
                    treesRef.set(staged.trees());
                    snapshotRef.set(staged.snapshot());
                    bootConfig = staged.config();
                    smeltResolver.invalidate();
                    if (iconCache != null) iconCache.clear();
                    messages.setDefaultLocale(WeaveConfig.parseLocale(staged.snapshot().settings().locale()));
                    messages.reload();
                },
                () -> {
                    treesRef.set(prevTrees);
                    snapshotRef.set(prevSnap);
                    bootConfig = prevConfig;
                },
                () -> {}
        );
    }

    private synchronized void syncAddonModules() {
        clearAddonModuleHandles();
        for (MechanicModule mod : strandRegistry.allModules()) {
            if (!coreModuleIds.contains(mod.id())) {
                addonModuleHandles.add(foldRegistry.registerAction(
                        new ModuleActionAdapter(mod), "aetherweave:addon", FoldRegistry.PRIORITY_ADDON));
            }
        }
    }

    private synchronized void clearAddonModuleHandles() {
        for (RegistrationHandle h : addonModuleHandles) {
            try { h.close(); } catch (Throwable ignored) {}
        }
        addonModuleHandles.clear();
    }
}

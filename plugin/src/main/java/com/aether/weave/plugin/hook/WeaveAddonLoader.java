package com.aether.weave.plugin.hook;

import com.aether.config.core.ConfigManager;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.view.ConfigSection;
import com.aether.config.yaml.YamlFormat;
import com.aether.extension.AddonManager;
import com.aether.extension.AddonManifest;
import com.aether.extension.DagAddonClassLoader;
import com.aether.kernel.ComponentContainer;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.WeaveContentPack;
import com.aether.weave.api.spi.StrandRuntime.ConditionCompiler;
import com.aether.weave.api.spi.StrandRuntime.DeliveryCompiler;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.api.spi.StrandRuntime.TriggerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Isolated JAR addon loader powered by {@code AetherLib:aether-extension}'s unified
 * {@link AddonManager} ({@link DagAddonClassLoader} + topological dependency sorting +
 * per-addon child {@link ComponentContainer} LIFO cleanup).
 */
public final class WeaveAddonLoader implements AutoCloseable {

    private static final List<String> BLOCKED_PREFIXES = List.of(
            "com.aether.weave.engine.",
            "com.aether.weave.plugin."
    );
    private static final List<String> PARENT_FIRST_PREFIXES = List.of(
            "com.aether.weave.api."
    );
    private static final ConfigManager MANIFEST_CONFIG = ConfigManager.builder()
            .format(YamlFormat.create())
            .build();

    private final Path addonsDir;
    private final Path dataDir;
    private final StrandRegistry registry;
    private final Logger logger;
    private final AddonManager<ContentPackAddon> addonManager;

    private volatile List<String> loadedPacks = List.of();

    public WeaveAddonLoader(
            Path dataDir,
            ClassLoader hostClassLoader,
            @Nullable ComponentContainer parentContainer,
            StrandRegistry registry,
            Logger logger
    ) {
        this.dataDir = dataDir;
        this.addonsDir = dataDir.resolve("addons");
        this.registry = registry;
        this.logger = logger;
        this.addonManager = new AddonManager<>(
                hostClassLoader,
                parentContainer,
                BLOCKED_PREFIXES,
                PARENT_FIRST_PREFIXES,
                err -> logger.warn("Error in AetherWeave addon lifecycle", err)
        );
    }

    /** Unloads previously loaded addon JARs (reverse topological LIFO) and scans {@code addons/*.jar}. */
    public synchronized int reloadAddons() {
        unloadAll();
        try {
            Files.createDirectories(addonsDir);
        } catch (IOException ex) {
            logger.warn("Could not create addons directory {}: {}", addonsDir, ex.getMessage());
            return 0;
        }

        List<Path> jars;
        try (Stream<Path> s = Files.list(addonsDir)) {
            jars = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException ex) {
            logger.warn("Failed scanning addons directory {}: {}", addonsDir, ex.getMessage());
            return 0;
        }
        if (jars.isEmpty()) {
            loadedPacks = List.of();
            return 0;
        }

        List<AddonManager.DiscoveryEntry> discovered = new ArrayList<>(jars.size());
        for (Path jar : jars) {
            discovered.add(new AddonManager.DiscoveryEntry(readManifestOrDefault(jar), jar));
        }

        Set<String> externalPlugins = collectEnabledPlugins();
        List<String> packIds = new ArrayList<>();
        Map<String, String> failures = addonManager.loadAll(
                discovered,
                externalPlugins,
                (manifest, loader) -> new ContentPackAddon(manifest.id(), loader, packIds)
        );
        failures.forEach((id, reason) ->
                logger.error("Failed loading AetherWeave addon '{}': {}", id, reason));

        this.loadedPacks = List.copyOf(packIds);
        return packIds.size();
    }

    public List<String> loadedPacks() {
        return loadedPacks;
    }

    public synchronized void unloadAll() {
        addonManager.close();
        loadedPacks = List.of();
    }

    @Override
    public void close() {
        unloadAll();
    }

    private static Set<String> collectEnabledPlugins() {
        if (Bukkit.getServer() == null) return Set.of();
        Set<String> out = new HashSet<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (p.isEnabled()) out.add(p.getName());
        }
        return out;
    }

    private static AddonManifest readManifestOrDefault(Path jar) {
        String fileName = jar.getFileName().toString();
        String fallbackId = fileName.substring(0, fileName.length() - 4);
        try (JarFile jf = new JarFile(jar.toFile())) {
            JarEntry entry = jf.getJarEntry("addon.yml");
            if (entry != null) {
                try (InputStream in = jf.getInputStream(entry);
                     InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    ConfigSection sec = MANIFEST_CONFIG.parseSection(fileName + "!/addon.yml", reader, new ConfigDiagnostics());
                    String id = sec.getString("id", fallbackId);
                    String name = sec.getString("name", id);
                    String version = sec.getString("version", "1.0.0");
                    String apiVersion = sec.getString("api-version", "1.0");
                    String mainClass = sec.getString("main", WeaveContentPack.class.getName());
                    List<String> depend = sec.getStringList("depend");
                    List<String> softDepend = sec.getStringList("softdepend");
                    List<String> authors = sec.getStringList("authors");
                    return new AddonManifest(id, name, version, apiVersion, mainClass, depend, softDepend, authors);
                }
            }
        } catch (Exception ignored) {
        }
        return new AddonManifest(
                fallbackId, fallbackId, "1.0.0", "1.0",
                WeaveContentPack.class.getName(), List.of(), List.of(), List.of()
        );
    }

    private void extractMissingAddonDefaults(ClassLoader cl, List<String> resources) {
        if (resources == null || resources.isEmpty()) return;
        for (String rel : resources) {
            if (rel == null || rel.isBlank()) continue;
            String clean = rel.startsWith("/") ? rel.substring(1) : rel;
            Path target = dataDir.resolve(clean).normalize();
            if (!target.startsWith(dataDir.normalize()) || Files.exists(target)) continue;
            String lookup = clean.startsWith("defaults/") ? clean : "defaults/" + clean;
            InputStream raw = cl.getResourceAsStream(lookup);
            if (raw == null) raw = cl.getResourceAsStream(clean);
            if (raw == null) continue;
            try (InputStream in = raw) {
                Files.createDirectories(target.getParent());
                Files.copy(in, target);
            } catch (IOException ex) {
                logger.warn("Failed extracting addon default resource '{}': {}", rel, ex.getMessage());
            }
        }
    }

    private final class ContentPackAddon implements AddonManager.ManagedAddon, ComponentLifecycle.Enableable {
        private final String addonId;
        private final DagAddonClassLoader classLoader;
        private final List<String> packIdSink;

        ContentPackAddon(String addonId, DagAddonClassLoader classLoader, List<String> packIdSink) {
            this.addonId = addonId;
            this.classLoader = classLoader;
            this.packIdSink = packIdSink;
        }

        @Override
        public void enable(ComponentContext ctx) {
            StrandRegistry tracked = new ScopedRegistry(registry, ctx);
            ServiceLoader<WeaveContentPack> loader = ServiceLoader.load(WeaveContentPack.class, classLoader);
            int countInJar = 0;
            for (WeaveContentPack pack : loader) {
                pack.registerPrimitives(tracked);
                extractMissingAddonDefaults(classLoader, pack.defaultYamlResources());
                packIdSink.add(pack.packId());
                countInJar++;
            }
            if (countInJar == 0) {
                logger.warn("Addon JAR '{}' contained no META-INF/services/{} entries.",
                        addonId, WeaveContentPack.class.getName());
            } else {
                logger.info("Loaded AetherWeave addon '{}' ({} content pack(s)).", addonId, countInJar);
            }
        }
    }

    private record ScopedRegistry(StrandRegistry delegate, ComponentContext ctx) implements StrandRegistry {
        @Override public AutoCloseable register(PrimitiveMetadata metadata) { return ctx.track(delegate.register(metadata)); }
        @Override public AutoCloseable registerCondition(PrimitiveMetadata metadata, ConditionCompiler compiler) { return ctx.track(delegate.registerCondition(metadata, compiler)); }
        @Override public AutoCloseable registerEffect(PrimitiveMetadata metadata, EffectCompiler compiler) { return ctx.track(delegate.registerEffect(metadata, compiler)); }
        @Override public AutoCloseable registerTargeter(PrimitiveMetadata metadata, TargeterCompiler compiler) { return ctx.track(delegate.registerTargeter(metadata, compiler)); }
        @Override public AutoCloseable registerDelivery(PrimitiveMetadata metadata, DeliveryCompiler compiler) { return ctx.track(delegate.registerDelivery(metadata, compiler)); }
        @Override public AutoCloseable registerModifier(PrimitiveMetadata metadata, ModifierHandler handler) { return ctx.track(delegate.registerModifier(metadata, handler)); }
        @Override public AutoCloseable registerTriggerAdapter(TriggerAdapter adapter) { return ctx.track(delegate.registerTriggerAdapter(adapter)); }
        @Override public AutoCloseable registerModule(MechanicModule module) { return ctx.track(delegate.registerModule(module)); }

        @Override public @Nullable PrimitiveMetadata find(Category category, String id) { return delegate.find(category, id); }
        @Override public Collection<PrimitiveMetadata> all(Category category) { return delegate.all(category); }
        @Override public Collection<String> ids(Category category) { return delegate.ids(category); }
        @Override public @Nullable ConditionCompiler conditionCompiler(String id) { return delegate.conditionCompiler(id); }
        @Override public @Nullable EffectCompiler effectCompiler(String id) { return delegate.effectCompiler(id); }
        @Override public @Nullable TargeterCompiler targeterCompiler(String id) { return delegate.targeterCompiler(id); }
        @Override public @Nullable DeliveryCompiler deliveryCompiler(String id) { return delegate.deliveryCompiler(id); }
        @Override public @Nullable ModifierHandler modifierHandler(String id) { return delegate.modifierHandler(id); }
        @Override public Collection<TriggerAdapter> triggerAdapters() { return delegate.triggerAdapters(); }
        @Override public @Nullable MechanicModule findModule(WeaveKey id) { return delegate.findModule(id); }
        @Override public Collection<MechanicModule> allModules() { return delegate.allModules(); }
    }
}

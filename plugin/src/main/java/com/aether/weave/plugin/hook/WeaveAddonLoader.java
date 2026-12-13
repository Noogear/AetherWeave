package com.aether.weave.plugin.hook;

import com.aether.extension.DagAddonClassLoader;
import com.aether.extension.ResourceScope;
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
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.ServiceLoader;
import java.util.stream.Stream;

/**
 * Isolated JAR addon loader built on {@code AetherLib:aether-extension}
 * ({@link DagAddonClassLoader} + {@link ResourceScope}).
 *
 * <p>Scans {@code plugins/AetherWeave/addons/*.jar}, blocks access to internal
 * {@code com.aether.weave.engine.} and {@code com.aether.weave.plugin.} packages,
 * loads {@link WeaveContentPack} providers via {@link ServiceLoader}, and tracks every
 * registered strand primitive, Tier 3 {@link MechanicModule}, and {@link ClassLoader}
 * in LIFO order so reload/shutdown leaves zero leaks.
 */
public final class WeaveAddonLoader implements AutoCloseable {

    private static final List<String> BLOCKED_PREFIXES = List.of(
            "com.aether.weave.engine.",
            "com.aether.weave.plugin."
    );
    private static final List<String> PARENT_FIRST_PREFIXES = List.of(
            "com.aether.weave.api."
    );

    private final Path addonsDir;
    private final Path dataDir;
    private final ClassLoader hostClassLoader;
    private final StrandRegistry registry;
    private final Logger logger;

    private @Nullable ResourceScope activeScope;
    private volatile List<String> loadedPacks = List.of();

    public WeaveAddonLoader(
            Path dataDir,
            ClassLoader hostClassLoader,
            StrandRegistry registry,
            Logger logger
    ) {
        this.dataDir = dataDir;
        this.addonsDir = dataDir.resolve("addons");
        this.hostClassLoader = hostClassLoader;
        this.registry = registry;
        this.logger = logger;
    }

    /** Unloads previously loaded addon JARs (LIFO) and scans {@code addons/*.jar}. */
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
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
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

        ResourceScope scope = new ResourceScope(err -> logger.warn("Error closing addon resource", err));
        List<String> packIds = new ArrayList<>();
        List<DagAddonClassLoader> loadedCl = new ArrayList<>();

        for (Path jar : jars) {
            String fileName = jar.getFileName().toString();
            String addonId = fileName.substring(0, fileName.length() - 4);
            try {
                DagAddonClassLoader cl = new DagAddonClassLoader(
                        addonId, jar, hostClassLoader, BLOCKED_PREFIXES, PARENT_FIRST_PREFIXES, loadedCl);
                // Track classloader FIRST so LIFO closes primitive registrations before closing JAR file!
                scope.track(cl);
                loadedCl.add(cl);

                StrandRegistry tracked = new ScopedRegistry(registry, scope);
                ServiceLoader<WeaveContentPack> loader = ServiceLoader.load(WeaveContentPack.class, cl);
                int countInJar = 0;
                for (WeaveContentPack pack : loader) {
                    pack.registerPrimitives(tracked);
                    extractMissingAddonDefaults(cl, pack.defaultYamlResources());
                    packIds.add(pack.packId());
                    countInJar++;
                }
                if (countInJar == 0) {
                    logger.warn("Addon JAR '{}' contained no META-INF/services/{} entries.",
                            fileName, WeaveContentPack.class.getName());
                } else {
                    logger.info("Loaded AetherWeave addon '{}' ({} content pack(s)).", fileName, countInJar);
                }
            } catch (Throwable ex) {
                logger.error("Failed loading AetherWeave addon JAR '{}': {}", fileName, ex.getMessage(), ex);
            }
        }

        this.activeScope = scope;
        this.loadedPacks = List.copyOf(packIds);
        return packIds.size();
    }

    public List<String> loadedPacks() {
        return loadedPacks;
    }

    public synchronized void unloadAll() {
        if (activeScope != null) {
            activeScope.close();
            activeScope = null;
        }
        loadedPacks = List.of();
    }

    @Override
    public void close() {
        unloadAll();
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

    private record ScopedRegistry(StrandRegistry delegate, ResourceScope scope) implements StrandRegistry {
        @Override public AutoCloseable register(PrimitiveMetadata metadata) { return scope.track(delegate.register(metadata)); }
        @Override public AutoCloseable registerCondition(PrimitiveMetadata metadata, ConditionCompiler compiler) { return scope.track(delegate.registerCondition(metadata, compiler)); }
        @Override public AutoCloseable registerEffect(PrimitiveMetadata metadata, EffectCompiler compiler) { return scope.track(delegate.registerEffect(metadata, compiler)); }
        @Override public AutoCloseable registerTargeter(PrimitiveMetadata metadata, TargeterCompiler compiler) { return scope.track(delegate.registerTargeter(metadata, compiler)); }
        @Override public AutoCloseable registerDelivery(PrimitiveMetadata metadata, DeliveryCompiler compiler) { return scope.track(delegate.registerDelivery(metadata, compiler)); }
        @Override public AutoCloseable registerModifier(PrimitiveMetadata metadata, ModifierHandler handler) { return scope.track(delegate.registerModifier(metadata, handler)); }
        @Override public AutoCloseable registerTriggerAdapter(TriggerAdapter adapter) { return scope.track(delegate.registerTriggerAdapter(adapter)); }
        @Override public AutoCloseable registerModule(MechanicModule module) { return scope.track(delegate.registerModule(module)); }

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

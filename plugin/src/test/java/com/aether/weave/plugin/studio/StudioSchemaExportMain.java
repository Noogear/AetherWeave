package com.aether.weave.plugin.studio;

import com.aether.registry.StudioManifestHub;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.plugin.content.FoldRegistryBootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Headless build-time exporter invoked by Gradle task {@code :plugin:exportStudioSchema}.
 * Generates {@code AetherStudio/src/generated/weaveSchema.json} strictly from open-registry
 * Java SSOT descriptors ({@link FoldRegistry} + {@link DefaultStrandRegistry}, zero sample workspace entities).
 */
public final class StudioSchemaExportMain {

    private StudioSchemaExportMain() {}

    public static String renderSchemaJson() {
        var foldRegistry = new FoldRegistry();
        var strandRegistry = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldRegistry, strandRegistry);
        return StudioManifestHub.toJson(
                WeaveStudioManifestContributor.describeEngineSchema(foldRegistry, strandRegistry));
    }

    public static void main(String[] args) throws Exception {
        Path out = args.length > 0
                ? Path.of(args[0])
                : Path.of("../../AetherStudio/src/generated/weaveSchema.json").toAbsolutePath().normalize();
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        String json = renderSchemaJson();
        Files.writeString(out, json, StandardCharsets.UTF_8);
        System.out.println("Exported AetherWeave SSOT schema -> " + out + " (" + json.length() + " chars)");
    }
}

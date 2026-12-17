package com.aether.weave.plugin;

import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.dialog.BootstrapDialogRegistrar;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Paper 26.3 bootstrapper mounting AetherWeave's {@code quick-action} dialog entries into the
 * native Minecraft ESC Pause Screen / Quick Actions menu via {@link BootstrapDialogRegistrar}.
 */
public final class AetherWeaveBootstrap implements PluginBootstrap {

    private static final List<String> BOOTSTRAP_DEFAULTS = List.of(
            "lang/zh_CN.yml",
            "lang/en_US.yml",
            "dialogs/codex_quick.yml",
            "dialogs/skill_detail.yml"
    );

    @Override
    public void bootstrap(@NotNull BootstrapContext context) {
        Path dataDir = context.getDataDirectory();
        try {
            extractMissing(dataDir);
            ConfigManager cm = ConfigManager.builder().format(YamlFormat.create()).build();
            ResourceProvider rp = path -> AetherWeaveBootstrap.class.getClassLoader().getResourceAsStream("defaults/" + path);
            MessageBundle bundle = MessageBundle.builder(cm, dataDir.resolve("lang"))
                    .defaultLocale(Locale.SIMPLIFIED_CHINESE)
                    .defaults(rp, "lang/zh_CN.yml", "lang/en_US.yml")
                    .load();
            Path dialogsDir = dataDir.resolve("dialogs");
            if (Files.isDirectory(dialogsDir)) {
                BootstrapDialogRegistrar.register(context, dialogsDir, "aetherweave", bundle, reg ->
                        reg.registerValidationStubs(
                                java.util.Set.of("weave:open-hub", "weave:open-loadouts", "weave:sync-adv", "weave:detail-action")
                        )
                );
            }
        } catch (Throwable ex) {
            context.getLogger().warn("Skipped bootstrap dialog registration (will retry at runtime): {}", ex.getMessage());
        }
    }

    private static void extractMissing(Path dataDir) throws IOException {
        ClassLoader cl = AetherWeaveBootstrap.class.getClassLoader();
        for (String rel : BOOTSTRAP_DEFAULTS) {
            Path target = dataDir.resolve(rel);
            if (Files.exists(target)) continue;
            try (InputStream in = cl.getResourceAsStream("defaults/" + rel)) {
                if (in == null) continue;
                Files.createDirectories(target.getParent());
                Files.copy(in, target);
            }
        }
    }
}

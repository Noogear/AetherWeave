package com.aether.weave.plugin;

import com.aether.config.annotation.Default;
import com.aether.config.annotation.Key;
import com.aether.config.bind.NamingStrategy;
import com.aether.config.bind.SyncMode;
import com.aether.config.bind.UnknownKeyPolicy;
import com.aether.config.core.ConfigManager;
import com.aether.config.yaml.YamlFormat;
import com.aether.database.DatabaseConfig;
import com.aether.hook.hud.ExternalHudDetector;
import com.aether.weave.engine.antiexploit.AntiExploitEngine;
import com.aether.weave.engine.compile.UnitParser;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.LoomBlockListener;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.runtime.ChargeStateMachine;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.PacketEventsHudBridge;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;
import net.kyori.adventure.bossbar.BossBar;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Declarative {@code aether-config} record-bound loader for {@code config.yml} sections
 * (database, anti-exploit, HUD, Loom) and default resource extraction.
 */
final class WeaveConfigLoader {

    private static final ConfigManager CONFIG_MANAGER = ConfigManager.builder()
            .format(YamlFormat.create())
            .naming(NamingStrategy.KEBAB_CASE)
            .unknownKeys(UnknownKeyPolicy.IGNORE)
            .syncMode(SyncMode.READ_ONLY)
            .strictMode(false)
            .build();

    public record DatabaseRaw(
            @Default("SQLITE") String type,
            @Default("data/storage.db") String file,
            @Default("127.0.0.1") String host,
            @Default("3306") int port,
            @Default("aetherweave") String database,
            @Default("root") String username,
            @Default("") String password,
            @Key("table-prefix") @Default("weave_") String tablePrefix,
            @Key("max-pool-size") @Default("8") int maxPoolSize
    ) {}

    public record AntiExploitRaw(
            @Key("chunk-soft-cap-xp") @Default("1200.0") double chunkSoftCapXp,
            @Key("chunk-min-multiplier") @Default("0.40") double chunkMinMultiplier,
            @Key("stationary-threshold") @Default("40") int stationaryThreshold,
            @Key("stationary-multiplier") @Default("0.50") double stationaryMultiplier
    ) {}

    public record ChargeBarRaw(
            @Default("10") int length,
            @Key("filled-char") @Default("█") String filledChar,
            @Key("empty-char") @Default("░") String emptyChar,
            @Key("filled-color") @Default("<#fbbf24>") String filledColor,
            @Key("empty-color") @Default("<#334155>") String emptyColor
    ) {}

    public record HudRaw(
            @Key("idle-actionbar-enabled") @Default("true") boolean idleActionbarEnabled,
            @Key("xp-bossbar-enabled") @Default("true") boolean xpBossbarEnabled,
            @Key("xp-bossbar-duration-ticks") @Default("60") long xpBossbarDurationTicks,
            @Key("idle-hide-when-full-after") @Nullable String idleHideWhenFullAfter,
            @Key("xp-bossbar-overlay") @Nullable String xpBossbarOverlay,
            @Key("actionbar-min-interval") @Nullable String actionbarMinInterval,
            @Key("actionbar-keep-alive") @Nullable String actionbarKeepAlive,
            @Key("actionbar-external-pause") @Nullable String actionbarExternalPause,
            @Key("xp-bossbar-min-interval") @Nullable String xpBossbarMinInterval,
            @Key("title-dedup-window") @Nullable String titleDedupWindow,
            @Key("external-actionbar-manager") @Default("auto") String externalActionbarManager,
            @Key("stance-display") @Nullable String stanceDisplay,
            @Key("charge-bar") @Nullable ChargeBarRaw chargeBar
    ) {}

    public record LoomCellIconsRaw(
            @Nullable String locked,
            @Nullable String empty,
            @Nullable String energized,
            @Nullable String hub,
            @Nullable String overload,
            @Nullable String preview
    ) {}

    public record LoomRaw(
            @Nullable List<String> blocks,
            @Key("dust-item") @Nullable String dustItem,
            @Key("cell-icons") @Nullable LoomCellIconsRaw cellIcons
    ) {}

    public record RootFileConfig(
            @Nullable DatabaseRaw database,
            @Key("anti-exploit") @Nullable AntiExploitRaw antiExploit,
            @Nullable HudRaw hud,
            @Nullable LoomRaw loom
    ) {}

    record AntiExploitSettings(
            double chunkSoftCapXp,
            double chunkMinMultiplier,
            int stationaryThreshold,
            double stationaryMultiplier
    ) {
        static final AntiExploitSettings DEFAULTS = new AntiExploitSettings(1200.0, 0.40, 40, 0.50);
    }

    record ChargeBarSettings(
            int length,
            String filledChar,
            String emptyChar,
            String filledColor,
            String emptyColor
    ) {
        static final ChargeBarSettings DEFAULTS = new ChargeBarSettings(10, "█", "░", "<#fbbf24>", "<#334155>");
    }

    record HudSettings(
            boolean present,
            boolean idleEnabled,
            boolean xpBossBarEnabled,
            long xpBossBarDurationTicks,
            long idleHideWhenFullAfterMs,
            BossBar.Overlay overlay,
            long actionBarMinIntervalMs,
            long actionBarKeepAliveMs,
            long actionBarExternalPauseMs,
            long xpBossBarMinIntervalMs,
            long titleDedupWindowMs,
            String externalActionBarManager,
            @Nullable String stanceDisplay,
            @Nullable ChargeBarSettings chargeBar
    ) {
        static final HudSettings ABSENT = new HudSettings(
                false, true, true, 60L, 3000L, BossBar.Overlay.NOTCHED_10,
                HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS,
                HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS,
                HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS,
                HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS,
                HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS,
                "auto", null, null
        );
    }

    record LoomCellIcons(
            @Nullable String locked,
            @Nullable String empty,
            @Nullable String energized,
            @Nullable String hub,
            @Nullable String overload,
            @Nullable String preview
    ) {}

    record LoomSettings(
            @Nullable List<String> blocks,
            @Nullable String dustItem,
            @Nullable LoomCellIcons cellIcons
    ) {
        static final LoomSettings EMPTY = new LoomSettings(null, null, null);
    }

    record LoadedConfig(
            DatabaseConfig database,
            AntiExploitSettings antiExploit,
            HudSettings hud,
            LoomSettings loom
    ) {
        static final LoadedConfig DEFAULTS = new LoadedConfig(
                DatabaseConfig.sqlite("data/storage.db", "weave_"),
                AntiExploitSettings.DEFAULTS,
                HudSettings.ABSENT,
                LoomSettings.EMPTY
        );

        void applyAntiExploit(AntiExploitEngine.PressureDecayTracker tracker) {
            tracker.configure(
                    antiExploit.chunkSoftCapXp(),
                    antiExploit.chunkMinMultiplier(),
                    antiExploit.stationaryThreshold(),
                    antiExploit.stationaryMultiplier()
            );
        }

        void applyHudAndLoom(
                HudCompositor hudCompositor,
                @Nullable PacketEventsHudBridge packetHudBridge,
                @Nullable CastingStanceManager castingStance,
                @Nullable ChargeStateMachine chargeMachine,
                @Nullable LoomBlockListener loomBlockListener,
                @Nullable RuneItemService runeItems,
                @Nullable WeaveMenuAndDialogHost uiHost
        ) {
            if (hud.present()) {
                boolean externalManaged = resolveExternalHudManaged(hud.externalActionBarManager(), hudCompositor);
                if (packetHudBridge != null) {
                    packetHudBridge.setExternalActionBarManager(externalManaged);
                }
                hudCompositor.configure(
                        !externalManaged && hud.idleEnabled(),
                        hud.xpBossBarEnabled(),
                        hud.xpBossBarDurationTicks(),
                        hud.idleHideWhenFullAfterMs(),
                        hud.overlay(),
                        hud.actionBarMinIntervalMs(),
                        hud.actionBarKeepAliveMs(),
                        externalManaged ? 0L : hud.actionBarExternalPauseMs(),
                        hud.xpBossBarMinIntervalMs(),
                        hud.titleDedupWindowMs()
                );
                if (castingStance != null) {
                    String stanceDisp = hud.stanceDisplay() != null
                            ? hud.stanceDisplay()
                            : (externalManaged ? "bossbar" : "actionbar");
                    castingStance.setDisplayMode(CastingStanceManager.StanceDisplayMode.parse(stanceDisp));
                }
                if (chargeMachine != null && hud.chargeBar() != null) {
                    ChargeBarSettings cb = hud.chargeBar();
                    chargeMachine.configureBar(cb.length(), cb.filledChar(), cb.emptyChar(), cb.filledColor(), cb.emptyColor());
                }
            }
            if (loomBlockListener != null && loom.blocks() != null) {
                loomBlockListener.configureBlocks(loom.blocks());
            }
            if (runeItems != null && loom.dustItem() != null) {
                runeItems.setDustCustomItemId(loom.dustItem());
            }
            if (uiHost != null && loom.cellIcons() != null) {
                LoomCellIcons ci = loom.cellIcons();
                uiHost.configureLoomCellIcons(ci.locked(), ci.empty(), ci.energized(), ci.hub(), ci.overload(), ci.preview());
            }
        }
    }

    private WeaveConfigLoader() {}

    static LoadedConfig load(Path configFile) {
        if (!Files.isRegularFile(configFile)) return LoadedConfig.DEFAULTS;
        try {
            RootFileConfig raw = CONFIG_MANAGER.load(RootFileConfig.class, configFile).get();
            return new LoadedConfig(
                    toDatabaseConfig(raw.database()),
                    toAntiExploit(raw.antiExploit()),
                    toHud(raw.hud()),
                    toLoom(raw.loom())
            );
        } catch (RuntimeException ex) {
            return LoadedConfig.DEFAULTS;
        }
    }

    static DatabaseConfig readDatabaseConfig(Path configFile) {
        return load(configFile).database();
    }

    static Locale parseLocale(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return Locale.SIMPLIFIED_CHINESE;
        String[] parts = raw.replace('-', '_').split("_");
        return parts.length >= 2 ? Locale.of(parts[0], parts[1]) : Locale.of(parts[0]);
    }

    static void extractMissingDefaults(
            Path dataDir,
            List<String> resources,
            Function<String, @Nullable InputStream> resourceOpener,
            Logger logger
    ) {
        for (String rel : resources) {
            Path target = dataDir.resolve(rel);
            if (Files.exists(target)) continue;
            try (InputStream in = resourceOpener.apply(rel)) {
                if (in == null) continue;
                Files.createDirectories(target.getParent());
                Files.copy(in, target);
            } catch (IOException ex) {
                logger.warn("Failed to extract default resource '{}': {}", rel, ex.getMessage());
            }
        }
    }

    private static boolean resolveExternalHudManaged(String rawMode, HudCompositor hud) {
        return switch (rawMode.trim().toLowerCase(Locale.ROOT)) {
            case "force", "true", "on" -> true;
            case "off", "false", "none" -> false;
            default -> hud.isExternalHudManaged() || ExternalHudDetector.isExternalHudPresent();
        };
    }

    private static DatabaseConfig toDatabaseConfig(@Nullable DatabaseRaw dm) {
        if (dm == null) return DatabaseConfig.sqlite("data/storage.db", "weave_");
        return new DatabaseConfig(
                dm.type() != null ? dm.type() : "SQLITE",
                dm.file() != null ? dm.file() : "data/storage.db",
                dm.host() != null ? dm.host() : "127.0.0.1",
                dm.port(),
                dm.database() != null ? dm.database() : "aetherweave",
                dm.username() != null ? dm.username() : "root",
                dm.password() != null ? dm.password() : "",
                dm.tablePrefix() != null ? dm.tablePrefix() : "weave_",
                false, true, dm.maxPoolSize(), 600
        );
    }

    private static AntiExploitSettings toAntiExploit(@Nullable AntiExploitRaw am) {
        if (am == null) return AntiExploitSettings.DEFAULTS;
        return new AntiExploitSettings(
                am.chunkSoftCapXp(),
                am.chunkMinMultiplier(),
                am.stationaryThreshold(),
                am.stationaryMultiplier()
        );
    }

    private static HudSettings toHud(@Nullable HudRaw hm) {
        if (hm == null) return HudSettings.ABSENT;
        ChargeBarSettings chargeBar = hm.chargeBar() == null ? null : new ChargeBarSettings(
                hm.chargeBar().length(),
                hm.chargeBar().filledChar() != null ? hm.chargeBar().filledChar() : "█",
                hm.chargeBar().emptyChar() != null ? hm.chargeBar().emptyChar() : "░",
                hm.chargeBar().filledColor() != null ? hm.chargeBar().filledColor() : "<#fbbf24>",
                hm.chargeBar().emptyColor() != null ? hm.chargeBar().emptyColor() : "<#334155>"
        );
        return new HudSettings(
                true,
                hm.idleActionbarEnabled(),
                hm.xpBossbarEnabled(),
                hm.xpBossbarDurationTicks(),
                UnitParser.parseMillis(hm.idleHideWhenFullAfter(), 3000L),
                HudCompositor.parseOverlay(hm.xpBossbarOverlay()),
                UnitParser.parseMillis(hm.actionbarMinInterval(), HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS),
                UnitParser.parseMillis(hm.actionbarKeepAlive(), HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS),
                UnitParser.parseMillis(hm.actionbarExternalPause(), HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS),
                UnitParser.parseMillis(hm.xpBossbarMinInterval(), HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS),
                UnitParser.parseMillis(hm.titleDedupWindow(), HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS),
                hm.externalActionbarManager() != null ? hm.externalActionbarManager() : "auto",
                hm.stanceDisplay(),
                chargeBar
        );
    }

    private static LoomSettings toLoom(@Nullable LoomRaw lm) {
        if (lm == null) return LoomSettings.EMPTY;
        LoomCellIcons icons = lm.cellIcons() == null ? null : new LoomCellIcons(
                lm.cellIcons().locked(),
                lm.cellIcons().empty(),
                lm.cellIcons().energized(),
                lm.cellIcons().hub(),
                lm.cellIcons().overload(),
                lm.cellIcons().preview()
        );
        return new LoomSettings(lm.blocks(), lm.dustItem(), icons);
    }
}

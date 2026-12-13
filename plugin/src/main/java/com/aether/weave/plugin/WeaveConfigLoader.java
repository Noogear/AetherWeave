package com.aether.weave.plugin;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.config.yaml.YamlFormat;
import com.aether.database.DatabaseConfig;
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
import org.bukkit.Bukkit;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Single-pass loader for {@code config.yml} sections (database, anti-exploit, HUD, Loom)
 * and default resource extraction, keeping {@link WeaveRuntimeBootstrap} concise.
 */
final class WeaveConfigLoader {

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
        try (Reader r = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            ConfigNode.MapNode root = YamlFormat.create().parse("config.yml", r, new ConfigDiagnostics());
            return new LoadedConfig(
                    parseDatabase(root),
                    parseAntiExploit(root),
                    parseHud(root),
                    parseLoom(root)
            );
        } catch (IOException ex) {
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
            default -> hud.isExternalHudManaged()
                    || (Bukkit.getServer() != null && (Bukkit.getPluginManager().isPluginEnabled("CustomNameplates")
                    || Bukkit.getPluginManager().isPluginEnabled("BetterHud")));
        };
    }

    private static DatabaseConfig parseDatabase(ConfigNode.MapNode root) {
        DatabaseConfig base = DatabaseConfig.sqlite("data/storage.db", "weave_");
        if (!(root.child("database") instanceof ConfigNode.MapNode dm)) return base;
        String type = str(dm, "type", "SQLITE");
        String file = str(dm, "file", "data/storage.db");
        String host = str(dm, "host", "127.0.0.1");
        int port = intVal(dm, "port", 3306);
        String database = str(dm, "database", "aetherweave");
        String user = str(dm, "username", "root");
        String pass = str(dm, "password", "");
        String prefix = str(dm, "table-prefix", "weave_");
        int pool = intVal(dm, "max-pool-size", 8);
        return new DatabaseConfig(type, file, host, port, database, user, pass, prefix, false, true, pool, 600);
    }

    private static AntiExploitSettings parseAntiExploit(ConfigNode.MapNode root) {
        if (!(root.child("anti-exploit") instanceof ConfigNode.MapNode am)) {
            return AntiExploitSettings.DEFAULTS;
        }
        return new AntiExploitSettings(
                doubleVal(am, "chunk-soft-cap-xp", 1200.0),
                doubleVal(am, "chunk-min-multiplier", 0.40),
                intVal(am, "stationary-threshold", 40),
                doubleVal(am, "stationary-multiplier", 0.50)
        );
    }

    private static HudSettings parseHud(ConfigNode.MapNode root) {
        if (!(root.child("hud") instanceof ConfigNode.MapNode hm)) {
            return HudSettings.ABSENT;
        }
        boolean idle = boolVal(hm, "idle-actionbar-enabled", true);
        boolean bb = boolVal(hm, "xp-bossbar-enabled", true);
        long dur = longVal(hm, "xp-bossbar-duration-ticks", 60L);
        long hideAfterMs = millisVal(hm, "idle-hide-when-full-after", 3000L);
        BossBar.Overlay overlay = HudCompositor.parseOverlay(optStr(hm, "xp-bossbar-overlay"));
        long abMinMs = millisVal(hm, "actionbar-min-interval", HudCompositor.DEFAULT_ACTIONBAR_MIN_INTERVAL_MS);
        long abKeepAliveMs = millisVal(hm, "actionbar-keep-alive", HudCompositor.DEFAULT_ACTIONBAR_KEEP_ALIVE_MS);
        long abExternalPauseMs = millisVal(hm, "actionbar-external-pause", HudCompositor.DEFAULT_EXTERNAL_PAUSE_MS);
        long bbMinMs = millisVal(hm, "xp-bossbar-min-interval", HudCompositor.DEFAULT_BOSSBAR_MIN_INTERVAL_MS);
        long titleDedupMs = millisVal(hm, "title-dedup-window", HudCompositor.DEFAULT_TITLE_DEDUP_WINDOW_MS);
        String extMgr = str(hm, "external-actionbar-manager", "auto");
        String stanceDisp = optStr(hm, "stance-display");
        ChargeBarSettings chargeBar = null;
        if (hm.child("charge-bar") instanceof ConfigNode.MapNode cb) {
            chargeBar = new ChargeBarSettings(
                    intVal(cb, "length", 10),
                    str(cb, "filled-char", "█"),
                    str(cb, "empty-char", "░"),
                    str(cb, "filled-color", "<#fbbf24>"),
                    str(cb, "empty-color", "<#334155>")
            );
        }
        return new HudSettings(true, idle, bb, dur, hideAfterMs, overlay, abMinMs, abKeepAliveMs,
                abExternalPauseMs, bbMinMs, titleDedupMs, extMgr, stanceDisp, chargeBar);
    }

    private static LoomSettings parseLoom(ConfigNode.MapNode root) {
        if (!(root.child("loom") instanceof ConfigNode.MapNode lm)) {
            return LoomSettings.EMPTY;
        }
        List<String> blocks = null;
        if (lm.child("blocks") instanceof ConfigNode.ListNode bl) {
            blocks = bl.elements().stream()
                    .map(n -> n.rawValue() != null ? n.rawValue().toString() : "")
                    .toList();
        }
        String dust = optStr(lm, "dust-item");
        LoomCellIcons icons = null;
        if (lm.child("cell-icons") instanceof ConfigNode.MapNode ci) {
            icons = new LoomCellIcons(
                    optStr(ci, "locked"),
                    optStr(ci, "empty"),
                    optStr(ci, "energized"),
                    optStr(ci, "hub"),
                    optStr(ci, "overload"),
                    optStr(ci, "preview")
            );
        }
        return new LoomSettings(blocks, dust, icons);
    }

    private static String str(ConfigNode.MapNode map, String key, String def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : def;
    }

    private static @Nullable String optStr(ConfigNode.MapNode map, String key) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() != null ? s.value().toString() : null;
    }

    private static boolean boolVal(ConfigNode.MapNode map, String key, boolean def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() != null
                ? Boolean.parseBoolean(s.value().toString())
                : def;
    }

    private static int intVal(ConfigNode.MapNode map, String key, int def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.intValue() : def;
    }

    private static long longVal(ConfigNode.MapNode map, String key, long def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.longValue() : def;
    }

    private static double doubleVal(ConfigNode.MapNode map, String key, double def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s && s.value() instanceof Number n ? n.doubleValue() : def;
    }

    private static long millisVal(ConfigNode.MapNode map, String key, long def) {
        return map.child(key) instanceof ConfigNode.ScalarNode s ? UnitParser.parseMillis(s.value(), def) : def;
    }
}

package com.aether.weave.plugin.command;

import com.aether.command.CommandContext;
import com.aether.command.Reply;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.plugin.AetherWeavePlugin;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Heavy admin/developer subcommand implementations extracted from {@link WeaveCommand}
 * ({@code new}, {@code trace}, {@code preview}, {@code fold}, and region-safe async replies).
 */
final class WeaveAdminCommandSupport {

    private static final UUID CONSOLE_UUID = new UUID(0L, 0L);

    private final AetherWeavePlugin plugin;

    WeaveAdminCommandSupport(AetherWeavePlugin plugin) {
        this.plugin = plugin;
    }

    Reply scaffold(String discipline, String skill, String preset) {
        String cleanDisc = discipline.contains(":") ? discipline.substring(discipline.indexOf(':') + 1) : discipline;
        cleanDisc = cleanDisc.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        String cleanSkill = skill.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        Path rel = Path.of("skills", cleanDisc, cleanSkill + ".yml");
        Path out = plugin.getDataFolder().toPath().resolve(rel);
        if (Files.exists(out)) {
            return Reply.error("cmd.new-exists", "path", rel.toString().replace('\\', '/'));
        }
        String presetKey = switch (preset.toLowerCase(Locale.ROOT)) {
            case "active", "toggle", "keystone" -> preset.toLowerCase(Locale.ROOT);
            default -> "passive";
        };
        String rawTemplate = loadScaffoldTemplate(presetKey);
        if (rawTemplate == null) {
            return Reply.error("cmd.new-missing-template", "preset", presetKey);
        }
        String template = rawTemplate.replace("{skill}", cleanSkill).replace("{discipline}", cleanDisc);
        try {
            Files.createDirectories(out.getParent());
            Files.writeString(out, template, StandardCharsets.UTF_8);
            return Reply.of("cmd.new-ok", "path", rel.toString().replace('\\', '/'));
        } catch (IOException ex) {
            return Reply.error("cmd.new-fail", "error", ex.getMessage());
        }
    }

    private @Nullable String loadScaffoldTemplate(String presetKey) {
        Path external = plugin.getDataFolder().toPath().resolve("templates").resolve(presetKey + ".yml");
        try {
            if (Files.isRegularFile(external)) {
                return Files.readString(external, StandardCharsets.UTF_8);
            }
            try (var in = plugin.getClass().getClassLoader().getResourceAsStream("defaults/templates/" + presetKey + ".yml")) {
                if (in != null) return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    Reply trace(CommandContext ctx, String targetRaw, @Nullable String skillRaw) {
        CommandSender sender = ctx.sender();
        UUID observerId = sender instanceof Player p ? p.getUniqueId() : CONSOLE_UUID;
        if ("off".equalsIgnoreCase(targetRaw)) {
            return plugin.tracer().unsubscribe(observerId)
                    ? Reply.of("trace.stopped")
                    : Reply.error("trace.not-active");
        }
        Player target = Bukkit.getPlayerExact(targetRaw);
        if (target == null) {
            return Reply.error("cmd.player-not-loaded");
        }
        WeaveKey filter = null;
        if (skillRaw != null && !skillRaw.isBlank()) {
            filter = WeaveKey.tryParse(skillRaw, WeaveKey.DEFAULT_NAMESPACE);
            if (filter == null || plugin.snapshot().skill(filter) == null) {
                return Reply.error("cmd.unknown-skill", "skill", skillRaw);
            }
        }
        plugin.tracer().subscribe(observerId, target.getUniqueId(), filter, entry -> {
            String compact = entry.formatCompact();
            if (observerId.equals(CONSOLE_UUID)) {
                Bukkit.getConsoleSender().sendMessage(WeaveTextHelper.render(plugin.messages(), Locale.SIMPLIFIED_CHINESE, compact));
                return;
            }
            Player lp = Bukkit.getPlayer(observerId);
            if (lp == null) {
                plugin.tracer().unsubscribe(observerId);
                return;
            }
            plugin.scheduler().runHereOrForEntity(lp, () -> {
                if (!lp.isOnline()) return;
                var msgs = plugin.messages();
                lp.sendMessage(WeaveTextHelper.render(msgs, msgs.resolveLocale(lp), compact));
            }, null);
        });
        return Reply.of("trace.started",
                "player", target.getName(),
                "filter", filter != null ? filter.asString() : "*");
    }

    Reply preview(Player player, String skillRaw, int level, @Nullable String augmentsRaw) {
        WeaveKey key = WeaveKey.tryParse(skillRaw, WeaveKey.DEFAULT_NAMESPACE);
        if (key == null || plugin.snapshot().skill(key) == null) {
            return Reply.error("cmd.unknown-skill", "skill", skillRaw);
        }
        List<WeaveKey> augKeys = new ArrayList<>();
        if (augmentsRaw != null && !augmentsRaw.isBlank()) {
            for (String token : augmentsRaw.split("[\\s,]+")) {
                if (token.isBlank()) continue;
                WeaveKey ak = WeaveKey.tryParse(token, "augment");
                if (ak == null || plugin.snapshot().rune(ak) == null) {
                    return Reply.error("cmd.unknown-augment", "augment", token);
                }
                augKeys.add(ak);
            }
        }
        plugin.ui().openPreviewDialog(player, key, level, augKeys);
        return Reply.silent();
    }

    Reply foldReport(CommandContext ctx, @Nullable Player target) {
        Player p = target != null ? target : (ctx.sender() instanceof Player sp ? sp : null);
        if (p == null) return Reply.error("cmd.player-not-loaded");
        var session = plugin.sessions().session(p.getUniqueId());
        if (session == null || session.compiled() == null) return Reply.error("cmd.player-not-loaded");
        var r = session.compiled().report();
        String msg = "<#38bdf8>✦ AetherFold Brain Report</#38bdf8> <#94a3b8>(" + p.getName() + ")</#94a3b8>\n"
                + "<#cbd5e1>• Modules:</#cbd5e1> <#f8fafc>" + r.inputModuleCount() + "</#f8fafc>"
                + "  <#cbd5e1>Rules:</#cbd5e1> <#f8fafc>" + r.inputRuleCount() + "</#f8fafc>"
                + "  <#cbd5e1>Pruned:</#cbd5e1> <#4ade80>" + r.deadRulesPruned() + "</#4ade80>\n"
                + "<#cbd5e1>• StaticFold:</#cbd5e1> <#4ade80>" + r.staticPredicatesFolded() + "</#4ade80>"
                + "  <#cbd5e1>VRP:</#cbd5e1> <#4ade80>" + r.vrpPredicatesEliminated() + "</#4ade80>"
                + "  <#cbd5e1>Bitmasks:</#cbd5e1> <#38bdf8>" + r.bitmaskPredicatesCompressed() + "</#38bdf8>"
                + "  <#cbd5e1>Switches:</#cbd5e1> <#c084fc>" + r.switchesLowered() + "</#c084fc>\n"
                + "<#cbd5e1>• QueryCSE:</#cbd5e1> <#38bdf8>" + r.spatialQueriesDeduplicated() + "</#38bdf8>"
                + "  <#cbd5e1>FusedDmg:</#cbd5e1> <#fbbf24>" + r.staticDamagesFused() + "</#fbbf24>"
                + "  <#cbd5e1>DSE:</#cbd5e1> <#4ade80>" + r.deadStoresEliminated() + "</#4ade80>\n"
                + "<#cbd5e1>• Auras:</#cbd5e1> <#38bdf8>" + r.reactiveAurasCompiled() + "</#38bdf8>"
                + "  <#cbd5e1>Pulses:</#cbd5e1> <#fbbf24>" + r.gatedPulsesCompiled() + "</#fbbf24>"
                + "  <#cbd5e1>HiddenClasses:</#cbd5e1> <#c084fc>" + r.hiddenClassesCompiled() + " new / " + r.hiddenClassesReused() + " reused</#c084fc>";
        ctx.sender().sendMessage(WeaveTextHelper.render(plugin.messages(), Locale.SIMPLIFIED_CHINESE, msg));
        return Reply.silent();
    }

    void replyAsync(CommandSender sender, String key, Object... args) {
        if (sender instanceof Player p) {
            plugin.scheduler().runHereOrForEntity(p, () -> {
                if (p.isOnline()) plugin.messages().sendArgs(p, key, args);
            }, null);
        } else {
            plugin.messages().sendArgs(sender, key, args);
        }
    }
}

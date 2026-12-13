package com.aether.weave.plugin.command;

import com.aether.command.CommandContext;
import com.aether.command.Reply;
import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Command;
import com.aether.command.annotation.ExecThread;
import com.aether.command.annotation.Perm;
import com.aether.command.annotation.PlayerOnly;
import com.aether.command.annotation.Sub;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.compile.UnitParser;
import com.aether.weave.plugin.AetherWeavePlugin;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionDefault;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Primary {@code /weave} Brigadier command tree built on {@code AetherLib:aether-command}.
 */
@Command(name = "weave", aliases = {"aw", "skills", "skill"}, desc = "AetherWeave skill engine", autoHelp = true)
@Perm(value = "aetherweave.use", def = PermissionDefault.TRUE)
public final class WeaveCommand {

    private static final UUID CONSOLE_UUID = new UUID(0L, 0L);

    private final AetherWeavePlugin plugin;

    public WeaveCommand(AetherWeavePlugin plugin) {
        this.plugin = plugin;
    }

    @Sub(value = "", desc = "Open the AetherWeave codex hub menu")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply root(CommandContext ctx) {
        plugin.ui().openHub(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "adv", desc = "cmd.adv-description")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply advancements(CommandContext ctx) {
        var ui = com.aether.advancement.AdvancementUiOpener.find(plugin);
        if (ui == null) return Reply.error("cmd.adv-unavailable");
        ui.openForOwner(ctx.requirePlayer(), "aetherweave");
        return Reply.silent();
    }

    @Sub(value = "open [discipline]", desc = "Open codex hub or a specific discipline tree")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply open(CommandContext ctx, @Arg(value = "discipline", optional = true, suggest = "weave:disciplines") String discipline) {
        Player player = ctx.requirePlayer();
        if (discipline == null || discipline.isBlank()) {
            plugin.ui().openHub(player);
        } else {
            WeaveKey dk = WeaveKey.tryParse(discipline, WeaveKey.DEFAULT_NAMESPACE);
            if (dk == null) return Reply.error("cmd.unknown-discipline", "discipline", discipline);
            plugin.ui().openTree(player, dk);
        }
        return Reply.silent();
    }

    @Sub(value = "loadouts", desc = "Manage skill loadout presets")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply loadouts(CommandContext ctx) {
        plugin.ui().openLoadouts(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "bindings", desc = "Bind active skills to cast slots")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply bindings(CommandContext ctx) {
        plugin.ui().openBindings(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "cast <slot>", desc = "Cast the active skill bound to a slot or by skill id")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply castSlot(CommandContext ctx, @Arg("slot") String slot) {
        Player p = ctx.requirePlayer();
        if (slot.contains(":")) {
            WeaveKey sk = WeaveKey.tryParse(slot, WeaveKey.DEFAULT_NAMESPACE);
            if (sk == null) return Reply.error("cmd.unknown-skill", "skill", slot);
            return plugin.api().castSkill(p, sk) ? Reply.silent() : Reply.error("cmd.slot-cast-no-active", "skill", sk.asString());
        }
        return plugin.castBoundSlot(p, slot);
    }

    @Sub(value = "loom", desc = "Open the 2D Aether Loom weaving grid")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply loom(CommandContext ctx) {
        plugin.ui().openLoom(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "forge", desc = "Open the Aether Loom Rune Forge")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply forge(CommandContext ctx) {
        plugin.ui().openForge(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "stance", desc = "Toggle the 1-6 Casting Stance bar")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply stance(CommandContext ctx) {
        plugin.castingStance().toggleStance(ctx.requirePlayer());
        return Reply.silent();
    }

    @Sub(value = "give-rune <player> <rune> [amount]", desc = "Give a physical tradable Rune or Conduit item", category = "admin")
    @Perm("aetherweave.admin")
    public Reply giveRune(
            CommandContext ctx,
            @Arg("player") Player target,
            @Arg(value = "rune", suggest = "weave:augments") String runeRaw,
            @Arg(value = "amount", def = "1", min = 1, max = 64) int amount
    ) {
        WeaveKey key = WeaveKey.tryParse(runeRaw, "augment");
        if (key == null) return Reply.error("cmd.unknown-augment", "augment", runeRaw);
        var item = plugin.api().createRuneItem(key, amount);
        if (item == null) {
            key = WeaveKey.tryParse(runeRaw, "conduit");
            item = key != null ? plugin.api().createRuneItem(key, amount) : null;
        }
        if (item == null) return Reply.error("cmd.unknown-augment", "augment", runeRaw);
        var finalItem = item;
        plugin.scheduler().runForEntity(target, () -> {
            if (!target.isOnline()) return;
            var overflow = target.getInventory().addItem(finalItem);
            overflow.values().forEach(d -> target.getWorld().dropItemNaturally(target.getLocation(), d));
        }, null);
        return Reply.of("cmd.give-rune-ok", "amount", amount, "rune", key.asString(), "player", target.getName());
    }

    @Sub(value = "give-dust <player> [amount]", desc = "Give physical tradable Aether Loom Dust", category = "admin")
    @Perm("aetherweave.admin")
    public Reply giveDust(
            CommandContext ctx,
            @Arg("player") Player target,
            @Arg(value = "amount", def = "10", min = 1, max = 64) int amount
    ) {
        var dust = plugin.runeItems().createDustItem(amount);
        plugin.scheduler().runForEntity(target, () -> {
            if (!target.isOnline()) return;
            var overflow = target.getInventory().addItem(dust);
            overflow.values().forEach(d -> target.getWorld().dropItemNaturally(target.getLocation(), d));
        }, null);
        return Reply.of("cmd.give-dust-ok", "amount", amount, "player", target.getName());
    }

    @Sub(value = "sync", desc = "Resynchronize packet-based advancement trees")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply sync(CommandContext ctx) {
        Player p = ctx.requirePlayer();
        var s = plugin.players().session(p.getUniqueId());
        if (s == null) return Reply.error("cmd.player-not-loaded");
        plugin.advancements().syncPlayer(p, false);
        return Reply.of("cmd.adv-synced");
    }

    @Sub(value = "reload", desc = "Validate and atomically hot-reload all YAML definitions", category = "admin")
    @Perm("aetherweave.reload")
    public Reply reload(CommandContext ctx) {
        var report = plugin.reloadAll();
        if (!report.success()) {
            return Reply.error("cmd.reload-fail",
                    "errors", report.errors(),
                    "summary", report.summary());
        }
        return Reply.of("cmd.reload-ok",
                "disciplines", report.disciplines(),
                "skills", report.skills(),
                "augments", report.augments(),
                "ms", report.elapsedMs(),
                "warnings", report.warnings());
    }

    @Sub(value = "schema", desc = "Export dynamic JSON Schemas to .schema/", category = "admin")
    @Perm("aetherweave.schema")
    public Reply schema(CommandContext ctx) {
        try {
            List<Path> files = plugin.exportSchemas();
            return Reply.of("cmd.schema-ok", "count", files.size());
        } catch (IOException ex) {
            return Reply.error("cmd.schema-fail", "error", ex.getMessage());
        }
    }

    @Sub(value = "new <discipline> <skill> [preset]", desc = "Scaffold a new DSL v2 skill YAML template", category = "admin")
    @Perm("aetherweave.new")
    public Reply scaffold(
            CommandContext ctx,
            @Arg(value = "discipline", suggest = "weave:disciplines") String discipline,
            @Arg("skill") String skill,
            @Arg(value = "preset", def = "passive", suggest = "weave:presets") String preset
    ) {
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

    private @org.jetbrains.annotations.Nullable String loadScaffoldTemplate(String presetKey) {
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

    @Sub(value = "temp grant <target> <skill> [level] [remember] [duration]", desc = "Grant a temporary skill to a player", category = "admin")
    @Perm("aetherweave.temp")
    public Reply tempGrant(
            CommandContext ctx,
            @Arg("target") Player target,
            @Arg(value = "skill", suggest = "weave:skills") String skillRaw,
            @Arg(value = "level", def = "1", min = 1, max = 100) int level,
            @Arg(value = "remember", def = "false") boolean remember,
            @Arg(value = "duration", optional = true) String durationRaw
    ) {
        WeaveKey key = WeaveKey.tryParse(skillRaw, WeaveKey.DEFAULT_NAMESPACE);
        if (key == null || plugin.snapshot().skill(key) == null) {
            return Reply.error("cmd.unknown-skill", "skill", skillRaw);
        }
        Duration dur = null;
        if (durationRaw != null && !durationRaw.isBlank()) {
            long ms = UnitParser.parseMillis(durationRaw, 0L);
            if (ms > 0L) dur = Duration.ofMillis(ms);
        }
        final Duration finalDur = dur;
        plugin.scheduler().runForEntity(target, () ->
                plugin.api().grantTempSkill(target.getUniqueId(), key, level, remember, finalDur, "cmd:" + ctx.sender().getName()), null);
        return Reply.of("cmd.temp-grant",
                "player", target.getName(),
                "skill", key.asString(),
                "level", level,
                "remember", remember);
    }

    @Sub(value = "temp revoke <target> <skill>", desc = "Revoke a temporary skill from a player", category = "admin")
    @Perm("aetherweave.temp")
    public Reply tempRevoke(
            CommandContext ctx,
            @Arg("target") Player target,
            @Arg(value = "skill", suggest = "weave:skills") String skillRaw
    ) {
        WeaveKey key = WeaveKey.tryParse(skillRaw, WeaveKey.DEFAULT_NAMESPACE);
        if (key == null) return Reply.error("cmd.unknown-skill", "skill", skillRaw);
        CommandSender sender = ctx.sender();
        String targetName = target.getName();
        plugin.scheduler().runHereOrForEntity(target, () -> {
            boolean had = plugin.api().revokeTempSkill(target.getUniqueId(), key);
            replyAsync(sender, had ? "cmd.temp-revoke" : "cmd.temp-missing", "player", targetName, "skill", key.asString());
        }, () -> replyAsync(sender, "cmd.player-not-loaded"));
        return Reply.silent();
    }

    @Sub(value = "admin xp <target> <discipline> <amount>", desc = "Grant discipline XP to a player", category = "admin")
    @Perm("aetherweave.admin")
    public Reply giveXp(
            CommandContext ctx,
            @Arg("target") Player target,
            @Arg(value = "discipline", suggest = "weave:disciplines") String discRaw,
            @Arg(value = "amount", min = 0.01) double amount
    ) {
        WeaveKey dk = WeaveKey.tryParse(discRaw, WeaveKey.DEFAULT_NAMESPACE);
        if (dk == null || plugin.snapshot().discipline(dk) == null) {
            return Reply.error("cmd.unknown-discipline", "discipline", discRaw);
        }
        CommandSender sender = ctx.sender();
        String targetName = target.getName();
        plugin.scheduler().runHereOrForEntity(target, () -> {
            var out = plugin.players().grantDisciplineXp(target.getUniqueId(), dk, amount);
            if (out == null) replyAsync(sender, "cmd.player-not-loaded");
            else replyAsync(sender, "cmd.xp-grant", "player", targetName, "discipline", dk.asString(), "amount", amount, "level", out.newLevel());
        }, () -> replyAsync(sender, "cmd.player-not-loaded"));
        return Reply.silent();
    }

    @Sub(value = "admin points <target> <amount> [discipline]", desc = "Grant global or discipline skill points", category = "admin")
    @Perm("aetherweave.admin")
    public Reply givePoints(
            CommandContext ctx,
            @Arg("target") Player target,
            @Arg(value = "amount", min = 1) int amount,
            @Arg(value = "discipline", optional = true, suggest = "weave:disciplines") String discRaw
    ) {
        WeaveKey dk = null;
        if (discRaw != null && !discRaw.isBlank()) {
            dk = WeaveKey.tryParse(discRaw, WeaveKey.DEFAULT_NAMESPACE);
            if (dk == null || plugin.snapshot().discipline(dk) == null) {
                return Reply.error("cmd.unknown-discipline", "discipline", discRaw);
            }
        }
        final WeaveKey finalDk = dk;
        CommandSender sender = ctx.sender();
        String targetName = target.getName();
        plugin.scheduler().runHereOrForEntity(target, () -> {
            boolean ok = plugin.players().grantPoints(target.getUniqueId(), amount, finalDk);
            if (ok) replyAsync(sender, "cmd.points-grant", "player", targetName, "amount", amount);
            else replyAsync(sender, "cmd.player-not-loaded");
        }, () -> replyAsync(sender, "cmd.player-not-loaded"));
        return Reply.silent();
    }

    @Sub(value = "admin augment <target> <augment> [tier]", desc = "Unlock a weave augment in a player's catalog", category = "admin")
    @Perm("aetherweave.admin")
    public Reply unlockAugment(
            CommandContext ctx,
            @Arg("target") Player target,
            @Arg(value = "augment", suggest = "weave:augments") String augRaw,
            @Arg(value = "tier", def = "1", min = 1, max = 10) int tier
    ) {
        WeaveKey ak = WeaveKey.tryParse(augRaw, "augment");
        if (ak == null || plugin.snapshot().augment(ak) == null) {
            return Reply.error("cmd.unknown-augment", "augment", augRaw);
        }
        CommandSender sender = ctx.sender();
        String targetName = target.getName();
        plugin.scheduler().runHereOrForEntity(target, () -> {
            boolean ok = plugin.players().unlockAugment(target.getUniqueId(), ak, tier);
            if (ok) replyAsync(sender, "augment.unlocked", "player", targetName, "augment", ak.asString());
            else replyAsync(sender, "cmd.player-not-loaded");
        }, () -> replyAsync(sender, "cmd.player-not-loaded"));
        return Reply.silent();
    }

    @Sub(value = "trace <target> [skill]", desc = "Toggle live zero-overhead pipeline tracing (use 'off' to stop)", category = "admin")
    @Perm("aetherweave.admin")
    public Reply trace(
            CommandContext ctx,
            @Arg(value = "target", suggest = "weave:trace-targets") String targetRaw,
            @Arg(value = "skill", optional = true, suggest = "weave:skills") String skillRaw
    ) {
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

    @Sub(value = "preview <skill> [level] [augments]", desc = "Preview skill formulas, augment rewrites, and test-cast", category = "admin")
    @Perm("aetherweave.admin")
    @PlayerOnly
    @ExecThread(ExecThread.Policy.ENTITY)
    public Reply preview(
            CommandContext ctx,
            @Arg(value = "skill", suggest = "weave:skills") String skillRaw,
            @Arg(value = "level", def = "1", min = 1, max = 100) int level,
            @Arg(value = "augments", optional = true, greedy = true, suggest = "weave:augments") String augmentsRaw
    ) {
        WeaveKey key = WeaveKey.tryParse(skillRaw, WeaveKey.DEFAULT_NAMESPACE);
        if (key == null || plugin.snapshot().skill(key) == null) {
            return Reply.error("cmd.unknown-skill", "skill", skillRaw);
        }
        List<WeaveKey> augKeys = new ArrayList<>();
        if (augmentsRaw != null && !augmentsRaw.isBlank()) {
            for (String token : augmentsRaw.split("[\\s,]+")) {
                if (token.isBlank()) continue;
                WeaveKey ak = WeaveKey.tryParse(token, "augment");
                if (ak == null || plugin.snapshot().augment(ak) == null) {
                    return Reply.error("cmd.unknown-augment", "augment", token);
                }
                augKeys.add(ak);
            }
        }
        plugin.ui().openPreviewDialog(ctx.requirePlayer(), key, level, augKeys);
        return Reply.silent();
    }

    private void replyAsync(CommandSender sender, String key, Object... args) {
        if (sender instanceof Player p) {
            plugin.scheduler().runHereOrForEntity(p, () -> {
                if (p.isOnline()) plugin.messages().sendArgs(p, key, args);
            }, null);
        } else {
            plugin.messages().sendArgs(sender, key, args);
        }
    }
}

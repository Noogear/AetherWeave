package com.aether.weave.plugin.hook;

import com.aether.hook.placeholder.AetherPlaceholders;
import com.aether.math.bound.UnitParser;
import com.aether.text.placeholder.registry.CachePolicy;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.text.placeholder.registry.PlaceholderContext;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Registers the {@code %aetherweave_*%} expansion through {@code AetherLib:aether-text}
 * ({@link AetherPlaceholders}) backed exclusively by immutable volatile session snapshots and
 * pre-evaluated stat/resource-max caches (safe for async PlaceholderAPI callers).
 */
public final class WeavePlaceholderHook implements AutoCloseable {

    private static final CachePolicy SHORT_CACHE = CachePolicy.player(250L);

    private final PlayerSessionStore sessions;
    private final @Nullable ProgressionService progression;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final @Nullable CastingStanceManager stanceManager;
    private final @Nullable NoveltyXpTracker noveltyXp;
    private final @Nullable CompiledExpansion expansion;
    private final @Nullable CompiledExpansion.Module module;
    private final @Nullable AutoCloseable advancementHandle;

    public WeavePlaceholderHook(
            Plugin plugin,
            PlayerSessionStore sessions,
            @Nullable ProgressionService progression,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            @Nullable CastingStanceManager stanceManager,
            @Nullable NoveltyXpTracker noveltyXp
    ) {
        this.sessions = sessions;
        this.progression = progression;
        this.snapshotSupplier = snapshotSupplier;
        this.stanceManager = stanceManager;
        this.noveltyXp = noveltyXp;
        CompiledExpansion exp = AetherPlaceholders.register(plugin, "aetherweave", true);
        var advancements = com.aether.advancement.AdvancementService.find(plugin);
        this.advancementHandle = advancements != null
                ? advancements.bindPlaceholders(plugin, exp, "adv_", false) : null;
        this.expansion = exp;
        this.module = exp.module("", "core")
                .player("master_level", SHORT_CACHE, ctx -> withSession(ctx, "1", (s, _) -> String.valueOf(s.viewSnapshot().masterLevel())))
                .player("global_points", SHORT_CACHE, ctx -> withSession(ctx, "0", (s, _) -> String.valueOf(s.viewSnapshot().globalPoints())))
                .player("capacity_used", SHORT_CACHE, ctx -> withSession(ctx, "0", (s, _) -> String.valueOf(s.cachedCapUsed())))
                .player("capacity_max", SHORT_CACHE, ctx -> withSession(ctx, "0", (s, _) -> String.valueOf(s.cachedCapMax())))
                .player("loadout", SHORT_CACHE, ctx -> withSession(ctx, "default", (s, _) -> s.viewSnapshot().activeLoadout()))
                .player("loom_dust", SHORT_CACHE, ctx -> withSession(ctx, "0", (s, _) -> String.valueOf(s.viewSnapshot().loomDust())))
                .player("inspiration", SHORT_CACHE, ctx -> withSession(ctx, "1.0", (s, _) ->
                        noveltyXp != null ? String.format(Locale.ROOT, "%.2f", noveltyXp.currentMultiplier(s.state().playerId())) : "1.0"))
                .player("stance_active", CachePolicy.player(50L), ctx -> {
                    OfflinePlayer op = ctx.player();
                    return (op != null && stanceManager != null && stanceManager.isInStance(op.getUniqueId())) ? "true" : "false";
                })
                .player("resonance", SHORT_CACHE, ctx -> withSession(ctx, "", (s, _) -> {
                    var c = s.compiled();
                    if (c == null || c.compiledBoard() == null || c.compiledBoard().activeResonance() == null) return "";
                    return WeaveTextHelper.stripTags(c.compiledBoard().activeResonance().baseDisplay().name());
                }))
                .player("recent_aspect", SHORT_CACHE, ctx -> withSession(ctx, "", (s, snap) -> {
                    WeaveKey recent = progression != null ? progression.recentAspect(s.state().playerId()) : null;
                    if (recent == null) return "";
                    var d = snap.discipline(recent);
                    return d != null ? WeaveTextHelper.stripTags(d.display().name()) : recent.key();
                }))
                .player("recent_xp_pct", SHORT_CACHE, ctx -> withSession(ctx, "0", (s, snap) -> {
                    WeaveKey recent = progression != null ? progression.recentAspect(s.state().playerId()) : null;
                    if (recent == null) return "0";
                    var d = snap.discipline(recent);
                    var dp = s.viewSnapshot().disciplines().get(recent);
                    if (d == null || dp == null) return "0";
                    double req = LearningTransactionEngine.xpRequiredForLevel(d.xpFormula(), dp.level());
                    int pct = req > 0 ? (int) Math.min(100, Math.round((dp.xp() * 100.0) / req)) : 100;
                    return String.valueOf(pct);
                }))
                .player("mana", SHORT_CACHE, ctx -> resolveResourceValue(ctx, "mana"))
                .player("mana_max", SHORT_CACHE, ctx -> resolveResourceMax(ctx, "mana"))
                .player("mana_pct", SHORT_CACHE, ctx -> resolveResourcePct(ctx, "mana"))
                .player("stamina", SHORT_CACHE, ctx -> resolveResourceValue(ctx, "stamina"))
                .player("stamina_max", SHORT_CACHE, ctx -> resolveResourceMax(ctx, "stamina"))
                .player("stamina_pct", SHORT_CACHE, ctx -> resolveResourcePct(ctx, "stamina"))
                .pattern("slot_{idx}_{field}", CachePolicy.player(100L), (ctx, args) -> resolveSlotField(ctx, args.stringAt(0), args.stringAt(1)))
                .pattern("level_{id}", SHORT_CACHE, (ctx, args) -> withSession(ctx, "1", (s, _) -> {
                    WeaveKey dk = WeaveKey.tryParse(args.stringAt(0), WeaveKey.DEFAULT_NAMESPACE);
                    DisciplineProgress dp = dk != null ? s.viewSnapshot().disciplines().get(dk) : null;
                    return String.valueOf(dp != null ? dp.level() : 1);
                }))
                .pattern("xp_{id}", SHORT_CACHE, (ctx, args) -> withSession(ctx, "0", (s, _) -> {
                    WeaveKey dk = WeaveKey.tryParse(args.stringAt(0), WeaveKey.DEFAULT_NAMESPACE);
                    DisciplineProgress dp = dk != null ? s.viewSnapshot().disciplines().get(dk) : null;
                    return WeaveTextHelper.fmt(dp != null ? dp.xp() : 0.0);
                }))
                .pattern("points_{id}", SHORT_CACHE, (ctx, args) -> withSession(ctx, "0", (s, _) -> {
                    WeaveKey dk = WeaveKey.tryParse(args.stringAt(0), WeaveKey.DEFAULT_NAMESPACE);
                    DisciplineProgress dp = dk != null ? s.viewSnapshot().disciplines().get(dk) : null;
                    return String.valueOf(dp != null ? dp.spendablePoints() : 0);
                }))
                .pattern("skill_{id}", SHORT_CACHE, (ctx, args) -> withSession(ctx, "0", (s, _) -> {
                    WeaveKey sk = WeaveKey.tryParse(args.stringAt(0), WeaveKey.DEFAULT_NAMESPACE);
                    if (sk == null) return "0";
                    var compiled = s.compiled();
                    if (compiled != null) return String.valueOf(compiled.activeLevel(sk));
                    SkillProgress sp = s.viewSnapshot().skills().get(sk);
                    return String.valueOf(sp != null ? sp.learnedLevel() : 0);
                }))
                .pattern("stat_{id}", SHORT_CACHE, (ctx, args) -> withSession(ctx, "0", (s, snap) -> {
                    String norm = UnitParser.normalizeVarName(args.stringAt(0));
                    int slot = snap.slots().stats().slotOf(norm);
                    double[] vals = s.statValues();
                    return (slot >= 0 && slot < vals.length) ? WeaveTextHelper.fmt(vals[slot]) : "0";
                }))
                .pattern("resource_max_{id}", SHORT_CACHE, (ctx, args) -> resolveResourceMax(ctx, args.stringAt(0)))
                .pattern("resource_{id}", SHORT_CACHE, (ctx, args) -> {
                    String raw = args.stringAt(0);
                    if (raw.startsWith("max_") && raw.length() > 4) {
                        return resolveResourceMax(ctx, raw.substring(4));
                    }
                    return withSession(ctx, "0", (s, snap) -> {
                        int slot = snap.slots().resources().slotOf(UnitParser.normalizeVarName(raw));
                        return WeaveTextHelper.fmt(s.resourceValueAt(slot));
                    });
                })
                .register();
    }

    private String resolveResourceValue(PlaceholderContext ctx, String rawId) {
        return withSession(ctx, "0", (s, snap) -> {
            int slot = snap.slots().resources().slotOf(UnitParser.normalizeVarName(rawId));
            return WeaveTextHelper.fmt(s.resourceValueAt(slot));
        });
    }

    private String resolveResourcePct(PlaceholderContext ctx, String rawId) {
        return withSession(ctx, "0", (s, snap) -> {
            int slot = snap.slots().resources().slotOf(UnitParser.normalizeVarName(rawId));
            if (slot < 0) return "0";
            double max = s.resourceMax(slot, snap);
            double cur = s.resourceValueAt(slot);
            int pct = max > 0 ? (int) Math.min(100, Math.max(0, Math.round((cur * 100.0) / max))) : 0;
            return String.valueOf(pct);
        });
    }

    private static final Map<String, java.util.function.Function<CastingStanceManager.SlotView, String>> SLOT_FIELD_EXTRACTORS = Map.of(
            "id", sv -> sv.skillId() != null ? sv.skillId().asString() : "",
            "name", sv -> sv.plainName().isEmpty() && sv.skillId() != null ? WeaveTextHelper.stripTags(sv.richName()) : sv.plainName(),
            "ready", sv -> sv.skillId() != null && sv.ready() ? "true" : "false",
            "cd", sv -> sv.ready() ? "0" : String.format(Locale.ROOT, "%.1f", sv.cooldownRemainingSec()),
            "cd_pct", sv -> String.valueOf(sv.cooldownPercent())
    );

    private String resolveSlotField(PlaceholderContext ctx, String rawIdx, String field) {
        if (stanceManager == null) return "";
        int slot;
        try {
            slot = Integer.parseInt(rawIdx.trim());
        } catch (NumberFormatException ex) {
            return "";
        }
        if (slot < 1 || slot > CastingStanceManager.MAX_SLOTS) return "";
        var extractor = SLOT_FIELD_EXTRACTORS.get(field.trim().toLowerCase(Locale.ROOT));
        if (extractor == null) return "";
        return withSession(ctx, "", (s, snap) -> extractor.apply(stanceManager.resolveSlots(s, snap).get(slot - 1)));
    }

    private String resolveResourceMax(PlaceholderContext ctx, String rawId) {
        return withSession(ctx, "0", (s, snap) -> {
            int slot = snap.slots().resources().slotOf(UnitParser.normalizeVarName(rawId));
            if (slot < 0) return "0";
            return WeaveTextHelper.fmt(Math.max(0.0, s.resourceMax(slot, snap)));
        });
    }

    @FunctionalInterface
    private interface SessionResolver {
        String apply(PlayerSession session, WeaveRegistrySnapshot snapshot);
    }

    private String withSession(PlaceholderContext ctx, String fallback, SessionResolver fn) {
        OfflinePlayer op = ctx.player();
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (op == null || snap == null) return fallback;
        PlayerSession s = sessions.session(op.getUniqueId());
        if (s == null) return fallback;
        return fn.apply(s, snap);
    }

    @Override
    public void close() {
        if (advancementHandle != null) {
            try { advancementHandle.close(); } catch (Exception ignored) {}
        }
        if (module != null) {
            module.close();
        } else if (expansion != null) {
            expansion.unregisterOwner("core");
        }
    }
}

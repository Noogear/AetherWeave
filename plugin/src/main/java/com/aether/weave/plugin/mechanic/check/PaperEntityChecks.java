package com.aether.weave.plugin.mechanic.check;

import com.aether.weave.api.fold.registry.FoldCompileContext;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldEntityCheck.ArgCompiler;
import com.aether.weave.api.fold.registry.FoldExec.EntityChecker;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
import com.aether.weave.plugin.fold.PaperContextView;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Registers all 11 core Paper {@link FoldEntityCheck} implementations plus all 21 unique checks
 * consolidated from legacy {@code BuiltinConditions} into {@link FoldRegistry} at {@link FoldRegistry#PRIORITY_PAPER}.
 */
public final class PaperEntityChecks {

    private static final String OWNER = "aetherweave:paper";

    private record StandingOnSpec(
            String raw,
            boolean managed,
            @Nullable Predicate<Material> blockMatcher,
            @Nullable ManagedBlockCapability boundManaged
    ) {}

    private PaperEntityChecks() {}

    @SuppressWarnings("unchecked")
    public static void registerAll(FoldRegistry reg) {
        // --- Core 11 entity checks (overriding headless stubs) ---
        override(reg, "is_crit", ArgCompiler.NONE, (ctx, _) -> {
            Player a = v(ctx).actor();
            return !((Entity) a).isOnGround() && a.getFallDistance() > 0f && !a.isInWater();
        });
        override(reg, "in_combat", ArgCompiler.NONE, (ctx, _) -> {
            var svc = v(ctx).services();
            return svc != null && svc.isInCombat(v(ctx).actor().getUniqueId());
        });
        override(reg, "target_is_player", ArgCompiler.NONE, (ctx, _) -> v(ctx).currentTarget() instanceof Player);
        override(reg, "target_is_mob", ArgCompiler.NONE, (ctx, _) -> {
            LivingEntity t = v(ctx).currentTarget();
            return t != null && !(t instanceof Player);
        });
        override(reg, "target_burning", ArgCompiler.NONE, (ctx, _) -> {
            LivingEntity t = v(ctx).currentTarget();
            return t != null && t.getFireTicks() > 0;
        });
        override(reg, "target_undead", ArgCompiler.NONE, (ctx, _) -> {
            LivingEntity t = v(ctx).currentTarget();
            return t != null && Tag.ENTITY_TYPES_UNDEAD.isTagged(t.getType());
        });
        overrideWithAliases(reg, "target_tag", List.of("target.has_tag"),
                (arg, ctx) -> ctx.compileTagHandle(arg),
                (ctx, arg) -> {
                    LivingEntity t = v(ctx).currentTarget();
                    var svc = v(ctx).services();
                    return t != null && svc != null && arg instanceof CompiledTag ct && svc.hasEntityTag(t, ct);
                });
        override(reg, "actor_tag",
                (arg, ctx) -> ctx.compileTagHandle(arg),
                (ctx, arg) -> {
                    var svc = v(ctx).services();
                    return svc != null && arg instanceof CompiledTag ct && svc.hasActorTag(v(ctx).actor().getUniqueId(), ct);
                });
        overrideWithAliases(reg, "block_is", List.of("block"),
                (arg, ctx) -> ctx instanceof PaperFoldCompileSupport sup ? sup.blockMatcher(arg) : null,
                (ctx, arg) -> {
                    Block b = v(ctx).payload().eventBlock;
                    return b != null && arg instanceof Predicate<?> p && ((Predicate<Material>) p).test(b.getType());
                });
        override(reg, "target_type", PaperEntityChecks::compileEntityType, (ctx, arg) -> {
            LivingEntity t = v(ctx).currentTarget();
            if (t == null || arg == null) return false;
            return arg instanceof EntityType et ? t.getType() == et : t.getType().name().equalsIgnoreCase(arg.toString());
        });
        overrideWithAliases(reg, "biome", List.of("in_biome"),
                (arg, _) -> arg == null ? "" : arg.trim().toLowerCase(Locale.ROOT),
                (ctx, arg) -> {
                    if (arg == null) return false;
                    String needle = arg.toString();
                    String key = v(ctx).actor().getLocation().getBlock().getBiome().getKey().getKey().toLowerCase(Locale.ROOT);
                    return key.equals(needle) || key.contains(needle);
                });

        // --- 21 unique checks consolidated from legacy BuiltinConditions ---
        addFlag(reg, "in_lava", List.of(), "处于岩浆中", 4, (ctx, _) -> v(ctx).actor().isInLava());
        addFlag(reg, "on_ladder", List.of("climbing"), "正在攀爬", 4, (ctx, _) -> v(ctx).actor().isClimbing());
        addFlag(reg, "falling", List.of(), "正在下坠", 4, (ctx, _) -> {
            Player a = v(ctx).actor();
            return a.getFallDistance() > 0.6f && a.getVelocity().getY() < -0.08;
        });
        addFlag(reg, "is_riding", List.of("mounted"), "骑乘中", 4, (ctx, _) -> v(ctx).actor().isInsideVehicle());
        addFlag(reg, "sliding", List.of(), "滑铲中", 4, (ctx, _) -> {
            Player a = v(ctx).actor();
            return a.isSprinting() && a.isSneaking();
        });
        addFlag(reg, "target_boss", List.of(), "目标是 Boss", 4, (ctx, _) -> v(ctx).currentTarget() instanceof Boss);
        addFlag(reg, "in_water_or_rain", List.of(), "水中或雨中", 4, (ctx, _) -> {
            Player a = v(ctx).actor();
            return a.isInWater() || a.isInRain();
        });
        addFlag(reg, "pvp_allowed", List.of(), "世界允许 PvP", 3, (ctx, _) -> {
            var svc = v(ctx).services();
            return svc != null && svc.isWorldPvpEnabled(v(ctx).actor().getWorld());
        });
        addFlag(reg, "clicked_air", List.of(), "点击空气", 3, (ctx, _) ->
                v(ctx).payload().rawEvent instanceof PlayerInteractEvent pie
                        && (pie.getAction() == Action.LEFT_CLICK_AIR || pie.getAction() == Action.RIGHT_CLICK_AIR));
        addFlag(reg, "projectile_hit_block", List.of(), "弹射物击中方块", 3, (ctx, _) -> {
            var payload = v(ctx).payload();
            if (payload.rawEvent instanceof ProjectileHitEvent phe) {
                return phe.getHitBlock() != null && phe.getHitEntity() == null;
            }
            return "projectile_hit".equals(payload.triggerKey) && payload.eventBlock != null && payload.primaryEntity == null;
        });
        addFlag(reg, "item_is_armor", List.of(), "受损物品是护甲", 3, (ctx, _) -> {
            if (!(v(ctx).payload().rawEvent instanceof PlayerItemDamageEvent ide)) return false;
            String n = ide.getItem().getType().name();
            return n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE") || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS");
        });
        addFlag(reg, "has_absorption", List.of(), "拥有伤害吸收护盾", 3, (ctx, _) -> v(ctx).actor().getAbsorptionAmount() > 0.0);
        addFlag(reg, "has_hooked_entity", List.of(), "鱼钩勾中生物", 4, (ctx, _) -> {
            FishHook hook = v(ctx).actor().getFishHook();
            return hook != null && hook.isValid() && hook.getHookedEntity() instanceof LivingEntity;
        });
        addFlag(reg, "hit_entity", List.of("has_target"), "命中生物目标", 2, (ctx, _) -> v(ctx).currentTarget() != null);
        addFlag(reg, "projectile_is_arrow", List.of(), "弹射物是箭矢", 3, (ctx, _) ->
                v(ctx).payload().rawEvent instanceof ProjectileHitEvent phe && phe.getEntity() instanceof AbstractArrow);

        reg.registerEntityCheck(new FoldEntityCheck(
                "event.has_tag", List.of("event_has_tag"), "事件源含标签", "text", 3,
                (arg, _) -> arg == null ? "" : arg.trim().toLowerCase(Locale.ROOT),
                (ctx, arg) -> {
                    var svc = v(ctx).services();
                    return svc != null && arg != null && svc.hasSourceTag(arg.toString());
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);

        reg.registerEntityCheck(new FoldEntityCheck(
                "standing_on", List.of(), "脚下站立于方块", "block", 5,
                PaperEntityChecks::compileStandingOn,
                (ctx, arg) -> {
                    if (!(arg instanceof StandingOnSpec spec)) return false;
                    Block below = v(ctx).actor().getLocation().subtract(0, 0.25, 0).getBlock();
                    if (spec.managed()) {
                        ManagedBlockCapability cap = spec.boundManaged() != null ? spec.boundManaged()
                                : (v(ctx).services() != null ? v(ctx).services().capabilityOrNull(ManagedBlockCapability.class) : null);
                        return cap != null && cap.matches(below, spec.raw());
                    }
                    return spec.blockMatcher() != null && spec.blockMatcher().test(below.getType());
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);

        reg.registerEntityCheck(new FoldEntityCheck(
                "advancement", List.of(), "已完成进度", "text", 6,
                (arg, _) -> arg == null ? null : NamespacedKey.fromString(arg.trim().toLowerCase(Locale.ROOT)),
                (ctx, arg) -> {
                    if (!(arg instanceof NamespacedKey key) || Bukkit.getServer() == null) return false;
                    var adv = Bukkit.getAdvancement(key);
                    return adv != null && v(ctx).actor().getAdvancementProgress(adv).isDone();
                }
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static StandingOnSpec compileStandingOn(String arg, FoldCompileContext ctx) {
        String clean = arg == null ? "" : arg.trim();
        boolean managed = clean.startsWith("managed:");
        PaperFoldCompileSupport sup = ctx instanceof PaperFoldCompileSupport s ? s : null;
        Predicate<Material> matPred = (!managed && sup != null) ? sup.blockMatcher(clean) : null;
        ManagedBlockCapability cap = (managed && sup != null && sup.services() != null)
                ? sup.services().capabilityOrNull(ManagedBlockCapability.class) : null;
        return new StandingOnSpec(clean, managed, matPred, cap);
    }

    private static @Nullable Object compileEntityType(String arg, FoldCompileContext ctx) {
        if (arg == null || arg.isBlank()) return null;
        String clean = arg.trim().toLowerCase(Locale.ROOT);
        if (Bukkit.getServer() != null) {
            NamespacedKey k = clean.contains(":") ? NamespacedKey.fromString(clean) : NamespacedKey.minecraft(clean);
            EntityType et = k != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE).get(k) : null;
            if (et != null) return et;
        }
        return clean;
    }

    private static void override(FoldRegistry reg, String id, ArgCompiler argCompiler, EntityChecker checker) {
        FoldEntityCheck base = reg.entityCheck(id);
        if (base == null) return;
        reg.registerEntityCheck(base.withRuntime(argCompiler, checker), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static void overrideWithAliases(FoldRegistry reg, String id, List<String> extraAliases, ArgCompiler argCompiler, EntityChecker checker) {
        FoldEntityCheck base = reg.entityCheck(id);
        if (base == null) return;
        var merged = new java.util.ArrayList<>(base.aliases());
        for (String a : extraAliases) if (!merged.contains(a)) merged.add(a);
        reg.registerEntityCheck(new FoldEntityCheck(
                base.id(), merged, base.labelZh(), base.argType(), base.staticCost(), argCompiler, checker
        ), OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static void addFlag(FoldRegistry reg, String id, List<String> aliases, String labelZh, int cost, EntityChecker checker) {
        reg.registerEntityCheck(new FoldEntityCheck(id, aliases, labelZh, "none", cost, ArgCompiler.NONE, checker),
                OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static PaperContextView v(Object ctx) {
        return (PaperContextView) ctx;
    }
}

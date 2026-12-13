package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.ConditionCompiler;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.keys.tags.EnchantmentTagKeys;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * Registers all built-in condition compilers directly into {@link StrandRegistry}.
 * Every matcher, tag slot, preference bit, and probability formula resolves strictly at compile time.
 */
public final class BuiltinConditions {

    private BuiltinConditions() {}

    public static void registerAll(StrandRegistry reg) {
        flag(reg, "sneaking", "Actor is sneaking", (ctx, _) -> ctx.actor().isSneaking());
        flag(reg, "sprinting", "Actor is sprinting", (ctx, _) -> ctx.actor().isSprinting());
        flag(reg, "flying", "Actor is flying", (ctx, _) -> ctx.actor().isFlying());
        flag(reg, "in_water", "Actor is submerged in water", (ctx, _) -> ctx.actor().isInWater());
        flag(reg, "in_lava", "Actor is submerged in lava", (ctx, _) -> ctx.actor().isInLava());
        flag(reg, "on_ladder", "Actor is climbing", (ctx, _) -> ctx.actor().isClimbing());
        flag(reg, "climbing", "Actor is climbing", (ctx, _) -> ctx.actor().isClimbing());
        flag(reg, "on_ground", "Actor is on the ground", (ctx, _) -> ((Entity) ctx.actor()).isOnGround());
        flag(reg, "in_air", "Actor is airborne", (ctx, _) -> !((Entity) ctx.actor()).isOnGround() && !ctx.actor().isInWater());
        flag(reg, "falling", "Actor is descending in a fall", (ctx, _) -> ctx.actor().getFallDistance() > 0.6f && ctx.actor().getVelocity().getY() < -0.08);
        flag(reg, "is_riding", "Actor is inside a vehicle", (ctx, _) -> ctx.actor().isInsideVehicle());
        flag(reg, "mounted", "Actor is mounted", (ctx, _) -> ctx.actor().isInsideVehicle());
        flag(reg, "blocking", "Actor is blocking with a shield", (ctx, _) -> ctx.actor().isBlocking());
        flag(reg, "sliding", "Actor is sprinting and sneaking", (ctx, _) -> ctx.actor().isSprinting() && ctx.actor().isSneaking());
        flag(reg, "empty_hand", "Actor main hand is empty", (ctx, _) -> ctx.actor().getInventory().getItemInMainHand().getType().isAir());
        flag(reg, "unarmed", "Actor main hand is empty", (ctx, _) -> ctx.actor().getInventory().getItemInMainHand().getType().isAir());
        flag(reg, "in_nether", "Actor is in the Nether", (ctx, _) -> ctx.actor().getWorld().getEnvironment() == World.Environment.NETHER);
        flag(reg, "in_end", "Actor is in the End", (ctx, _) -> ctx.actor().getWorld().getEnvironment() == World.Environment.THE_END);
        flag(reg, "target_burning", "Target is on fire", (_, target) -> target != null && target.getFireTicks() > 0);
        flag(reg, "target_boss", "Target implements Boss", (_, target) -> target instanceof Boss);
        flag(reg, "in_combat", "Actor engaged in combat recently", (ctx, _) -> ctx.services().isInCombat(ctx.actor().getUniqueId()));
        flag(reg, "is_night", "World time is night", (ctx, _) -> {
            long t = ctx.actor().getWorld().getTime() % 24000L;
            return t >= 13000L && t <= 23000L;
        });
        flag(reg, "is_raining", "World currently has storm weather", (ctx, _) -> ctx.actor().getWorld().hasStorm());
        flag(reg, "in_rain", "Actor is currently exposed to rain", (ctx, _) -> ctx.actor().isInRain());
        flag(reg, "in_water_or_rain", "Actor is in water or exposed to rain", (ctx, _) -> ctx.actor().isInWater() || ctx.actor().isInRain());
        flag(reg, "pvp_allowed", "World PvP gamerule is enabled", (ctx, _) -> ctx.services().isWorldPvpEnabled(ctx.actor().getWorld()));
        flag(reg, "clicked_air", "Interact event clicked air (left or right)", (ctx, _) ->
                ctx.rawEvent() instanceof PlayerInteractEvent pie
                        && (pie.getAction() == Action.LEFT_CLICK_AIR || pie.getAction() == Action.RIGHT_CLICK_AIR));
        flag(reg, "projectile_hit_block", "ProjectileHitEvent struck a block without hitting an entity", (ctx, _) -> {
            if (ctx.rawEvent() instanceof ProjectileHitEvent phe) {
                return phe.getHitBlock() != null && phe.getHitEntity() == null;
            }
            return "projectile_hit".equals(ctx.triggerKey()) && ctx.eventBlock() != null && ctx.primaryEntity() == null;
        });
        flag(reg, "item_is_armor", "Damaged item in PlayerItemDamageEvent is armor", (ctx, _) ->
                ctx.rawEvent() instanceof PlayerItemDamageEvent pide && isArmorMaterial(pide.getItem().getType()));
        flag(reg, "has_absorption", "Actor currently has golden absorption hearts", (ctx, _) ->
                ctx.actor().getAbsorptionAmount() > 0.0);
        flag(reg, "has_hooked_entity", "Actor's fish hook currently hooks a living entity", (ctx, _) -> {
            FishHook hook = ctx.actor().getFishHook();
            return hook != null && hook.isValid() && hook.getHookedEntity() instanceof LivingEntity;
        });
        flag(reg, "has_target", "Event carries a living primary target entity", (ctx, target) ->
                target != null || ctx.primaryEntity() != null);
        flag(reg, "hit_entity", "Event hit or targeted a living entity", (ctx, target) ->
                target != null || ctx.primaryEntity() != null);
        flag(reg, "projectile_is_arrow", "ProjectileHitEvent involved an arrow or trident projectile", (ctx, _) ->
                ctx.rawEvent() instanceof ProjectileHitEvent phe && phe.getEntity() instanceof org.bukkit.entity.AbstractArrow);
        flag(reg, "holding_cursed", "Actor main hand holds an item with a curse enchantment", (ctx, _) -> {
            ItemStack hand = ctx.actor().getInventory().getItemInMainHand();
            if (hand.getType().isAir() || hand.getEnchantments().isEmpty()) return false;
            var curseTag = RegistryAccess.registryAccess()
                    .getRegistry(RegistryKey.ENCHANTMENT)
                    .getTag(EnchantmentTagKeys.CURSE);
            for (Enchantment ench : hand.getEnchantments().keySet()) {
                if (curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) return true;
            }
            return false;
        });

        bind(reg, "dual_wielding", "Both hands hold melee weapons (#swords or #axes)", (_, cctx) -> {
            Predicate<ItemStack> sword = cctx.itemMatcher("#swords");
            Predicate<ItemStack> axe = cctx.itemMatcher("#axes");
            return (ctx, _) -> {
                ItemStack mh = ctx.actor().getInventory().getItemInMainHand();
                ItemStack oh = ctx.actor().getInventory().getItemInOffHand();
                return (sword.test(mh) || axe.test(mh)) && (sword.test(oh) || axe.test(oh));
            };
        });

        bind(reg, "chance", "Random probability check (0.0..1.0 or percentage)", (arg, cctx) -> {
            BoundNumber prob = cctx.number(arg, 0.0);
            if (prob.isConstant()) {
                double p = prob.constantValue();
                if (p <= 0.0) return CompiledCondition.ALWAYS_FALSE;
                if (p >= 1.0) return CompiledCondition.ALWAYS_TRUE;
                return (_, _) -> ThreadLocalRandom.current().nextDouble() < p;
            }
            return (ctx, _) -> ThreadLocalRandom.current().nextDouble() < prob.eval(ctx.vars());
        });

        bind(reg, "event.has_tag", "Active DamagePipeline source tag matches prefix", (arg, cctx) -> {
            BoundText tagText = cctx.text(arg.trim(), "");
            if (tagText.isStatic()) {
                String tag = tagText.raw();
                return (ctx, _) -> ctx.services().hasSourceTag(tag);
            }
            return (ctx, _) -> ctx.services().hasSourceTag(tagText.evalPlain(ctx));
        });

        bind(reg, "target.has_tag", "Target entity carries hierarchical tag", (arg, cctx) -> {
            CompiledTag tag = cctx.tag(arg);
            return (ctx, target) -> target != null && ctx.services().hasEntityTag(target, tag);
        });

        bind(reg, "has_tag", "Actor carries hierarchical tag", (arg, cctx) -> {
            CompiledTag tag = cctx.tag(arg);
            return (ctx, _) -> ctx.services().hasActorTag(ctx.actor().getUniqueId(), tag);
        });

        bind(reg, "pref", "Skill toggle or choice preference matches (key or key=value)", (arg, cctx) -> {
            String trimmed = arg.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                String key = trimmed.substring(0, eq).trim();
                String expected = trimmed.substring(eq + 1).trim();
                return cctx.preferenceChoice(key, "").equalsIgnoreCase(expected)
                        ? CompiledCondition.ALWAYS_TRUE : CompiledCondition.ALWAYS_FALSE;
            }
            int bit = cctx.preferenceBit(trimmed);
            return (bit >= 0 && cctx.hasPreferenceBit(bit)) ? CompiledCondition.ALWAYS_TRUE : CompiledCondition.ALWAYS_FALSE;
        });

        bind(reg, "holding", "Actor main-hand item matches spec or group", (arg, cctx) -> {
            Predicate<ItemStack> matcher = cctx.itemMatcher(arg);
            return (ctx, _) -> matcher.test(ctx.actor().getInventory().getItemInMainHand());
        });

        bind(reg, "wearing", "Actor armor slot contains matching item spec", (arg, cctx) -> {
            Predicate<ItemStack> matcher = cctx.itemMatcher(arg);
            return (ctx, _) -> {
                for (ItemStack armor : ctx.actor().getInventory().getArmorContents()) {
                    if (matcher.test(armor)) return true;
                }
                return false;
            };
        });

        bind(reg, "standing_on", "Block beneath actor matches spec, group, or managed:<id>", (arg, cctx) -> {
            String trimmed = arg.trim();
            if (trimmed.startsWith("managed:")) {
                ManagedBlockCapability bound = cctx.capability(ManagedBlockCapability.class);
                return (ctx, _) -> {
                    ManagedBlockCapability mb = bound != null ? bound : ctx.services().capabilityOrNull(ManagedBlockCapability.class);
                    if (mb == null) return false;
                    Block below = ctx.actor().getLocation().subtract(0, 0.25, 0).getBlock();
                    return mb.matches(below, trimmed);
                };
            }
            Predicate<Material> matcher = cctx.blockMatcher(trimmed);
            return (ctx, _) -> matcher.test(ctx.actor().getLocation().subtract(0, 0.25, 0).getBlock().getType());
        });

        bind(reg, "block", "Event block matches spec or configured block group", (arg, cctx) -> {
            Predicate<Material> matcher = cctx.blockMatcher(arg);
            return (ctx, _) -> ctx.eventBlock() != null && matcher.test(ctx.eventBlock().getType());
        });

        bind(reg, "perm", "Actor holds Bukkit permission node", (arg, cctx) -> {
            BoundText permText = cctx.text(arg.trim(), "");
            if (permText.isStatic()) {
                String perm = permText.raw();
                return (ctx, _) -> ctx.actor().hasPermission(perm);
            }
            return (ctx, _) -> ctx.actor().hasPermission(permText.evalPlain(ctx));
        });

        bind(reg, "world", "Actor is inside named world", (arg, cctx) -> {
            BoundText worldText = cctx.text(arg.trim(), "");
            if (worldText.isStatic()) {
                String world = worldText.raw();
                return (ctx, _) -> ctx.actor().getWorld().getName().equalsIgnoreCase(world);
            }
            return (ctx, _) -> ctx.actor().getWorld().getName().equalsIgnoreCase(worldText.evalPlain(ctx));
        });

        bind(reg, "in_biome", "Actor biome key contains token", (arg, cctx) -> {
            BoundText tokenText = cctx.text(arg.trim(), "");
            if (tokenText.isStatic()) {
                String token = tokenText.raw().toLowerCase(Locale.ROOT);
                return (ctx, _) -> ctx.actor().getLocation().getBlock().getBiome().getKey().toString().toLowerCase(Locale.ROOT).contains(token);
            }
            return (ctx, _) -> ctx.actor().getLocation().getBlock().getBiome().getKey().toString().toLowerCase(Locale.ROOT)
                    .contains(tokenText.evalPlain(ctx).toLowerCase(Locale.ROOT));
        });

        bind(reg, "advancement", "Actor has completed vanilla/datapack advancement", (arg, _) -> {
            NamespacedKey key = NamespacedKey.fromString(arg.trim());
            if (key == null) return CompiledCondition.ALWAYS_FALSE;
            return (ctx, _) -> {
                var adv = Bukkit.getAdvancement(key);
                return adv != null && ctx.actor().getAdvancementProgress(adv).isDone();
            };
        });
    }

    static boolean isArmorMaterial(@Nullable Material mat) {
        if (mat == null || mat.isAir()) return false;
        String name = mat.name();
        return name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE")
                || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS");
    }

    private static void flag(StrandRegistry reg, String id, String desc, CompiledCondition predicate) {
        reg.registerCondition(PrimitiveMetadata.simple(Category.CONDITION, id, desc, true), (_, _) -> predicate);
    }

    private static void bind(StrandRegistry reg, String id, String desc, ConditionCompiler compiler) {
        reg.registerCondition(PrimitiveMetadata.simple(Category.CONDITION, id, desc, true), compiler);
    }
}

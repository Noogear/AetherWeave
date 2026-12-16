package com.aether.weave.plugin.runtime.primitives;

import com.aether.math.bound.BoundNumber;
import com.aether.math.bound.UnitParser;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.ParamKey;
import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.WeaveCapabilities.BloodGlobeCapability;
import com.aether.weave.api.spi.WeaveCapabilities.CorpsePoolCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PrivateVisualCapability;
import com.aether.weave.api.spi.WeaveCapabilities.SnareTrapCapability;
import com.aether.weave.plugin.runtime.RuntimeInvocation;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.keys.tags.EnchantmentTagKeys;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.LingeringPotionSplashEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.generator.structure.StructureType;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MenuType;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Registers status, tag, visual, workstation, loot, repair, progression, and sandbox-marker effects.
 */
public final class UtilityEffects {

    /** Strictly non-storage vanilla workstations (ADR-05), further filtered by {@code runtime.allowed-stations}. */
    private enum WorkstationType {
        ANVIL("anvil", MenuType.ANVIL::create),
        GRINDSTONE("grindstone", MenuType.GRINDSTONE::create),
        STONECUTTER("stonecutter", MenuType.STONECUTTER::create),
        LOOM("loom", MenuType.LOOM::create),
        CARTOGRAPHY_TABLE("cartography_table", MenuType.CARTOGRAPHY_TABLE::create),
        SMITHING("smithing", MenuType.SMITHING::create);

        final String canonicalKey;
        final Function<Player, InventoryView> factory;

        WorkstationType(String canonicalKey, Function<Player, InventoryView> factory) {
            this.canonicalKey = canonicalKey;
            this.factory = factory;
        }

        static @Nullable WorkstationType tryParse(String key) {
            return switch (key) {
                case "anvil" -> ANVIL;
                case "grindstone" -> GRINDSTONE;
                case "stonecutter" -> STONECUTTER;
                case "loom" -> LOOM;
                case "cartography_table", "cartography" -> CARTOGRAPHY_TABLE;
                case "smithing" -> SMITHING;
                default -> null;
            };
        }
    }

    private static final EquipmentSlot[] MENDING_SLOTS = {
            EquipmentSlot.HAND, EquipmentSlot.OFF_HAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final ParamKey<String> POTION_TYPE = ParamKey.potion("type");
    private static final ParamKey<BoundNumber<VarScope>> POTION_AMP = ParamKey.formula("amplifier", 0);
    private static final ParamKey<BoundNumber<VarScope>> POTION_DURATION = ParamKey.ticks("duration", 60);
    private static final ParamKey<BoundNumber<VarScope>> POTION_SCALE = ParamKey.formula("duration_multiplier", 1, 0.1, 10).advanced();

    private UtilityEffects() {}

    public static void registerAll(StrandRegistry reg) {
        reg.effect("tag").describe("Add or remove hierarchical tags on target entities")
                .params(ParamKey.raw("value", ParamType.STRING)).shorthand("value")
                .bind((node, cctx) -> {
            String raw = String.valueOf(node.params().getOrDefault("value", "")).trim();
            if (raw.isEmpty()) return CompiledEffect.NOOP;
            boolean remove = raw.startsWith("-");
            String body = (remove || raw.startsWith("+")) ? raw.substring(1).trim() : raw;
            String[] parts = body.split("\\s+");
            CompiledTag compiled = cctx.tag(parts[0]);
            BoundNumber<VarScope> durNum = parts.length >= 2 ? cctx.durationTicks(parts[1], 100L) : BoundNumber.zero();
            String source = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return new CoreEffect.Tag(compiled, remove, durNum, source);
        });

        EffectCompiler potionCompiler = (node, cctx) -> compilePotion(node.params(), cctx);
        reg.effect("potion").describe("Apply Minecraft potion effect (or alias from runtime.status-aliases)")
                .params(ParamKey.string("value", ""), POTION_TYPE, POTION_AMP, POTION_DURATION, POTION_SCALE).shorthand("value")
                .bind(potionCompiler);
        reg.effect("status").describe("Apply semantic status effect mapped via runtime.status-aliases")
                .params(ParamKey.string("value", ""), POTION_TYPE, POTION_AMP, POTION_DURATION, POTION_SCALE).shorthand("value")
                .bind(potionCompiler);

        var extendPotionsMultiplier = ParamKey.formula("multiplier", 1.25).alias("value");
        reg.effect("extend_potions").describe("Scale duration of active finite potion effects")
                .params(extendPotionsMultiplier).shorthand("multiplier")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bMult = extendPotionsMultiplier.read(node.params(), cctx);
            return (ctx, targets) -> {
                double mult = bMult.eval(ctx.vars());
                return ctx.services().forEachEntity(targets, le -> {
                    int changed = 0;
                    for (PotionEffect e : le.getActivePotionEffects()) {
                        if (e.getDuration() > 0 && e.getDuration() < 20 * 600) {
                            le.addPotionEffect(new PotionEffect(e.getType(), (int) (e.getDuration() * mult),
                                    e.getAmplifier(), e.isAmbient(), e.hasParticles(), e.hasIcon()));
                            changed++;
                        }
                    }
                    return changed > 0;
                });
            };
        });

        reg.effect("cleanse_debuffs").describe("Remove active HARMFUL potion effects using Paper MobEffect categories")
                .bind((_, _) ->
                (ctx, targets) -> ctx.services().forEachEntity(targets, le -> {
                    ArrayList<PotionEffectType> harmful = null;
                    for (PotionEffect pe : le.getActivePotionEffects()) {
                        if (pe.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) {
                            if (harmful == null) harmful = new ArrayList<>();
                            harmful.add(pe.getType());
                        }
                    }
                    if (harmful == null) return false;
                    for (var type : harmful) le.removePotionEffect(type);
                    return true;
                }));

        reg.effect("cleanse_curses").describe("Strip curse enchantments from main-hand item")
                .bind((_, _) -> (ctx, _) -> {
            ItemStack hand = ctx.actor().getInventory().getItemInMainHand();
            if (hand.getType().isAir() || hand.getEnchantments().isEmpty()) return 0;
            var curseTag = RegistryAccess.registryAccess()
                    .getRegistry(RegistryKey.ENCHANTMENT)
                    .getTag(EnchantmentTagKeys.CURSE);
            int removed = 0;
            for (Enchantment ench : new ArrayList<>(hand.getEnchantments().keySet())) {
                if (curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) {
                    hand.removeEnchantment(ench);
                    removed++;
                }
            }
            return removed;
        });

        reg.effect("open_station").describe("Open a permitted non-storage vanilla workstation")
                .params(ParamKey.raw("value", ParamType.STRING)).shorthand("value")
                .bind((node, cctx) -> {
            String key = UnitParser.normalizeVarName(String.valueOf(node.params().getOrDefault("value", "anvil")));
            WorkstationType station = WorkstationType.tryParse(key);
            if (station == null || !cctx.allowedStations().contains(station.canonicalKey)) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.actor().openInventory(station.factory.apply(ctx.actor()));
                return 1;
            };
        });

        var packetGlowDuration = ParamKey.ticks("duration", 100L).alias("value");
        reg.effect("packet_glow").describe("Send private packet glow highlight for target blocks and entities")
                .params(packetGlowDuration).shorthand("duration")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bDur = packetGlowDuration.read(node.params(), cctx);
            return (ctx, targets) -> ctx.services().capability(PrivateVisualCapability.class).map(vis -> {
                long dur = bDur.evalTicks(ctx.vars(), 20L);
                int shown = 0;
                if (targets.blocks != null && !targets.blocks.isEmpty()) {
                    List<Location> locs = new ArrayList<>(targets.blocks.size());
                    for (Block b : targets.blocks) locs.add(b.getLocation());
                    shown += vis.highlightBlocks(ctx.actor(), locs, dur);
                }
                shown += ctx.services().forEachEntity(targets, le -> {
                    vis.highlightEntity(ctx.actor(), le, dur);
                    return true;
                });
                return shown;
            }).orElse(0);
        });

        var scanBlocksGlowRadius = ParamKey.formula("radius", 10.0);
        var scanBlocksGlowMax = ParamKey.formula("max", 24.0);
        var scanBlocksGlowDuration = ParamKey.ticks("duration", 120L);
        reg.effect("scan_blocks_glow").describe("Scan spherical volume for matching blocks and glow privately")
                .params(scanBlocksGlowRadius, scanBlocksGlowMax, scanBlocksGlowDuration, ParamKey.raw("filter", ParamType.BLOCK_SPEC)).shorthand("filter")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber<VarScope> bRad = scanBlocksGlowRadius.read(node.params(), cctx);
            BoundNumber<VarScope> bMax = scanBlocksGlowMax.read(node.params(), cctx);
            BoundNumber<VarScope> bDur = scanBlocksGlowDuration.read(node.params(), cctx);
            Predicate<Material> filter = cctx.blockMatcher(String.valueOf(p.getOrDefault("filter", p.getOrDefault("value", "#ores"))));
            return (ctx, _) -> ctx.services().capability(PrivateVisualCapability.class).map(vis -> {
                int r = bRad.evalInt(ctx.vars(), 2, 18);
                int rSq = r * r;
                int max = bMax.evalInt(ctx.vars(), 1, 48);
                long dur = bDur.evalTicks(ctx.vars(), 20L);
                Block center = ctx.actor().getLocation().getBlock();
                List<Location> hits = new ArrayList<>();
                for (int dx = -r; dx <= r && hits.size() < max; dx++) {
                    for (int dy = -r; dy <= r && hits.size() < max; dy++) {
                        for (int dz = -r; dz <= r && hits.size() < max; dz++) {
                            if (dx * dx + dy * dy + dz * dz > rSq) continue;
                            Block b = center.getRelative(dx, dy, dz);
                            Location bLoc = b.getLocation();
                            if (Bukkit.getServer() != null && (!bLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(bLoc))) continue;
                            if (filter.test(b.getType()) && ctx.services().canInteractBlock(ctx.actor(), bLoc)) {
                                hits.add(bLoc);
                            }
                        }
                    }
                }
                if (hits.isEmpty()) return 0;
                int count = vis.highlightBlocks(ctx.actor(), hits, dur);
                if (count == 0) {
                    for (Location l : hits) {
                        vis.spawnPrivateParticle(ctx.actor(), Particle.END_ROD, l.clone().add(0.5, 0.5, 0.5), 2);
                    }
                    count = hits.size();
                }
                return count;
            }).orElse(0);
        });

        reg.effect("locate_structure").describe("Asynchronously locate nearest structure type and display private cue")
                .params(ParamKey.raw("structure", ParamType.STRING), ParamKey.raw("radius", ParamType.FORMULA)).shorthand("structure")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            String rawType = String.valueOf(p.getOrDefault("structure", p.getOrDefault("value", "village"))).toLowerCase(Locale.ROOT);
            int maxLocate = Math.max(16, cctx.locateStructureMaxRadius());
            BoundNumber<VarScope> bRad = cctx.number(p.get("radius"), maxLocate).clamped(16.0, maxLocate);
            StructureType resolved = null;
            if (Bukkit.getServer() != null) {
                var regSt = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE_TYPE);
                NamespacedKey key = rawType.contains(":") ? NamespacedKey.fromString(rawType) : NamespacedKey.minecraft(rawType);
                resolved = key != null ? regSt.get(key) : null;
                if (resolved == null) resolved = StructureType.JIGSAW;
            }
            StructureType chosen = resolved;
            if (chosen == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                Player actor = ctx.actor();
                Location origin = actor.getLocation().clone();
                World world = origin.getWorld();
                if (world == null) return 0;
                int radius = (int) Math.round(bRad.eval(ctx.vars()));
                var svc = ctx.services();
                svc.scheduleLocation(origin, () -> {
                    try {
                        var res = world.locateNearestStructure(origin, chosen, radius, false);
                        svc.scheduleEntity(actor, () -> {
                            if (!actor.isOnline()) return;
                            if (res != null && res.getLocation() != null) {
                                Location found = res.getLocation();
                                double dist = Math.hypot(found.getX() - origin.getX(), found.getZ() - origin.getZ());
                                svc.sendLocalizedActionBar(actor, "locate", "hud.locate-found", 3500L,
                                        "x", found.getBlockX(), "z", found.getBlockZ(), "dist", WeaveTextHelper.fmt(dist));
                                Vector dir = new Vector(found.getX() - origin.getX(), 0, found.getZ() - origin.getZ()).normalize();
                                svc.capability(PrivateVisualCapability.class).ifPresent(vis -> {
                                    for (int i = 1; i <= 6; i++) {
                                        vis.spawnPrivateParticle(actor, Particle.END_ROD,
                                                actor.getEyeLocation().add(dir.clone().multiply(i * 1.2)), 2);
                                    }
                                });
                            } else {
                                svc.sendLocalizedActionBar(actor, "locate", "hud.locate-none", 3500L);
                            }
                        });
                    } catch (RuntimeException ignored) {
                    }
                });
                return 1;
            };
        });

        var spreadTagTag = ParamKey.string("tag", "state.plague").alias("value");
        var spreadTagRadius = ParamKey.formula("radius", 5.0, 1.0, 12.0);
        var spreadTagMax = ParamKey.formula("max", 8.0, 1.0, 24.0);
        var spreadTagDuration = ParamKey.ticks("duration", 100L);
        reg.effect("spread_tag").describe("Propagate a hierarchical tag to nearby enemy entities")
                .params(spreadTagTag, spreadTagRadius, spreadTagMax, spreadTagDuration).shorthand("tag")
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            CompiledTag compiled = pr.tag(spreadTagTag.read(node.params(), cctx));
            BoundNumber<VarScope> bRad = spreadTagRadius.read(node.params(), cctx);
            BoundNumber<VarScope> bMax = spreadTagMax.read(node.params(), cctx);
            BoundNumber<VarScope> bDur = spreadTagDuration.read(node.params(), cctx);
            return (ctx, _) -> {
                Location center = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                double r = bRad.eval(ctx.vars());
                int max = (int) Math.round(bMax.eval(ctx.vars()));
                long dur = bDur.evalTicks(ctx.vars(), 20L);
                List<LivingEntity> near = ctx.services().queryEntitiesInSphere(ctx.actor(), center, r, TeamFilter.ENEMY, true, max, TargetSort.NEAREST);
                int spread = 0;
                for (LivingEntity le : near) {
                    if (le.equals(ctx.primaryEntity())) continue;
                    ctx.services().applyEntityTag(le, compiled, dur, "weave");
                    spread++;
                }
                return spread;
            };
        });

        var recordCorpseDuration = ParamKey.millis("duration", 15_000L).alias("value");
        reg.effect("record_corpse").describe("Store spatial corpse marker for necromancy skills")
                .params(recordCorpseDuration).shorthand("duration")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bTtl = recordCorpseDuration.read(node.params(), cctx);
            return (ctx, _) -> ctx.services().capability(CorpsePoolCapability.class).map(pool -> {
                Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                double mhp = ctx.primaryEntity() != null ? RuntimeInvocation.maxHp(ctx.primaryEntity()) : 20.0;
                pool.record(loc, mhp, bTtl.evalMillis(ctx.vars(), 1000L));
                return 1;
            }).orElse(0);
        });

        var spawnBloodGlobeHeal = ParamKey.formula("heal", 4.0).alias("value");
        var spawnBloodGlobeDuration = ParamKey.ticks("duration", 160L);
        reg.effect("spawn_blood_globe").describe("Spawn healing ItemDisplay pickup globe")
                .params(spawnBloodGlobeHeal, spawnBloodGlobeDuration).shorthand("heal")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bHeal = spawnBloodGlobeHeal.read(node.params(), cctx);
            BoundNumber<VarScope> bDur = spawnBloodGlobeDuration.read(node.params(), cctx);
            return (ctx, _) -> ctx.services().capability(BloodGlobeCapability.class).map(globes -> {
                Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                globes.spawn(ctx.actor().getUniqueId(), loc, bHeal.eval(ctx.vars()), bDur.evalTicks(ctx.vars(), 40L));
                return 1;
            }).orElse(0);
        });

        var placeSnareRadius = ParamKey.formula("radius", 1.8);
        var placeSnareDamage = ParamKey.formula("damage", 5.0);
        var placeSnareRoot = ParamKey.ticks("root", 60L);
        var placeSnareDuration = ParamKey.millis("duration", 25_000L);
        reg.effect("place_snare").describe("Place bounded TTL ground snare trap at actor location")
                .params(placeSnareRadius, placeSnareDamage, placeSnareRoot, placeSnareDuration)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bRad = placeSnareRadius.read(node.params(), cctx);
            BoundNumber<VarScope> bDmg = placeSnareDamage.read(node.params(), cctx);
            BoundNumber<VarScope> bRoot = placeSnareRoot.read(node.params(), cctx);
            BoundNumber<VarScope> bTtl = placeSnareDuration.read(node.params(), cctx);
            return (ctx, _) -> ctx.services().capability(SnareTrapCapability.class).map(traps -> {
                Location loc = ctx.actor().getLocation();
                traps.place(ctx.actor().getUniqueId(), loc, bRad.evalClamped(ctx.vars(), 0.8, 4.0),
                        bDmg.eval(ctx.vars()), bRoot.evalTicks(ctx.vars(), 20L), bTtl.evalMillis(ctx.vars(), 2000L));
                loc.getWorld().spawnParticle(Particle.CRIT, loc.clone().add(0, 0.2, 0), 8, 0.4, 0.1, 0.4, 0.0);
                return 1;
            }).orElse(0);
        });

        var repairInventoryAmount = ParamKey.formula("amount", 4.0).alias("value");
        reg.effect("repair_inventory").describe("Restore durability on damaged inventory items")
                .params(repairInventoryAmount).shorthand("amount")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bAmt = repairInventoryAmount.read(node.params(), cctx);
            return (ctx, _) -> {
                int amt = bAmt.evalInt(ctx.vars(), 1, 10000);
                int repaired = 0;
                for (ItemStack item : ctx.actor().getInventory().getContents()) {
                    if (item == null || item.getType().isAir()) continue;
                    if (item.getItemMeta() instanceof Damageable dm && dm.hasDamage() && dm.getDamage() > 0) {
                        dm.setDamage(Math.max(0, dm.getDamage() - amt));
                        item.setItemMeta(dm);
                        repaired++;
                    }
                }
                return repaired;
            };
        });

        var shareXpAllAmount = ParamKey.formula("amount", 0.0).alias("value");
        reg.effect("share_xp_all").describe("Distribute XP evenly across eligible gameplay disciplines")
                .params(shareXpAllAmount).shorthand("amount")
                .bind((node, cctx) -> {
            boolean explicit = node.params().containsKey("amount") || node.params().containsKey("value");
            BoundNumber<VarScope> bAmt = explicit ? shareXpAllAmount.read(node.params(), cctx) : null;
            return (ctx, _) -> {
                double xp = bAmt != null ? bAmt.eval(ctx.vars()) : ctx.expAmount() * 0.5;
                if (xp <= 0.01) return 0;
                ctx.services().grantAllDisciplinesXp(ctx.actor().getUniqueId(), xp);
                return 1;
            };
        });

        reg.effect("preserve_exp").describe("Keep player experience level on death")
                .bind((_, _) -> (ctx, _) -> {
            ctx.setPreserveExp(true);
            return 1;
        });

        var feedFood = ParamKey.formula("food", 2.0).alias("value");
        var feedSaturation = ParamKey.formula("saturation", 1.0);
        reg.effect("feed").describe("Restore player hunger and saturation")
                .params(feedFood, feedSaturation).shorthand("food")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bFood = feedFood.read(node.params(), cctx);
            BoundNumber<VarScope> bSat = feedSaturation.read(node.params(), cctx);
            return (ctx, _) -> {
                Player actor = ctx.actor();
                int nextFood = Math.min(20, Math.max(0, actor.getFoodLevel() + (int) Math.round(bFood.eval(ctx.vars()))));
                actor.setFoodLevel(nextFood);
                actor.setSaturation(Math.min(nextFood, actor.getSaturation() + (float) bSat.eval(ctx.vars())));
                return 1;
            };
        });

        var rollLootDirect = ParamKey.bool("direct", false);
        var rollLootExcludePlayers = ParamKey.bool("exclude-players", false).advanced();
        var rollLootExcludePassive = ParamKey.bool("exclude-passive", false).advanced();
        var lootPoolKey = ParamKey.lootPool("pool").alias("value").required();
        reg.effect("roll_loot").describe("Roll a data-driven loot pool from loot/*.yml")
                .params(rollLootDirect, rollLootExcludePlayers, rollLootExcludePassive, lootPoolKey).shorthand("pool")
                .bind((node, cctx) -> {
            BoundValue<WeaveKey> poolVal = lootPoolKey.read(node.params(), cctx);
            if (poolVal.isConstant() && poolVal.constantValue() == null) return CompiledEffect.NOOP;
            boolean forceDirect = rollLootDirect.read(node.params(), cctx);
            boolean excludePlayers = rollLootExcludePlayers.read(node.params(), cctx);
            boolean excludePassive = rollLootExcludePassive.read(node.params(), cctx);
            return (ctx, _) -> {
                if (excludePlayers && (ctx.primaryEntity() == null || ctx.primaryEntity() instanceof Player)) return 0;
                if (excludePassive && (ctx.primaryEntity() == null || ctx.services().isPassiveEntity(ctx.primaryEntity()))) return 0;
                WeaveKey poolKey = poolVal.resolve(ctx);
                if (poolKey == null) return 0;
                Location dropLoc = ctx.eventBlock() != null ? ctx.eventBlock().getLocation().add(0.5, 0.5, 0.5)
                        : (ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation() : ctx.actor().getLocation());
                return ctx.services().rollLootPool(poolKey, ctx.activeLevel(), ctx.actor(), dropLoc, forceDirect || ctx.dropToInventory());
            };

        });

        var incCounterAmount = ParamKey.formula("amount", 1.0);
        reg.effect("inc_counter").describe("Increment a skill milestone counter")
                .params(incCounterAmount, ParamKey.raw("key", ParamType.STRING)).shorthand("key")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            String counter = String.valueOf(p.getOrDefault("key", p.getOrDefault("value", "count")));
            BoundNumber<VarScope> bDelta = incCounterAmount.read(node.params(), cctx);
            WeaveKey skillId = cctx.skillId();
            if (skillId == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.services().incrementCounter(ctx.actor().getUniqueId(), skillId, counter, bDelta.eval(ctx.vars()));
                return 1;
            };
        });

        reg.effect("grant_milestone").describe("Unlock an event-type skill milestone")
                .params(ParamKey.raw("id", ParamType.STRING)).shorthand("id")
                .bind((node, cctx) -> {
            String mid = String.valueOf(node.params().getOrDefault("id", node.params().getOrDefault("value", "")));
            WeaveKey skillId = cctx.skillId();
            if (skillId == null || mid.isBlank()) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.services().grantMilestone(ctx.actor().getUniqueId(), skillId, mid);
                return 1;
            };
        });

        var grantXpAmount = ParamKey.formula("amount", 0.0).alias("value");
        reg.effect("grant_xp").describe("Award discipline XP to actor")
                .params(grantXpAmount, ParamKey.ref("discipline", RefKinds.WEAVE_DISCIPLINE)).shorthand("amount")
                .bind((node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber<VarScope> bXp = grantXpAmount.read(node.params(), cctx);
            WeaveKey explicitDisc = p.containsKey("discipline")
                    ? WeaveKey.parse(p.get("discipline").toString(), WeaveKey.DEFAULT_NAMESPACE)
                    : (cctx.disciplineKey() != null ? WeaveKey.of(WeaveKey.DEFAULT_NAMESPACE, cctx.disciplineKey()) : null);
            if (explicitDisc == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                double xp = bXp.eval(ctx.vars());
                if (xp <= 0.0) return 0;
                ctx.services().grantDisciplineXp(ctx.actor().getUniqueId(), explicitDisc, xp);
                return 1;
            };
        });

        var hudTimerDuration = ParamKey.millis("duration", 3000L);
        var hudTimerLabel = ParamKey.text("label", "");
        reg.effect("hud_timer").describe("Display a localized ActionBar countdown overlay")
                .params(hudTimerDuration, hudTimerLabel, ParamKey.raw("id", ParamType.STRING))
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            String fallbackId = cctx.skillId() != null ? cctx.skillId().key() : "timer";
            String channel = "timer:" + pr.str("id", fallbackId);
            BoundNumber<VarScope> bMs = hudTimerDuration.read(node.params(), cctx);
            BoundText customLabel = pr.has("label") ? hudTimerLabel.read(node.params(), cctx) : null;
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 100L);
                String label = customLabel != null ? customLabel.evalPlain(ctx) : (ctx.skillDisplayName() != null ? ctx.skillDisplayName() : fallbackId);
                ctx.services().sendLocalizedActionBar(ctx.actor(), channel, "hud.timer", ms,
                        "label", label, "seconds", WeaveTextHelper.fmt(ms / 1000.0));
                return 1;
            };
        });

        reg.effect("clear_hud").describe("Clear an active ActionBar timer overlay")
                .params(ParamKey.raw("id", ParamType.STRING)).shorthand("id")
                .bind((node, cctx) -> {
            String fallbackId = cctx.skillId() != null ? cctx.skillId().key() : "timer";
            String channel = "timer:" + node.params().getOrDefault("id", node.params().getOrDefault("value", fallbackId));
            return (ctx, _) -> {
                ctx.services().clearActionBar(ctx.actor(), channel);
                return 1;
            };
        });

        var actionLine = ParamKey.actionLine("value");
        reg.effect("action").describe("Execute an AetherLib action script line")
                .params(actionLine).shorthand("value")
                .bind((node, cctx) -> {
            return actionLine.read(node.params(), cctx);
        });

        var statAdd = ParamKey.formula("add", 0.0);
        var statAddPercent = ParamKey.formula("add-percent", 0.0).alias("percent");
        var statMultiply = ParamKey.formula("multiply", 0.0);
        var statDuration = ParamKey.ticks("duration", 60L);
        var statId = ParamKey.stat("id");
        reg.effect("stat").describe("Apply a timed custom AetherWeave stat modifier")
                .params(statAdd, statAddPercent, statMultiply, statDuration, statId)
                .bind((node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int slot = statId.read(node.params(), cctx);
            if (slot < 0) return CompiledEffect.NOOP;
            StatOperation op;
            BoundNumber<VarScope> bAmt;
            if (pr.has("add")) {
                op = StatOperation.ADD_FLAT;
                bAmt = statAdd.read(node.params(), cctx);
            } else if (pr.has("add-percent") || pr.has("percent")) {
                op = StatOperation.ADD_PERCENT;
                bAmt = statAddPercent.read(node.params(), cctx);
            } else if (pr.has("multiply")) {
                op = StatOperation.MULTIPLY_FINAL;
                bAmt = statMultiply.read(node.params(), cctx);
            } else {
                return CompiledEffect.NOOP;
            }
            BoundNumber<VarScope> bDur = statDuration.read(node.params(), cctx);
            String sourceId = (cctx.skillId() != null ? cctx.skillId().asString() : "weave")
                    + ":" + (cctx.behaviorId() != null ? cctx.behaviorId() : "stat")
                    + ":" + node.id();
            return new CoreEffect.Stat(slot, sourceId, op, bAmt, bDur);
        });

        var pauseResourceRegenDuration = ParamKey.millis("duration", 1500L).alias("value");
        var resourceKey = ParamKey.resource("resource", "mana");
        reg.effect("pause_resource_regen").describe("Pause natural regeneration of a resource slot for a duration")
                .params(pauseResourceRegenDuration, resourceKey).shorthand("duration")
                .bind((node, cctx) -> {
            int resSlot = resourceKey.read(node.params(), cctx);
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber<VarScope> bMs = pauseResourceRegenDuration.read(node.params(), cctx);
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 0L);
                if (ms <= 0L) return 0;
                ctx.services().pauseResourceRegen(ctx.actor().getUniqueId(), resSlot, ms);
                return 1;
            };
        });

        var retrieveArrowDelay = ParamKey.ticks("delay", 60L);
        var retrieveArrowMaxDistance = ParamKey.formula("max-distance", 32.0, 1.0, 128.0);
        reg.effect("retrieve_arrow").describe("Retrieve an embedded pickup-allowed arrow back to shooter inventory (Folia-safe)")
                .params(retrieveArrowDelay, retrieveArrowMaxDistance)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bDelay = retrieveArrowDelay.read(node.params(), cctx).clamped(1.0, 20.0 * 30.0);
            BoundNumber<VarScope> bMaxDist = retrieveArrowMaxDistance.read(node.params(), cctx);
            return (ctx, _) -> {
                if (!(ctx.rawEvent() instanceof ProjectileHitEvent phe)) return 0;
                if (!(phe.getEntity() instanceof AbstractArrow arrow)) return 0;
                Player shooter = ctx.actor();
                Location hitLoc = ctx.origin();
                double maxDist = bMaxDist.eval(ctx.vars());
                if (hitLoc != null) {
                    Location actorLoc = shooter.getLocation();
                    if (hitLoc.getWorld() != actorLoc.getWorld() || hitLoc.distanceSquared(actorLoc) > maxDist * maxDist) {
                        return 0;
                    }
                }
                long delayTicks = bDelay.evalTicks(ctx.vars(), 1L);
                var svc = ctx.services();
                svc.scheduleEntityLater(arrow, delayTicks, () -> {
                    if (!arrow.isValid() || !arrow.isInBlock()) return;
                    if (arrow.getPickupStatus() != AbstractArrow.PickupStatus.ALLOWED) return;
                    ItemStack recovered = arrow.getItemStack().clone();
                    if (recovered.getType().isAir()) return;
                    arrow.remove();
                    svc.scheduleEntity(shooter, () -> {
                        if (!shooter.isOnline() || shooter.isDead()) return;
                        var left = shooter.getInventory().addItem(recovered);
                        if (!left.isEmpty()) {
                            Location dropLoc = shooter.getLocation();
                            left.values().forEach(rem -> shooter.getWorld().dropItemNaturally(dropLoc, rem));
                        }
                    });
                });
                return 1;
            };
        });

        var repairMendingAmount = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("repair_mending").describe("Restore durability on a random damaged equipped item carrying Mending")
                .params(repairMendingAmount).shorthand("amount")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bAmt = repairMendingAmount.read(node.params(), cctx);
            return (ctx, _) -> {
                int amt = bAmt.evalInt(ctx.vars(), 1, 10_000);
                var inv = ctx.actor().getInventory();
                List<EquipmentSlot> candidates = null;
                for (EquipmentSlot slot : MENDING_SLOTS) {
                    ItemStack item = inv.getItem(slot);
                    if (item.getType().isAir() || item.getEnchantmentLevel(Enchantment.MENDING) <= 0) continue;
                    if (item.getItemMeta() instanceof Damageable dm && dm.hasDamage() && dm.getDamage() > 0) {
                        if (candidates == null) candidates = new ArrayList<>(6);
                        candidates.add(slot);
                    }
                }
                if (candidates == null || candidates.isEmpty()) return 0;
                EquipmentSlot chosenSlot = candidates.size() == 1
                        ? candidates.getFirst()
                        : candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
                ItemStack chosen = inv.getItem(chosenSlot);
                if (chosen.getItemMeta() instanceof Damageable dm && dm.hasDamage() && dm.getDamage() > 0) {
                    dm.setDamage(Math.max(0, dm.getDamage() - amt));
                    chosen.setItemMeta(dm);
                    inv.setItem(chosenSlot, chosen);
                    return 1;
                }
                return 0;
            };
        });

        var giveExpAmount = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("give_exp").describe("Grant positive integer vanilla experience points to actor")
                .params(giveExpAmount).shorthand("amount")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bAmt = giveExpAmount.read(node.params(), cctx);
            return (ctx, _) -> {
                int amt = bAmt.evalInt(ctx.vars(), 0, 100_000);
                if (amt <= 0) return 0;
                ctx.actor().giveExp(amt);
                return 1;
            };
        });

        var scaleHookVelocityMultiplier = ParamKey.formula("multiplier", 1.2, 0.1, 5.0).alias("value");
        var scaleHookVelocityMaxSpeed = ParamKey.formula("max-speed", 2.4, 0.5, 4.0).advanced();
        reg.effect("scale_hook_velocity").describe("Amplify fishing-rod entity reel velocity on the next tick with speed cap")
                .params(scaleHookVelocityMultiplier, scaleHookVelocityMaxSpeed).shorthand("multiplier")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bMult = scaleHookVelocityMultiplier.read(node.params(), cctx);
            BoundNumber<VarScope> bMaxSpeed = scaleHookVelocityMaxSpeed.read(node.params(), cctx);
            return (ctx, _) -> {
                Entity caught = (ctx.rawEvent() instanceof PlayerFishEvent pfe && pfe.getCaught() != null)
                        ? pfe.getCaught() : ctx.primaryEntity();
                if (caught == null) return 0;
                if (caught instanceof LivingEntity le && !ctx.services().canKnockbackEntity(ctx.actor(), le)) return 0;
                double mult = bMult.eval(ctx.vars());
                double maxSpeed = bMaxSpeed.eval(ctx.vars());
                ctx.services().scheduleEntityLater(caught, 1L, () -> {
                    if (!caught.isValid()) return;
                    Vector vel = caught.getVelocity().multiply(mult);
                    double lenSq = vel.lengthSquared();
                    if (lenSq > maxSpeed * maxSpeed) {
                        vel.multiply(maxSpeed / Math.sqrt(lenSq));
                    }
                    caught.setVelocity(vel);
                });
                return 1;
            };
        });

        var scaleCloudDurationDurationMult = ParamKey.formula("duration-mult", 1.0, 0.1, 5.0).alias("value");
        var scaleCloudDurationOnUseMult = ParamKey.formula("on-use-mult", 1.0, 0.0, 5.0);
        reg.effect("scale_cloud_duration").describe("Scale lingering AreaEffectCloud duration and per-use decay")
                .params(scaleCloudDurationDurationMult, scaleCloudDurationOnUseMult).shorthand("duration-mult")
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bDurMult = scaleCloudDurationDurationMult.read(node.params(), cctx);
            BoundNumber<VarScope> bOnUseMult = scaleCloudDurationOnUseMult.read(node.params(), cctx);
            return (ctx, _) -> {
                if (!(ctx.rawEvent() instanceof LingeringPotionSplashEvent lpse)) return 0;
                AreaEffectCloud cloud = lpse.getAreaEffectCloud();
                double durMult = bDurMult.eval(ctx.vars());
                double onUseMult = bOnUseMult.eval(ctx.vars());
                Runnable mutate = () -> {
                    if (!cloud.isValid()) return;
                    if (Math.abs(durMult - 1.0) > 1e-4) {
                        int nextDur = Math.max(20, Math.min(20 * 300, (int) Math.round(cloud.getDuration() * durMult)));
                        cloud.setDuration(nextDur);
                    }
                    if (Math.abs(onUseMult - 1.0) > 1e-4) {
                        cloud.setDurationOnUse((int) Math.round(cloud.getDurationOnUse() * onUseMult));
                    }
                };
                if (Bukkit.isOwnedByCurrentRegion(cloud)) mutate.run();
                else ctx.services().scheduleEntity(cloud, mutate);
                return 1;
            };
        });

        var extendSplashByAlliesPerAlly = ParamKey.formula("per-ally", 0.10, 0.0, 2.0);
        var extendSplashByAlliesMaxBonus = ParamKey.formula("max-bonus", 0.60, 0.0, 5.0);
        reg.effect("extend_splash_by_allies").describe("Extend newly applied beneficial splash potion effects per affected ally")
                .params(extendSplashByAlliesPerAlly, extendSplashByAlliesMaxBonus)
                .bind((node, cctx) -> {
            BoundNumber<VarScope> bPerAlly = extendSplashByAlliesPerAlly.read(node.params(), cctx);
            BoundNumber<VarScope> bMaxBonus = extendSplashByAlliesMaxBonus.read(node.params(), cctx);
            return (ctx, _) -> {
                if (!(ctx.rawEvent() instanceof PotionSplashEvent pse)) return 0;
                Player actor = ctx.actor();
                int allyCount = 0;
                List<LivingEntity> recipients = null;
                for (LivingEntity le : pse.getAffectedEntities()) {
                    if (pse.getIntensity(le) <= 0.0) continue;
                    boolean isSelf = le.getUniqueId().equals(actor.getUniqueId());
                    if (isSelf || ctx.services().isAllyEntity(actor, le)) {
                        if (!isSelf) allyCount++;
                        if (recipients == null) recipients = new ArrayList<>(4);
                        recipients.add(le);
                    }
                }
                if (allyCount <= 0 || recipients == null || recipients.isEmpty()) return 0;
                double bonus = Math.min(bMaxBonus.eval(ctx.vars()), allyCount * bPerAlly.eval(ctx.vars()));
                if (bonus <= 1e-4) return 0;
                double mult = 1.0 + bonus;
                int scheduled = 0;
                for (LivingEntity recipient : recipients) {
                    if (!Bukkit.isOwnedByCurrentRegion(recipient)) continue;
                    Map<PotionEffectType, Integer> before = new HashMap<>();
                    for (PotionEffect pe : recipient.getActivePotionEffects()) {
                        if (pe.getType().getEffectCategory() == PotionEffectType.Category.BENEFICIAL) {
                            before.put(pe.getType(), pe.getDuration());
                        }
                    }
                    ctx.services().scheduleEntityLater(recipient, 1L, () -> {
                        if (!recipient.isValid() || recipient.isDead()) return;
                        for (PotionEffect pe : List.copyOf(recipient.getActivePotionEffects())) {
                            if (pe.getDuration() <= 0 || pe.isInfinite()) continue;
                            if (pe.getType().getEffectCategory() != PotionEffectType.Category.BENEFICIAL) continue;
                            if (pe.getDuration() > before.getOrDefault(pe.getType(), 0)) {
                                recipient.addPotionEffect(pe.withDuration(Math.max(1, (int) Math.round(pe.getDuration() * mult))));
                            }
                        }
                    });
                    scheduled++;
                }
                return scheduled;
            };
        });
    }

    private static CompiledEffect compilePotion(Map<String, Object> p, CompileContext cctx) {
        if (Bukkit.getServer() == null) return CompiledEffect.NOOP;
        String raw = String.valueOf(p.getOrDefault("value", "")).trim();
        String name;
        BoundNumber<VarScope> bAmp;
        BoundNumber<VarScope> bDur;
        if (!raw.isEmpty()) {
            String[] parts = raw.split("\\s+");
            name = parts[0];
            int ampVal = 0;
            if (parts.length >= 2) {
                try {
                    ampVal = Math.max(0, Integer.parseInt(parts[1]) - 1);
                } catch (NumberFormatException ignored) {
                    ampVal = 0;
                }
            }
            long durVal = parts.length >= 3 ? UnitParser.parseTicks(parts[2], 60L, false) : 60L;
            bAmp = BoundNumber.constant(ampVal);
            bDur = BoundNumber.constant(durVal);
        } else {
            name = POTION_TYPE.read(p, cctx);
            bAmp = POTION_AMP.read(p, cctx);
            bDur = POTION_DURATION.read(p, cctx);
        }
        BoundNumber<VarScope> bDurMult = POTION_SCALE.read(p, cctx);
        BoundValue<PotionEffectType> typeVal = cctx.value(name, null, rawName -> {
            String mapped = cctx.resolveStatusAlias(rawName);
            NamespacedKey key = mapped.contains(":") ? NamespacedKey.fromString(mapped) : NamespacedKey.minecraft(mapped);
            return key != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.MOB_EFFECT).get(key) : null;
        });
        if (typeVal.isConstant() && typeVal.constantValue() == null) return CompiledEffect.NOOP;
        if (typeVal.isConstant() && bAmp.isConstant() && bDur.isConstant() && bDurMult.isConstant()) {
            PotionEffectType constType = typeVal.constantValue();
            int durTicks = Math.max(10, (int) Math.round(bDur.constantValue() * bDurMult.constantValue()));
            PotionEffect frozen = new PotionEffect(constType, durTicks, Math.max(0, (int) Math.round(bAmp.constantValue())));
            return new CoreEffect.Potion(typeVal, bAmp, bDur, bDurMult, frozen);
        }
        return new CoreEffect.Potion(typeVal, bAmp, bDur, bDurMult, null);
    }

}

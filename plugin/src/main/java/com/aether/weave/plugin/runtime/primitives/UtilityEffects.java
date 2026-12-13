package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.StatOperation;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.ParamSchema;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.WeaveCapabilities.BloodGlobeCapability;
import com.aether.weave.api.spi.WeaveCapabilities.CorpsePoolCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PrivateVisualCapability;
import com.aether.weave.api.spi.WeaveCapabilities.SnareTrapCapability;
import com.aether.weave.engine.compile.UnitParser;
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

    private UtilityEffects() {}

    public static void registerAll(StrandRegistry reg) {
        bind(reg, "tag", "Add or remove hierarchical tags on target entities", (node, cctx) -> {
            String raw = String.valueOf(node.params().getOrDefault("value", "")).trim();
            if (raw.isEmpty()) return CompiledEffect.NOOP;
            boolean remove = raw.startsWith("-");
            String body = (remove || raw.startsWith("+")) ? raw.substring(1).trim() : raw;
            String[] parts = body.split("\\s+");
            CompiledTag compiled = cctx.tag(parts[0]);
            BoundNumber durNum = parts.length >= 2 ? cctx.durationTicks(parts[1], 100L) : BoundNumber.ZERO;
            String source = cctx.skillId() != null ? cctx.skillId().asString() : "weave";
            return (ctx, targets) -> {
                long dur = remove ? 0L : durNum.evalTicks(ctx.vars(), 0L);
                return ctx.services().forEachEntity(targets, le -> {
                    if (remove) ctx.services().removeEntityTag(le, compiled);
                    else ctx.services().applyEntityTag(le, compiled, dur, source);
                    return true;
                });
            };
        });

        EffectCompiler potionCompiler = (node, cctx) -> compilePotion(node.params(), cctx);
        bind(reg, "potion", "Apply Minecraft potion effect (or alias from runtime.status-aliases)", potionCompiler);
        bind(reg, "status", "Apply semantic status effect mapped via runtime.status-aliases", potionCompiler);

        bind(reg, "extend_potions", "Scale duration of active finite potion effects", (node, cctx) -> {
            BoundNumber bMult = cctx.number(node.params().getOrDefault("multiplier", node.params().get("value")), 1.25);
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

        bind(reg, "cleanse_debuffs", "Remove active HARMFUL potion effects using Paper MobEffect categories", (_, _) ->
                (ctx, targets) -> ctx.services().forEachEntity(targets, le -> {
                    int removed = 0;
                    for (PotionEffect pe : new ArrayList<>(le.getActivePotionEffects())) {
                        if (pe.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) {
                            le.removePotionEffect(pe.getType());
                            removed++;
                        }
                    }
                    return removed > 0;
                }));

        bind(reg, "cleanse_curses", "Strip curse enchantments from main-hand item", (_, _) -> (ctx, _) -> {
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

        bind(reg, "open_station", "Open a permitted non-storage vanilla workstation", (node, cctx) -> {
            String key = UnitParser.normalizeVarName(String.valueOf(node.params().getOrDefault("value", "anvil")));
            WorkstationType station = WorkstationType.tryParse(key);
            if (station == null || !cctx.allowedStations().contains(station.canonicalKey)) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.actor().openInventory(station.factory.apply(ctx.actor()));
                return 1;
            };
        });

        bind(reg, "packet_glow", "Send private packet glow highlight for target blocks and entities", (node, cctx) -> {
            BoundNumber bDur = cctx.durationTicks(node.params().getOrDefault("duration", node.params().get("value")), 100L);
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

        bind(reg, "scan_blocks_glow", "Scan spherical volume for matching blocks and glow privately", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bRad = cctx.number(p.get("radius"), 10.0);
            BoundNumber bMax = cctx.number(p.get("max"), 24.0);
            BoundNumber bDur = cctx.durationTicks(p.get("duration"), 120L);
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

        bind(reg, "locate_structure", "Asynchronously locate nearest structure type and display private cue", (node, cctx) -> {
            Map<String, Object> p = node.params();
            String rawType = String.valueOf(p.getOrDefault("structure", p.getOrDefault("value", "village"))).toLowerCase(Locale.ROOT);
            int maxLocate = Math.max(16, cctx.locateStructureMaxRadius());
            BoundNumber bRad = cctx.number(p.get("radius"), maxLocate).clamped(16.0, maxLocate);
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

        bind(reg, "spread_tag", "Propagate a hierarchical tag to nearby enemy entities", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            CompiledTag compiled = pr.tag(pr.str("tag", "value", "state.plague"));
            BoundNumber bRad = pr.num("radius", 5.0).clamped(1.0, 12.0);
            BoundNumber bMax = pr.num("max", 8.0).clamped(1.0, 24.0);
            BoundNumber bDur = pr.ticks("duration", 100L);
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

        bind(reg, "record_corpse", "Store spatial corpse marker for necromancy skills", (node, cctx) -> {
            BoundNumber bTtl = cctx.durationMillis(node.params().getOrDefault("duration", node.params().get("value")), 15_000L);
            return (ctx, _) -> ctx.services().capability(CorpsePoolCapability.class).map(pool -> {
                Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                double mhp = ctx.primaryEntity() != null ? RuntimeInvocation.maxHp(ctx.primaryEntity()) : 20.0;
                pool.record(loc, mhp, bTtl.evalMillis(ctx.vars(), 1000L));
                return 1;
            }).orElse(0);
        });

        bind(reg, "spawn_blood_globe", "Spawn healing ItemDisplay pickup globe", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bHeal = cctx.number(p.getOrDefault("heal", p.get("value")), 4.0);
            BoundNumber bDur = cctx.durationTicks(p.get("duration"), 160L);
            return (ctx, _) -> ctx.services().capability(BloodGlobeCapability.class).map(globes -> {
                Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                globes.spawn(ctx.actor().getUniqueId(), loc, bHeal.eval(ctx.vars()), bDur.evalTicks(ctx.vars(), 40L));
                return 1;
            }).orElse(0);
        });

        bind(reg, "place_snare", "Place bounded TTL ground snare trap at actor location", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bRad = cctx.number(p.get("radius"), 1.8);
            BoundNumber bDmg = cctx.number(p.get("damage"), 5.0);
            BoundNumber bRoot = cctx.durationTicks(p.get("root"), 60L);
            BoundNumber bTtl = cctx.durationMillis(p.get("duration"), 25_000L);
            return (ctx, _) -> ctx.services().capability(SnareTrapCapability.class).map(traps -> {
                Location loc = ctx.actor().getLocation();
                traps.place(ctx.actor().getUniqueId(), loc, bRad.evalClamped(ctx.vars(), 0.8, 4.0),
                        bDmg.eval(ctx.vars()), bRoot.evalTicks(ctx.vars(), 20L), bTtl.evalMillis(ctx.vars(), 2000L));
                loc.getWorld().spawnParticle(Particle.CRIT, loc.clone().add(0, 0.2, 0), 8, 0.4, 0.1, 0.4, 0.0);
                return 1;
            }).orElse(0);
        });

        bind(reg, "repair_inventory", "Restore durability on damaged inventory items", (node, cctx) -> {
            BoundNumber bAmt = cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 4.0);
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

        bind(reg, "share_xp_all", "Distribute XP evenly across eligible gameplay disciplines", (node, cctx) -> {
            boolean explicit = node.params().containsKey("amount") || node.params().containsKey("value");
            BoundNumber bAmt = explicit ? cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 0.0) : null;
            return (ctx, _) -> {
                double xp = bAmt != null ? bAmt.eval(ctx.vars()) : ctx.expAmount() * 0.5;
                if (xp <= 0.01) return 0;
                ctx.services().grantAllDisciplinesXp(ctx.actor().getUniqueId(), xp);
                return 1;
            };
        });

        bind(reg, "preserve_exp", "Keep player experience level on death", (_, _) -> (ctx, _) -> {
            ctx.setPreserveExp(true);
            return 1;
        });

        bind(reg, "feed", "Restore player hunger and saturation", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bFood = cctx.number(p.getOrDefault("food", p.get("value")), 2.0);
            BoundNumber bSat = cctx.number(p.get("saturation"), 1.0);
            return (ctx, _) -> {
                Player actor = ctx.actor();
                int nextFood = Math.min(20, Math.max(0, actor.getFoodLevel() + (int) Math.round(bFood.eval(ctx.vars()))));
                actor.setFoodLevel(nextFood);
                actor.setSaturation(Math.min(nextFood, actor.getSaturation() + (float) bSat.eval(ctx.vars())));
                return 1;
            };
        });

        reg.registerEffect(new PrimitiveMetadata("roll_loot", Category.EFFECT, "Roll a data-driven loot pool from loot/*.yml",
                Map.of("pool", ParamSchema.of("string", "Loot pool key (e.g. gathering:mining_bonus)", true),
                        "direct", ParamSchema.of("boolean", "Insert rolled items directly into actor inventory", false),
                        "exclude-players", ParamSchema.of("boolean", "Skip when primary target is absent or a player", false),
                        "exclude-passive", ParamSchema.of("boolean", "Skip when primary target is absent or a passive/tamed mob", false)), true),
                (node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    String defaultNs = cctx.disciplineKey() != null ? cctx.disciplineKey() : WeaveKey.DEFAULT_NAMESPACE;
                    BoundValue<WeaveKey> poolVal = pr.value("pool", "value", null, s -> WeaveKey.tryParse(s, defaultNs));
                    if (poolVal.isConstant() && poolVal.constantValue() == null) return CompiledEffect.NOOP;
                    boolean forceDirect = pr.bool("direct", false);
                    boolean excludePlayers = pr.bool("exclude-players", false);
                    boolean excludePassive = pr.bool("exclude-passive", false);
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

        bind(reg, "inc_counter", "Increment a skill milestone counter", (node, cctx) -> {
            Map<String, Object> p = node.params();
            String counter = String.valueOf(p.getOrDefault("key", p.getOrDefault("value", "count")));
            BoundNumber bDelta = cctx.number(p.get("amount"), 1.0);
            WeaveKey skillId = cctx.skillId();
            if (skillId == null) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.services().incrementCounter(ctx.actor().getUniqueId(), skillId, counter, bDelta.eval(ctx.vars()));
                return 1;
            };
        });

        bind(reg, "grant_milestone", "Unlock an event-type skill milestone", (node, cctx) -> {
            String mid = String.valueOf(node.params().getOrDefault("id", node.params().getOrDefault("value", "")));
            WeaveKey skillId = cctx.skillId();
            if (skillId == null || mid.isBlank()) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                ctx.services().grantMilestone(ctx.actor().getUniqueId(), skillId, mid);
                return 1;
            };
        });

        bind(reg, "grant_xp", "Award discipline XP to actor", (node, cctx) -> {
            Map<String, Object> p = node.params();
            BoundNumber bXp = cctx.number(p.getOrDefault("amount", p.get("value")), 0.0);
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

        bind(reg, "hud_timer", "Display a localized ActionBar countdown overlay", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            String fallbackId = cctx.skillId() != null ? cctx.skillId().key() : "timer";
            String channel = "timer:" + pr.str("id", fallbackId);
            BoundNumber bMs = pr.millis("duration", 3000L);
            BoundText customLabel = pr.has("label") ? pr.text("label", "") : null;
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 100L);
                String label = customLabel != null ? customLabel.evalPlain(ctx) : (ctx.skillDisplayName() != null ? ctx.skillDisplayName() : fallbackId);
                ctx.services().sendLocalizedActionBar(ctx.actor(), channel, "hud.timer", ms,
                        "label", label, "seconds", WeaveTextHelper.fmt(ms / 1000.0));
                return 1;
            };
        });

        bind(reg, "clear_hud", "Clear an active ActionBar timer overlay", (node, cctx) -> {
            String fallbackId = cctx.skillId() != null ? cctx.skillId().key() : "timer";
            String channel = "timer:" + node.params().getOrDefault("id", node.params().getOrDefault("value", fallbackId));
            return (ctx, _) -> {
                ctx.services().clearActionBar(ctx.actor(), channel);
                return 1;
            };
        });

        bind(reg, "action", "Execute an AetherLib action script line", (node, cctx) -> {
            BoundText line = cctx.params(node.params()).text("value", "");
            if (line.isStatic() && line.raw().isBlank()) return CompiledEffect.NOOP;
            return (ctx, _) -> {
                String resolved = line.evalPlain(ctx).trim();
                if (resolved.isEmpty()) return 0;
                ctx.services().executeActionLine(ctx.actor(), resolved);
                return 1;
            };
        });

        bind(reg, "stat", "Apply a timed custom AetherWeave stat modifier", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            String sid = pr.str("id", "");
            int slot = cctx.statSlot(sid);
            if (slot < 0) return CompiledEffect.NOOP;
            StatOperation op;
            BoundNumber bAmt;
            if (pr.has("add")) {
                op = StatOperation.ADD_FLAT;
                bAmt = pr.num("add", 0.0);
            } else if (pr.has("add-percent") || pr.has("percent")) {
                op = StatOperation.ADD_PERCENT;
                bAmt = pr.num("add-percent", "percent", 0.0);
            } else if (pr.has("multiply")) {
                op = StatOperation.MULTIPLY_FINAL;
                bAmt = pr.num("multiply", 0.0);
            } else {
                return CompiledEffect.NOOP;
            }
            BoundNumber bDur = pr.ticks("duration", 60L);
            String sourceId = (cctx.skillId() != null ? cctx.skillId().asString() : "weave")
                    + ":" + (cctx.behaviorId() != null ? cctx.behaviorId() : "stat")
                    + ":" + node.id();
            return (ctx, _) -> {
                long dur = bDur.evalTicks(ctx.vars(), 1L);
                double val = bAmt.eval(ctx.vars());
                if (dur <= 0L || Math.abs(val) <= 1e-9) return 0;
                ctx.services().applyTimedStat(ctx.actor(), sourceId, slot, op, val, dur);
                return 1;
            };
        });

        bind(reg, "pause_resource_regen", "Pause natural regeneration of a resource slot for a duration", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            int resSlot = cctx.resourceSlot(pr.str("resource", "mana"));
            if (resSlot < 0) return CompiledEffect.NOOP;
            BoundNumber bMs = pr.millis("duration", "value", 1500L);
            return (ctx, _) -> {
                long ms = bMs.evalMillis(ctx.vars(), 0L);
                if (ms <= 0L) return 0;
                ctx.services().pauseResourceRegen(ctx.actor().getUniqueId(), resSlot, ms);
                return 1;
            };
        });

        bind(reg, "retrieve_arrow", "Retrieve an embedded pickup-allowed arrow back to shooter inventory (Folia-safe)", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bDelay = pr.ticks("delay", 60L).clamped(1.0, 20.0 * 30.0);
            BoundNumber bMaxDist = pr.num("max-distance", 32.0).clamped(1.0, 128.0);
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

        bind(reg, "repair_mending", "Restore durability on a random damaged equipped item carrying Mending", (node, cctx) -> {
            BoundNumber bAmt = cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 1.0);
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

        bind(reg, "give_exp", "Grant positive integer vanilla experience points to actor", (node, cctx) -> {
            BoundNumber bAmt = cctx.number(node.params().getOrDefault("amount", node.params().get("value")), 1.0);
            return (ctx, _) -> {
                int amt = bAmt.evalInt(ctx.vars(), 0, 100_000);
                if (amt <= 0) return 0;
                ctx.actor().giveExp(amt);
                return 1;
            };
        });

        bind(reg, "scale_hook_velocity", "Amplify fishing-rod entity reel velocity on the next tick with speed cap", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bMult = pr.num("multiplier", "value", 1.2).clamped(0.1, 5.0);
            BoundNumber bMaxSpeed = pr.num("max-speed", 2.4).clamped(0.5, 4.0);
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

        bind(reg, "scale_cloud_duration", "Scale lingering AreaEffectCloud duration and per-use decay", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bDurMult = pr.num("duration-mult", "value", 1.0).clamped(0.1, 5.0);
            BoundNumber bOnUseMult = pr.num("on-use-mult", 1.0).clamped(0.0, 5.0);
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

        bind(reg, "extend_splash_by_allies", "Extend newly applied beneficial splash potion effects per affected ally", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            BoundNumber bPerAlly = pr.num("per-ally", 0.10).clamped(0.0, 2.0);
            BoundNumber bMaxBonus = pr.num("max-bonus", 0.60).clamped(0.0, 5.0);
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
        BoundNumber bAmp;
        BoundNumber bDur;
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
            name = String.valueOf(p.getOrDefault("type", ""));
            bAmp = cctx.number(p.get("amplifier"), 0.0);
            bDur = cctx.durationTicks(p.get("duration"), 60L);
        }
        BoundNumber bDurMult = cctx.number(p.get("duration_multiplier"), 1.0).clamped(0.1, 10.0);
        BoundValue<PotionEffectType> typeVal = cctx.value(name, null, rawName -> {
            String mapped = cctx.resolveStatusAlias(rawName);
            NamespacedKey key = mapped.contains(":") ? NamespacedKey.fromString(mapped) : NamespacedKey.minecraft(mapped);
            return key != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.MOB_EFFECT).get(key) : null;
        });
        if (typeVal.isConstant() && typeVal.constantValue() == null) return CompiledEffect.NOOP;
        if (typeVal.isConstant() && bAmp.isConstant() && bDur.isConstant() && bDurMult.isConstant()) {
            PotionEffectType constType = typeVal.constantValue();
            boolean harmful = constType.getEffectCategory() == PotionEffectType.Category.HARMFUL;
            int durTicks = Math.max(10, (int) Math.round(bDur.constantValue() * bDurMult.constantValue()));
            PotionEffect frozen = new PotionEffect(constType, durTicks, Math.max(0, (int) Math.round(bAmp.constantValue())));
            return (ctx, targets) -> ctx.services().forEachEntity(targets, le -> {
                if (harmful && !le.getUniqueId().equals(ctx.actor().getUniqueId()) && !ctx.services().canDamageEntity(ctx.actor(), le)) {
                    return false;
                }
                le.addPotionEffect(frozen);
                return true;
            });
        }
        return (ctx, targets) -> {
            PotionEffectType type = typeVal.resolve(ctx);
            if (type == null) return 0;
            boolean harmful = type.getEffectCategory() == PotionEffectType.Category.HARMFUL;
            int durTicks = Math.max(10, (int) Math.round(bDur.evalTicks(ctx.vars(), 10L) * bDurMult.eval(ctx.vars())));
            PotionEffect pe = new PotionEffect(type, durTicks, Math.max(0, (int) Math.round(bAmp.eval(ctx.vars()))));
            return ctx.services().forEachEntity(targets, le -> {
                if (harmful && !le.getUniqueId().equals(ctx.actor().getUniqueId()) && !ctx.services().canDamageEntity(ctx.actor(), le)) {
                    return false;
                }
                le.addPotionEffect(pe);
                return true;
            });
        };
    }

    private static void bind(StrandRegistry reg, String id, String desc, EffectCompiler compiler) {
        reg.registerEffect(PrimitiveMetadata.simple(Category.EFFECT, id, desc, true), compiler);
    }
}

package com.aether.weave.plugin.mechanic.action.world;

import com.aether.action.meta.ParamType;
import com.aether.math.bound.BoundNumber;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.WeaveCapabilities.*;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.generator.structure.StructureType;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MenuType;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/** Registers workstation, private glow/scan, structure locating, sandbox markers, arrow retrieval, and hook velocity effects. */
public final class WorldAndSandboxAtomicActions {

    private enum WorkstationType {
        ANVIL("anvil", MenuType.ANVIL::create),
        GRINDSTONE("grindstone", MenuType.GRINDSTONE::create),
        STONECUTTER("stonecutter", MenuType.STONECUTTER::create),
        LOOM("loom", MenuType.LOOM::create),
        CARTOGRAPHY_TABLE("cartography_table", MenuType.CARTOGRAPHY_TABLE::create),
        SMITHING("smithing", MenuType.SMITHING::create);

        private static final Map<String, WorkstationType> BY_KEY = Map.of(
                "anvil", ANVIL, "grindstone", GRINDSTONE, "stonecutter", STONECUTTER,
                "loom", LOOM, "cartography_table", CARTOGRAPHY_TABLE, "cartography", CARTOGRAPHY_TABLE,
                "smithing", SMITHING);

        final String canonicalKey;
        final Function<Player, InventoryView> factory;

        WorkstationType(String canonicalKey, Function<Player, InventoryView> factory) {
            this.canonicalKey = canonicalKey;
            this.factory = factory;
        }

        static @Nullable WorkstationType tryParse(String key) { return BY_KEY.get(key); }
    }

    private WorldAndSandboxAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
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
                        shown += ctx.services().forEachEntity(targets, le -> { vis.highlightEntity(ctx.actor(), le, dur); return true; });
                        return shown;
                    }).orElse(0);
                });

        var scanRadius = ParamKey.formula("radius", 10.0);
        var scanMax = ParamKey.formula("max", 24.0);
        var scanDur = ParamKey.ticks("duration", 120L);
        reg.effect("scan_blocks_glow").describe("Scan spherical volume for matching blocks and glow privately")
                .params(scanRadius, scanMax, scanDur, ParamKey.raw("filter", ParamType.BLOCK_SPEC)).shorthand("filter")
                .bind((node, cctx) -> {
                    Map<String, Object> p = node.params();
                    BoundNumber<VarScope> bRad = scanRadius.read(p, cctx), bMax = scanMax.read(p, cctx), bDur = scanDur.read(p, cctx);
                    Predicate<Material> filter = cctx.blockMatcher(String.valueOf(p.getOrDefault("filter", p.getOrDefault("value", "#ores"))));
                    return (ctx, _) -> ctx.services().capability(PrivateVisualCapability.class).map(vis -> {
                        int r = bRad.evalInt(ctx.vars(), 2, 18), rSq = r * r, max = bMax.evalInt(ctx.vars(), 1, 48);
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
                                    if (filter.test(b.getType()) && ctx.services().canInteractBlock(ctx.actor(), bLoc)) hits.add(bLoc);
                                }
                            }
                        }
                        if (hits.isEmpty()) return 0;
                        int count = vis.highlightBlocks(ctx.actor(), hits, dur);
                        if (count == 0) {
                            for (Location l : hits) vis.spawnPrivateParticle(ctx.actor(), Particle.END_ROD, l.clone().add(0.5, 0.5, 0.5), 2);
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
                            } catch (RuntimeException ignored) {}
                        });
                        return 1;
                    };
                });

        var recordCorpseDur = ParamKey.millis("duration", 15_000L).alias("value");
        reg.effect("record_corpse").describe("Store spatial corpse marker for necromancy skills")
                .params(recordCorpseDur).shorthand("duration")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bTtl = recordCorpseDur.read(node.params(), cctx);
                    return (ctx, _) -> ctx.services().capability(CorpsePoolCapability.class).map(pool -> {
                        Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                                : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                        double mhp = ctx.primaryEntity() != null ? RuntimeInvocation.maxHp(ctx.primaryEntity()) : 20.0;
                        pool.record(loc, mhp, bTtl.evalMillis(ctx.vars(), 1000L));
                        return 1;
                    }).orElse(0);
                });

        var bloodHeal = ParamKey.formula("heal", 4.0).alias("value");
        var bloodDur = ParamKey.ticks("duration", 160L);
        reg.effect("spawn_blood_globe").describe("Spawn healing ItemDisplay pickup globe")
                .params(bloodHeal, bloodDur).shorthand("heal")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bHeal = bloodHeal.read(node.params(), cctx), bDur = bloodDur.read(node.params(), cctx);
                    return (ctx, _) -> ctx.services().capability(BloodGlobeCapability.class).map(globes -> {
                        Location loc = ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                                : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
                        globes.spawn(ctx.actor().getUniqueId(), loc, bHeal.eval(ctx.vars()), bDur.evalTicks(ctx.vars(), 40L));
                        return 1;
                    }).orElse(0);
                });

        var snareRad = ParamKey.formula("radius", 1.8);
        var snareDmg = ParamKey.formula("damage", 5.0);
        var snareRoot = ParamKey.ticks("root", 60L);
        var snareDur = ParamKey.millis("duration", 25_000L);
        reg.effect("place_snare").describe("Place bounded TTL ground snare trap at actor location")
                .params(snareRad, snareDmg, snareRoot, snareDur)
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bRad = snareRad.read(node.params(), cctx), bDmg = snareDmg.read(node.params(), cctx);
                    BoundNumber<VarScope> bRoot = snareRoot.read(node.params(), cctx), bTtl = snareDur.read(node.params(), cctx);
                    return (ctx, _) -> ctx.services().capability(SnareTrapCapability.class).map(traps -> {
                        Location loc = ctx.actor().getLocation();
                        traps.place(ctx.actor().getUniqueId(), loc, bRad.evalClamped(ctx.vars(), 0.8, 4.0),
                                bDmg.eval(ctx.vars()), bRoot.evalTicks(ctx.vars(), 20L), bTtl.evalMillis(ctx.vars(), 2000L));
                        loc.getWorld().spawnParticle(Particle.CRIT, loc.clone().add(0, 0.2, 0), 8, 0.4, 0.1, 0.4, 0.0);
                        return 1;
                    }).orElse(0);
                });

        var arrowDelay = ParamKey.ticks("delay", 60L);
        var arrowMaxDist = ParamKey.formula("max-distance", 32.0, 1.0, 128.0);
        reg.effect("retrieve_arrow").describe("Retrieve an embedded pickup-allowed arrow back to shooter inventory (Folia-safe)")
                .params(arrowDelay, arrowMaxDist)
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bDelay = arrowDelay.read(node.params(), cctx).clamped(1.0, 20.0 * 30.0);
                    BoundNumber<VarScope> bMaxDist = arrowMaxDist.read(node.params(), cctx);
                    return (ctx, _) -> {
                        if (!(ctx.rawEvent() instanceof ProjectileHitEvent phe) || !(phe.getEntity() instanceof AbstractArrow arrow)) return 0;
                        Player shooter = ctx.actor();
                        Location hitLoc = ctx.origin();
                        double maxDist = bMaxDist.eval(ctx.vars());
                        if (hitLoc != null) {
                            Location actorLoc = shooter.getLocation();
                            if (hitLoc.getWorld() != actorLoc.getWorld() || hitLoc.distanceSquared(actorLoc) > maxDist * maxDist) return 0;
                        }
                        var svc = ctx.services();
                        svc.scheduleEntityLater(arrow, bDelay.evalTicks(ctx.vars(), 1L), () -> {
                            if (!arrow.isValid() || !arrow.isInBlock() || arrow.getPickupStatus() != AbstractArrow.PickupStatus.ALLOWED) return;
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

        var hookMult = ParamKey.formula("multiplier", 1.2, 0.1, 5.0).alias("value");
        var hookMaxSpeed = ParamKey.formula("max-speed", 2.4, 0.5, 4.0).advanced();
        reg.effect("scale_hook_velocity").describe("Amplify fishing-rod entity reel velocity on the next tick with speed cap")
                .params(hookMult, hookMaxSpeed).shorthand("multiplier")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bMult = hookMult.read(node.params(), cctx), bMaxSpeed = hookMaxSpeed.read(node.params(), cctx);
                    return (ctx, _) -> {
                        Entity caught = (ctx.rawEvent() instanceof PlayerFishEvent pfe && pfe.getCaught() != null)
                                ? pfe.getCaught() : ctx.primaryEntity();
                        if (caught == null) return 0;
                        if (caught instanceof LivingEntity le && !ctx.services().canKnockbackEntity(ctx.actor(), le)) return 0;
                        double mult = bMult.eval(ctx.vars()), maxSpeed = bMaxSpeed.eval(ctx.vars());
                        ctx.services().scheduleEntityLater(caught, 1L, () -> {
                            if (!caught.isValid()) return;
                            Vector vel = caught.getVelocity().multiply(mult);
                            double lenSq = vel.lengthSquared();
                            if (lenSq > maxSpeed * maxSpeed) vel.multiply(maxSpeed / Math.sqrt(lenSq));
                            caught.setVelocity(vel);
                        });
                        return 1;
                    };
                });
    }
}

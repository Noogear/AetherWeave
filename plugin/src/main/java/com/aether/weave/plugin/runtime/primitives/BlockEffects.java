package com.aether.weave.plugin.runtime.primitives;

import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.ParamSchema;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.WeaveCapabilities.ManagedBlockCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PlacedBlockCapability;
import com.aether.weave.api.spi.WeaveCapabilities.TempBlockCapability;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;

import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Registers all built-in block manipulation, temporary block replacement, harvesting,
 * config-driven material morphing, and native destroy-speed tool swapping effects.
 */
public final class BlockEffects {

    private enum AnchorMode {
        ORIGIN {
            @Override Location resolve(InvocationContext ctx) {
                return ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation();
            }
        },
        ACTOR {
            @Override Location resolve(InvocationContext ctx) {
                return ctx.actor().getLocation();
            }
        },
        ACTOR_BELOW {
            @Override Location resolve(InvocationContext ctx) {
                return ctx.actor().getLocation().subtract(0, 1, 0);
            }
        },
        TARGET {
            @Override Location resolve(InvocationContext ctx) {
                return ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation()
                        : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation());
            }
        };

        abstract Location resolve(InvocationContext ctx);

        static AnchorMode parse(String raw) {
            return switch (raw) {
                case "actor" -> ACTOR;
                case "actor_below" -> ACTOR_BELOW;
                case "target" -> TARGET;
                default -> ORIGIN;
            };
        }
    }

    private enum FootprintShape {
        CIRCLE {
            @Override boolean contains(int dx, int dz, int rSq) {
                return dx * dx + dz * dz <= rSq;
            }
        },
        SQUARE {
            @Override boolean contains(int dx, int dz, int rSq) {
                return true;
            }
        };

        abstract boolean contains(int dx, int dz, int rSq);

        static FootprintShape parse(String raw) {
            return "square".equals(raw) ? SQUARE : CIRCLE;
        }
    }

    private BlockEffects() {}

    public static void registerAll(StrandRegistry reg) {
        bind(reg, "mark_block", "Mark target blocks under a managed-block ID", (node, cctx) -> {
            String id = cctx.params(node.params()).str("value", "default");
            ManagedBlockCapability bound = cctx.capability(ManagedBlockCapability.class);
            return (ctx, targets) -> {
                if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                ManagedBlockCapability mb = bound != null ? bound : ctx.services().capabilityOrNull(ManagedBlockCapability.class);
                if (mb == null) return 0;
                int count = 0;
                for (Block b : targets.blocks) {
                    if (ctx.services().canInteractBlock(ctx.actor(), b.getLocation()) && mb.mark(b, id)) count++;
                }
                return count;
            };
        });

        bind(reg, "unmark_block", "Remove managed-block markers from target blocks", (_, cctx) -> {
            ManagedBlockCapability bound = cctx.capability(ManagedBlockCapability.class);
            return (ctx, targets) -> {
                if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                ManagedBlockCapability mb = bound != null ? bound : ctx.services().capabilityOrNull(ManagedBlockCapability.class);
                if (mb == null) return 0;
                int count = 0;
                for (Block b : targets.blocks) {
                    if (mb.unmark(b)) count++;
                }
                return count;
            };
        });

        bind(reg, "temp_block", "Place anti-dupe temporary blocks across target set", (node, cctx) -> {
            ParamReader pr = cctx.params(node.params());
            Object rawMat = pr.raw("material");
            BoundValue<Material> matVal = cctx.value(rawMat != null ? rawMat : "SNOW", null, BlockEffects::matchPlaceableBlock);
            if (matVal.isConstant() && matVal.constantValue() == null) return CompiledEffect.NOOP;
            BoundNumber bEffDur = pr.ticks("duration", 80L).multiply(pr.num("duration_multiplier", 1.0)).clamped(10.0, Double.POSITIVE_INFINITY);
            boolean physics = pr.bool("physics", false);
            TempBlockCapability boundTb = cctx.capability(TempBlockCapability.class);
            return (ctx, targets) -> {
                if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                Material mat = matVal.resolve(ctx);
                if (mat == null) return 0;
                TempBlockCapability tb = boundTb != null ? boundTb : ctx.services().capabilityOrNull(TempBlockCapability.class);
                if (tb == null) return 0;
                long dur = Math.round(bEffDur.eval(ctx.vars()));
                int count = 0;
                for (Block b : targets.blocks) {
                    if (tb.place(ctx.actor(), b.getLocation(), mat, dur, physics)) count++;
                }
                return count;
            };
        });

        reg.registerEffect(new PrimitiveMetadata("replace_blocks_temp", Category.EFFECT,
                "Temporarily replace matching blocks in a horizontal disc or square around an anchor",
                Map.of("material", ParamSchema.of("string", "Replacement temporary block material", true),
                        "only", ParamSchema.of("string", "Source block material or #group filter", true),
                        "anchor", ParamSchema.enumOf("Anchor position", false, "actor", "actor_below", "target", "origin"),
                        "radius", ParamSchema.of("string", "Horizontal radius", false),
                        "shape", ParamSchema.enumOf("Footprint shape", false, "circle", "square"),
                        "duration", ParamSchema.of("string", "Temporary block lifetime", false)), false),
                (node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    BoundValue<Material> matVal = pr.value("material", null, BlockEffects::matchPlaceableBlock);
                    if (matVal.isConstant() && matVal.constantValue() == null) return CompiledEffect.NOOP;
                    Predicate<Material> only = cctx.blockMatcher(pr.str("only", "AIR"));
                    AnchorMode anchor = AnchorMode.parse(pr.lower("anchor", "origin"));
                    FootprintShape shape = FootprintShape.parse(pr.lower("shape", "circle"));
                    BoundNumber bRad = pr.num("radius", 1.0).clamped(0.0, 6.0);
                    BoundNumber bEffDur = pr.ticks("duration", 80L).multiply(pr.num("duration_multiplier", 1.0)).clamped(10.0, Double.POSITIVE_INFINITY);
                    int hardMax = cctx.hardMaxBlocks();
                    TempBlockCapability boundTb = cctx.capability(TempBlockCapability.class);
                    return (ctx, _) -> {
                        Material mat = matVal.resolve(ctx);
                        TempBlockCapability tb = boundTb != null ? boundTb : ctx.services().capabilityOrNull(TempBlockCapability.class);
                        if (mat == null || tb == null) return 0;
                        Block center = anchor.resolve(ctx).getBlock();
                        int r = (int) Math.round(bRad.eval(ctx.vars()));
                        int rSq = r * r + 1;
                        long dur = Math.round(bEffDur.eval(ctx.vars()));
                        int placed = 0;
                        for (int dx = -r; dx <= r && placed < hardMax; dx++) {
                            for (int dz = -r; dz <= r && placed < hardMax; dz++) {
                                if (!shape.contains(dx, dz, rSq)) continue;
                                Block b = center.getRelative(dx, 0, dz);
                                if (only.test(b.getType()) && tb.place(ctx.actor(), b.getLocation(), mat, dur, false)) {
                                    placed++;
                                }
                            }
                        }
                        return placed;
                    };
                });

        bind(reg, "break_blocks", "Break target blocks respecting protection, placed-block, and internal-break guards", (node, cctx) -> {
            PlacedBlockCapability boundPlaced = cctx.capability(PlacedBlockCapability.class);
            boolean ignorePlaced = cctx.params(node.params()).bool("ignore-placed", cctx.ignorePlacedBlocks());
            return (ctx, targets) -> {
                if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                ItemStack tool = ctx.actor().getInventory().getItemInMainHand();
                PlacedBlockCapability placedCap = boundPlaced != null ? boundPlaced : ctx.services().capabilityOrNull(PlacedBlockCapability.class);
                int[] count = {0};
                Runnable work = () -> {
                    for (Block b : targets.blocks) {
                        if (b.equals(ctx.eventBlock()) || b.getType().isAir()) continue;
                        if (b.getType().getHardness() < 0f || b.getState(false) instanceof TileState) continue;
                        if (ignorePlaced && placedCap != null && placedCap.isPlaced(b)) continue;
                        if (!ctx.services().canBreakBlock(ctx.actor(), b)) continue;
                        if (ctx.dropToInventory()) {
                            for (ItemStack drop : b.getDrops(tool, ctx.actor())) {
                                var left = ctx.actor().getInventory().addItem(drop);
                                left.values().forEach(rem -> b.getWorld().dropItemNaturally(b.getLocation(), rem));
                            }
                            b.setType(Material.AIR, true);
                        } else {
                            b.breakNaturally(tool, true, true);
                        }
                        count[0]++;
                    }
                };
                if (placedCap != null) placedCap.runAsInternalBreak(work);
                else work.run();
                return count[0];
            };
        });

        bind(reg, "place_from_inventory", "Place one block from off-hand beneath actor feet", (_, _) -> (ctx, _) -> {
            Block below = ctx.actor().getLocation().subtract(0, 1, 0).getBlock();
            if (!below.getType().isAir() || !ctx.services().canPlaceBlock(ctx.actor(), below.getLocation())) return 0;
            ItemStack off = ctx.actor().getInventory().getItemInOffHand();
            if (off.getType().isAir() || !off.getType().isBlock()) return 0;
            below.setType(off.getType(), true);
            ctx.services().capability(PlacedBlockCapability.class).ifPresent(pb -> pb.markPlaced(below));
            if (ctx.actor().getGameMode() != GameMode.CREATIVE) off.setAmount(off.getAmount() - 1);
            return 1;
        });

        bind(reg, "replant", "Replant broken ageable crop at age 0 next tick", (_, _) -> (ctx, _) -> {
            Block eb = ctx.eventBlock();
            if (eb == null || !(eb.getBlockData() instanceof Ageable)) return 0;
            Material crop = eb.getType();
            Location loc = eb.getLocation().clone();
            Player actor = ctx.actor();
            var svc = ctx.services();
            svc.scheduleLocationLater(loc, 1L, () -> {
                if (!actor.isOnline()) return;
                Block cur = loc.getBlock();
                if (cur.getType().isAir() && svc.canPlaceBlock(actor, loc)) {
                    cur.setType(crop, false);
                    if (cur.getBlockData() instanceof Ageable ag) {
                        ag.setAge(0);
                        cur.setBlockData(ag, false);
                    }
                }
            });
            return 1;
        });

        bind(reg, "bonemeal", "Advance growth age of nearby crops", (node, cctx) -> {
            BoundNumber bRad = cctx.number(node.params().getOrDefault("radius", node.params().get("value")), 3.0);
            BoundNumber bSteps = cctx.number(node.params().get("stages"), 1.0);
            return (ctx, _) -> {
                int r = bRad.evalInt(ctx.vars(), 1, 6);
                int stages = bSteps.evalInt(ctx.vars(), 1, 7);
                Block center = ctx.actor().getLocation().getBlock();
                int grown = 0;
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        Block b = center.getRelative(dx, 0, dz);
                        Location bLoc = b.getLocation();
                        if (Bukkit.getServer() != null && (!bLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(bLoc))) continue;
                        if (!ctx.services().canInteractBlock(ctx.actor(), bLoc)) continue;
                        if (b.getBlockData() instanceof Ageable ag && ag.getAge() < ag.getMaximumAge()) {
                            ag.setAge(Math.min(ag.getMaximumAge(), ag.getAge() + stages));
                            b.setBlockData(ag, false);
                            grown++;
                        }
                    }
                }
                return grown;
            };
        });

        bind(reg, "auto_smelt", "Flag current block break to smelt drops via FurnaceRecipe registry", (_, _) -> (ctx, _) -> {
            ctx.setAutoSmelt(true);
            return 1;
        });

        bind(reg, "drop_to_inventory", "Flag current block break to route drops directly into inventory", (_, _) -> (ctx, _) -> {
            ctx.setDropToInventory(true);
            return 1;
        });

        bind(reg, "silk_spawner", "Drop spawner preserving its configured spawned entity type", (_, _) -> (ctx, _) -> {
            Block eb = ctx.eventBlock();
            if (eb == null || eb.getType() != Material.SPAWNER) return 0;
            if (!(eb.getState() instanceof CreatureSpawner cs)) return 0;
            ItemStack spawner = new ItemStack(Material.SPAWNER);
            if (spawner.getItemMeta() instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof CreatureSpawner itemCs) {
                itemCs.setSpawnedType(cs.getSpawnedType());
                bsm.setBlockState(itemCs);
                spawner.setItemMeta(bsm);
            }
            if (ctx.rawEvent() instanceof BlockBreakEvent bbe) {
                bbe.setExpToDrop(0);
                bbe.setDropItems(false);
            }
            eb.getWorld().dropItemNaturally(eb.getLocation(), spawner);
            return 1;
        });

        reg.registerEffect(new PrimitiveMetadata("morph", Category.EFFECT,
                "Toggle baby/adult entity age and/or advance event block along a configured runtime.block-cycles entry",
                Map.of("toggle-age", ParamSchema.of("boolean", "Flip Ageable living entities between baby and adult", false),
                        "cycle", ParamSchema.of("string", "Block transition cycle ID from config.yml runtime.block-cycles", false)), false),
                (node, cctx) -> {
                    Map<String, Object> p = node.params();
                    boolean toggleAge = Boolean.parseBoolean(String.valueOf(p.getOrDefault("toggle-age", false)));
                    java.util.EnumMap<Material, Material> merged = new java.util.EnumMap<>(Material.class);
                    if (p.get("cycle") != null) {
                        merged.putAll(cctx.blockCycle(p.get("cycle").toString()));
                    }
                    if (p.get("cycles") instanceof java.util.List<?> list) {
                        for (Object item : list) {
                            if (item != null) merged.putAll(cctx.blockCycle(item.toString()));
                        }
                    }
                    Map<Material, Material> transitions = merged.isEmpty() ? Map.of() : java.util.Collections.unmodifiableMap(merged);
                    return (ctx, _) -> {
                        if (toggleAge && ctx.primaryEntity() instanceof org.bukkit.entity.Ageable age) {
                            if (age.isAdult()) age.setBaby();
                            else age.setAdult();
                            return 1;
                        }
                        Block eb = ctx.eventBlock();
                        if (eb != null && !transitions.isEmpty() && ctx.services().canBreakBlock(ctx.actor(), eb)) {
                            Material next = transitions.get(eb.getType());
                            if (next != null) {
                                eb.setType(next, true);
                                return 1;
                            }
                        }
                        return 0;
                    };
                });

        bind(reg, "smart_tool_swap", "Select hotbar slot yielding highest native Paper destroy speed for event block", (_, _) -> (ctx, _) -> {
            Block eb = ctx.eventBlock();
            if (eb == null) return 0;
            var inv = ctx.actor().getInventory();
            int curSlot = inv.getHeldItemSlot();
            ItemStack curItem = inv.getItem(curSlot);
            float bestSpeed = destroyScore(eb, curItem);
            int bestSlot = curSlot;
            for (int slot = 0; slot < 9; slot++) {
                if (slot == curSlot) continue;
                ItemStack cand = inv.getItem(slot);
                if (cand == null || cand.getType().isAir()) continue;
                float score = destroyScore(eb, cand);
                if (score > bestSpeed + 0.01f) {
                    bestSpeed = score;
                    bestSlot = slot;
                }
            }
            if (bestSlot != curSlot) {
                inv.setHeldItemSlot(bestSlot);
                return 1;
            }
            return 0;
        });
    }

    private static @org.jetbrains.annotations.Nullable Material matchPlaceableBlock(String raw) {
        if (raw.isBlank()) return null;
        Material mat = Material.matchMaterial(raw.trim());
        return (mat != null && (Bukkit.getServer() == null || mat.isBlock())) ? mat : null;
    }

    private static float destroyScore(Block block, @org.jetbrains.annotations.Nullable ItemStack item) {
        if (item == null || item.getType().isAir()) return 1.0f;
        return block.getDestroySpeed(item, true);
    }

    private static void bind(StrandRegistry reg, String id, String desc, EffectCompiler compiler) {
        reg.registerEffect(PrimitiveMetadata.simple(Category.EFFECT, id, desc, true), compiler);
    }
}

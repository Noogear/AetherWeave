package com.aether.weave.plugin.mechanic.action.block;

import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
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
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Registers block manipulation, harvesting, temporary replacement, morphing, and tool-swap effects. */
public final class BlockAtomicActions {

    private enum AnchorMode {
        ORIGIN { @Override Location resolve(InvocationContext ctx) { return ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation(); } },
        ACTOR { @Override Location resolve(InvocationContext ctx) { return ctx.actor().getLocation(); } },
        ACTOR_BELOW { @Override Location resolve(InvocationContext ctx) { return ctx.actor().getLocation().subtract(0, 1, 0); } },
        TARGET { @Override Location resolve(InvocationContext ctx) { return ctx.primaryEntity() != null ? ctx.primaryEntity().getLocation() : (ctx.origin() != null ? ctx.origin() : ctx.actor().getLocation()); } };
        abstract Location resolve(InvocationContext ctx);
    }

    private enum FootprintShape {
        CIRCLE { @Override boolean contains(int dx, int dz, int rSq) { return dx * dx + dz * dz <= rSq; } },
        SQUARE { @Override boolean contains(int dx, int dz, int rSq) { return true; } };
        abstract boolean contains(int dx, int dz, int rSq);
    }

    private BlockAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
        reg.effect("mark_block").describe("Mark target blocks under a managed-block ID")
                .params(ParamKey.ref("value", RefKinds.WEAVE_MANAGED_BLOCK)).shorthand("value")
                .bind((node, cctx) -> {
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

        reg.effect("unmark_block").describe("Remove managed-block markers from target blocks")
                .bind((_, cctx) -> {
                    ManagedBlockCapability bound = cctx.capability(ManagedBlockCapability.class);
                    return (ctx, targets) -> {
                        if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                        ManagedBlockCapability mb = bound != null ? bound : ctx.services().capabilityOrNull(ManagedBlockCapability.class);
                        if (mb == null) return 0;
                        int count = 0;
                        for (Block b : targets.blocks) if (mb.unmark(b)) count++;
                        return count;
                    };
                });

        var tempBlockDuration = ParamKey.ticks("duration", 80L);
        var tempBlockDurationMultiplier = ParamKey.formula("duration_multiplier", 1.0).advanced();
        var tempBlockPhysics = ParamKey.bool("physics", false).advanced();
        reg.effect("temp_block").describe("Place anti-dupe temporary blocks across target set")
                .params(tempBlockDuration, tempBlockDurationMultiplier, tempBlockPhysics, ParamKey.raw("material", ParamType.BLOCK_SPEC).required())
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    Object rawMat = pr.raw("material");
                    BoundValue<Material> matVal = cctx.value(rawMat != null ? rawMat : "SNOW", null, BlockAtomicActions::matchPlaceableBlock);
                    if (matVal.isConstant() && matVal.constantValue() == null) return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bEffDur = tempBlockDuration.read(node.params(), cctx).multiply(tempBlockDurationMultiplier.read(node.params(), cctx)).clamped(10.0, Double.POSITIVE_INFINITY);
                    boolean physics = tempBlockPhysics.read(node.params(), cctx);
                    TempBlockCapability boundTb = cctx.capability(TempBlockCapability.class);
                    return (ctx, targets) -> {
                        if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                        Material mat = matVal.resolve(ctx);
                        TempBlockCapability tb = boundTb != null ? boundTb : ctx.services().capabilityOrNull(TempBlockCapability.class);
                        if (mat == null || tb == null) return 0;
                        long dur = Math.round(bEffDur.eval(ctx.vars()));
                        int count = 0;
                        for (Block b : targets.blocks) if (tb.place(ctx.actor(), b.getLocation(), mat, dur, physics)) count++;
                        return count;
                    };
                });

        var repRad = ParamKey.formula("radius", 1.0, 0.0, 6.0);
        var repDur = ParamKey.ticks("duration", 80L);
        var repMult = ParamKey.formula("duration_multiplier", 1.0).advanced();
        var repAnchor = ParamKey.enumOf("anchor", AnchorMode.class, AnchorMode.ORIGIN);
        var repShape = ParamKey.enumOf("shape", FootprintShape.class, FootprintShape.CIRCLE);
        reg.effect("replace_blocks_temp").describe("Temporarily replace matching blocks in a horizontal disc or square around an anchor")
                .params(repRad, repDur, repMult, repAnchor, repShape, ParamKey.raw("material", ParamType.BLOCK_SPEC).required(), ParamKey.raw("only", ParamType.BLOCK_SPEC))
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    BoundValue<Material> matVal = pr.value("material", null, BlockAtomicActions::matchPlaceableBlock);
                    if (matVal.isConstant() && matVal.constantValue() == null) return CompiledEffect.NOOP;
                    Predicate<Material> only = cctx.blockMatcher(pr.str("only", "AIR"));
                    AnchorMode anchor = repAnchor.read(node.params(), cctx);
                    FootprintShape shape = repShape.read(node.params(), cctx);
                    BoundNumber<VarScope> bRad = repRad.read(node.params(), cctx);
                    BoundNumber<VarScope> bEffDur = repDur.read(node.params(), cctx).multiply(repMult.read(node.params(), cctx)).clamped(10.0, Double.POSITIVE_INFINITY);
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
                                if (only.test(b.getType()) && tb.place(ctx.actor(), b.getLocation(), mat, dur, false)) placed++;
                            }
                        }
                        return placed;
                    };
                });

        var breakDropInv = ParamKey.bool("drop-to-inventory", false).advanced();
        reg.effect("break_blocks").describe("Break target blocks respecting protection, placed-block, and internal-break guards")
                .params(ParamKey.raw("ignore-placed", ParamType.BOOLEAN), breakDropInv)
                .bind((node, cctx) -> {
                    PlacedBlockCapability boundPlaced = cctx.capability(PlacedBlockCapability.class);
                    ParamReader pr = cctx.params(node.params());
                    boolean ignorePlaced = pr.bool("ignore-placed", cctx.ignorePlacedBlocks());
                    boolean forceDirect = breakDropInv.read(node.params(), cctx);
                    return (ctx, targets) -> {
                        if (targets.blocks == null || targets.blocks.isEmpty()) return 0;
                        ItemStack tool = ctx.actor().getInventory().getItemInMainHand();
                        PlacedBlockCapability placedCap = boundPlaced != null ? boundPlaced : ctx.services().capabilityOrNull(PlacedBlockCapability.class);
                        boolean toInv = forceDirect || ctx.dropToInventory();
                        int[] count = {0};
                        Runnable work = () -> {
                            for (Block b : targets.blocks) {
                                if (b.equals(ctx.eventBlock()) || b.getType().isAir()) continue;
                                if (b.getType().getHardness() < 0f || b.getState(false) instanceof TileState) continue;
                                if (ignorePlaced && placedCap != null && placedCap.isPlaced(b)) continue;
                                if (!ctx.services().canBreakBlock(ctx.actor(), b)) continue;
                                if (toInv) {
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

        reg.effect("place_from_inventory").describe("Place one block from off-hand beneath actor feet")
                .bind((_, _) -> (ctx, _) -> {
                    Block below = ctx.actor().getLocation().subtract(0, 1, 0).getBlock();
                    if (!below.getType().isAir() || !ctx.services().canPlaceBlock(ctx.actor(), below.getLocation())) return 0;
                    ItemStack off = ctx.actor().getInventory().getItemInOffHand();
                    if (off.getType().isAir() || !off.getType().isBlock()) return 0;
                    below.setType(off.getType(), true);
                    ctx.services().capability(PlacedBlockCapability.class).ifPresent(pb -> pb.markPlaced(below));
                    if (ctx.actor().getGameMode() != GameMode.CREATIVE) off.setAmount(off.getAmount() - 1);
                    return 1;
                });

        reg.effect("replant").describe("Replant broken ageable crop at age 0 next tick")
                .bind((_, _) -> (ctx, _) -> {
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

        var bonemealRadius = ParamKey.formula("radius", 3.0).alias("value");
        var bonemealStages = ParamKey.formula("stages", 1.0);
        reg.effect("bonemeal").describe("Advance growth age of nearby crops")
                .params(bonemealRadius, bonemealStages).shorthand("radius")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bRad = bonemealRadius.read(node.params(), cctx);
                    BoundNumber<VarScope> bSteps = bonemealStages.read(node.params(), cctx);
                    return (ctx, _) -> {
                        int r = bRad.evalInt(ctx.vars(), 1, 6), stages = bSteps.evalInt(ctx.vars(), 1, 7);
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

        reg.effect("auto_smelt").describe("Flag current block break to smelt drops via FurnaceRecipe registry")
                .bind((_, _) -> (ctx, _) -> { ctx.setAutoSmelt(true); return 1; });

        reg.effect("drop_to_inventory").describe("Flag current block break to route drops directly into inventory")
                .bind((_, _) -> (ctx, _) -> { ctx.setDropToInventory(true); return 1; });

        reg.effect("silk_spawner").describe("Drop spawner preserving its configured spawned entity type")
                .bind((_, _) -> (ctx, _) -> {
                    Block eb = ctx.eventBlock();
                    if (eb == null || eb.getType() != Material.SPAWNER || !(eb.getState() instanceof CreatureSpawner cs)) return 0;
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

        reg.effect("morph").describe("Toggle baby/adult entity age and/or advance event block along a configured runtime.block-cycles entry")
                .params(ParamKey.raw("toggle-age", ParamType.BOOLEAN), ParamKey.raw("cycle", ParamType.STRING), ParamKey.raw("cycles", ParamType.LIST))
                .bind((node, cctx) -> {
                    Map<String, Object> p = node.params();
                    boolean toggleAge = Boolean.parseBoolean(String.valueOf(p.getOrDefault("toggle-age", false)));
                    EnumMap<Material, Material> merged = new EnumMap<>(Material.class);
                    if (p.get("cycle") != null) merged.putAll(cctx.blockCycle(p.get("cycle").toString()));
                    if (p.get("cycles") instanceof List<?> list) {
                        for (Object item : list) if (item != null) merged.putAll(cctx.blockCycle(item.toString()));
                    }
                    Map<Material, Material> transitions = merged.isEmpty() ? Map.of() : Collections.unmodifiableMap(merged);
                    return (ctx, _) -> {
                        if (toggleAge && ctx.primaryEntity() instanceof org.bukkit.entity.Ageable age) {
                            if (age.isAdult()) age.setBaby(); else age.setAdult();
                            return 1;
                        }
                        Block eb = ctx.eventBlock();
                        if (eb != null && !transitions.isEmpty() && ctx.services().canBreakBlock(ctx.actor(), eb)) {
                            Material next = transitions.get(eb.getType());
                            if (next != null) { eb.setType(next, true); return 1; }
                        }
                        return 0;
                    };
                });

        reg.effect("smart_tool_swap").describe("Select hotbar slot yielding highest native Paper destroy speed for event block")
                .bind((_, _) -> (ctx, _) -> {
                    Block eb = ctx.eventBlock();
                    if (eb == null) return 0;
                    var inv = ctx.actor().getInventory();
                    int curSlot = inv.getHeldItemSlot();
                    float bestSpeed = destroyScore(eb, inv.getItem(curSlot));
                    int bestSlot = curSlot;
                    for (int slot = 0; slot < 9; slot++) {
                        if (slot == curSlot) continue;
                        ItemStack cand = inv.getItem(slot);
                        if (cand == null || cand.getType().isAir()) continue;
                        float score = destroyScore(eb, cand);
                        if (score > bestSpeed + 0.01f) { bestSpeed = score; bestSlot = slot; }
                    }
                    if (bestSlot != curSlot) { inv.setHeldItemSlot(bestSlot); return 1; }
                    return 0;
                });
    }

    private static @Nullable Material matchPlaceableBlock(String raw) {
        if (raw.isBlank()) return null;
        Material mat = Material.matchMaterial(raw.trim());
        return (mat != null && (Bukkit.getServer() == null || mat.isBlock())) ? mat : null;
    }

    private static float destroyScore(Block block, @Nullable ItemStack item) {
        return (item == null || item.getType().isAir()) ? 1.0f : block.getDestroySpeed(item, true);
    }
}

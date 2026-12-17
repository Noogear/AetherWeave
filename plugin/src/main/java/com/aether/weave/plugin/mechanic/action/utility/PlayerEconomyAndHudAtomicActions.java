package com.aether.weave.plugin.mechanic.action.utility;

import com.aether.action.meta.ParamType;
import com.aether.action.meta.RefKinds;
import com.aether.math.bound.BoundNumber;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.Location;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Registers repair, XP, food, loot, milestone, HUD, action-line, timed stat, and resource effects. */
public final class PlayerEconomyAndHudAtomicActions {

    private static final EquipmentSlot[] MENDING_SLOTS = {
            EquipmentSlot.HAND, EquipmentSlot.OFF_HAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private PlayerEconomyAndHudAtomicActions() {}

    public static void registerAll(StrandRegistry reg) {
        var repairInvAmt = ParamKey.formula("amount", 4.0).alias("value");
        reg.effect("repair_inventory").describe("Restore durability on damaged inventory items")
                .params(repairInvAmt).shorthand("amount")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bAmt = repairInvAmt.read(node.params(), cctx);
                    return (ctx, _) -> {
                        int amt = bAmt.evalInt(ctx.vars(), 1, 10000), repaired = 0;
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

        var repairMendAmt = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("repair_mending").describe("Restore durability on a random damaged equipped item carrying Mending")
                .params(repairMendAmt).shorthand("amount")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bAmt = repairMendAmt.read(node.params(), cctx);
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
                        EquipmentSlot chosenSlot = candidates.size() == 1 ? candidates.getFirst()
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

        var shareXpAmt = ParamKey.formula("amount", 0.0).alias("value");
        reg.effect("share_xp_all").describe("Distribute XP evenly across eligible gameplay disciplines")
                .params(shareXpAmt).shorthand("amount")
                .bind((node, cctx) -> {
                    boolean explicit = node.params().containsKey("amount") || node.params().containsKey("value");
                    BoundNumber<VarScope> bAmt = explicit ? shareXpAmt.read(node.params(), cctx) : null;
                    return (ctx, _) -> {
                        double xp = bAmt != null ? bAmt.eval(ctx.vars()) : ctx.expAmount() * 0.5;
                        if (xp <= 0.01) return 0;
                        ctx.services().grantAllDisciplinesXp(ctx.actor().getUniqueId(), xp);
                        return 1;
                    };
                });

        reg.effect("preserve_exp").describe("Keep player experience level on death")
                .bind((_, _) -> (ctx, _) -> { ctx.setPreserveExp(true); return 1; });

        var feedFood = ParamKey.formula("food", 2.0).alias("value");
        var feedSat = ParamKey.formula("saturation", 1.0);
        reg.effect("feed").describe("Restore player hunger and saturation")
                .params(feedFood, feedSat).shorthand("food")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bFood = feedFood.read(node.params(), cctx), bSat = feedSat.read(node.params(), cctx);
                    return (ctx, _) -> {
                        Player actor = ctx.actor();
                        int nextFood = Math.min(20, Math.max(0, actor.getFoodLevel() + (int) Math.round(bFood.eval(ctx.vars()))));
                        actor.setFoodLevel(nextFood);
                        actor.setSaturation(Math.min(nextFood, actor.getSaturation() + (float) bSat.eval(ctx.vars())));
                        return 1;
                    };
                });

        var rollDirect = ParamKey.bool("direct", false);
        var rollExclPlayers = ParamKey.bool("exclude-players", false).advanced();
        var rollExclPassive = ParamKey.bool("exclude-passive", false).advanced();
        var lootPoolKey = ParamKey.lootPool("pool").alias("value").required();
        reg.effect("roll_loot").describe("Roll a data-driven loot pool from loot/*.yml")
                .params(rollDirect, rollExclPlayers, rollExclPassive, lootPoolKey).shorthand("pool")
                .bind((node, cctx) -> {
                    BoundValue<WeaveKey> poolVal = lootPoolKey.read(node.params(), cctx);
                    if (poolVal.isConstant() && poolVal.constantValue() == null) return CompiledEffect.NOOP;
                    boolean forceDirect = rollDirect.read(node.params(), cctx);
                    boolean excludePlayers = rollExclPlayers.read(node.params(), cctx);
                    boolean excludePassive = rollExclPassive.read(node.params(), cctx);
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

        var incAmt = ParamKey.formula("amount", 1.0);
        reg.effect("inc_counter").describe("Increment a skill milestone counter")
                .params(incAmt, ParamKey.raw("key", ParamType.STRING)).shorthand("key")
                .bind((node, cctx) -> {
                    String counter = String.valueOf(node.params().getOrDefault("key", node.params().getOrDefault("value", "count")));
                    BoundNumber<VarScope> bDelta = incAmt.read(node.params(), cctx);
                    WeaveKey skillId = cctx.skillId();
                    if (skillId == null) return CompiledEffect.NOOP;
                    return (ctx, _) -> { ctx.services().incrementCounter(ctx.actor().getUniqueId(), skillId, counter, bDelta.eval(ctx.vars())); return 1; };
                });

        reg.effect("grant_milestone").describe("Unlock an event-type skill milestone")
                .params(ParamKey.raw("id", ParamType.STRING)).shorthand("id")
                .bind((node, cctx) -> {
                    String mid = String.valueOf(node.params().getOrDefault("id", node.params().getOrDefault("value", "")));
                    WeaveKey skillId = cctx.skillId();
                    if (skillId == null || mid.isBlank()) return CompiledEffect.NOOP;
                    return (ctx, _) -> { ctx.services().grantMilestone(ctx.actor().getUniqueId(), skillId, mid); return 1; };
                });

        var grantXpAmt = ParamKey.formula("amount", 0.0).alias("value");
        reg.effect("grant_xp").describe("Award discipline XP to actor")
                .params(grantXpAmt, ParamKey.ref("discipline", RefKinds.WEAVE_DISCIPLINE)).shorthand("amount")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bXp = grantXpAmt.read(node.params(), cctx);
                    WeaveKey explicitDisc = node.params().containsKey("discipline")
                            ? WeaveKey.parse(node.params().get("discipline").toString(), WeaveKey.DEFAULT_NAMESPACE)
                            : (cctx.disciplineKey() != null ? WeaveKey.of(WeaveKey.DEFAULT_NAMESPACE, cctx.disciplineKey()) : null);
                    if (explicitDisc == null) return CompiledEffect.NOOP;
                    return (ctx, _) -> {
                        double xp = bXp.eval(ctx.vars());
                        if (xp <= 0.0) return 0;
                        ctx.services().grantDisciplineXp(ctx.actor().getUniqueId(), explicitDisc, xp);
                        return 1;
                    };
                });

        var hudTimerDur = ParamKey.millis("duration", 3000L);
        var hudTimerLabel = ParamKey.text("label", "");
        reg.effect("hud_timer").describe("Display a localized ActionBar countdown overlay")
                .params(hudTimerDur, hudTimerLabel, ParamKey.raw("id", ParamType.STRING))
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    String fallbackId = cctx.skillId() != null ? cctx.skillId().key() : "timer";
                    String channel = "timer:" + pr.str("id", fallbackId);
                    BoundNumber<VarScope> bMs = hudTimerDur.read(node.params(), cctx);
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
                    return (ctx, _) -> { ctx.services().clearActionBar(ctx.actor(), channel); return 1; };
                });

        var actionLine = ParamKey.actionLine("value");
        reg.effect("action").describe("Execute an AetherLib action script line")
                .params(actionLine).shorthand("value")
                .bind((node, cctx) -> actionLine.read(node.params(), cctx));

        var statAdd = ParamKey.formula("add", 0.0);
        var statAddPct = ParamKey.formula("add-percent", 0.0).alias("percent");
        var statMul = ParamKey.formula("multiply", 0.0);
        var statDur = ParamKey.ticks("duration", 60L);
        var statId = ParamKey.stat("id");
        reg.effect("stat").describe("Apply a timed custom AetherWeave stat modifier")
                .params(statAdd, statAddPct, statMul, statDur, statId)
                .bind((node, cctx) -> {
                    ParamReader pr = cctx.params(node.params());
                    int slot = statId.read(node.params(), cctx);
                    if (slot < 0) return CompiledEffect.NOOP;
                    StatOperation op;
                    BoundNumber<VarScope> bAmt;
                    if (pr.has("add")) { op = StatOperation.ADD_FLAT; bAmt = statAdd.read(node.params(), cctx); }
                    else if (pr.has("add-percent") || pr.has("percent")) { op = StatOperation.ADD_PERCENT; bAmt = statAddPct.read(node.params(), cctx); }
                    else if (pr.has("multiply")) { op = StatOperation.MULTIPLY_FINAL; bAmt = statMul.read(node.params(), cctx); }
                    else return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bDur = statDur.read(node.params(), cctx);
                    String sourceId = (cctx.skillId() != null ? cctx.skillId().asString() : "weave")
                            + ":" + (cctx.behaviorId() != null ? cctx.behaviorId() : "stat") + ":" + node.id();
                    return (ctx, _) -> {
                        long dur = bDur.evalTicks(ctx.vars(), 20L);
                        if (dur <= 0L) return 0;
                        ctx.services().applyTimedStat(ctx.actor(), sourceId, slot, op, bAmt.eval(ctx.vars()), dur);
                        return 1;
                    };
                });

        var pauseDur = ParamKey.millis("duration", 1500L).alias("value");
        var resKey = ParamKey.resource("resource", "mana");
        reg.effect("pause_resource_regen").describe("Pause natural regeneration of a resource slot for a duration")
                .params(pauseDur, resKey).shorthand("duration")
                .bind((node, cctx) -> {
                    int resSlot = resKey.read(node.params(), cctx);
                    if (resSlot < 0) return CompiledEffect.NOOP;
                    BoundNumber<VarScope> bMs = pauseDur.read(node.params(), cctx);
                    return (ctx, _) -> {
                        long ms = bMs.evalMillis(ctx.vars(), 0L);
                        if (ms <= 0L) return 0;
                        ctx.services().pauseResourceRegen(ctx.actor().getUniqueId(), resSlot, ms);
                        return 1;
                    };
                });

        var giveExpAmt = ParamKey.formula("amount", 1.0).alias("value");
        reg.effect("give_exp").describe("Grant positive integer vanilla experience points to actor")
                .params(giveExpAmt).shorthand("amount")
                .bind((node, cctx) -> {
                    BoundNumber<VarScope> bAmt = giveExpAmt.read(node.params(), cctx);
                    return (ctx, _) -> {
                        int amt = bAmt.evalInt(ctx.vars(), 0, 100_000);
                        if (amt <= 0) return 0;
                        ctx.actor().giveExp(amt);
                        return 1;
                    };
                });
    }
}

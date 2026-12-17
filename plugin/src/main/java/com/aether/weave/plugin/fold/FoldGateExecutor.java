package com.aether.weave.plugin.fold;

import com.aether.common.cooldown.CostTransaction;
import com.aether.weave.api.model.WeaveSpecs.AntiAbuseSpec;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport.CompiledGate;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport.ItemCost;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport.ResourceCost;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/** Stateless cooldown, resource, item, anti-abuse, and batch-counter gate evaluator for {@link PaperFoldRuntimeContext}. */
final class FoldGateExecutor {

    private static final ResourceCost[] EMPTY_RCOSTS = new ResourceCost[0];

    private FoldGateExecutor() {}

    static boolean tryGate(
            PaperFoldRuntimeContext ctx,
            int gateId,
            double cooldownMs,
            int maxCharges,
            @Nullable Object gateHandle
    ) {
        long nowMs = System.currentTimeMillis();
        Player actor = ctx.actor();
        PlayerSession session = ctx.session();
        WeaveRegistrySnapshot snap = ctx.snapshot();
        TriggerPayload payload = ctx.payload();

        if (!(gateHandle instanceof CompiledGate cg)) {
            if (cooldownMs > 0.0) {
                long rechargeMs = applyHaste(actor, session, snap, cooldownMs, false);
                CostTransaction.SlotReservation res = CostTransaction.SlotReservation.borrow();
                try {
                    if (!res.reserve(session.resourceValues(), EMPTY_RCOSTS, null,
                            session.state().cooldowns(), "g:" + gateId, Math.max(1, maxCharges), rechargeMs, nowMs, false)) return false;
                    res.complete(1, false);
                } finally { res.release(); }
            }
            ctx.gatePassed = true;
            return true;
        }
        if (cg.moduleId() != null) ctx.lastModuleId = cg.moduleId();
        AntiAbuseSpec abuse = cg.antiAbuse();
        if (abuse.ignorePlaced() && payload.placedBlock) return false;
        if (abuse.ignoreInternalBreaks() && payload.internalBreak) return false;
        if (abuse.ignoreSpawner() && payload.fromSpawner) return false;
        if (abuse.targetCooldownMs() > 0L && payload.primaryEntity != null
                && !ctx.runtime().antiExploit().tryTargetCooldown(actor.getUniqueId(), cg.cooldownKey(), payload.primaryEntity.getUniqueId(), abuse.targetCooldownMs(), nowMs)) return false;
        if (cg.count() != null && !session.state().batchCounters().record(cg.cooldownKey(), payload.countDelta, Math.max(0.0001, cg.count().every()), cg.count().carryRemainder()).triggered()) return false;
        if (cg.itemCosts().length > 0 && actor.getGameMode() != GameMode.CREATIVE) {
            for (ItemCost ic : cg.itemCosts()) if (!actor.getInventory().containsAtLeast(ic.unit(), ic.amount())) return false;
        }
        RuntimeInvocation inv = null;
        CostTransaction.SlotReservation res = null;
        try {
            double hpCost = 0.0; int foodCost = 0, expCost = 0;
            if (cg.hasDirectCost() || cg.resourceCosts().length > 0) inv = ctx.acquireInvocation();
            if (cg.hasDirectCost() && actor.getGameMode() != GameMode.CREATIVE) {
                hpCost = Math.max(0.0, cg.healthCost().eval(inv));
                foodCost = Math.max(0, (int) Math.round(cg.foodCost().eval(inv)));
                expCost = Math.max(0, (int) Math.round(cg.expCost().eval(inv)));
                if (hpCost > 0.0 && actor.getHealth() <= hpCost + 0.5) return false;
                if (foodCost > 0 && actor.getFoodLevel() < foodCost) return false;
                if (expCost > 0 && actor.calculateTotalExperiencePoints() < expCost) return false;
            }
            long rechargeMs = cooldownMs > 0.0 ? applyHaste(actor, session, snap, cooldownMs, cg.respectPrivilege()) : 0L;
            ResourceCost[] rCosts = cg.resourceCosts();
            if (rechargeMs > 0L || rCosts.length > 0) {
                res = CostTransaction.SlotReservation.borrow();
                if (!res.reserve(session.resourceValues(), rCosts, inv,
                        session.state().cooldowns(), cg.cooldownKey(), Math.max(1, maxCharges), rechargeMs, nowMs, false)) return false;
                res.complete(1, false);
                if (rCosts.length > 0) session.refreshResourceSnapshot();
            }
            if (cg.itemCosts().length > 0 && actor.getGameMode() != GameMode.CREATIVE) {
                for (ItemCost ic : cg.itemCosts()) actor.getInventory().removeItem(ic.stackToRemove());
            }
            if (cg.hasDirectCost() && actor.getGameMode() != GameMode.CREATIVE) {
                if (hpCost > 0.0) actor.setHealth(Math.max(1.0, actor.getHealth() - hpCost));
                if (foodCost > 0) actor.setFoodLevel(Math.max(0, actor.getFoodLevel() - foodCost));
                if (expCost > 0) actor.setExperienceLevelAndProgress(Math.max(0, actor.calculateTotalExperiencePoints() - expCost));
            }
            ctx.gatePassed = true;
            return true;
        } finally {
            if (res != null) res.release();
            if (inv != null) inv.release();
        }
    }

    private static long applyHaste(Player actor, PlayerSession session, WeaveRegistrySnapshot snap, double rawMs, boolean respectPrivilege) {
        double ms = rawMs;
        if (respectPrivilege && snap.hasCooldownPrivileges()) ms *= CostTransaction.privilegeMultiplier(snap.settings().cooldownPrivileges(), actor::hasPermission);
        int hasteSlot = snap.cooldownHasteStatSlot();
        double[] stats = session.statValues();
        if (hasteSlot >= 0 && hasteSlot < stats.length) ms *= (1.0 - Math.max(0.0, Math.min(snap.runtimeRules().maxCooldownHaste(), stats[hasteSlot])));
        return Math.max(0L, Math.round(ms));
    }
}

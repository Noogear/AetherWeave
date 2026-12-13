package com.aether.weave.plugin.runtime;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.WeaveSpecs.AntiAbuseSpec;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.antiexploit.AntiExploitEngine;
import com.aether.weave.engine.combat.DamagePipeline;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.CompiledModifier;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.ItemCost;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.ResourceCost;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.CostTransaction;
import com.aether.weave.engine.trace.WeaveTraceRecorder;
import com.aether.weave.engine.trace.WeaveTraceRecorder.CostStatus;
import com.aether.weave.engine.trace.WeaveTraceRecorder.Outcome;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shortest-path behavior pipeline runner using pooled {@link RuntimeInvocation} frames,
 * fused {@link CompiledBehaviorPlan#fusedBody()}, zero-map dense resource slot transactions,
 * and a fast direct branch bypassing every unused stage.
 */
public final class PipelineRunner {

    private static final double[] EMPTY_AMOUNTS = new double[0];
    private static final ThreadLocal<double[]> COST_SCRATCH = ThreadLocal.withInitial(() -> new double[8]);

    private final StrandRegistry strandRegistry;
    private final WeavePlayerManager players;
    private final HostWeaveServices services;
    private final AntiExploitEngine.PressureDecayTracker antiExploit;
    private final WeaveTraceRecorder tracer;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Consumer<UUID> extraPlayerCleanup;
    private final Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup;
    private volatile @Nullable TriggerSink skillCastSink;
    private WeaveAdvancementSignals advancementSignals;

    public PipelineRunner(
            StrandRegistry strandRegistry,
            WeavePlayerManager players,
            HostWeaveServices services,
            AntiExploitEngine.PressureDecayTracker antiExploit,
            WeaveTraceRecorder tracer,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Consumer<UUID> extraPlayerCleanup
    ) {
        this.strandRegistry = strandRegistry;
        this.players = players;
        this.services = services;
        this.antiExploit = antiExploit;
        this.tracer = tracer;
        this.snapshotSupplier = snapshotSupplier;
        this.extraPlayerCleanup = extraPlayerCleanup;
        this.sessionLookup = p -> players.session(p.getUniqueId());
        this.services.setSkillTriggerHandler(this::triggerSkillById);
    }

    public void setSkillCastSink(@Nullable TriggerSink sink) {
        this.skillCastSink = sink;
    }

    public void setAdvancementSignals(WeaveAdvancementSignals signals) {
        advancementSignals = signals;
    }

    boolean tracksCasts() {
        return advancementSignals != null && advancementSignals.tracksCasts();
    }

    void publishCast(Player player, CompiledPlayerWeave.BoundBehavior behavior) {
        if (advancementSignals != null) advancementSignals.cast(player, behavior);
    }

    public HostWeaveServices services() {
        return services;
    }

    public void forgetPlayer(UUID playerId) {
        for (MechanicModule module : strandRegistry.allModules()) {
            module.onDisable(playerId);
        }
        services.forgetPlayer(playerId);
        antiExploit.clearPlayer(playerId);
        extraPlayerCleanup.accept(playerId);
    }

    /** Executes a compiled {@link CompiledPlayerWeave.BoundBehavior} along the shortest valid path. */
    public boolean execute(CompiledPlayerWeave.BoundBehavior bound, WeavePlayerManager.Session session, TriggerPayload payload) {
        CompiledBehaviorPlan plan = bound.plan();
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (plan == null || snap == null) return false;

        BehaviorSpec spec = bound.spec();
        boolean trace = tracer.isAnyActive() && tracer.isTracing(payload.actor.getUniqueId());
        if (!trace && plan.fastDirect()) {
            if (DamagePipeline.currentChainDepth() > spec.maxChainDepth()) return false;
            RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, plan.papiSlots(), services, sessionLookup);
            try {
                if (!BehaviorPlanCompiler.testAll(plan.when(), inv, payload.primaryEntity)) return false;
                boolean affected = plan.fusedBody().applyAsInt(inv) > 0;
                if (affected && plan.emitSkillCast()) publishCast(payload.actor, bound);
                return affected;
            } finally {
                inv.release();
            }
        }

        long startNs = trace ? System.nanoTime() : 0L;
        int depth = DamagePipeline.currentChainDepth();
        if (depth > spec.maxChainDepth()) {
            recordTrace(trace, payload, bound, Outcome.SKIP_CHAIN_DEPTH, CostStatus.NONE, 0, startNs, "depth=" + depth + ">" + spec.maxChainDepth());
            return false;
        }

        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, plan.papiSlots(), services, sessionLookup);
        try {
            if (!BehaviorPlanCompiler.testAll(plan.when(), inv, payload.primaryEntity)) {
                recordTrace(trace, payload, bound, Outcome.DENY_COND, CostStatus.NONE, 0, startNs, "");
                return false;
            }

            long nowMs = 0L;
            if (plan.hasAntiAbuse()) {
                AntiAbuseSpec abuse = spec.antiAbuse();
                if (abuse.ignorePlaced() && payload.placedBlock) {
                    recordTrace(trace, payload, bound, Outcome.SKIP_PLACED, CostStatus.NONE, 0, startNs, "");
                    return false;
                }
                if (abuse.ignoreInternalBreaks() && payload.internalBreak) {
                    recordTrace(trace, payload, bound, Outcome.SKIP_INTERNAL_BREAK, CostStatus.NONE, 0, startNs, "");
                    return false;
                }
                if (abuse.ignoreSpawner() && payload.fromSpawner) {
                    recordTrace(trace, payload, bound, Outcome.SKIP_SPAWNER, CostStatus.NONE, 0, startNs, "");
                    return false;
                }
                if (abuse.targetCooldownMs() > 0L && payload.primaryEntity != null) {
                    nowMs = System.currentTimeMillis();
                    if (!antiExploit.tryTargetCooldown(payload.actor.getUniqueId(), plan.behaviorKey(), payload.primaryEntity.getUniqueId(), abuse.targetCooldownMs(), nowMs)) {
                        recordTrace(trace, payload, bound, Outcome.SKIP_TARGET_CD, CostStatus.NONE, 0, startNs, "");
                        return false;
                    }
                }
            }

            if (spec.count() != null) {
                double every = Math.max(0.0001, plan.countEvery().eval(inv));
                var step = session.state().batchCounters().record(plan.behaviorKey(), payload.countDelta, every, spec.count().carryRemainder());
                if (!step.triggered()) {
                    recordTrace(trace, payload, bound, Outcome.COUNT_ACCUM, CostStatus.NONE, 0, startNs, "rem=" + step.remainder());
                    return false;
                }
                inv.setCountAmount(step.triggers());
            }

            CostTransaction tx = null;
            boolean spentResource = false;
            double hpCost = 0.0;
            int foodCost = 0;
            int expCost = 0;
            if (plan.hasCooldown() || plan.hasCost()) {
                if (nowMs == 0L) nowMs = System.currentTimeMillis();
                long rechargeMs = computeRechargeMs(snap, session, payload.actor, spec, plan, inv);
                boolean notifyFail = shouldNotifyCastFail(spec, payload);
                if (!checkItemCosts(payload.actor, plan.itemCosts())) {
                    if (notifyFail) notifyCastFailure(payload.actor, snap, bound, "hud.fail-items", "items", formatItemCost(plan.itemCosts()));
                    recordTrace(trace, payload, bound, Outcome.NO_ITEMS, CostStatus.NONE, 0, startNs, "");
                    return false;
                }
                hpCost = Math.max(0.0, plan.healthCost().eval(inv));
                foodCost = Math.max(0, (int) Math.round(plan.foodCost().eval(inv)));
                expCost = Math.max(0, (int) Math.round(plan.expCost().eval(inv)));
                if (!checkDirectCosts(payload.actor, hpCost, foodCost, expCost)) {
                    if (notifyFail) notifyCastFailure(payload.actor, snap, bound, "hud.fail-cost", "detail", formatDirectCost(hpCost, foodCost, expCost));
                    recordTrace(trace, payload, bound, Outcome.NO_DIRECT_COST, CostStatus.NONE, 0, startNs, "");
                    return false;
                }
                ResourceCost[] rCosts = plan.resourceCosts();
                double[] amounts = evaluateResourceCosts(rCosts, inv);
                spentResource = rCosts.length > 0;
                var res = CostTransaction.reserveSlots(
                        session.resourceValues(), rCosts, amounts, session.state().cooldowns(),
                        plan.cooldownKey(), plan.charges(), rechargeMs, nowMs, spec.cost().refundOnMiss()
                );
                if (!res.ok()) {
                    if (notifyFail) notifyReserveFailure(payload.actor, snap, bound, res.failure());
                    recordTrace(trace, payload, bound, Outcome.fromCostFailure(res.failure().reason()), CostStatus.NONE, 0, startNs, res.failure().detail());
                    return false;
                }
                tx = res.transaction();
            }

            int affected = 0;
            CompiledModifier[] modifiers = plan.modifiers();
            for (int i = 0; i < modifiers.length; i++) {
                CompiledModifier mod = modifiers[i];
                if (BehaviorPlanCompiler.testAll(mod.when(), inv, payload.primaryEntity)) {
                    mod.handler().apply(inv, mod.op(), mod.value().eval(inv));
                    affected++;
                }
            }

            if (plan.hasBody()) {
                affected += plan.fusedBody().applyAsInt(inv);
            }

            boolean willRefund = tx != null && spec.cost().refundOnMiss() && affected <= 0;
            if (!willRefund && !plan.compiledCues().isEmpty()) {
                Location cueLoc = payload.primaryEntity != null ? payload.primaryEntity.getLocation()
                        : (payload.eventBlock != null ? payload.eventBlock.getLocation().add(0.5, 0.5, 0.5) : payload.actor.getLocation());
                services.playCues(plan.compiledCues(), cueLoc, payload.actor, null, inv);
            }

            CostStatus costStatus = CostStatus.NONE;
            if (tx != null) {
                CostTransaction.Status status = tx.complete(affected, false);
                costStatus = CostStatus.from(status);
                if (status == CostTransaction.Status.SETTLED) {
                    if (spentResource) session.refreshResourceSnapshot();
                    if (plan.itemCosts().length > 0) consumeItemCosts(payload.actor, plan.itemCosts());
                    if (hpCost > 0.0 || foodCost > 0 || expCost > 0) {
                        consumeDirectCosts(payload.actor, hpCost, foodCost, expCost);
                    }
                }
            }

            boolean succeeded = affected > 0 || tx == null || costStatus == CostStatus.SETTLED;
            if (succeeded && !willRefund && plan.emitSkillCast()) {
                publishCast(payload.actor, bound);
                TriggerSink sink = snap.usesTrigger("skill_cast") ? this.skillCastSink : null;
                if (sink != null) {
                    TriggerPayload castPayload = new TriggerPayload(payload.actor, "skill_cast", payload.origin);
                    castPayload.primaryEntity = payload.primaryEntity;
                    DamagePipeline.runWithOrigin(payload.actor.getUniqueId(), bound.skill().id().asString(), "skill.cast",
                            () -> sink.dispatch(payload.actor, "skill_cast", castPayload));
                }
            }

            recordTrace(trace, payload, bound, Outcome.OK, costStatus, affected, startNs, "");
            return succeeded;
        } finally {
            inv.release();
        }
    }

    /** Executes an explicit compiled effect segment (used by toggle/charge phase hooks). */
    public int executePhase(
            CompiledPlayerWeave.BoundBehavior bound,
            WeavePlayerManager.Session session,
            TriggerPayload payload,
            CompiledEffect[] effects
    ) {
        CompiledBehaviorPlan plan = bound.plan();
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (plan == null || snap == null || effects.length == 0) return 0;
        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, plan.papiSlots(), services, sessionLookup);
        try {
            TargetSet targets = plan.targeter().resolve(inv, payload.origin);
            return BehaviorPlanCompiler.executeAll(effects, inv, targets);
        } finally {
            inv.release();
        }
    }

    private int triggerSkillById(Player actor, WeaveKey skillId, InvocationContext parentCtx) {
        var session = players.session(actor.getUniqueId());
        if (session == null || session.compiled() == null) return 0;
        CompiledPlayerWeave.BoundBehavior target = session.compiled().primaryActiveBehavior(skillId);
        if (target == null) return 0;
        if (DamagePipeline.currentChainDepth() > target.spec().maxChainDepth()) return 0;
        TriggerPayload child = new TriggerPayload(actor, "trigger_skill", parentCtx.origin());
        child.primaryEntity = parentCtx.primaryEntity();
        child.eventBlock = parentCtx.eventBlock();
        child.eventDamage = parentCtx.eventDamage();
        int[] result = {0};
        DamagePipeline.runWithOrigin(actor.getUniqueId(), skillId.asString(), parentCtx.sourceTag(), () -> {
            if (execute(target, session, child)) result[0] = 1;
        });
        return result[0];
    }

    private static double[] evaluateResourceCosts(ResourceCost[] costs, RuntimeInvocation inv) {
        int len = costs.length;
        if (len == 0) return EMPTY_AMOUNTS;
        double[] buf = COST_SCRATCH.get();
        if (buf.length < len) {
            buf = new double[len];
            COST_SCRATCH.set(buf);
        }
        for (int i = 0; i < len; i++) {
            buf[i] = Math.max(0.0, costs[i].amount().eval(inv));
        }
        return buf;
    }

    /** Tests strictly whether {@code bound}'s {@code when:} guards match {@code payload} without checking costs or CD. */
    public boolean matchesWhen(
            CompiledPlayerWeave.BoundBehavior bound,
            WeavePlayerManager.Session session,
            TriggerPayload payload
    ) {
        CompiledBehaviorPlan plan = bound.plan();
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (plan == null || snap == null || plan.alwaysFalse()) return false;
        if (plan.when().length == 0) return true;
        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, plan.papiSlots(), services, sessionLookup);
        try {
            return BehaviorPlanCompiler.testAll(plan.when(), inv, payload.primaryEntity);
        } finally {
            inv.release();
        }
    }

    /** Verifies stage-1 arming conditions, cooldown, and costs before arming an {@code on-ready} window. */
    public boolean canArmReady(
            CompiledPlayerWeave.BoundBehavior bound,
            WeavePlayerManager.Session session,
            TriggerPayload payload,
            long nowMs
    ) {
        return checkPreFlight(bound, session, payload, nowMs, true, true);
    }

    /** Verifies conditions, cooldown, and resource/item/direct costs before starting a charge or toggle. */
    public boolean canStartActive(
            CompiledPlayerWeave.BoundBehavior bound,
            WeavePlayerManager.Session session,
            TriggerPayload payload,
            long nowMs,
            boolean notifyFailure
    ) {
        return checkPreFlight(bound, session, payload, nowMs, false, notifyFailure);
    }

    private boolean checkPreFlight(
            CompiledPlayerWeave.BoundBehavior bound,
            WeavePlayerManager.Session session,
            TriggerPayload payload,
            long nowMs,
            boolean useArmWhen,
            boolean notifyFailure
    ) {
        CompiledBehaviorPlan plan = bound.plan();
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (plan == null || snap == null || plan.alwaysFalse()) return false;
        RuntimeInvocation inv = RuntimeInvocation.acquire(payload, session, snap, bound, plan.papiSlots(), services, sessionLookup);
        try {
            var guards = useArmWhen ? plan.armWhen() : plan.when();
            if (guards.length > 0 && !BehaviorPlanCompiler.testAll(guards, inv, payload.primaryEntity)) {
                return false;
            }
            if (plan.hasCooldown() && plan.cooldownKey() != null) {
                long rechargeMs = computeRechargeMs(snap, session, payload.actor, bound.spec(), plan, inv);
                if (rechargeMs > 0L) {
                    long rem = session.state().cooldowns().remainingMs(plan.cooldownKey(), plan.charges(), rechargeMs, nowMs);
                    if (rem > 0L) {
                        if (notifyFailure) {
                            notifyReserveFailure(payload.actor, snap, bound,
                                    new CostTransaction.ReserveFailure(CostTransaction.ReserveFailure.Reason.ON_COOLDOWN, plan.cooldownKey(), rem));
                        }
                        return false;
                    }
                }
            }
            if (plan.hasCost()) {
                if (!checkItemCosts(payload.actor, plan.itemCosts())) {
                    if (notifyFailure) notifyCastFailure(payload.actor, snap, bound, "hud.fail-items", "items", formatItemCost(plan.itemCosts()));
                    return false;
                }
                double hpCost = Math.max(0.0, plan.healthCost().eval(inv));
                int foodCost = Math.max(0, (int) Math.round(plan.foodCost().eval(inv)));
                int expCost = Math.max(0, (int) Math.round(plan.expCost().eval(inv)));
                if (!checkDirectCosts(payload.actor, hpCost, foodCost, expCost)) {
                    if (notifyFailure) notifyCastFailure(payload.actor, snap, bound, "hud.fail-cost", "detail", formatDirectCost(hpCost, foodCost, expCost));
                    return false;
                }
                ResourceCost[] rCosts = plan.resourceCosts();
                if (rCosts.length > 0) {
                    double[] amounts = evaluateResourceCosts(rCosts, inv);
                    double[] pool = session.resourceValues();
                    for (int i = 0; i < rCosts.length; i++) {
                        double need = amounts[i];
                        if (need <= 0.0) continue;
                        int slot = rCosts[i].slot();
                        double have = (slot >= 0 && slot < pool.length) ? pool[slot] : 0.0;
                        if (have + 1e-9 < need) {
                            if (notifyFailure) {
                                notifyReserveFailure(payload.actor, snap, bound,
                                        new CostTransaction.ReserveFailure(CostTransaction.ReserveFailure.Reason.INSUFFICIENT_RESOURCE, rCosts[i].resourceId(), 0L));
                            }
                            return false;
                        }
                    }
                }
            }
            return true;
        } finally {
            inv.release();
        }
    }

    private static boolean shouldNotifyCastFail(BehaviorSpec spec, TriggerPayload payload) {
        if ("slot_cast".equals(payload.triggerKey)) return true;
        var t = spec.trigger();
        return t instanceof com.aether.weave.api.model.TriggerSpec.ActiveInput
                || t instanceof com.aether.weave.api.model.TriggerSpec.Charge
                || t instanceof com.aether.weave.api.model.TriggerSpec.Toggle;
    }

    private void notifyReserveFailure(Player actor, WeaveRegistrySnapshot snap, CompiledPlayerWeave.BoundBehavior bound, CostTransaction.ReserveFailure fail) {
        if (fail == null) return;
        if (fail.reason() == CostTransaction.ReserveFailure.Reason.ON_COOLDOWN) {
            String sec = String.format(java.util.Locale.ROOT, "%.1f", Math.max(0.1, fail.remainingMs() / 1000.0));
            notifyCastFailure(actor, snap, bound, "hud.fail-cooldown", "seconds", sec);
        } else {
            var rd = snap.resources().get(fail.detail());
            String resName = rd != null ? rd.displayName() : fail.detail();
            notifyCastFailure(actor, snap, bound, "hud.fail-resource", "resource", resName);
        }
    }

    private void notifyCastFailure(Player actor, WeaveRegistrySnapshot snap, CompiledPlayerWeave.BoundBehavior bound, String msgKey, String argKey, String argVal) {
        if (actor == null || !actor.isOnline()) return;
        services.sendLocalizedActionBar(actor, "cast_fail", msgKey, 1200L,
                "skill", bound.skill().display().name(), argKey, argVal);
    }

    private static String formatItemCost(ItemCost[] items) {
        if (items == null || items.length == 0) return "";
        return items[0].unit().getType().name() + " x" + items[0].amount();
    }

    private static String formatDirectCost(double hp, int food, int exp) {
        if (hp > 0.0) return "HP " + (int) Math.ceil(hp);
        if (food > 0) return "Food " + food;
        if (exp > 0) return "XP " + exp;
        return "";
    }

    private static long computeRechargeMs(
            WeaveRegistrySnapshot snap,
            WeavePlayerManager.Session session,
            Player actor,
            BehaviorSpec spec,
            CompiledBehaviorPlan plan,
            RuntimeInvocation inv
    ) {
        double cdTicks = plan.hasCooldown() ? Math.max(0.0, plan.cooldownTicks().eval(inv)) : 0.0;
        if (cdTicks > 0.0) {
            if (spec.cooldown().respectPrivilege()) {
                cdTicks *= CostTransaction.privilegeMultiplier(snap.settings().cooldownPrivileges(), actor::hasPermission);
            }
            int hasteSlot = snap.cooldownHasteStatSlot();
            double[] stats = session.statValues();
            if (hasteSlot >= 0 && hasteSlot < stats.length) {
                double haste = Math.max(0.0, Math.min(snap.runtimeRules().maxCooldownHaste(), stats[hasteSlot]));
                cdTicks *= (1.0 - haste);
            }
        }
        return Math.max(0L, Math.round(cdTicks * 50.0));
    }

    private static boolean checkDirectCosts(Player player, double hpCost, int foodCost, int expCost) {
        if (player.getGameMode() == GameMode.CREATIVE) return true;
        if (hpCost > 0.0 && player.getHealth() <= hpCost + 0.5) return false;
        if (foodCost > 0 && player.getFoodLevel() < foodCost) return false;
        if (expCost > 0 && player.calculateTotalExperiencePoints() < expCost) return false;
        return true;
    }

    private static void consumeDirectCosts(Player player, double hpCost, int foodCost, int expCost) {
        if (player.getGameMode() == GameMode.CREATIVE) return;
        if (hpCost > 0.0) {
            player.setHealth(Math.max(1.0, player.getHealth() - hpCost));
        }
        if (foodCost > 0) {
            player.setFoodLevel(Math.max(0, player.getFoodLevel() - foodCost));
        }
        if (expCost > 0) {
            player.setExperienceLevelAndProgress(Math.max(0, player.calculateTotalExperiencePoints() - expCost));
        }
    }

    private static boolean checkItemCosts(Player player, ItemCost[] items) {
        if (items.length == 0 || player.getGameMode() == GameMode.CREATIVE) return true;
        for (ItemCost ic : items) {
            if (!player.getInventory().containsAtLeast(ic.unit(), ic.amount())) return false;
        }
        return true;
    }

    private static void consumeItemCosts(Player player, ItemCost[] items) {
        if (items.length == 0 || player.getGameMode() == GameMode.CREATIVE) return;
        for (ItemCost ic : items) {
            player.getInventory().removeItem(ic.stackToRemove());
        }
    }

    private void recordTrace(boolean trace, TriggerPayload payload, CompiledPlayerWeave.BoundBehavior bound,
                             Outcome outcome, CostStatus costStatus, int affected, long startNs, String detail) {
        if (!trace) return;
        long us = (System.nanoTime() - startNs) / 1000L;
        tracer.record(new WeaveTraceRecorder.TraceEntry(
                System.currentTimeMillis(), payload.actor.getUniqueId(), bound.skill().id(), bound.spec().id(),
                payload.triggerKey, bound.spec().sourceTag(), DamagePipeline.currentChainDepth(),
                outcome, costStatus, affected, us, detail
        ));
    }
}

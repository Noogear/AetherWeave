package com.aether.weave.plugin.fold;

import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.BoundTrigger;
import com.aether.weave.engine.fold.FoldViewModels.ReactiveAuraEntry;
import com.aether.weave.engine.trace.WeaveTrace;
import com.aether.weave.plugin.combat.ShieldTokenTracker;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Paper execution runtime driving compiled JDK 25 {@link CompiledTriggerHandler} Hidden Classes
 * on pooled {@link PaperFoldRuntimeContext} frames (including async delivery callbacks).
 */
public final class FoldRuntime implements TriggerInvoker {

    public static final boolean IS_FOLIA = classExists("io.papermc.paper.threadedregions.RegionizedServer");
    private static final int MAX_FRAME_DEPTH = 6;

    private static boolean classExists(String name) {
        try { Class.forName(name, false, FoldRuntime.class.getClassLoader()); return true; }
        catch (ClassNotFoundException ignored) { return false; }
    }

    public static int executeEffects(CompiledEffect[] effects, InvocationContext ctx, TargetSet targets) {
        int hits = 0;
        for (int i = 0; i < effects.length; i++) hits += effects[i].execute(ctx, targets);
        return hits;
    }

    public static boolean testConditions(CompiledCondition[] conds, InvocationContext ctx, @Nullable LivingEntity target) {
        for (int i = 0; i < conds.length; i++) if (!conds[i].test(ctx, target)) return false;
        return true;
    }

    private static final class FrameStack {
        final PaperFoldRuntimeContext[] frames = new PaperFoldRuntimeContext[MAX_FRAME_DEPTH];
        int depth;
    }

    private final ThreadLocal<FrameStack> framePool = ThreadLocal.withInitial(() -> {
        FrameStack fs = new FrameStack();
        for (int i = 0; i < MAX_FRAME_DEPTH; i++) fs.frames[i] = new PaperFoldRuntimeContext(this);
        return fs;
    });

    private final StrandRegistry strandRegistry;
    private final Function<UUID, @Nullable PlayerSession> sessionById;
    private final Function<Player, @Nullable PlayerSession> sessionByPlayer;
    private final WeaveServices services;
    private final @Nullable ShieldTokenTracker shieldTracker;
    private final AnchorRuntime anchors;
    private final @Nullable AuraDirtySink auraDirtySink;
    private final PressureDecayTracker antiExploit;
    private final ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<@Nullable PaperFoldCompileSupport> compileSupportSupplier;
    private final Consumer<UUID> extraPlayerCleanup;

    public FoldRuntime(
            StrandRegistry strandRegistry,
            Function<UUID, @Nullable PlayerSession> sessionById,
            WeaveServices services,
            @Nullable ShieldTokenTracker shieldTracker,
            AnchorRuntime anchors,
            @Nullable AuraDirtySink auraDirtySink,
            PressureDecayTracker antiExploit,
            ExecutionTraceRecorder<WeaveKey, WeaveTrace.Entry> tracer,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<@Nullable PaperFoldCompileSupport> compileSupportSupplier,
            Consumer<UUID> extraPlayerCleanup
    ) {
        this.strandRegistry = strandRegistry;
        this.sessionById = sessionById;
        this.sessionByPlayer = p -> p != null ? sessionById.apply(p.getUniqueId()) : null;
        this.services = services;
        this.shieldTracker = shieldTracker;
        this.anchors = anchors;
        this.auraDirtySink = auraDirtySink;
        this.antiExploit = antiExploit;
        this.tracer = tracer;
        this.snapshotSupplier = snapshotSupplier;
        this.compileSupportSupplier = compileSupportSupplier;
        this.extraPlayerCleanup = extraPlayerCleanup;
    }

    public WeaveServices services() { return services; }
    public @Nullable ShieldTokenTracker shieldTracker() { return shieldTracker; }
    public AnchorRuntime anchors() { return anchors; }
    public PressureDecayTracker antiExploit() { return antiExploit; }
    public @Nullable PaperFoldCompileSupport compileSupport() { return compileSupportSupplier.get(); }
    public Function<Player, @Nullable PlayerSession> sessionLookup() { return sessionByPlayer; }

    public void forgetPlayer(UUID playerId) {
        for (MechanicModule mod : strandRegistry.allModules()) mod.onDisable(playerId);
        anchors.forgetPlayer(playerId);
        antiExploit.clearPlayer(playerId);
        if (extraPlayerCleanup != null) extraPlayerCleanup.accept(playerId);
    }

    @Override
    public boolean execute(
            Player actor, PlayerSession session, WeaveRegistrySnapshot snap,
            BoundTrigger trigger, TriggerPayload payload
    ) {
        return executeTrigger(actor, session, snap, trigger, payload, 0.0, 0.0, 0.0, 0.0);
    }

    public boolean executeTrigger(
            Player actor, PlayerSession session, WeaveRegistrySnapshot snap,
            BoundTrigger trigger, TriggerPayload payload
    ) {
        return executeTrigger(actor, session, snap, trigger, payload, 0.0, 0.0, 0.0, 0.0);
    }

    boolean executeTrigger(
            Player actor, PlayerSession session, WeaveRegistrySnapshot snap,
            BoundTrigger trigger, TriggerPayload payload,
            double sig0, double sig1, double sig2, double sig3
    ) {
        if (trigger == null || trigger == BoundTrigger.NOOP) return false;
        FrameStack stack = framePool.get();
        if (stack.depth >= MAX_FRAME_DEPTH) return false;

        boolean trace = tracer != null && tracer.isAnyActive() && tracer.isTracing(actor.getUniqueId());
        long startNs = trace ? System.nanoTime() : 0L;

        PaperFoldRuntimeContext ctx = stack.frames[stack.depth++];
        ctx.reset(actor, session, snap, payload, sig0, sig1, sig2, sig3);
        try {
            trigger.execute(ctx);
            ctx.flushStagedDamage();
            if (ctx.stateDirty && auraDirtySink != null) {
                auraDirtySink.onChannelDirty(actor, session, ReactiveAuraEntry.CHANNEL_STATE);
            }
            if (trace) {
                long us = (System.nanoTime() - startNs) / 1000L;
                WeaveKey modKey = ctx.lastModuleId != null ? ctx.lastModuleId : WeaveKey.of("weave", "fold");
                tracer.record(new WeaveTrace.Entry(
                        System.currentTimeMillis(), actor.getUniqueId(), modKey, trigger.shapeKey(),
                        payload.triggerKey, null, stack.depth - 1,
                        ctx.actionCount > 0 ? WeaveTrace.Outcome.OK : WeaveTrace.Outcome.DENY_COND,
                        WeaveTrace.CostStatus.NONE, ctx.actionCount, us, "actions=" + ctx.actionCount));
            }
            return ctx.actionCount > 0 || ctx.gatePassed;
        } finally {
            ctx.releaseRefs();
            stack.depth--;
        }
    }

    /**
     * Executes a compiled {@code DeliverOp} inner body handler on a fresh pooled frame (used by async
     * {@code projectile} impact and periodic {@code zone} tick callbacks on Folia region threads).
     */
    public void executeDeliveryBody(
            Player actor,
            PlayerSession session,
            WeaveRegistrySnapshot snap,
            TriggerPayload payload,
            @Nullable List<LivingEntity> deliveredTargets,
            @Nullable Location deliveredOrigin,
            CompiledTriggerHandler bodyHandler,
            double[] dConsts,
            int[] iConsts
    ) {
        if (bodyHandler == null || actor == null || session == null || snap == null) return;
        FrameStack stack = framePool.get();
        if (stack.depth >= MAX_FRAME_DEPTH) return;
        PaperFoldRuntimeContext ctx = stack.frames[stack.depth++];
        ctx.reset(actor, session, snap, payload, 0.0, 0.0, 0.0, 0.0);
        try {
            ctx.runWithDeliveredTargets(deliveredTargets, deliveredOrigin, bodyHandler, dConsts, iConsts);
            ctx.flushStagedDamage();
            if (ctx.stateDirty && auraDirtySink != null) {
                auraDirtySink.onChannelDirty(actor, session, ReactiveAuraEntry.CHANNEL_STATE);
            }
        } finally {
            ctx.releaseRefs();
            stack.depth--;
        }
    }

    public int triggerSkillById(Player actor, WeaveKey skillId, @Nullable InvocationContext parentCtx) {
        PlayerSession session = sessionById.apply(actor.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null || session.compiled() == null) return 0;
        var cast = session.compiled().directSkillCast(skillId);
        if (cast == null) return 0;
        Location origin = parentCtx != null ? parentCtx.origin() : actor.getLocation();
        TriggerPayload child = EventSubscriptionHub.borrowPayload(actor, "trigger_skill", origin);
        try {
            if (parentCtx != null) {
                child.primaryEntity = parentCtx.primaryEntity();
                child.eventBlock = parentCtx.eventBlock();
                child.eventDamage = parentCtx.eventDamage();
            }
            return executeTrigger(actor, session, snap, cast.trigger(), child) ? 1 : 0;
        } finally {
            EventSubscriptionHub.releasePayload(child);
        }
    }
}

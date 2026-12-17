package com.aether.weave.plugin.trigger;

import com.aether.math.bound.BoundNumber;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.trigger.filter.NoveltyXpTracker;
import com.aether.trigger.filter.PressureDecayTracker;
import com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition;
import com.aether.weave.api.model.WeaveSpecs.AntiAbuseSpec;
import com.aether.weave.api.model.WeaveSpecs.PressureSpec;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.PaperFoldCompileSupport;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.function.Function;

/**
 * Trigger-slot-indexed XP source evaluator sharing the unified Fold condition and
 * {@link BoundNumber} pipelines (O(1) per event, zero duplicated parser).
 */
public final class XpSourceRouter {

    private static final CompiledXpSource[] EMPTY = new CompiledXpSource[0];

    private record CompiledXpSource(
            XpSourceDefinition def,
            String counterBucket,
            CompiledCondition[] conditions,
            BoundNumber<VarScope> xpFormula,
            CompiledPapiSlot[] papiSlots
    ) {}

    private final PlayerSessionStore sessions;
    private final ProgressionService progression;
    private final WeaveServices services;
    private final PressureDecayTracker antiExploit;
    private final @Nullable NoveltyXpTracker noveltyXp;
    private final Function<Player, @Nullable PlayerSession> sessionLookup;
    private volatile CompiledXpSource[][] byTriggerSlot = new CompiledXpSource[0][];
    private volatile long compiledGeneration = -1L;

    public XpSourceRouter(
            PlayerSessionStore sessions,
            ProgressionService progression,
            WeaveServices services,
            PressureDecayTracker antiExploit,
            @Nullable NoveltyXpTracker noveltyXp
    ) {
        this.sessions = sessions;
        this.progression = progression;
        this.services = services;
        this.antiExploit = antiExploit;
        this.noveltyXp = noveltyXp;
        this.sessionLookup = p -> sessions.session(p.getUniqueId());
    }

    public void recompile(WeaveRegistrySnapshot snap, PaperFoldCompileSupport support) {
        int trigCount = snap.slots().triggers().size();
        CompiledXpSource[][] table = new CompiledXpSource[trigCount][];
        for (int slot = 0; slot < trigCount; slot++) {
            XpSourceDefinition[] raw = snap.xpSourcesForTriggerSlot(slot);
            if (raw.length == 0) {
                table[slot] = EMPTY;
                continue;
            }
            CompiledXpSource[] bucket = new CompiledXpSource[raw.length];
            for (int i = 0; i < raw.length; i++) {
                XpSourceDefinition xs = raw[i];
                PapiSlotCollector collector = new PapiSlotCollector();
                CompileContext cctx = support.newCompileContext(null, "xp:" + xs.id(), Map.of(), collector);
                bucket[i] = new CompiledXpSource(
                        xs,
                        "xp:" + xs.id(),
                        cctx.conditions(xs.when()),
                        cctx.number(xs.xpFormula(), 0.0),
                        collector.toArray()
                );
            }
            table[slot] = bucket;
        }
        this.byTriggerSlot = table;
        this.compiledGeneration = snap.generation();
    }

    public void evaluate(Player player, PlayerSession session, WeaveRegistrySnapshot snap, int triggerSlot, TriggerPayload payload) {
        if (compiledGeneration != snap.generation()) return;
        CompiledXpSource[][] table = this.byTriggerSlot;
        if (triggerSlot < 0 || triggerSlot >= table.length) return;
        CompiledXpSource[] bucket = table[triggerSlot];
        if (bucket.length == 0) return;

        long now = System.currentTimeMillis();
        for (CompiledXpSource src : bucket) {
            XpSourceDefinition xs = src.def();
            if (xs.antiAbuse().ignorePlaced() && payload.placedBlock) continue;
            if (xs.antiAbuse().ignoreInternalBreaks() && payload.internalBreak) continue;
            if (xs.antiAbuse().ignoreSpawner() && payload.fromSpawner) continue;

            RuntimeInvocation inv = null;
            double rawXp;
            try {
                if (src.conditions().length > 0 || !src.xpFormula().isConstant()) {
                    inv = RuntimeInvocation.acquire(payload, session, snap, src.papiSlots(), services, sessionLookup);
                }
                if (src.conditions().length > 0 && !FoldRuntime.testConditions(src.conditions(), inv, payload.primaryEntity)) {
                    continue;
                }
                double countAmt = payload.countDelta;
                if (xs.count() != null) {
                    var step = session.state().batchCounters().record(src.counterBucket(), payload.countDelta, xs.count().every(), xs.count().carryRemainder());
                    if (!step.triggered()) continue;
                    countAmt = step.triggers();
                }
                if (inv != null) inv.setCountAmount(countAmt);
                rawXp = src.xpFormula().isConstant()
                        ? src.xpFormula().constantValue()
                        : src.xpFormula().eval(inv);
            } finally {
                if (inv != null) inv.release();
            }
            if (rawXp <= 0.0) continue;

            Location loc = payload.eventBlock != null ? payload.eventBlock.getLocation() : player.getLocation();
            int bx = loc.getBlockX();
            int by = loc.getBlockY();
            int bz = loc.getBlockZ();
            long chunkKey = PressureDecayTracker.chunkKey(loc.getWorld() != null ? loc.getWorld().getUID() : null, bx, bz);
            AntiAbuseSpec abuse = xs.antiAbuse();
            PressureSpec pressure = abuse.pressure();
            double filtered = antiExploit.filterXp(
                    player.getUniqueId(), xs.disciplineId().key(), rawXp, abuse.maxXpPerMinute(),
                    pressure != null ? pressure.threshold() : 0.0,
                    pressure != null ? pressure.resetAfterMs() : 0L,
                    pressure != null ? pressure.multiplier() : 1.0,
                    true, chunkKey, bx, by, bz, now);
            if (filtered > 0.001) {
                double mult = noveltyXp != null
                        ? noveltyXp.recordAndScale(player.getUniqueId(), xs.disciplineId().key(), xs.triggerEvent(), chunkKey, now)
                        : 1.0;
                progression.recordAspectActivity(player, xs.disciplineId());
                progression.grantDisciplineXp(player.getUniqueId(), xs.disciplineId(), filtered * mult);
            }
        }
    }
}

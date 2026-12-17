package com.aether.weave.plugin.fold;

import com.aether.math.MathNode;
import com.aether.runtime.stat.StatAggregator;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldIr.CompiledPred;
import com.aether.weave.engine.fold.FoldViewModels.*;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerStatsAndPulseService;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * Event-driven reactive aura and gate-driven tick pulse controller (0 tick cost for auras &amp; idle pulses).
 * Reuses open {@link FoldMetric#playerReader()} with zero metric switches and decouples from
 * {@link FoldRuntime} via {@link TriggerInvoker}.
 */
public final class ReactiveAuraManager implements AuraDirtySink {

    private final PlayerStatsAndPulseService statsAndPulse;
    private final BiPredicate<java.util.UUID, Integer> anchorExistsCheck;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<PaperFoldCompileSupport> compileSupportSupplier;
    private final Supplier<@Nullable TriggerInvoker> triggerInvokerSupplier;

    public ReactiveAuraManager(
            PlayerStatsAndPulseService statsAndPulse,
            BiPredicate<java.util.UUID, Integer> anchorExistsCheck,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<PaperFoldCompileSupport> compileSupportSupplier,
            Supplier<@Nullable TriggerInvoker> triggerInvokerSupplier
    ) {
        this.statsAndPulse = statsAndPulse;
        this.anchorExistsCheck = anchorExistsCheck;
        this.snapshotSupplier = snapshotSupplier;
        this.compileSupportSupplier = compileSupportSupplier;
        this.triggerInvokerSupplier = triggerInvokerSupplier;
    }

    public void syncAll(Player player, PlayerSession session) {
        onChannelDirty(player, session, 0xFFFF);
    }

    public void revokeAll(Player player, PlayerSession session, @Nullable CompiledPlayerBrain prevBrain) {
        if (prevBrain == null) return;
        long prevBits = session.activeAuraBits();
        if (prevBits != 0L) {
            for (ReactiveAuraEntry aura : prevBrain.reactiveAuras()) {
                int idx = aura.auraBitIndex();
                if (idx >= 0 && idx < 64 && (prevBits & (1L << idx)) != 0L) {
                    applyAuraState(player, session, aura, false);
                }
            }
            session.setActiveAuraBits(0L);
        }
        session.setActivePulseBits(0L);
    }

    @Override
    public void onChannelDirty(Player player, PlayerSession session, int dirtyMask) {
        CompiledPlayerBrain brain = session.compiled();
        if (brain == null) return;

        boolean statsOrAttrsChanged = false;
        long curAuraBits = session.activeAuraBits();
        long nextAuraBits = curAuraBits;

        for (ReactiveAuraEntry aura : brain.reactiveAuras()) {
            if (dirtyMask != 0xFFFF && (aura.dirtyChannelMask() & dirtyMask) == 0) continue;
            int idx = aura.auraBitIndex();
            if (idx < 0 || idx >= 64) continue;
            long bit = 1L << idx;
            boolean wasOn = (curAuraBits & bit) != 0L;
            boolean nowOn = evalGuards(player, session, aura.guards());
            if (nowOn != wasOn) {
                if (nowOn) nextAuraBits |= bit; else nextAuraBits &= ~bit;
                if (applyAuraState(player, session, aura, nowOn)) statsOrAttrsChanged = true;
            }
        }
        if (nextAuraBits != curAuraBits) session.setActiveAuraBits(nextAuraBits);

        long curPulseBits = session.activePulseBits();
        long nextPulseBits = curPulseBits;
        for (GatedPulseEntry pulse : brain.gatedPulses()) {
            if (dirtyMask != 0xFFFF && pulse.dirtyChannelMask() != 0 && (pulse.dirtyChannelMask() & dirtyMask) == 0) continue;
            int idx = pulse.pulseBitIndex();
            if (idx < 0 || idx >= 64) continue;
            long bit = 1L << idx;
            boolean nowOn = pulse.activationGuards().isEmpty() || evalGuards(player, session, pulse.activationGuards());
            if (nowOn) nextPulseBits |= bit; else nextPulseBits &= ~bit;
        }
        if (nextPulseBits != curPulseBits) {
            session.setActivePulseBits(nextPulseBits);
            statsAndPulse.refreshPulseDemand(player, session);
        }

        if (statsOrAttrsChanged) {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            if (snap != null) statsAndPulse.recomputeStatsAndAttributes(player, session, snap);
        }
    }

    public void tickActivePulses(Player player, PlayerSession session, WeaveRegistrySnapshot snap, long currentTick) {
        long activeBits = session.activePulseBits();
        if (activeBits == 0L) return;
        CompiledPlayerBrain brain = session.compiled();
        TriggerInvoker invoker = triggerInvokerSupplier.get();
        if (brain == null || invoker == null) return;
        for (GatedPulseEntry pulse : brain.gatedPulses()) {
            int idx = pulse.pulseBitIndex();
            if (idx < 0 || idx >= 64 || (activeBits & (1L << idx)) == 0L) continue;
            if (currentTick % pulse.intervalTicks() != 0L) continue;
            TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, "tick", null);
            try {
                invoker.execute(player, session, snap, pulse.pulseTrigger(), payload);
            } finally {
                EventSubscriptionHub.releasePayload(payload);
            }
        }
    }

    public void collectActiveAttributes(PlayerSession session, CompiledPlayerBrain brain, List<StaticAttributeDelta> out) {
        long bits = session.activeAuraBits();
        if (bits == 0L) return;
        for (ReactiveAuraEntry aura : brain.reactiveAuras()) {
            int idx = aura.auraBitIndex();
            if (idx < 0 || idx >= 64 || (bits & (1L << idx)) == 0L) continue;
            if (aura.kind() == MutationNode.AuraMutation.Kind.ATTRIBUTE) {
                out.add(new StaticAttributeDelta(aura.key(), aura.op(), aura.foldedAmount()));
            }
        }
    }

    public void collectActiveStats(PlayerSession session, CompiledPlayerBrain brain, List<StatAggregator.StatModifier> out) {
        long bits = session.activeAuraBits();
        if (bits == 0L) return;
        for (ReactiveAuraEntry aura : brain.reactiveAuras()) {
            int idx = aura.auraBitIndex();
            if (idx < 0 || idx >= 64 || (bits & (1L << idx)) == 0L) continue;
            if (aura.kind() == MutationNode.AuraMutation.Kind.STAT && aura.statSlot() >= 0) {
                out.add(new StatAggregator.StatModifier(
                        "aura:" + idx, aura.statSlot(), PlayerStatsAndPulseService.toStatOp(aura.op()), aura.foldedAmount(),
                        1, 1, StatAggregator.StackingPolicy.REFRESH, 0L
                ));
            }
        }
    }

    private boolean applyAuraState(Player player, PlayerSession session, ReactiveAuraEntry aura, boolean active) {
        return switch (aura.kind()) {
            case STAT, ATTRIBUTE -> true;
            case POTION -> {
                PaperFoldCompileSupport sup = compileSupportSupplier.get();
                Object h = sup != null ? sup.resolvePotionHandle(aura.key()) : null;
                if (h instanceof PotionEffectType pet) {
                    if (active) {
                        int amp = Math.max(0, (int) Math.round(aura.foldedAmount()));
                        player.addPotionEffect(new PotionEffect(pet, PotionEffect.INFINITE_DURATION, amp, true, false, true));
                    } else {
                        player.removePotionEffect(pet);
                    }
                }
                yield false;
            }
            case TAG -> {
                String k = aura.key();
                if ("fly".equals(k) || "allow_flight".equals(k)) {
                    if (player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE) {
                        player.setAllowFlight(active);
                        if (!active) player.setFlying(false);
                    }
                } else if ("glow".equals(k) || "glowing".equals(k)) {
                    player.setGlowing(active);
                } else if (active) {
                    session.tags().add(com.aether.runtime.tag.HierarchicalTag.of(k), 1, 1, 0L, session.currentTick(), "aura");
                } else {
                    session.tags().remove(com.aether.runtime.tag.HierarchicalTag.of(k));
                }
                yield false;
            }
        };
    }

    public boolean evalGuards(Player player, PlayerSession session, List<CompiledPred> guards) {
        for (CompiledPred p : guards) {
            if (!evalSinglePred(player, session, p)) return false;
        }
        return true;
    }

    private boolean evalSinglePred(Player player, PlayerSession session, CompiledPred pred) {
        return switch (pred) {
            case CompiledPred.BitmaskCheck bc -> {
                long w = session.bitmaskWord(bc.wordIndex());
                yield (w & bc.reqMask()) == bc.reqMask() && (w & bc.forbMask()) == 0L;
            }
            case CompiledPred.AnchorCheck ac -> anchorExistsCheck.test(player.getUniqueId(), ac.anchorSlot());
            case CompiledPred.StateCmp sc -> {
                double lhs = sc.scope() == StateDecl.Scope.PLAYER
                        ? (sc.isDouble() ? session.readPlayerDouble(sc.stateSlot()) : session.readPlayerInt(sc.stateSlot()))
                        : 0.0;
                yield compare(lhs, sc.op(), evalSimpleMath(sc.rhs()));
            }
            case CompiledPred.MetricCmp mc -> {
                double lhs = mc.metric().readForPlayer(player);
                yield compare(lhs, mc.op(), evalSimpleMath(mc.rhs()));
            }
            default -> true;
        };
    }

    private static double evalSimpleMath(MathNode node) {
        return node instanceof MathNode.LiteralNode(double v) ? v : 0.0;
    }

    private static boolean compare(double a, CompareOp op, double b) {
        return switch (op) {
            case EQ -> Math.abs(a - b) < 1e-6;
            case NEQ -> Math.abs(a - b) >= 1e-6;
            case GT -> a > b;
            case GTE -> a >= b;
            case LT -> a < b;
            case LTE -> a <= b;
        };
    }
}

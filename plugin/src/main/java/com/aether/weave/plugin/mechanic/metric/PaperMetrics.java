package com.aether.weave.plugin.mechanic.metric;

import com.aether.weave.api.fold.registry.FoldExec.MetricReader;
import com.aether.weave.api.fold.registry.FoldExec.PlayerMetricReader;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.plugin.fold.PaperContextView;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;

/**
 * Registers Paper-native zero-switch {@link FoldMetric} readers (and player-only aura readers)
 * into {@link FoldRegistry} at {@link FoldRegistry#PRIORITY_PAPER}.
 */
public final class PaperMetrics {

    private static final String OWNER = "aetherweave:paper";

    private PaperMetrics() {}

    public static void registerAll(FoldRegistry reg) {
        override(reg, "hp",
                ctx -> v(ctx).actor().getHealth(),
                p -> ((Player) p).getHealth());
        override(reg, "max_hp",
                ctx -> RuntimeInvocation.maxHp(v(ctx).actor()),
                p -> RuntimeInvocation.maxHp((Player) p));
        override(reg, "hp_pct",
                ctx -> {
                    Player a = v(ctx).actor();
                    double m = RuntimeInvocation.maxHp(a);
                    return m > 0.0 ? a.getHealth() / m : 1.0;
                },
                p -> {
                    Player a = (Player) p;
                    double m = RuntimeInvocation.maxHp(a);
                    return m > 0.0 ? a.getHealth() / m : 1.0;
                });
        override(reg, "food",
                ctx -> v(ctx).actor().getFoodLevel(),
                p -> ((Player) p).getFoodLevel());
        override(reg, "y",
                ctx -> v(ctx).actor().getLocation().getY(),
                p -> ((Player) p).getLocation().getY());

        override(reg, "event_damage", ctx -> v(ctx).payload().eventDamage, null);
        override(reg, "fall_distance", ctx -> {
            var p = v(ctx);
            return p.payload().fallDistance > 0.0 ? p.payload().fallDistance : p.actor().getFallDistance();
        }, null);
        override(reg, "player_speed", ctx -> {
            var p = v(ctx);
            return p.payload().playerSpeed > 0.0 ? p.payload().playerSpeed : p.actor().getVelocity().length();
        }, null);
        override(reg, "exp_amount", ctx -> v(ctx).payload().expAmount, null);
        override(reg, "charge_pct", ctx -> v(ctx).payload().chargePct, null);

        override(reg, "target_hp", ctx -> {
            LivingEntity t = v(ctx).currentTarget();
            return t != null ? t.getHealth() : 0.0;
        }, null);
        override(reg, "target_max_hp", ctx -> {
            LivingEntity t = v(ctx).currentTarget();
            return t != null ? RuntimeInvocation.maxHp(t) : 20.0;
        }, null);
        override(reg, "target_hp_pct", ctx -> {
            LivingEntity t = v(ctx).currentTarget();
            if (t == null) return 1.0;
            double tm = RuntimeInvocation.maxHp(t);
            return tm > 0.0 ? t.getHealth() / tm : 1.0;
        }, null);
        override(reg, "target_missing_hp", ctx -> {
            LivingEntity t = v(ctx).currentTarget();
            return t == null ? 0.0 : Math.max(0.0, RuntimeInvocation.maxHp(t) - t.getHealth());
        }, null);

        override(reg, "distance", ctx -> v(ctx).distanceToCurrentTarget(), null);
        override(reg, "target_count", ctx -> v(ctx).currentTargetCount(), null);
        override(reg, "target_index", ctx -> v(ctx).currentTargetIndex(), null);
        override(reg, "signal_arg0", ctx -> v(ctx).sigArg(0), null);
        override(reg, "signal_arg1", ctx -> v(ctx).sigArg(1), null);
        override(reg, "signal_arg2", ctx -> v(ctx).sigArg(2), null);
        override(reg, "signal_arg3", ctx -> v(ctx).sigArg(3), null);
    }

    private static void override(FoldRegistry reg, String id, MetricReader reader, PlayerMetricReader playerReader) {
        FoldMetric base = reg.metric(id);
        if (base == null) return;
        FoldMetric updated = base.withReaders(reader, playerReader);
        reg.registerMetric(updated, OWNER, FoldRegistry.PRIORITY_PAPER);
    }

    private static PaperContextView v(Object ctx) {
        return (PaperContextView) ctx;
    }
}

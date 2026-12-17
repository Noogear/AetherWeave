package com.aether.weave.api.fold;

import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

/**
 * Optional runtime gate guarding a {@link FoldRule}: cooldown/charges, resource/item costs,
 * anti-abuse filters, hit/distance/xp counters, and delivery transport (instant / projectile / zone).
 */
public record GateSpec(
        WeaveSpecs.CooldownSpec cooldown,
        WeaveSpecs.CostSpec cost,
        WeaveSpecs.AntiAbuseSpec antiAbuse,
        @Nullable WeaveSpecs.CountSpec count,
        WeaveSpecs.DeliverySpec delivery
) {
    public static final GateSpec NONE = new GateSpec(
            WeaveSpecs.CooldownSpec.NONE,
            WeaveSpecs.CostSpec.NONE,
            WeaveSpecs.AntiAbuseSpec.NONE,
            null,
            WeaveSpecs.DeliverySpec.INSTANT
    );

    public GateSpec {
        cooldown = cooldown != null ? cooldown : WeaveSpecs.CooldownSpec.NONE;
        cost = cost != null ? cost : WeaveSpecs.CostSpec.NONE;
        antiAbuse = antiAbuse != null ? antiAbuse : WeaveSpecs.AntiAbuseSpec.NONE;
        delivery = delivery != null ? delivery : WeaveSpecs.DeliverySpec.INSTANT;
    }

    public boolean isEmpty() {
        return cooldown.isEmpty()
                && cost.isEmpty()
                && antiAbuse.equals(WeaveSpecs.AntiAbuseSpec.NONE)
                && count == null
                && "instant".equals(delivery.type());
    }

    public boolean hasResourceOrCooldownGate() {
        return !cooldown.isEmpty() || !cost.isEmpty() || count != null;
    }
}

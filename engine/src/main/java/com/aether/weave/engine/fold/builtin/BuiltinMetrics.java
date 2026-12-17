package com.aether.weave.engine.fold.builtin;

import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;

import java.util.List;

/** Registers the 21 built-in numeric runtime metrics into an open {@link FoldRegistry}. */
public final class BuiltinMetrics {

    public static final int SLOT_HP = 0;
    public static final int SLOT_MAX_HP = 1;
    public static final int SLOT_HP_PCT = 2;
    public static final int SLOT_FOOD = 3;
    public static final int SLOT_Y = 4;
    public static final int SLOT_EVENT_DAMAGE = 5;
    public static final int SLOT_FALL_DISTANCE = 6;
    public static final int SLOT_PLAYER_SPEED = 7;
    public static final int SLOT_EXP_AMOUNT = 8;
    public static final int SLOT_CHARGE_PCT = 9;
    public static final int SLOT_TARGET_HP = 10;
    public static final int SLOT_TARGET_MAX_HP = 11;
    public static final int SLOT_TARGET_HP_PCT = 12;
    public static final int SLOT_TARGET_MISSING_HP = 13;
    public static final int SLOT_DISTANCE = 14;
    public static final int SLOT_TARGET_COUNT = 15;
    public static final int SLOT_TARGET_INDEX = 16;
    public static final int SLOT_SIGNAL_ARG0 = 17;
    public static final int SLOT_SIGNAL_ARG1 = 18;
    public static final int SLOT_SIGNAL_ARG2 = 19;
    public static final int SLOT_SIGNAL_ARG3 = 20;

    private BuiltinMetrics() {}

    public static void registerAll(FoldRegistry registry) {
        reg(registry, SLOT_HP, "hp", List.of("health"), "自身生命值", 4, false, true, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_MAX_HP, "max_hp", List.of("max_health"), "自身最大生命", 4, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_HP_PCT, "hp_pct", List.of("health_pct"), "自身生命比例", 4, false, true, 0.0, 1.0);
        reg(registry, SLOT_FOOD, "food", List.of(), "饱食度", 4, false, true, 0.0, 20.0);
        reg(registry, SLOT_Y, "y", List.of(), "Y 轴高度", 4, false, false, Double.NaN, Double.NaN);
        reg(registry, SLOT_EVENT_DAMAGE, "event_damage", List.of("damage"), "事件原始伤害", 4, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_FALL_DISTANCE, "fall_distance", List.of(), "坠落高度", 4, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_PLAYER_SPEED, "player_speed", List.of("vel_speed"), "自身移动速度", 4, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_EXP_AMOUNT, "exp_amount", List.of(), "事件经验值", 4, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_CHARGE_PCT, "charge_pct", List.of("bow_force"), "蓄力比例", 4, false, false, 0.0, 1.0);
        reg(registry, SLOT_TARGET_HP, "target.hp", List.of("target_hp"), "目标生命值", 5, true, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_TARGET_MAX_HP, "target.max_hp", List.of("target_max_hp"), "目标最大生命", 5, true, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_TARGET_HP_PCT, "target.hp_pct", List.of("target_hp_pct"), "目标生命比例", 5, true, false, 0.0, 1.0);
        reg(registry, SLOT_TARGET_MISSING_HP, "target.missing_hp", List.of("target_missing_hp"), "目标已损生命", 5, true, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_DISTANCE, "distance", List.of("dist"), "与目标距离", 5, true, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_TARGET_COUNT, "target.count", List.of("target_count"), "命中目标数量", 5, false, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_TARGET_INDEX, "target.index", List.of("target_index", "bounce_index"), "目标循环序号", 5, true, false, 0.0, Double.POSITIVE_INFINITY);
        reg(registry, SLOT_SIGNAL_ARG0, "signal.arg0", List.of("arg0"), "信号参数 0", 4, false, false, Double.NaN, Double.NaN);
        reg(registry, SLOT_SIGNAL_ARG1, "signal.arg1", List.of("arg1"), "信号参数 1", 4, false, false, Double.NaN, Double.NaN);
        reg(registry, SLOT_SIGNAL_ARG2, "signal.arg2", List.of("arg2"), "信号参数 2", 4, false, false, Double.NaN, Double.NaN);
        reg(registry, SLOT_SIGNAL_ARG3, "signal.arg3", List.of("arg3"), "信号参数 3", 4, false, false, Double.NaN, Double.NaN);
    }

    private static void reg(
            FoldRegistry registry,
            int headlessSlot,
            String id,
            List<String> aliases,
            String labelZh,
            int cost,
            boolean targetDependent,
            boolean eventTrackable,
            double min,
            double max
    ) {
        registry.registerMetric(new FoldMetric(
                id, aliases, labelZh, cost, targetDependent, eventTrackable, min, max,
                ctx -> ctx.readMetric(headlessSlot)
        ));
    }
}

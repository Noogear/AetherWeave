package com.aether.weave.engine.fold.builtin;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldBitmaskFact.Channel;
import com.aether.weave.api.fold.registry.FoldDeliveryType;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldEventModifier;
import com.aether.weave.api.fold.registry.FoldEventModifier.ValueKind;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldProfilePred;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldTargetSelector;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/**
 * Consolidated headless registration for built-in Fold entity checks, bitmask facts,
 * event modifiers, T1 profile predicates, target geometry selectors, and delivery transports.
 */
final class BuiltinFoldPrimitives {

    private static final FoldExec.DeliveryExecutor DIRECT_DELIVERY =
            (ctx, _, _, body, dConsts, iConsts) -> body.execute(ctx, dConsts, iConsts);

    private BuiltinFoldPrimitives() {}

    static void registerAll(FoldRegistry registry) {
        registerEntityChecks(registry);
        registerBitmaskFacts(registry);
        registerEventModifiers(registry);
        registerProfilePreds(registry);
        registerTargetSelectors(registry);
        registerDeliveries(registry);
    }

    private static void registerEntityChecks(FoldRegistry registry) {
        check(registry, 0, "is_crit", List.of("crit"), "本次暴击命中", "none", 3);
        check(registry, 1, "in_combat", List.of(), "处于战斗中", "none", 3);
        check(registry, 2, "target_is_player", List.of(), "目标是玩家", "none", 5);
        check(registry, 3, "target_is_mob", List.of(), "目标是怪物/生物", "none", 5);
        check(registry, 4, "target_burning", List.of("target_on_fire"), "目标着火中", "none", 5);
        check(registry, 5, "target_undead", List.of(), "目标是亡灵生物", "none", 5);
        check(registry, 6, "target_tag", List.of(), "目标带有标签", "tag", 8);
        check(registry, 7, "actor_tag", List.of(), "自身带有标签", "tag", 8);
        check(registry, 8, "block_is", List.of(), "方块匹配", "block", 8);
        check(registry, 9, "target_type", List.of(), "目标生物类型", "entity_type", 10);
        check(registry, 10, "biome", List.of(), "所在生物群系", "biome", 10);
    }

    private static void check(FoldRegistry registry, int headlessId, String id, List<String> aliases,
                              String labelZh, String argType, int cost) {
        FoldEntityCheck.ArgCompiler argCompiler = "none".equals(argType)
                ? FoldEntityCheck.ArgCompiler.NONE
                : (rawArg, ctx) -> ctx.compileEntityCheckArg(id, rawArg);
        registry.registerEntityCheck(new FoldEntityCheck(
                id, aliases, labelZh, argType, cost, argCompiler,
                (ctx, arg) -> ctx.checkEntity(headlessId, 0, arg)));
    }

    private static void registerBitmaskFacts(FoldRegistry registry) {
        bitmask(registry, "holding", List.of(), "主手持物品", "item", Channel.HAND, null);
        bitmask(registry, "offhand", List.of(), "副手持物品", "item", Channel.HAND, null);
        bitmask(registry, "wearing", List.of(), "穿戴装备", "item", Channel.ARMOR, null);
        bitmask(registry, "in_world", List.of("world"), "位于指定世界", "world", Channel.WORLD, "world");
        bitmask(registry, "dimension", List.of(), "位于指定维度", "dimension", Channel.WORLD, "dimension");

        bitmask(registry, "empty_hand", List.of(), "主手为空", "none", Channel.HAND, "mainhand_empty");
        bitmask(registry, "dual_wielding", List.of(), "双持物品", "none", Channel.HAND, null);
        bitmask(registry, "holding_cursed", List.of(), "手持诅咒附魔物品", "none", Channel.HAND, null);

        bitmask(registry, "sneaking", List.of(), "潜行中", "none", Channel.STANCE, null);
        bitmask(registry, "sprinting", List.of(), "疾跑中", "none", Channel.STANCE, null);
        bitmask(registry, "flying", List.of(), "飞行中", "none", Channel.STANCE, null);
        bitmask(registry, "gliding", List.of(), "鞘翅滑翔中", "none", Channel.STANCE, null);
        bitmask(registry, "swimming", List.of(), "游泳中", "none", Channel.STANCE, null);
        bitmask(registry, "blocking", List.of(), "持盾格挡中", "none", Channel.STANCE, null);

        bitmask(registry, "in_water", List.of(), "处于水中", "none", Channel.ENV, null);
        bitmask(registry, "on_ground", List.of(), "站在地面", "none", Channel.ENV, "ground_state");
        bitmask(registry, "in_air", List.of(), "处于空中", "none", Channel.ENV, "ground_state");
        bitmask(registry, "on_fire", List.of(), "自身着火", "none", Channel.ENV, null);

        bitmask(registry, "day", List.of(), "白天", "none", Channel.WORLD, "daytime");
        bitmask(registry, "night", List.of(), "夜晚", "none", Channel.WORLD, "daytime");
        bitmask(registry, "in_rain", List.of("raining"), "下雨天气", "none", Channel.WORLD, null);
        bitmask(registry, "in_storm", List.of(), "雷暴天气", "none", Channel.WORLD, null);
        bitmask(registry, "under_sky", List.of(), "露天无遮挡", "none", Channel.WORLD, null);
    }

    private static void bitmask(FoldRegistry registry, String id, List<String> aliases, String labelZh,
                                String argType, Channel channel, @Nullable String mutexGroup) {
        registry.registerBitmaskFact(new FoldBitmaskFact(
                id, aliases, labelZh, argType, channel, mutexGroup, FoldBitmaskFact.EvaluatorCompiler.ALWAYS_FALSE));
    }

    private static void registerEventModifiers(FoldRegistry registry) {
        modifier(registry, 0, "damage", List.of("event_damage"), "事件伤害倍率/修正", ValueKind.FORMULA, "mul", "1.15");
        modifier(registry, 1, "item_damage", List.of("durability"), "装备耐久消耗", ValueKind.FORMULA, "mul", "0.5");
        modifier(registry, 2, "exp", List.of("exp_mod"), "经验获取倍率", ValueKind.FORMULA, "mul", "1.2");
        modifier(registry, 3, "food", List.of("food_mod"), "饱食度变化倍率", ValueKind.FORMULA, "mul", "0.8");
        modifier(registry, 4, "anvil_cost", List.of(), "铁砧等级花费", ValueKind.FORMULA, "mul", "0.7");
        modifier(registry, 5, "anvil_max_cost", List.of(), "铁砧最高花费上限", ValueKind.FORMULA, "set", "30");
        modifier(registry, 6, "anvil_material_repair", List.of(), "铁砧材料修复加成", ValueKind.FORMULA, "add", "0.25");
        modifier(registry, 7, "lapis_refund", List.of(), "附魔青金石返还概率", ValueKind.FORMULA, "add", "0.35");
        modifier(registry, 8, "potion_duration", List.of(), "药水持续时间倍率", ValueKind.FORMULA, "mul", "1.25");
        modifier(registry, 9, "cancel", List.of("cancelled"), "取消本次事件", ValueKind.BOOLEAN, "set", "true");
        modifier(registry, 10, "prevent_death", List.of(), "抵挡致命伤害", ValueKind.BOOLEAN, "set", "true");
        modifier(registry, 11, "preserve_exp", List.of(), "死亡保留经验", ValueKind.BOOLEAN, "set", "true");
        modifier(registry, 12, "auto_smelt", List.of(), "挖掘自动熔炼", ValueKind.BOOLEAN, "set", "true");
        modifier(registry, 13, "drop_to_inventory", List.of(), "掉落物直入背包", ValueKind.BOOLEAN, "set", "true");
    }

    private static void modifier(FoldRegistry registry, int headlessId, String id, List<String> aliases,
                                 String labelZh, ValueKind valueKind, String defaultOp, String defaultValue) {
        registry.registerEventModifier(new FoldEventModifier(
                id, aliases, labelZh, valueKind, defaultOp, defaultValue,
                (ctx, opOrd, val) -> ctx.applyEventModifier(headlessId, opOrd, val)));
    }

    private static void registerProfilePreds(FoldRegistry registry) {
        registry.registerProfilePred(FoldProfilePred.metric("level", List.of("skill_level"), "技能等级",
                FoldProfilePred.ProfileInput::activeLevel));
        registry.registerProfilePred(FoldProfilePred.metric("max_level", List.of(), "技能上限等级",
                FoldProfilePred.ProfileInput::maxLevel));
        registry.registerProfilePred(FoldProfilePred.metric("master_level", List.of(), "总精通等级",
                FoldProfilePred.ProfileInput::masterLevel));
        registry.registerProfilePred(FoldProfilePred.metric("discipline_level", List.of(), "学科等级",
                FoldProfilePred.ProfileInput::disciplineLevel));
        registry.registerProfilePred(FoldProfilePred.metric("prestige", List.of(), "转生/声望阶数",
                FoldProfilePred.ProfileInput::prestige));

        registry.registerProfilePred(FoldProfilePred.flag("has_skill", List.of(), "已习得技能", "skill", (in, arg) -> {
            WeaveKey k = WeaveKey.tryParse(arg, WeaveKey.DEFAULT_NAMESPACE);
            return k != null && in.skillLevel(k) > 0;
        }));
        registry.registerProfilePred(FoldProfilePred.flag("has_permission", List.of("perm"), "拥有权限节点", "permission",
                FoldProfilePred.ProfileInput::hasPermission));
        registry.registerProfilePred(FoldProfilePred.flag("has_tag", List.of("tag"), "拥有玩家标签", "tag",
                (in, arg) -> in.hasActiveTag(arg.toLowerCase(Locale.ROOT))));
        registry.registerProfilePred(FoldProfilePred.flag("has_rune", List.of(), "已镶嵌符文", "rune", (in, arg) -> {
            WeaveKey k = WeaveKey.tryParse(arg, "augment");
            return k != null && in.hasUnlockedRune(k);
        }));
        registry.registerProfilePred(FoldProfilePred.flag("pref_flag", List.of("pref"), "启用偏好开关", "text",
                (in, arg) -> in.prefFlag(arg.toLowerCase(Locale.ROOT))));
    }

    private static void registerTargetSelectors(FoldRegistry registry) {
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "self", List.of("caster", "actor"), "Targets the skill actor", false, false,
                (_, _, _, _) -> TargetExpr.Self.INSTANCE));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "victim", List.of("target", "primary"), "Primary hit victim", false, false,
                (_, _, _, _) -> TargetExpr.Victim.INSTANCE));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "event_block", List.of("block"), "Block from the triggering block event", false, true,
                (_, _, _, _) -> TargetExpr.EventBlock.INSTANCE));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "anchor", List.of(), "Named spatial-temporal anchor point", false, false,
                (m, sc, _, _) -> new TargetExpr.AnchorPoint(m != null ? str(m, "key", "anchor") : (sc != null ? sc : "anchor"))));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "sphere", List.of("aoe", "nearby"), "Entities within a spherical radius", true, false,
                (m, _, team, excl) -> m == null ? TargetExpr.Self.INSTANCE : new TargetExpr.Sphere(
                        TargetExpr.Origin.parse(str(m, "origin", str(m, "from", "self"))),
                        str(m, "radius", "5"), team, excl, str(m, "max", "16"),
                        TargetSort.parse(str(m, "sort", "nearest")))));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "line", List.of("beam"), "Entities along a line segment or beam", true, false,
                (m, _, team, excl) -> m == null ? TargetExpr.Self.INSTANCE : new TargetExpr.Line(
                        TargetExpr.Origin.parse(str(m, "from", "self")),
                        m.child("to") != null ? TargetExpr.Origin.parse(str(m, "to", "self")) : null,
                        str(m, "length", str(m, "range", "12")), str(m, "width", "2.0"),
                        team, excl, str(m, "max", "16"))));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "cone", List.of(), "Enemies inside a horizontal forward cone", true, false,
                (m, _, team, excl) -> m == null ? TargetExpr.Self.INSTANCE : new TargetExpr.Cone(
                        TargetExpr.Origin.parse(str(m, "origin", "self")),
                        str(m, "range", "6"), str(m, "angle", "60"),
                        team, excl, str(m, "max", "16"))));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "chain", List.of(), "Jump between nearby distinct targets", true, false,
                (m, _, team, excl) -> m == null ? TargetExpr.Victim.INSTANCE : new TargetExpr.Chain(
                        TargetExpr.Origin.parse(str(m, "start", "victim")),
                        str(m, "bounces", "3"), str(m, "range", "6"), team, excl)));
        registry.registerTargetSelector(FoldTargetSelector.builtinGeometry(
                "raycast", List.of("ray"), "First living entity along actor line of sight", true, false,
                (m, _, team, excl) -> m == null ? TargetExpr.Victim.INSTANCE : new TargetExpr.Raycast(
                        str(m, "range", "16"), boolVal(m, "stop-on-block", true), team, excl)));
    }

    private static void registerDeliveries(FoldRegistry registry) {
        registry.registerDelivery(new FoldDeliveryType(
                "instant", List.of(), "Immediate target resolution",
                FoldDeliveryType.DeliveryCompiler.NOOP, DIRECT_DELIVERY));
        registry.registerDelivery(new FoldDeliveryType(
                "projectile", List.of(), "Region-stepped virtual projectile",
                (spec, _, _) -> spec, DIRECT_DELIVERY));
        registry.registerDelivery(new FoldDeliveryType(
                "zone", List.of(), "Region-scheduled persistent area zone",
                (spec, _, _) -> spec, DIRECT_DELIVERY));
        registry.registerDelivery(new FoldDeliveryType(
                "beam", List.of(), "Instant piercing raycast beam",
                (spec, _, _) -> spec, DIRECT_DELIVERY));
    }
}

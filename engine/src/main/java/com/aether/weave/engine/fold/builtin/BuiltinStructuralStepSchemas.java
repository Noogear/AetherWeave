package com.aether.weave.engine.fold.builtin;

import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldStepSchema.FieldSpec;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;

import java.util.List;

import static com.aether.weave.api.fold.registry.FoldStepSchema.*;

/**
 * Registers Studio {@link StepSpec} descriptors for non-action structural compiler steps
 * ({@code aura.*}, {@code var.*}, {@code view.*}, {@code patch.*}) in exact deterministic order.
 */
public final class BuiltinStructuralStepSchemas {

    private static final List<String> MOD_OPS = List.of("add", "sub", "mul", "set");

    private BuiltinStructuralStepSchemas() {}

    public static void registerAuraSchemas(FoldRegistry registry) {
        reg(registry, new StepSpec("aura.stat", List.of(), "aura", "被动属性光环",
                "被动属性 {key} {op} {amount}", false, false,
                map("key", "", "op", "add", "amount", "level * 2"),
                List.of(
                        req("key", "自定义属性", "stat", "", "选择 stats.yml 中定义的属性"),
                        sel("op", "运算方式", "add", MOD_OPS),
                        req("amount", "数值公式", "formula", "level * 2", "例: level * 2")
                )));
        reg(registry, new StepSpec("aura.attribute", List.of("aura.attr"), "aura", "原版属性光环",
                "原版属性 {key} {op} {amount}", false, false,
                map("key", "attack_damage", "op", "add", "amount", "level * 0.5"),
                List.of(
                        req("key", "原版属性", "attribute", "attack_damage", "如 attack_damage"),
                        sel("op", "运算方式", "add", MOD_OPS),
                        req("amount", "数值公式", "formula", "level * 0.5", "例: level * 0.5")
                )));
        reg(registry, new StepSpec("aura.potion", List.of(), "aura", "常驻药水光环",
                "常驻药水 {key} Lv.{amount}", false, false,
                map("key", "speed", "amount", "0"),
                List.of(
                        req("key", "药水类型", "potion", "speed", "原版药水 ID"),
                        opt("amount", "等级 (0=I)", "formula", "0")
                )));
        reg(registry, new StepSpec("aura.tag", List.of(), "aura", "常驻标签 / 能力光环",
                "常驻标签/能力 {key}", false, true, "glow",
                List.of(req("value", "标签或能力 (fly / glow / 自定义)", "text", "glow", "fly / glow / 自定义标签"))));
    }

    public static void registerVarSchemas(FoldRegistry registry) {
        List<FieldSpec> varFields = List.of(
                req("name", "变量名", "var_name", "base_dmg", "规则内共享变量"),
                req("expr", "表达式", "formula", "6 + level * 2", "支持全部指标与函数")
        );
        reg(registry, new StepSpec("var.set", List.of(), "var", "定义临时变量",
                "变量 {name} = {expr}", false, false, map("name", "base_dmg", "expr", "6 + level * 2"), varFields));
        reg(registry, new StepSpec("var.add", List.of(), "var", "累加临时变量",
                "变量 {name} += {expr}", false, false, map("name", "base_dmg", "expr", "4"), varFields));
        reg(registry, new StepSpec("var.mul", List.of(), "var", "倍乘临时变量",
                "变量 {name} *= {expr}", false, false, map("name", "base_dmg", "expr", "1.25"), varFields));
    }

    public static void registerViewAndPatchSchemas(FoldRegistry registry) {
        reg(registry, new StepSpec("view.name", List.of(), "view", "覆盖显示名称",
                "显示名改为 {value}", false, true, "<gold>觉醒形态",
                List.of(req("value", "MiniMessage 名称", "text", "<gold>觉醒形态", "支持 MiniMessage"))));
        reg(registry, new StepSpec("view.icon", List.of(), "view", "覆盖图标材质",
                "图标改为 {value}", false, true, "NETHER_STAR",
                List.of(req("value", "物品材质", "icon", "NETHER_STAR", "选择材质"))));
        reg(registry, new StepSpec("view.glow", List.of(), "view", "附魔发光效果",
                "图标发光 = {value}", false, true, true,
                List.of(req("value", "启用发光", "boolean", true, null))));
        reg(registry, new StepSpec("view.append_lore", List.of("view.add_lore"), "view", "追加说明行",
                "追加描述：{value}", false, true, "<gray>已解锁进阶特效",
                List.of(req("value", "追加说明", "text", "<gray>已解锁进阶特效", "支持 MiniMessage"))));
        reg(registry, new StepSpec("view.set_lore", List.of("view.lore"), "view", "覆盖说明文本",
                "覆写描述：{value}", false, true, "<gray>全新技能说明",
                List.of(req("value", "完整说明", "text", "<gray>全新技能说明", "多行可用 \\n"))));
        reg(registry, new StepSpec("view.add_tag", List.of("view.tag"), "view", "附加展示标签",
                "附加展示标签 {value}", false, true, "awakened",
                List.of(req("value", "标签文本", "text", "awakened", "例: awakened"))));
        reg(registry, new StepSpec("view.actionbar_hint", List.of(), "view", "动作栏提示",
                "动作栏提示：{value}", false, true, "<aqua>蓄力就绪",
                List.of(req("value", "提示文案", "text", "<aqua>蓄力就绪", "MiniMessage"))));

        patchScalar(registry, "patch.damage_mult", List.of("patch.damage_multiplier"), "伤害倍率补丁", "所有伤害 × {value}", 1.25);
        patchScalar(registry, "patch.cooldown_mult", List.of("patch.cooldown_multiplier"), "冷却倍率补丁", "冷却时间 × {value}", 0.8);
        patchScalar(registry, "patch.cost_mult", List.of("patch.cost_multiplier"), "消耗倍率补丁", "资源消耗 × {value}", 0.85);
        patchScalar(registry, "patch.radius_mult", List.of("patch.radius_multiplier"), "范围倍率补丁", "技能范围 × {value}", 1.3);
        patchScalar(registry, "patch.duration_mult", List.of("patch.duration_multiplier"), "时长倍率补丁", "持续时间 × {value}", 1.25);
        patchScalar(registry, "patch.charge_bonus", List.of(), "充能层数补丁", "最大充能 +{value}", 1);
        patchScalar(registry, "patch.split_projectile", List.of("patch.split"), "投射物分裂补丁", "额外分裂 {value} 发投射物", 2);
        patchScalar(registry, "patch.pierce", List.of(), "穿透补丁", "额外穿透 {value} 个目标", 1);
        patchScalar(registry, "patch.chain_entities", List.of("patch.chain"), "连锁弹射补丁", "额外弹射 {value} 个目标", 2);
        reg(registry, new StepSpec("patch.homing", List.of(), "patch", "自动追踪补丁", "启用投射物追踪", true, true, true,
                List.of(req("value", "启用追踪", "boolean", true, null))));
        reg(registry, new StepSpec("patch.expand_aoe", List.of(), "patch", "单体转范围补丁", "扩展为范围命中", true, true, true,
                List.of(req("value", "启用范围扩展", "boolean", true, null))));
        reg(registry, new StepSpec("patch.convert_damage_type", List.of("patch.convert_element"), "patch", "伤害属性转化补丁",
                "将 {ratio} 比例伤害转化为 {element}", true, false,
                map("element", "fire", "ratio", 0.5),
                List.of(
                        req("element", "目标属性", "damage_type", "fire", "选择伤害类型"),
                        req("ratio", "转化比例 (0~1)", "number", 0.5, "0.0 ~ 1.0")
                )));
        reg(registry, new StepSpec("patch.echo_recast", List.of("patch.echo"), "patch", "延时回响重放补丁",
                "延迟 {delay} 后以 {power} 倍威力回响重放", true, false,
                map("delay", "6t", "power", 0.45),
                List.of(
                        req("delay", "延迟时间", "duration", "6t", "例: 6t / 0.5s"),
                        req("power", "回响威力倍率", "number", 0.45, "例: 0.45")
                )));
    }

    private static void patchScalar(FoldRegistry registry, String key, List<String> aliases, String labelZh, String tpl, double defVal) {
        reg(registry, new StepSpec(key, aliases, "patch", labelZh, tpl, true, true, defVal,
                List.of(req("value", "数值", "number", defVal, String.valueOf(defVal)))));
    }

    private static void reg(FoldRegistry registry, StepSpec spec) {
        registry.registerStepSchema(spec, "aetherweave", FoldRegistry.PRIORITY_HEADLESS);
    }
}

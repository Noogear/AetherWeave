package com.aether.weave.engine.fold.builtin;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathFunction;
import com.aether.math.MathNode;
import com.aether.math.MathSimplifier;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;
import com.aether.weave.engine.fold.FoldFormulaBinder;
import org.jetbrains.annotations.Nullable;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.List;
import java.util.function.Function;

import static com.aether.weave.api.fold.registry.FoldStepSchema.*;
import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;
import static java.lang.constant.ConstantDescs.*;

/**
 * Registers the 5 core combat {@link FoldActionType}s: {@code damage}, {@code potion}, {@code heal},
 * {@code shield}, and {@code ignite} — each self-owning YAML parsing, Studio schema, Loom patching,
 * Pass 8 algebraic fusion, and zero-allocation condy execution.
 */
public final class BuiltinCombatActions {

    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    private static final MethodTypeDesc MTD_DEAL_DMG =
            MethodTypeDesc.of(CD_void, CD_int, CD_int, CD_int, CD_int, CD_double, CD_double, CD_int);

    /** Metadata carried on lowered {@code damage} actions for Tier-A fusion and Tier-B staging. */
    public record DamageMeta(int primaryElemSlot, int secondaryElemSlot, double convertRatio, int moduleSlot, boolean staged) {
        public DamageMeta asStaged() {
            return staged ? this : new DamageMeta(primaryElemSlot, secondaryElemSlot, convertRatio, moduleSlot, true);
        }
    }

    private static final FoldExec.ActionExec1O2I POTION_EXEC = FoldRuntimeContext::applyPotion;
    private static final FoldExec.ActionExec1D HEAL_EXEC = FoldRuntimeContext::heal;
    private static final FoldExec.ActionExec1D1I SHIELD_EXEC = FoldRuntimeContext::shield;
    private static final FoldExec.ActionExec1I IGNITE_EXEC = FoldRuntimeContext::ignite;

    private static final ExecBinding DAMAGE_BINDING = new ExecBinding.CustomEmit(
            (helper, bufSlot, inLoop, dArgs, _, _, meta) -> {
                DamageMeta dm = (DamageMeta) meta;
                helper.code().aload(helper.ctxSlot()).loadConstant(bufSlot);
                helper.emitEntityIdx(inLoop);
                helper.code().loadConstant(dm.primaryElemSlot())
                        .loadConstant(dm.secondaryElemSlot())
                        .loadConstant(dm.convertRatio());
                helper.emitMathDouble(dArgs[0]);
                helper.code().loadConstant(dm.moduleSlot());
                helper.code().invokeinterface(CD_CTX, dm.staged() ? "stageDamage" : "dealDamageDirect", MTD_DEAL_DMG);
            },
            (ctx, buf, idx, dVals, _, _, meta) -> {
                DamageMeta dm = (DamageMeta) meta;
                if (dVals[0] > 0.0) {
                    ctx.dealDamageDirect(buf, idx, dm.primaryElemSlot(), dm.secondaryElemSlot(),
                            dm.convertRatio(), dVals[0], dm.moduleSlot());
                }
            }
    );

    private BuiltinCombatActions() {}

    public static void registerAll(FoldRegistry registry) {
        registry.registerAction(new DealDamageType());
        registry.registerAction(new ApplyPotionType());
        registry.registerAction(new HealType());
        registry.registerAction(new ShieldType());
        registry.registerAction(new IgniteType());
    }

    public static final class DealDamageType implements FoldActionType<MutationNode.DealDamage> {
        private static final StepSpec STEP = new StepSpec(
                "damage", List.of("deal_damage"), "combat", "造成伤害",
                "对{target}造成 {amount} 点{element}伤害", false, false,
                map("target", "victim", "element", "physical", "amount", "4 + level * 1.5"),
                List.of(
                        req("amount", "伤害公式", "formula", "4 + level * 1.5", "例: 4 + level * 1.5"),
                        opt("element", "伤害属性", "damage_type", "physical"),
                        opt("target", "目标", "target", "victim"),
                        adv("secondary-element", "转化副属性", "damage_type", null),
                        adv("convert-ratio", "属性转化比例", "number", 0.0)
                ));

        @Override public String id() { return "damage"; }
        @Override public List<String> aliases() { return List.of("deal_damage"); }
        @Override public boolean isCombatAction() { return true; }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.DealDamage parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                             @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            return m != null
                    ? new MutationNode.DealDamage(targets.apply(m.child("target")),
                            str(m, "element", str(m, "type", "physical")),
                            str(m, "secondary-element", null), doubleVal(m, "convert-ratio", 0.0),
                            str(m, "amount", str(m, "value", "0")))
                    : new MutationNode.DealDamage(TargetExpr.Victim.INSTANCE, "physical", null, 0.0, sc != null ? sc : "0");
        }

        @Override
        public MutationNode.DealDamage patch(MutationNode.DealDamage d, LoomPatchContext p) {
            String amt = p.scaleExpr(d.amountExpr(), p.damageMult());
            TargetExpr target = p.patchTarget(d.target());
            String primary = d.element();
            String secondary = d.secondaryElement();
            double ratio = d.convertRatio();
            if (p.convertDamageType() != null) {
                if (p.convertRatio() >= 0.999) { primary = p.convertDamageType(); secondary = null; ratio = 0.0; }
                else { secondary = p.convertDamageType(); ratio = p.convertRatio(); }
            }
            return new MutationNode.DealDamage(target, primary, secondary, ratio, amt);
        }

        @Override
        public void collectClusterFeatures(MutationNode.DealDamage d, ClusterFeatureSink sink) {
            sink.addQuery(d.target().queryKey());
            sink.addFeature("D:" + d.target().queryKey() + "|" + d.element());
            sink.addVarHints(d.amountExpr());
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.DealDamage d, ActionLowerContext ctx) {
            MathNode amt = ctx.bindNumber(d.amountExpr(), 0.0);
            if (amt instanceof MathNode.LiteralNode(double v) && v <= 0.0) {
                ctx.markDeadStoreEliminated();
                return null;
            }
            int buf = ctx.resolveTargetBuf(d.target());
            int pElem = ctx.compileContext().damageTypeSlot(d.element());
            int sElem = d.secondaryElement() != null ? ctx.compileContext().damageTypeSlot(d.secondaryElement()) : -1;
            boolean inLoop = d.target().isSpatialQuery();
            String fusionKey = "dmg|" + buf + "|" + inLoop + "|" + pElem + "|" + sElem
                    + "|" + Double.doubleToLongBits(d.convertRatio()) + "|" + ctx.moduleSlot();
            return new LoweredActionSpec(this, buf, inLoop, false, false,
                    new MathNode[]{amt}, EMPTY_MATH, EMPTY_OBJECTS, EMPTY_STRINGS,
                    DAMAGE_BINDING, fusionKey, new DamageMeta(pElem, sElem, d.convertRatio(), ctx.moduleSlot(), false));
        }

        @Override
        public LoweredActionSpec tryFuse(LoweredActionSpec prev, LoweredActionSpec cur) {
            MathNode merged = FoldFormulaBinder.combineAdd(prev.dArgs()[0], cur.dArgs()[0]);
            return prev.withArgs(new MathNode[]{merged}, prev.iArgs());
        }
    }

    public static final class ApplyPotionType implements FoldActionType<MutationNode.ApplyPotion> {
        private static final StepSpec STEP = new StepSpec(
                "potion", List.of("apply_potion"), "combat", "施加药水效果",
                "为{target}施加 {type} Lv.{amp}（持续 {duration}）", false, false,
                map("target", "victim", "type", "slowness", "amp", "0", "duration", "3s"),
                List.of(
                        req("type", "药水类型", "potion", "slowness", "原版药水 ID"),
                        opt("amp", "效果等级 (0=I)", "formula", "0"),
                        opt("duration", "持续时间", "duration", "3s"),
                        opt("target", "目标", "target", "victim")
                ));
        private final ExecBinding binding;

        public ApplyPotionType() { this(POTION_EXEC); }
        public ApplyPotionType(FoldExec.ActionExec1O2I exec) { this.binding = new ExecBinding.Exec1O2I(exec); }

        @Override public String id() { return "potion"; }
        @Override public List<String> aliases() { return List.of("apply_potion"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.ApplyPotion parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                              @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m != null) {
                return new MutationNode.ApplyPotion(targets.apply(m.child("target")),
                        str(m, "type", str(m, "potion", "speed")),
                        str(m, "amp", str(m, "amplifier", "0")), str(m, "duration", "3s"));
            }
            if (sc == null || sc.isBlank()) return new MutationNode.ApplyPotion(TargetExpr.Self.INSTANCE, "speed", "0", "3s");
            String[] parts = sc.trim().split("\\s+");
            return new MutationNode.ApplyPotion(TargetExpr.Victim.INSTANCE, parts[0],
                    parts.length >= 2 ? parts[1] : "0", parts.length >= 3 ? parts[2] : "3s");
        }

        @Override
        public MutationNode.ApplyPotion patch(MutationNode.ApplyPotion p, LoomPatchContext patch) {
            return new MutationNode.ApplyPotion(patch.patchTarget(p.target()), p.potionType(),
                    p.amplifierExpr(), patch.scaleExpr(p.durationExpr(), patch.durationMult()));
        }

        @Override
        public void collectClusterFeatures(MutationNode.ApplyPotion p, ClusterFeatureSink sink) {
            sink.addQuery(p.target().queryKey());
            sink.addFeature("POT:" + p.target().queryKey() + "|" + p.potionType());
        }

        @Override
        public LoweredActionSpec lower(MutationNode.ApplyPotion p, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(p.target());
            MathNode amp = ctx.bindNumber(p.amplifierExpr(), 0.0);
            MathNode dur = ctx.bindDurationTicks(p.durationExpr(), 60.0);
            Object handle = ctx.compileContext().resolvePotionHandle(p.potionType());
            boolean inLoop = p.target().isSpatialQuery();
            return new LoweredActionSpec(this, buf, inLoop, false, false,
                    EMPTY_MATH, new MathNode[]{amp, dur}, new Object[]{handle}, new String[]{"pot:" + p.potionType()},
                    binding, "pot|" + buf + "|" + inLoop + "|" + p.potionType(), p.potionType());
        }

        @Override
        public LoweredActionSpec tryFuse(LoweredActionSpec prev, LoweredActionSpec cur) {
            MathNode maxAmp = MathSimplifier.canonicalize(
                    new MathNode.FunctionNode(MathFunction.MAX, List.of(prev.iArgs()[0], cur.iArgs()[0])), true);
            MathNode maxDur = MathSimplifier.canonicalize(
                    new MathNode.FunctionNode(MathFunction.MAX, List.of(prev.iArgs()[1], cur.iArgs()[1])), true);
            return prev.withArgs(prev.dArgs(), new MathNode[]{maxAmp, maxDur});
        }
    }

    public static final class HealType implements FoldActionType<MutationNode.Heal> {
        private static final StepSpec STEP = new StepSpec(
                "heal", List.of(), "combat", "恢复生命值",
                "为{target}恢复 {amount} 点生命", false, false,
                map("target", "self", "amount", "2 + level * 0.5"),
                List.of(
                        req("amount", "治疗公式", "formula", "2 + level * 0.5", "例: 2 + level * 0.5"),
                        opt("target", "目标", "target", "self")
                ));
        private final ExecBinding binding;

        public HealType() { this(HEAL_EXEC); }
        public HealType(FoldExec.ActionExec1D exec) { this.binding = new ExecBinding.Exec1D(exec); }

        @Override public String id() { return "heal"; }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.Heal parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                       @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            return m != null
                    ? new MutationNode.Heal(targets.apply(m.child("target")), str(m, "amount", str(m, "value", "0")))
                    : new MutationNode.Heal(TargetExpr.Self.INSTANCE, sc != null ? sc : "0");
        }

        @Override
        public MutationNode.Heal patch(MutationNode.Heal h, LoomPatchContext patch) {
            return new MutationNode.Heal(patch.patchTarget(h.target()), patch.scaleExpr(h.amountExpr(), patch.damageMult()));
        }

        @Override
        public void collectClusterFeatures(MutationNode.Heal h, ClusterFeatureSink sink) {
            sink.addQuery(h.target().queryKey());
            sink.addVarHints(h.amountExpr());
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.Heal h, ActionLowerContext ctx) {
            MathNode amt = ctx.bindNumber(h.amountExpr(), 0.0);
            if (amt instanceof MathNode.LiteralNode(double v) && v <= 0.0) {
                ctx.markDeadStoreEliminated();
                return null;
            }
            int buf = ctx.resolveTargetBuf(h.target());
            boolean inLoop = h.target().isSpatialQuery();
            return new LoweredActionSpec(this, buf, inLoop, false, false,
                    new MathNode[]{amt}, EMPTY_MATH, EMPTY_OBJECTS, EMPTY_STRINGS,
                    binding, "heal|" + buf + "|" + inLoop, null);
        }

        @Override
        public LoweredActionSpec tryFuse(LoweredActionSpec prev, LoweredActionSpec cur) {
            return prev.withArgs(new MathNode[]{FoldFormulaBinder.combineAdd(prev.dArgs()[0], cur.dArgs()[0])}, prev.iArgs());
        }
    }

    public static final class ShieldType implements FoldActionType<MutationNode.Shield> {
        private static final StepSpec STEP = new StepSpec(
                "shield", List.of(), "combat", "施加护盾",
                "为{target}提供 {amount} 点护盾（持续 {duration}）", false, false,
                map("target", "self", "amount", "4 + level", "duration", "8s"),
                List.of(
                        req("amount", "护盾量公式", "formula", "4 + level", "例: 4 + level"),
                        opt("duration", "持续时间", "duration", "8s"),
                        opt("target", "目标", "target", "self")
                ));
        private final ExecBinding binding;

        public ShieldType() { this(SHIELD_EXEC); }
        public ShieldType(FoldExec.ActionExec1D1I exec) { this.binding = new ExecBinding.Exec1D1I(exec); }

        @Override public String id() { return "shield"; }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.Shield parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                         @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            return m != null
                    ? new MutationNode.Shield(targets.apply(m.child("target")),
                            str(m, "amount", str(m, "value", "0")), str(m, "duration", "10s"))
                    : new MutationNode.Shield(TargetExpr.Self.INSTANCE, sc != null ? sc : "0", "10s");
        }

        @Override
        public MutationNode.Shield patch(MutationNode.Shield sh, LoomPatchContext patch) {
            String dur = sh.durationExpr() != null ? patch.scaleExpr(sh.durationExpr(), patch.durationMult()) : null;
            return new MutationNode.Shield(patch.patchTarget(sh.target()), patch.scaleExpr(sh.amountExpr(), patch.damageMult()), dur);
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.Shield sh, ActionLowerContext ctx) {
            MathNode amt = ctx.bindNumber(sh.amountExpr(), 0.0);
            if (amt instanceof MathNode.LiteralNode(double v) && v <= 0.0) {
                ctx.markDeadStoreEliminated();
                return null;
            }
            MathNode dur = ctx.bindDurationTicks(sh.durationExpr(), 200.0);
            int buf = ctx.resolveTargetBuf(sh.target());
            return new LoweredActionSpec(this, buf, sh.target().isSpatialQuery(), false, false,
                    new MathNode[]{amt}, new MathNode[]{dur}, EMPTY_OBJECTS, EMPTY_STRINGS, binding, null, null);
        }
    }

    public static final class IgniteType implements FoldActionType<MutationNode.Ignite> {
        private static final StepSpec STEP = new StepSpec(
                "ignite", List.of("burn"), "combat", "点燃目标",
                "点燃{target}，持续 {duration}", false, false,
                map("target", "victim", "duration", "3s"),
                List.of(
                        req("duration", "燃烧时长", "duration", "3s", "例: 3s"),
                        opt("target", "目标", "target", "victim")
                ));
        private final ExecBinding binding;

        public IgniteType() { this(IGNITE_EXEC); }
        public IgniteType(FoldExec.ActionExec1I exec) { this.binding = new ExecBinding.Exec1I(exec); }

        @Override public String id() { return "ignite"; }
        @Override public List<String> aliases() { return List.of("burn"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.Ignite parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                         @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            return m != null
                    ? new MutationNode.Ignite(targets.apply(m.child("target")), str(m, "duration", "3s"))
                    : new MutationNode.Ignite(TargetExpr.Victim.INSTANCE, sc != null ? sc : "3s");
        }

        @Override
        public MutationNode.Ignite patch(MutationNode.Ignite ig, LoomPatchContext patch) {
            return new MutationNode.Ignite(patch.patchTarget(ig.target()), patch.scaleExpr(ig.durationExpr(), patch.durationMult()));
        }

        @Override
        public LoweredActionSpec lower(MutationNode.Ignite ig, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(ig.target());
            MathNode dur = ctx.bindDurationTicks(ig.durationExpr(), 60.0);
            boolean inLoop = ig.target().isSpatialQuery();
            return new LoweredActionSpec(this, buf, inLoop, false, false,
                    EMPTY_MATH, new MathNode[]{dur}, EMPTY_OBJECTS, EMPTY_STRINGS,
                    binding, "ign|" + buf + "|" + inLoop, null);
        }

        @Override
        public LoweredActionSpec tryFuse(LoweredActionSpec prev, LoweredActionSpec cur) {
            MathNode maxDur = MathSimplifier.canonicalize(
                    new MathNode.FunctionNode(MathFunction.MAX, List.of(prev.iArgs()[0], cur.iArgs()[0])), true);
            return prev.withArgs(prev.dArgs(), new MathNode[]{maxDur});
        }
    }
}

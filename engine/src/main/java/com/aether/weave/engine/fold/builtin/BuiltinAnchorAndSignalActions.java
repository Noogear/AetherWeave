package com.aether.weave.engine.fold.builtin;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.MutationNode.AnchorOp;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldEventModifier;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;
import org.jetbrains.annotations.Nullable;

import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.aether.weave.api.fold.registry.FoldStepSchema.*;
import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;
import static java.lang.constant.ConstantDescs.*;

/**
 * Registers anchor lifecycle ({@code anchor.spawn/clear/swap/teleport}), signal emission ({@code emit}),
 * event modifier ({@code event_modifier}), atomic effect ({@code __atomic_effect}), and Tier-3 module
 * ({@code module}) {@link FoldActionType}s.
 */
public final class BuiltinAnchorAndSignalActions {

    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    private static final MethodTypeDesc MTD_BOOL_NOARG = MethodTypeDesc.of(CD_boolean);
    private static final MethodTypeDesc MTD_EMIT_SIGNAL = MethodTypeDesc.of(CD_void, CD_int, CD_double, CD_double, CD_double, CD_double);

    public record AnchorSpawnMeta(int anchorSlot, int originKind, int originAnchorSlot) {}

    private static final FoldExec.ActionExec1O1D1I ANCHOR_SPAWN_EXEC = (ctx, _, _, metaObj, tauntRadius, ttlTicks) -> {
        AnchorSpawnMeta m = (AnchorSpawnMeta) metaObj;
        ctx.spawnAnchor(m.anchorSlot(), m.originKind(), m.originAnchorSlot(), ttlTicks, tauntRadius);
    };
    private static final FoldExec.ActionExec1I ANCHOR_CLEAR_EXEC = (ctx, _, _, slot) -> ctx.clearAnchor(slot);
    private static final FoldExec.ActionExec1I ANCHOR_SWAP_EXEC = (ctx, _, _, slot) -> ctx.swapWithAnchor(slot);
    private static final FoldExec.ActionExec1I ANCHOR_TP_EXEC = (ctx, _, _, slot) -> ctx.teleportToAnchor(slot);
    private static final FoldExec.ActionExec1O ATOMIC_EXEC = (ctx, buf, _, compiled) -> ctx.invokeAtomicEffect(buf, compiled);

    private static final ExecBinding SIGNAL_BINDING = new ExecBinding.CustomEmit(
            (h, _, _, dArgs, _, _, metaObj) -> {
                Label skip = h.code().newLabel();
                h.code().aload(h.ctxSlot()).invokeinterface(CD_CTX, "checkBudget", MTD_BOOL_NOARG).ifeq(skip);
                h.code().aload(h.ctxSlot()).loadConstant((Integer) metaObj);
                h.emitMathDouble(dArgs[0]);
                h.emitMathDouble(dArgs[1]);
                h.emitMathDouble(dArgs[2]);
                h.emitMathDouble(dArgs[3]);
                h.code().invokeinterface(CD_CTX, "emitSignal", MTD_EMIT_SIGNAL);
                h.code().labelBinding(skip);
            },
            (ctx, _, _, dVals, _, _, metaObj) -> {
                if (ctx.checkBudget()) ctx.emitSignal((Integer) metaObj, dVals[0], dVals[1], dVals[2], dVals[3]);
            }
    );

    private BuiltinAnchorAndSignalActions() {}

    public static void registerAnchorAndSignal(FoldRegistry registry) {
        registry.registerAction(new AnchorActionType(AnchorOp.Action.SPAWN, "anchor.spawn", List.of(),
                new StepSpec("anchor.spawn", List.of(), "anchor", "生成空间锚点",
                        "在{at}生成锚点 {key}（存活 {ttl}）", false, false,
                        map("key", "shadow", "at", "self", "ttl", "8s", "taunt-radius", "0"),
                        List.of(
                                req("key", "锚点名", "anchor_key", "shadow", "已声明的锚点名"),
                                opt("at", "生成位置", "target", "self"),
                                opt("ttl", "存活时长", "duration", "8s"),
                                adv("taunt-radius", "嘲讽半径", "formula", "0")
                        ))));
        registry.registerAction(new AnchorActionType(AnchorOp.Action.CLEAR, "anchor.clear", List.of("anchor.despawn"),
                new StepSpec("anchor.clear", List.of("anchor.despawn"), "anchor", "销毁锚点",
                        "销毁锚点 {value}", false, true, "shadow",
                        List.of(req("value", "锚点名", "anchor_key", "shadow", "已声明的锚点名")))));
        registry.registerAction(new AnchorActionType(AnchorOp.Action.SWAP_SELF, "anchor.swap", List.of("anchor.swap_self"),
                new StepSpec("anchor.swap", List.of("anchor.swap_self"), "anchor", "与锚点换位",
                        "与锚点 {value} 互换位置", false, true, "shadow",
                        List.of(req("value", "锚点名", "anchor_key", "shadow", "已声明的锚点名")))));
        registry.registerAction(new AnchorActionType(AnchorOp.Action.TELEPORT_SELF, "anchor.teleport", List.of("anchor.teleport_self"),
                new StepSpec("anchor.teleport", List.of("anchor.teleport_self"), "anchor", "瞬移至锚点",
                        "瞬移到锚点 {value}", false, true, "shadow",
                        List.of(req("value", "锚点名", "anchor_key", "shadow", "已声明的锚点名")))));
        registry.registerAction(new EmitSignalType());
    }

    public static void registerModuleAndFallbacks(FoldRegistry registry) {
        registry.registerAction(new AtomicModuleType());
        registry.registerAction(new EventModifierType());
        registry.registerAction(new AtomicEffectType());
    }

    private static final class AnchorActionType implements FoldActionType<AnchorOp> {
        private final AnchorOp.Action action;
        private final String id;
        private final List<String> aliases;
        private final StepSpec step;

        private AnchorActionType(AnchorOp.Action action, String id, List<String> aliases, StepSpec step) {
            this.action = action;
            this.id = id;
            this.aliases = aliases;
            this.step = step;
        }

        @Override public String id() { return id; }
        @Override public List<String> aliases() { return aliases; }
        @Override public StepSpec stepSchema() { return step; }

        @Override
        public @Nullable AnchorOp parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                        @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m != null) {
                return new AnchorOp(str(m, "key", "anchor"), action,
                        m.child("at") != null ? targets.apply(m.child("at")) : null,
                        str(m, "ttl", str(m, "duration", null)), str(m, "taunt-radius", null));
            }
            return sc != null ? new AnchorOp(sc, action, null, null, null) : null;
        }

        @Override
        public void collectSlots(AnchorOp an, SlotCollector collector) {
            collector.addAnchor(an.anchorKey());
        }

        @Override
        public AnchorOp patch(AnchorOp an, LoomPatchContext patch) {
            String ttl = an.ttlExpr() != null ? patch.scaleExpr(an.ttlExpr(), patch.durationMult()) : null;
            String taunt = an.tauntRadiusExpr() != null ? patch.scaleExpr(an.tauntRadiusExpr(), patch.radiusMult()) : null;
            return new AnchorOp(an.anchorKey(), an.action(), an.at(), ttl, taunt);
        }

        @Override
        public @Nullable LoweredActionSpec lower(AnchorOp an, ActionLowerContext ctx) {
            int slot = ctx.compileContext().anchorSlot(an.anchorKey());
            if (slot < 0) return null;
            ctx.invalidateActiveQueries();
            if (an.action() == AnchorOp.Action.SPAWN) {
                TargetExpr.Origin origin = (an.at() instanceof TargetExpr.Victim) ? TargetExpr.Origin.Victim.INSTANCE
                        : (an.at() instanceof TargetExpr.AnchorPoint ap) ? new TargetExpr.Origin.NamedAnchor(ap.anchorKey())
                        : TargetExpr.Origin.Self.INSTANCE;
                MathNode ttl = ctx.bindDurationTicks(an.ttlExpr(), 120.0);
                MathNode taunt = ctx.bindNumber(an.tauntRadiusExpr(), 0.0);
                AnchorSpawnMeta meta = new AnchorSpawnMeta(slot, ctx.originKind(origin), ctx.originAnchorSlot(origin));
                return new LoweredActionSpec(this, -1, false, true, true,
                        new MathNode[]{taunt}, new MathNode[]{ttl},
                        new Object[]{meta}, new String[]{"ancSpawn:" + slot + ":" + meta.originKind() + ":" + meta.originAnchorSlot()},
                        new ExecBinding.Exec1O1D1I(ANCHOR_SPAWN_EXEC), null, meta);
            }
            FoldExec.ActionExec1I exec = switch (an.action()) {
                case CLEAR -> ANCHOR_CLEAR_EXEC;
                case SWAP_SELF -> ANCHOR_SWAP_EXEC;
                default -> ANCHOR_TP_EXEC;
            };
            return new LoweredActionSpec(this, -1, false, true, true,
                    EMPTY_MATH, new MathNode[]{new MathNode.LiteralNode(slot)},
                    EMPTY_OBJECTS, EMPTY_STRINGS, new ExecBinding.Exec1I(exec), null, null);
        }
    }

    private static final class EmitSignalType implements FoldActionType<MutationNode.EmitSignal> {
        private static final StepSpec STEP = new StepSpec(
                "emit", List.of("emit_signal", "signal"), "signal", "发射内部信号",
                "发射信号 {signal}", false, false,
                map("signal", "combo_finisher", "fields", Map.of()),
                List.of(
                        req("signal", "信号名", "text", "combo_finisher", "供其他规则 on: signal(...) 订阅"),
                        adv("fields", "附带参数 (arg0~3)", "kv_formula", Map.of())
                ));

        @Override public String id() { return "emit"; }
        @Override public List<String> aliases() { return List.of("emit_signal", "signal"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public @Nullable MutationNode.EmitSignal parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                                       @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m == null) return sc != null ? new MutationNode.EmitSignal(sc, Map.of()) : null;
            String sigKey = str(m, "signal", str(m, "key", "signal"));
            Map<String, String> fields = new LinkedHashMap<>();
            if (m.child("fields") instanceof ConfigNode.MapNode fm) {
                for (var fe : fm.entries().values()) {
                    String fs = rawScalarStr(fe.value());
                    if (fs != null) fields.put(fe.key(), fs);
                }
            }
            return new MutationNode.EmitSignal(sigKey, fields);
        }

        @Override
        public void collectSlots(MutationNode.EmitSignal sig, SlotCollector collector) {
            collector.addSignal(sig.signalKey());
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.EmitSignal sig, ActionLowerContext ctx) {
            int slot = ctx.compileContext().signalSlot(sig.signalKey());
            if (slot < 0) return null;
            List<String> keys = new ArrayList<>(sig.fields().keySet());
            MathNode a0 = keys.size() > 0 ? ctx.bindNumber(sig.fields().get(keys.get(0)), 0.0) : new MathNode.LiteralNode(0.0);
            MathNode a1 = keys.size() > 1 ? ctx.bindNumber(sig.fields().get(keys.get(1)), 0.0) : new MathNode.LiteralNode(0.0);
            MathNode a2 = keys.size() > 2 ? ctx.bindNumber(sig.fields().get(keys.get(2)), 0.0) : new MathNode.LiteralNode(0.0);
            MathNode a3 = keys.size() > 3 ? ctx.bindNumber(sig.fields().get(keys.get(3)), 0.0) : new MathNode.LiteralNode(0.0);
            ctx.invalidateActiveQueries();
            return new LoweredActionSpec(this, -1, false, true, false,
                    new MathNode[]{a0, a1, a2, a3}, EMPTY_MATH, EMPTY_OBJECTS, EMPTY_STRINGS,
                    SIGNAL_BINDING, null, slot);
        }
    }

    private static final class EventModifierType implements FoldActionType<MutationNode.EventModifier> {
        @Override public String id() { return "event_modifier"; }

        @Override
        public @Nullable MutationNode.EventModifier parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                                          @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            return null;
        }

        @Override
        public void collectClusterFeatures(MutationNode.EventModifier em, ClusterFeatureSink sink) {
            sink.addVarHints(em.valueExpr());
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.EventModifier em, ActionLowerContext ctx) {
            FoldEventModifier mod = ctx.registry().eventModifier(em.field());
            if (mod == null) return null;
            MathNode val = ctx.bindNumber(em.valueExpr(), 0.0);
            return new LoweredActionSpec(this, -1, false, false, false,
                    new MathNode[]{val}, new MathNode[]{new MathNode.LiteralNode(em.op().ordinal())},
                    EMPTY_OBJECTS, EMPTY_STRINGS, new ExecBinding.EventMod(mod.applier()), null, mod.id());
        }
    }

    private static final class AtomicEffectType implements FoldActionType<MutationNode.AtomicEffect> {
        @Override public String id() { return "__atomic_effect"; }
        @Override public boolean isCombatAction() { return true; }

        @Override
        public MutationNode.AtomicEffect parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                               @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            TargetExpr target = m != null && m.child("target") != null ? targets.apply(m.child("target")) : null;
            Map<String, Object> params = m != null ? toRawMap(m) : (sc != null ? Map.of("value", sc) : Map.of());
            return new MutationNode.AtomicEffect(key, target, params, com.aether.weave.api.fold.AlgebraicLaw.ORDERED_BARRIER);
        }

        @Override
        public LoweredActionSpec lower(MutationNode.AtomicEffect ae, ActionLowerContext ctx) {
            TargetExpr t = ae.target() != null ? ae.target() : TargetExpr.Self.INSTANCE;
            int buf = ctx.resolveTargetBuf(t);
            Object handle = ctx.compileContext().compileAtomicEffect(ctx.moduleId(), ae.effectId(), ae.params(), ctx.t1Constants());
            boolean barrier = ae.algebraicLaw().isBarrier();
            if (barrier) ctx.invalidateActiveQueries();
            return new LoweredActionSpec(this, buf, false, barrier, false,
                    EMPTY_MATH, EMPTY_MATH, new Object[]{handle}, new String[]{"fx:" + ae.effectId() + ":" + ae.params()},
                    new ExecBinding.Exec1O(ATOMIC_EXEC), null, ae.effectId());
        }
    }

    private static final class AtomicModuleType implements FoldActionType<MutationNode.AtomicModule> {
        private static final StepSpec STEP = new StepSpec(
                "module", List.of(), "module", "调用原子机制模块",
                "调用机制模块 {id}", false, false,
                map("id", "weave:lightning_strike", "config", Map.of()),
                List.of(
                        req("id", "机制模块 ID", "module_id", "", "选择内置/扩展机制模块"),
                        opt("config", "模块参数", "module_config", Map.of())
                ));

        @Override public String id() { return "module"; }
        @Override public boolean isCombatAction() { return true; }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public @Nullable MutationNode.AtomicModule parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                                         @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m != null) {
                String mid = str(m, "id", "");
                Map<String, Object> cfg = m.child("config") instanceof ConfigNode.MapNode cm ? toRawMap(cm) : toRawMap(m);
                return !mid.isBlank() ? new MutationNode.AtomicModule(WeaveKey.parse(mid, WeaveKey.DEFAULT_NAMESPACE), cfg) : null;
            }
            return sc != null ? new MutationNode.AtomicModule(WeaveKey.parse(sc, WeaveKey.DEFAULT_NAMESPACE), Map.of()) : null;
        }

        @Override
        public LoweredActionSpec lower(MutationNode.AtomicModule am, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(TargetExpr.Self.INSTANCE);
            Object handle = ctx.compileContext().compileAtomicModule(am.moduleId(), am.config(), ctx.t1Constants());
            ctx.invalidateActiveQueries();
            return new LoweredActionSpec(this, buf, false, true, false,
                    EMPTY_MATH, EMPTY_MATH, new Object[]{handle}, new String[]{"mod:" + am.moduleId()},
                    new ExecBinding.Exec1O(ATOMIC_EXEC), null, am.moduleId());
        }
    }
}

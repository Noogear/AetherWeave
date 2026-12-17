package com.aether.weave.engine.fold.builtin;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathNode;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.MutationNode.StateWrite;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldStepSchema.FieldSpec;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;
import org.jetbrains.annotations.Nullable;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.List;
import java.util.function.Function;

import static com.aether.weave.api.fold.registry.FoldStepSchema.*;
import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;
import static java.lang.constant.ConstantDescs.*;

/**
 * Registers inline {@code state.set}, {@code state.add}, and {@code state.clear} ({@code state.reset})
 * {@link FoldActionType}s with JDK 25 inline bytecode emission and full interpreter parity.
 */
public final class BuiltinStateWriteAction {

    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    private static final MethodTypeDesc MTD_INT_FROM_INT = MethodTypeDesc.of(CD_int, CD_int);
    private static final MethodTypeDesc MTD_DBL_FROM_INT = MethodTypeDesc.of(CD_double, CD_int);
    private static final MethodTypeDesc MTD_VOID_INT_INT = MethodTypeDesc.of(CD_void, CD_int, CD_int);
    private static final MethodTypeDesc MTD_VOID_INT_DBL = MethodTypeDesc.of(CD_void, CD_int, CD_double);
    private static final MethodTypeDesc MTD_READ_ENT_INT = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_READ_ENT_DBL = MethodTypeDesc.of(CD_double, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_WRITE_ENT_INT = MethodTypeDesc.of(CD_void, CD_int, CD_int, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_WRITE_ENT_DBL = MethodTypeDesc.of(CD_void, CD_int, CD_int, CD_int, CD_double, CD_int);

    private static final List<String> STATE_SCOPES = List.of("PLAYER", "ENTITY", "FRAME");
    private static final List<FieldSpec> STATE_FIELDS = List.of(
            sel("scope", "作用域", "PLAYER", STATE_SCOPES),
            req("key", "状态键名", "state_key", "stacks", "已声明的状态名"),
            req("value", "数值公式", "formula", "1", "例: 1"),
            adv("target", "实体目标", "target", "victim"),
            adv("duration", "实体状态时长", "duration", "5s")
    );

    /** Metadata carried on lowered {@code state.*} actions for backward DSE and inline bytecode emission. */
    public record StateWriteMeta(StateDecl.Scope scope, int stateSlot, boolean isDouble, StateWrite.Op op) {}

    private static final ExecBinding STATE_BINDING = new ExecBinding.CustomEmit(
            BuiltinStateWriteAction::emitBytecode,
            BuiltinStateWriteAction::execInterpreter
    );

    private BuiltinStateWriteAction() {}

    public static void registerAll(FoldRegistry registry) {
        registry.registerAction(new StateWriteType(StateWrite.Op.SET, "state.set", List.of(),
                new StepSpec("state.set", List.of(), "state", "设置状态值",
                        "将 {scope} 状态 {key} 设为 {value}", false, false,
                        map("scope", "PLAYER", "key", "stacks", "value", "1"), STATE_FIELDS)));
        registry.registerAction(new StateWriteType(StateWrite.Op.ADD, "state.add", List.of(),
                new StepSpec("state.add", List.of(), "state", "增减状态值",
                        "将 {scope} 状态 {key} 增加 {value}", false, false,
                        map("scope", "PLAYER", "key", "stacks", "value", "1"), STATE_FIELDS)));
        registry.registerAction(new StateWriteType(StateWrite.Op.CLEAR, "state.clear", List.of("state.reset"),
                new StepSpec("state.clear", List.of("state.reset"), "state", "清空状态值",
                        "清空 {scope} 状态 {key}", false, false,
                        map("scope", "PLAYER", "key", "stacks"),
                        List.of(
                                sel("scope", "作用域", "PLAYER", STATE_SCOPES),
                                req("key", "状态键名", "state_key", "stacks", "已声明的状态名"),
                                adv("target", "实体目标", "target", "victim")
                        ))));
    }

    private static void emitBytecode(
            FoldExec.BytecodeEmitHelper h, int bufSlot, boolean inLoop,
            MathNode[] dArgs, MathNode[] iArgs, int[] condyIdxs, @Nullable Object metaObj
    ) {
        StateWriteMeta sw = (StateWriteMeta) metaObj;
        CodeBuilder code = h.code();
        int ctx = h.ctxSlot();
        MathNode valNode = sw.isDouble() ? dArgs[0] : iArgs[0];
        MathNode durNode = sw.isDouble() ? iArgs[0] : iArgs[1];

        if (sw.scope() == StateDecl.Scope.PLAYER) {
            code.aload(ctx).loadConstant(sw.stateSlot());
            if (sw.op() == StateWrite.Op.CLEAR) {
                if (sw.isDouble()) code.dconst_0().invokeinterface(CD_CTX, "writePlayerDouble", MTD_VOID_INT_DBL);
                else code.iconst_0().invokeinterface(CD_CTX, "writePlayerInt", MTD_VOID_INT_INT);
            } else if (sw.op() == StateWrite.Op.ADD) {
                if (sw.isDouble()) {
                    code.aload(ctx).loadConstant(sw.stateSlot()).invokeinterface(CD_CTX, "readPlayerDouble", MTD_DBL_FROM_INT);
                    h.emitMathDouble(valNode);
                    code.dadd().invokeinterface(CD_CTX, "writePlayerDouble", MTD_VOID_INT_DBL);
                } else {
                    code.aload(ctx).loadConstant(sw.stateSlot()).invokeinterface(CD_CTX, "readPlayerInt", MTD_INT_FROM_INT);
                    h.emitMathInt(valNode);
                    code.iadd().invokeinterface(CD_CTX, "writePlayerInt", MTD_VOID_INT_INT);
                }
            } else {
                if (sw.isDouble()) { h.emitMathDouble(valNode); code.invokeinterface(CD_CTX, "writePlayerDouble", MTD_VOID_INT_DBL); }
                else { h.emitMathInt(valNode); code.invokeinterface(CD_CTX, "writePlayerInt", MTD_VOID_INT_INT); }
            }
        } else if (sw.scope() == StateDecl.Scope.FRAME) {
            code.aload(ctx).loadConstant(sw.stateSlot());
            if (sw.op() == StateWrite.Op.CLEAR) code.dconst_0();
            else if (sw.op() == StateWrite.Op.ADD) {
                code.aload(ctx).loadConstant(sw.stateSlot()).invokeinterface(CD_CTX, "readFrameDouble", MTD_DBL_FROM_INT);
                h.emitMathDouble(valNode);
                code.dadd();
            } else {
                h.emitMathDouble(valNode);
            }
            code.invokeinterface(CD_CTX, "writeFrameDouble", MTD_VOID_INT_DBL);
        } else {
            code.aload(ctx).loadConstant(bufSlot);
            h.emitEntityIdx(inLoop);
            code.loadConstant(sw.stateSlot());
            if (sw.op() == StateWrite.Op.CLEAR) {
                if (sw.isDouble()) code.dconst_0(); else code.iconst_0();
            } else if (sw.op() == StateWrite.Op.ADD) {
                code.aload(ctx).loadConstant(bufSlot);
                h.emitEntityIdx(inLoop);
                code.loadConstant(sw.stateSlot());
                if (sw.isDouble()) {
                    code.invokeinterface(CD_CTX, "readEntityDouble", MTD_READ_ENT_DBL);
                    h.emitMathDouble(valNode);
                    code.dadd();
                } else {
                    code.invokeinterface(CD_CTX, "readEntityInt", MTD_READ_ENT_INT);
                    h.emitMathInt(valNode);
                    code.iadd();
                }
            } else {
                if (sw.isDouble()) h.emitMathDouble(valNode); else h.emitMathInt(valNode);
            }
            h.emitMathInt(durNode);
            if (sw.isDouble()) code.invokeinterface(CD_CTX, "writeEntityDouble", MTD_WRITE_ENT_DBL);
            else code.invokeinterface(CD_CTX, "writeEntityInt", MTD_WRITE_ENT_INT);
        }
    }

    private static void execInterpreter(
            FoldRuntimeContext ctx, int buf, int idx, double[] dVals, int[] iVals, Object[] handles, @Nullable Object metaObj
    ) {
        StateWriteMeta sw = (StateWriteMeta) metaObj;
        double dVal = sw.isDouble() ? dVals[0] : iVals[0];
        int iVal = sw.isDouble() ? (int) Math.round(dVals[0]) : iVals[0];
        int dur = sw.isDouble() ? iVals[0] : iVals[1];
        if (sw.scope() == StateDecl.Scope.PLAYER) {
            if (sw.isDouble()) {
                double next = sw.op() == StateWrite.Op.CLEAR ? 0.0
                        : sw.op() == StateWrite.Op.ADD ? ctx.readPlayerDouble(sw.stateSlot()) + dVal : dVal;
                ctx.writePlayerDouble(sw.stateSlot(), next);
            } else {
                int next = sw.op() == StateWrite.Op.CLEAR ? 0
                        : sw.op() == StateWrite.Op.ADD ? ctx.readPlayerInt(sw.stateSlot()) + iVal : iVal;
                ctx.writePlayerInt(sw.stateSlot(), next);
            }
        } else if (sw.scope() == StateDecl.Scope.FRAME) {
            double next = sw.op() == StateWrite.Op.CLEAR ? 0.0
                    : sw.op() == StateWrite.Op.ADD ? ctx.readFrameDouble(sw.stateSlot()) + dVal : dVal;
            ctx.writeFrameDouble(sw.stateSlot(), next);
        } else {
            if (sw.isDouble()) {
                double next = sw.op() == StateWrite.Op.CLEAR ? 0.0
                        : sw.op() == StateWrite.Op.ADD ? ctx.readEntityDouble(buf, idx, sw.stateSlot()) + dVal : dVal;
                ctx.writeEntityDouble(buf, idx, sw.stateSlot(), next, dur);
            } else {
                int next = sw.op() == StateWrite.Op.CLEAR ? 0
                        : sw.op() == StateWrite.Op.ADD ? ctx.readEntityInt(buf, idx, sw.stateSlot()) + iVal : iVal;
                ctx.writeEntityInt(buf, idx, sw.stateSlot(), next, dur);
            }
        }
    }

    private static final class StateWriteType implements FoldActionType<MutationNode.StateWrite> {
        private final StateWrite.Op op;
        private final String id;
        private final List<String> aliases;
        private final StepSpec step;

        private StateWriteType(StateWrite.Op op, String id, List<String> aliases, StepSpec step) {
            this.op = op;
            this.id = id;
            this.aliases = aliases;
            this.step = step;
        }

        @Override public String id() { return id; }
        @Override public List<String> aliases() { return aliases; }
        @Override public StepSpec stepSchema() { return step; }

        @Override
        public @Nullable StateWrite parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                          @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m != null) {
                return new StateWrite(StateDecl.Scope.parse(str(m, "scope", "PLAYER")),
                        str(m, "key", "s"), op, str(m, "value", "0"),
                        m.child("target") != null ? targets.apply(m.child("target")) : null,
                        str(m, "duration", null));
            }
            return sc != null ? new StateWrite(StateDecl.Scope.PLAYER, sc, op, "0", null, null) : null;
        }

        @Override
        public void collectSlots(StateWrite action, SlotCollector collector) {
            collector.addState(action.scope(), action.stateKey());
        }

        @Override
        public @Nullable LoweredActionSpec lower(StateWrite sw, ActionLowerContext ctx) {
            int slot = ctx.compileContext().stateSlot(sw.scope(), sw.stateKey());
            if (slot < 0) return null;
            boolean isDbl = sw.scope() == StateDecl.Scope.FRAME || ctx.compileContext().isStateDouble(sw.scope(), sw.stateKey());
            MathNode val = ctx.bindNumber(sw.valueExpr(), 0.0);
            MathNode dur = ctx.bindDurationTicks(sw.durationExpr(), 0.0);
            int buf = -1;
            boolean inLoop = false;
            if (sw.scope() == StateDecl.Scope.ENTITY) {
                TargetExpr t = sw.target() != null ? sw.target() : TargetExpr.Victim.INSTANCE;
                buf = ctx.resolveTargetBuf(t);
                inLoop = t.isSpatialQuery();
            }
            MathNode[] dArgs = isDbl ? new MathNode[]{val} : EMPTY_MATH;
            MathNode[] iArgs = isDbl ? new MathNode[]{dur} : new MathNode[]{val, dur};
            return new LoweredActionSpec(this, buf, inLoop, true, false,
                    dArgs, iArgs, EMPTY_OBJECTS, EMPTY_STRINGS, STATE_BINDING, null,
                    new StateWriteMeta(sw.scope(), slot, isDbl, sw.op()));
        }
    }
}

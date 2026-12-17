package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.engine.fold.FoldIr.LoweredOp;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;

import static java.lang.constant.ConstantDescs.*;

/**
 * Action, gate, delivery, and spatial-query bytecode emitter extracted from {@link FoldBytecodeCompiler}.
 */
final class FoldActionAndQueryEmitter {

    private static final ClassDesc CD_HANDLER = ClassDesc.of(CompiledTriggerHandler.class.getName());
    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    private static final ClassDesc CD_DOUBLE_ARR = CD_double.arrayType();
    private static final ClassDesc CD_INT_ARR = CD_int.arrayType();

    private static final ClassDesc CD_EXEC_0 = ClassDesc.of(FoldExec.ActionExec0.class.getName());
    private static final ClassDesc CD_EXEC_1D = ClassDesc.of(FoldExec.ActionExec1D.class.getName());
    private static final ClassDesc CD_EXEC_1I = ClassDesc.of(FoldExec.ActionExec1I.class.getName());
    private static final ClassDesc CD_EXEC_1D1I = ClassDesc.of(FoldExec.ActionExec1D1I.class.getName());
    private static final ClassDesc CD_EXEC_2D1I = ClassDesc.of(FoldExec.ActionExec2D1I.class.getName());
    private static final ClassDesc CD_EXEC_1O2I = ClassDesc.of(FoldExec.ActionExec1O2I.class.getName());
    private static final ClassDesc CD_EXEC_1O = ClassDesc.of(FoldExec.ActionExec1O.class.getName());
    private static final ClassDesc CD_EXEC_1O1D1I = ClassDesc.of(FoldExec.ActionExec1O1D1I.class.getName());
    private static final ClassDesc CD_EVENT_MOD_APPLIER = ClassDesc.of(FoldExec.EventModifierApplier.class.getName());
    private static final ClassDesc CD_TARGET_POPULATOR = ClassDesc.of(FoldExec.TargetPopulator.class.getName());
    private static final ClassDesc CD_DELIVERY_EXEC = ClassDesc.of(FoldExec.DeliveryExecutor.class.getName());

    private static final MethodTypeDesc MTD_EXEC_0 = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int);
    private static final MethodTypeDesc MTD_EXEC_1D = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_double);
    private static final MethodTypeDesc MTD_EXEC_1I = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_EXEC_1D1I = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_double, CD_int);
    private static final MethodTypeDesc MTD_EXEC_2D1I = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_double, CD_double, CD_int);
    private static final MethodTypeDesc MTD_EXEC_1O2I = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_Object, CD_int, CD_int);
    private static final MethodTypeDesc MTD_EXEC_1O = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_EXEC_1O1D1I = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_int, CD_Object, CD_double, CD_int);
    private static final MethodTypeDesc MTD_EVENT_MOD_APPLY = MethodTypeDesc.of(CD_void, CD_CTX, CD_int, CD_double);
    private static final MethodTypeDesc MTD_TARGET_POPULATE = MethodTypeDesc.of(CD_int, CD_CTX, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_DELIVERY_DELIVER =
            MethodTypeDesc.of(CD_void, CD_CTX, CD_Object, CD_boolean, CD_HANDLER, CD_DOUBLE_ARR, CD_INT_ARR);

    private static final MethodTypeDesc MTD_INT_FROM_INT = MethodTypeDesc.of(CD_int, CD_int);
    private static final MethodTypeDesc MTD_VOID_NOARG = MethodTypeDesc.of(CD_void);
    private static final MethodTypeDesc MTD_TRY_GATE = MethodTypeDesc.of(CD_boolean, CD_int, CD_double, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_QUERY_ANCHOR = MethodTypeDesc.of(CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_QUERY_CUSTOM = MethodTypeDesc.of(CD_int, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_QUERY_SPHERE = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int, CD_double, CD_int, CD_boolean, CD_int, CD_int);
    private static final MethodTypeDesc MTD_QUERY_LINE = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int, CD_int, CD_int, CD_double, CD_double, CD_int, CD_boolean, CD_int);
    private static final MethodTypeDesc MTD_QUERY_CONE = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int, CD_double, CD_double, CD_int, CD_boolean, CD_int);
    private static final MethodTypeDesc MTD_QUERY_CHAIN = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int, CD_int, CD_double, CD_int, CD_boolean);
    private static final MethodTypeDesc MTD_QUERY_RAYCAST = MethodTypeDesc.of(CD_int, CD_int, CD_double, CD_boolean, CD_int, CD_boolean);

    private FoldActionAndQueryEmitter() {}

    static void emitOp(FoldBytecodeCompiler.EmitContext ec, LoweredOp op) {
        CodeBuilder code = ec.code;
        int ctxSlot = ec.ctxSlot();
        switch (op) {
            case LoweredOp.QueryOp q -> emitQuery(ec, q);
            case LoweredOp.GuardGate g -> {
                Label skip = code.newLabel();
                code.aload(ctxSlot).loadConstant(g.gateId());
                ec.emitMathDouble(g.cooldownMs());
                ec.emitMathInt(g.maxCharges());
                ec.emitClassDataOrNull(g.gateHandle() instanceof Integer idx ? idx : -1);
                code.invokeinterface(CD_CTX, "tryGate", MTD_TRY_GATE).ifeq(skip);
                for (LoweredOp sub : g.body()) emitOp(ec, sub);
                code.labelBinding(skip);
            }
            case LoweredOp.DeliverOp dl -> {
                ec.emitTypedClassData(dl.condyExecutorIdx(), CD_DELIVERY_EXEC);
                code.aload(ctxSlot);
                ec.emitClassDataOrNull(dl.condySpecIdx());
                code.loadConstant(dl.hasAnchorSpawn() ? 1 : 0);
                ec.emitTypedClassData(dl.condyBodyHandlerIdx(), CD_HANDLER);
                code.aload(ec.dConstsSlot()).aload(ec.iConstsSlot());
                code.invokeinterface(CD_DELIVERY_EXEC, "deliver", MTD_DELIVERY_DELIVER);
            }
            case LoweredOp.ForEachTarget fe -> ec.emitForEachTarget(fe);
            case LoweredOp.FlushStagedDamageOp _ ->
                    code.aload(ctxSlot).invokeinterface(CD_CTX, "flushStagedDamage", MTD_VOID_NOARG);
            case LoweredOp.LoweredAction act -> emitLoweredAction(ec, act);
        }
    }

    private static void emitLoweredAction(FoldBytecodeCompiler.EmitContext ec, LoweredOp.LoweredAction act) {
        CodeBuilder code = ec.code;
        int ctxSlot = ec.ctxSlot();
        var spec = act.spec();
        MathNode[] dArgs = spec.dArgs();
        MathNode[] iArgs = spec.iArgs();
        int[] handles = act.condyHandleIndices();
        int execIdx = act.condyExecIdx();
        int buf = spec.bufSlot();
        boolean inLoop = spec.inTargetLoop();

        switch (spec.binding()) {
            case ExecBinding.Exec0 _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_0);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                code.invokeinterface(CD_EXEC_0, "execute", MTD_EXEC_0);
            }
            case ExecBinding.Exec1D _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1D);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitMathDouble(dArgs[0]);
                code.invokeinterface(CD_EXEC_1D, "execute", MTD_EXEC_1D);
            }
            case ExecBinding.Exec1I _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1I);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitMathInt(iArgs[0]);
                code.invokeinterface(CD_EXEC_1I, "execute", MTD_EXEC_1I);
            }
            case ExecBinding.Exec1D1I _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1D1I);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitMathDouble(dArgs[0]);
                ec.emitMathInt(iArgs[0]);
                code.invokeinterface(CD_EXEC_1D1I, "execute", MTD_EXEC_1D1I);
            }
            case ExecBinding.Exec2D1I _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_2D1I);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitMathDouble(dArgs[0]);
                ec.emitMathDouble(dArgs[1]);
                ec.emitMathInt(iArgs[0]);
                code.invokeinterface(CD_EXEC_2D1I, "execute", MTD_EXEC_2D1I);
            }
            case ExecBinding.Exec1O2I _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1O2I);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitClassDataOrNull(handles.length > 0 ? handles[0] : -1);
                ec.emitMathInt(iArgs[0]);
                ec.emitMathInt(iArgs[1]);
                code.invokeinterface(CD_EXEC_1O2I, "execute", MTD_EXEC_1O2I);
            }
            case ExecBinding.Exec1O _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1O);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitClassDataOrNull(handles.length > 0 ? handles[0] : -1);
                code.invokeinterface(CD_EXEC_1O, "execute", MTD_EXEC_1O);
            }
            case ExecBinding.Exec1O1D1I _ -> {
                ec.emitTypedClassData(execIdx, CD_EXEC_1O1D1I);
                code.aload(ctxSlot).loadConstant(buf);
                ec.emitEntityIdx(inLoop);
                ec.emitClassDataOrNull(handles.length > 0 ? handles[0] : -1);
                ec.emitMathDouble(dArgs[0]);
                ec.emitMathInt(iArgs[0]);
                code.invokeinterface(CD_EXEC_1O1D1I, "execute", MTD_EXEC_1O1D1I);
            }
            case ExecBinding.EventMod _ -> {
                ec.emitTypedClassData(execIdx, CD_EVENT_MOD_APPLIER);
                code.aload(ctxSlot);
                ec.emitMathInt(iArgs[0]);
                ec.emitMathDouble(dArgs[0]);
                code.invokeinterface(CD_EVENT_MOD_APPLIER, "apply", MTD_EVENT_MOD_APPLY);
            }
            case ExecBinding.CustomEmit ce ->
                    ce.emitter().emit(ec, buf, inLoop, dArgs, iArgs, handles, spec.metadata());
        }
    }

    private static void emitQuery(FoldBytecodeCompiler.EmitContext ec, LoweredOp.QueryOp q) {
        CodeBuilder code = ec.code;
        int ctxSlot = ec.ctxSlot();
        if (q.kind() == LoweredOp.QueryOp.QueryKind.SELECTOR) {
            ec.emitTypedClassData(q.condyPopulatorIdx(), CD_TARGET_POPULATOR);
            code.aload(ctxSlot).loadConstant(q.bufSlot());
            ec.emitClassDataOrNull(q.customTargeter() instanceof Integer idx ? idx : -1);
            code.invokeinterface(CD_TARGET_POPULATOR, "populate", MTD_TARGET_POPULATE).pop();
            return;
        }
        code.aload(ctxSlot).loadConstant(q.bufSlot());
        switch (q.kind()) {
            case SELF -> code.invokeinterface(CD_CTX, "querySelf", MTD_INT_FROM_INT).pop();
            case VICTIM -> code.invokeinterface(CD_CTX, "queryVictim", MTD_INT_FROM_INT).pop();
            case EVENT_BLOCK -> code.invokeinterface(CD_CTX, "queryEventBlock", MTD_INT_FROM_INT).pop();
            case ANCHOR_POINT -> code.loadConstant(q.originASlot()).invokeinterface(CD_CTX, "queryAnchorPoint", MTD_QUERY_ANCHOR).pop();
            case SPHERE -> {
                code.loadConstant(q.originAKind()).loadConstant(q.originASlot());
                ec.emitMathDouble(q.paramA());
                code.loadConstant(q.teamOrdinal()).loadConstant(q.excludePassive() ? 1 : 0);
                ec.emitMathInt(q.maxOrBounces());
                code.loadConstant(q.sortOrdinal());
                code.invokeinterface(CD_CTX, "querySphere", MTD_QUERY_SPHERE).pop();
            }
            case LINE -> {
                code.loadConstant(q.originAKind()).loadConstant(q.originASlot())
                        .loadConstant(q.originBKind()).loadConstant(q.originBSlot());
                ec.emitMathDouble(q.paramA());
                ec.emitMathDouble(q.paramB());
                code.loadConstant(q.teamOrdinal()).loadConstant(q.excludePassive() ? 1 : 0);
                ec.emitMathInt(q.maxOrBounces());
                code.invokeinterface(CD_CTX, "queryLine", MTD_QUERY_LINE).pop();
            }
            case CONE -> {
                code.loadConstant(q.originAKind()).loadConstant(q.originASlot());
                ec.emitMathDouble(q.paramA());
                ec.emitMathDouble(q.paramB());
                code.loadConstant(q.teamOrdinal()).loadConstant(q.excludePassive() ? 1 : 0);
                ec.emitMathInt(q.maxOrBounces());
                code.invokeinterface(CD_CTX, "queryCone", MTD_QUERY_CONE).pop();
            }
            case CHAIN -> {
                code.loadConstant(q.originAKind()).loadConstant(q.originASlot());
                ec.emitMathInt(q.maxOrBounces());
                ec.emitMathDouble(q.paramA());
                code.loadConstant(q.teamOrdinal()).loadConstant(q.excludePassive() ? 1 : 0);
                code.invokeinterface(CD_CTX, "queryChain", MTD_QUERY_CHAIN).pop();
            }
            case RAYCAST -> {
                ec.emitMathDouble(q.paramA());
                code.loadConstant(q.originBKind() != 0 ? 1 : 0)
                        .loadConstant(q.teamOrdinal()).loadConstant(q.excludePassive() ? 1 : 0);
                code.invokeinterface(CD_CTX, "queryRaycast", MTD_QUERY_RAYCAST).pop();
            }
            case CUSTOM -> {
                ec.emitClassDataOrNull(q.customTargeter() instanceof Integer idx ? idx : -1);
                code.invokeinterface(CD_CTX, "queryCustom", MTD_QUERY_CUSTOM).pop();
            }
            case SELECTOR -> {}
        }
    }
}

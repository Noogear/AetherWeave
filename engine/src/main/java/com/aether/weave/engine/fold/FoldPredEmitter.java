package com.aether.weave.engine.fold;

import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.PredicateNode.CompareOp;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.engine.fold.FoldIr.CompiledPred;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;

import static java.lang.constant.ConstantDescs.*;

/**
 * Predicate bytecode emitter extracted from {@link FoldBytecodeCompiler}: lowers
 * {@link CompiledPred} guards into direct bitmask/condy/branch bytecode.
 */
final class FoldPredEmitter {

    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    static final ClassDesc CD_METRIC_READER = ClassDesc.of(FoldExec.MetricReader.class.getName());
    private static final ClassDesc CD_ENTITY_CHECKER = ClassDesc.of(FoldExec.EntityChecker.class.getName());

    static final MethodTypeDesc MTD_METRIC_READ = MethodTypeDesc.of(CD_double, CD_CTX);
    private static final MethodTypeDesc MTD_ENTITY_TEST = MethodTypeDesc.of(CD_boolean, CD_CTX, CD_Object);
    static final MethodTypeDesc MTD_BITMASK_WORD = MethodTypeDesc.of(CD_long, CD_int);
    static final MethodTypeDesc MTD_INT_FROM_INT = MethodTypeDesc.of(CD_int, CD_int);
    static final MethodTypeDesc MTD_DBL_FROM_INT = MethodTypeDesc.of(CD_double, CD_int);
    private static final MethodTypeDesc MTD_BOOL_FROM_INT = MethodTypeDesc.of(CD_boolean, CD_int);
    private static final MethodTypeDesc MTD_BOOL_FROM_DBL = MethodTypeDesc.of(CD_boolean, CD_double);
    private static final MethodTypeDesc MTD_BOOL_FROM_OBJ = MethodTypeDesc.of(CD_boolean, CD_Object);
    private static final MethodTypeDesc MTD_DIST = MethodTypeDesc.of(CD_double, CD_int, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_PAPI_STR = MethodTypeDesc.of(CD_String, CD_int);
    static final MethodTypeDesc MTD_READ_ENT_INT = MethodTypeDesc.of(CD_int, CD_int, CD_int, CD_int);
    static final MethodTypeDesc MTD_READ_ENT_DBL = MethodTypeDesc.of(CD_double, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_STR_EQUALS = MethodTypeDesc.of(CD_boolean, CD_Object);

    private FoldPredEmitter() {}

    static void emitPredJumpIfFalse(FoldBytecodeCompiler.EmitContext ec, CompiledPred pred, Label falseLabel) {
        CodeBuilder code = ec.code;
        int ctxSlot = ec.ctxSlot();
        switch (pred) {
            case CompiledPred.BitmaskCheck bm -> {
                if (bm.isTrivialTrue()) return;
                if (bm.isContradiction()) { code.goto_(falseLabel); return; }
                Integer cached = ec.cachedBitmaskSlots.get(bm.wordIndex());
                int wordLocal;
                if (cached != null) {
                    wordLocal = cached;
                } else if (bm.reqMask() != 0L && bm.forbMask() != 0L) {
                    wordLocal = code.allocateLocal(TypeKind.LONG);
                    code.aload(ctxSlot).loadConstant(bm.wordIndex())
                            .invokeinterface(CD_CTX, "bitmaskWord", MTD_BITMASK_WORD)
                            .lstore(wordLocal);
                } else {
                    wordLocal = -1;
                }
                if (bm.reqMask() != 0L) {
                    if (wordLocal >= 0) code.lload(wordLocal);
                    else code.aload(ctxSlot).loadConstant(bm.wordIndex()).invokeinterface(CD_CTX, "bitmaskWord", MTD_BITMASK_WORD);
                    code.loadConstant(bm.reqMask()).land().loadConstant(bm.reqMask()).lcmp().ifne(falseLabel);
                }
                if (bm.forbMask() != 0L) {
                    if (wordLocal >= 0) code.lload(wordLocal);
                    else code.aload(ctxSlot).loadConstant(bm.wordIndex()).invokeinterface(CD_CTX, "bitmaskWord", MTD_BITMASK_WORD);
                    code.loadConstant(bm.forbMask()).land().lconst_0().lcmp().ifne(falseLabel);
                }
            }
            case CompiledPred.AnchorCheck ac -> code.aload(ctxSlot).loadConstant(ac.anchorSlot())
                    .invokeinterface(CD_CTX, "anchorExists", MTD_BOOL_FROM_INT).ifeq(falseLabel);
            case CompiledPred.MetricCmp mc -> {
                ec.emitTypedClassData(mc.condyReaderIdx(), CD_METRIC_READER);
                code.aload(ctxSlot).invokeinterface(CD_METRIC_READER, "read", MTD_METRIC_READ);
                ec.emitMathDouble(mc.rhs());
                emitDoubleCompareJumpIfFalse(code, mc.op(), falseLabel);
            }
            case CompiledPred.DistCmp dc -> {
                code.aload(ctxSlot)
                        .loadConstant(dc.originAKind()).loadConstant(dc.originASlot())
                        .loadConstant(dc.originBKind()).loadConstant(dc.originBSlot())
                        .invokeinterface(CD_CTX, "distanceBetween", MTD_DIST);
                ec.emitMathDouble(dc.rhs());
                emitDoubleCompareJumpIfFalse(code, dc.op(), falseLabel);
            }
            case CompiledPred.StateCmp sc -> {
                if (sc.scope() == StateDecl.Scope.PLAYER && !sc.isDouble()) {
                    code.aload(ctxSlot).loadConstant(sc.stateSlot())
                            .invokeinterface(CD_CTX, "readPlayerInt", MTD_INT_FROM_INT).i2d();
                } else if (sc.scope() == StateDecl.Scope.PLAYER) {
                    code.aload(ctxSlot).loadConstant(sc.stateSlot())
                            .invokeinterface(CD_CTX, "readPlayerDouble", MTD_DBL_FROM_INT);
                } else if (sc.scope() == StateDecl.Scope.FRAME) {
                    code.aload(ctxSlot).loadConstant(sc.stateSlot())
                            .invokeinterface(CD_CTX, "readFrameDouble", MTD_DBL_FROM_INT);
                } else {
                    code.aload(ctxSlot).loadConstant(ec.activeLoopBufSlot);
                    if (ec.activeLoopIdxLocal >= 0) code.iload(ec.activeLoopIdxLocal); else code.iconst_0();
                    code.loadConstant(sc.stateSlot());
                    if (sc.isDouble()) code.invokeinterface(CD_CTX, "readEntityDouble", MTD_READ_ENT_DBL);
                    else code.invokeinterface(CD_CTX, "readEntityInt", MTD_READ_ENT_INT).i2d();
                }
                ec.emitMathDouble(sc.rhs());
                emitDoubleCompareJumpIfFalse(code, sc.op(), falseLabel);
            }
            case CompiledPred.EntityPred ep -> {
                ec.emitTypedClassData(ep.condyCheckerIdx(), CD_ENTITY_CHECKER);
                code.aload(ctxSlot);
                ec.emitClassDataOrNull(ep.condyArgIdx());
                code.invokeinterface(CD_ENTITY_CHECKER, "test", MTD_ENTITY_TEST).ifeq(falseLabel);
            }
            case CompiledPred.ChancePred ch -> {
                code.aload(ctxSlot);
                ec.emitMathDouble(ch.prob());
                code.invokeinterface(CD_CTX, "rollChance", MTD_BOOL_FROM_DBL).ifeq(falseLabel);
            }
            case CompiledPred.PapiCmp pc -> {
                if (pc.numericExpected() != null) {
                    code.aload(ctxSlot).loadConstant(pc.papiSlot())
                            .invokeinterface(CD_CTX, "readPapiDouble", MTD_DBL_FROM_INT);
                    code.loadConstant(pc.numericExpected());
                    emitDoubleCompareJumpIfFalse(code, pc.op(), falseLabel);
                } else {
                    code.aload(ctxSlot).loadConstant(pc.papiSlot())
                            .invokeinterface(CD_CTX, "readPapiString", MTD_PAPI_STR);
                    code.loadConstant(pc.expected()).swap();
                    code.invokevirtual(CD_String, "equals", MTD_STR_EQUALS);
                    if (pc.op() == CompareOp.NEQ) code.ifne(falseLabel);
                    else code.ifeq(falseLabel);
                }
            }
            case CompiledPred.CustomPred cp -> {
                int cdIdx = Integer.parseInt(cp.condKey());
                code.aload(ctxSlot);
                ec.emitClassDataOrNull(cdIdx);
                code.invokeinterface(CD_CTX, "checkCustomCond", MTD_BOOL_FROM_OBJ).ifeq(falseLabel);
            }
        }
    }

    private static void emitDoubleCompareJumpIfFalse(CodeBuilder code, CompareOp op, Label falseLabel) {
        switch (op) {
            case EQ -> code.dcmpl().ifne(falseLabel);
            case NEQ -> code.dcmpl().ifeq(falseLabel);
            case GT -> code.dcmpl().ifle(falseLabel);
            case GTE -> code.dcmpl().iflt(falseLabel);
            case LT -> code.dcmpg().ifge(falseLabel);
            case LTE -> code.dcmpg().ifgt(falseLabel);
        }
    }
}

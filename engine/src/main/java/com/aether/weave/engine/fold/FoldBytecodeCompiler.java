package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.math.MathNodeEmitter;
import com.aether.math.VariableEmitter;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.engine.fold.FoldIr.*;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.aether.weave.engine.fold.FoldPredEmitter.*;
import static java.lang.constant.ConstantDescs.*;

/**
 * Pass 10 — Java 25 {@code java.lang.classfile} Hidden-Class Bytecode Compiler.
 *
 * <p>Compiles any post-optimization {@link LiftedProgram} directly into a verified JVM Hidden Class
 * implementing {@link CompiledTriggerHandler}, delegating predicate lowering to {@link FoldPredEmitter}
 * and op/action/query lowering to {@link FoldActionAndQueryEmitter}.
 */
public final class FoldBytecodeCompiler {

    private static final AtomicInteger CLASS_SEQ = new AtomicInteger(0);
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final String GENERATED_PKG = FoldBytecodeCompiler.class.getPackageName().replace('.', '/');

    private static final ClassDesc CD_HANDLER = ClassDesc.of(CompiledTriggerHandler.class.getName());
    private static final ClassDesc CD_CTX = ClassDesc.of(FoldRuntimeContext.class.getName());
    private static final MethodTypeDesc MTD_EXECUTE =
            MethodTypeDesc.of(CD_void, CD_CTX, CD_double.arrayType(), CD_int.arrayType());
    private static final MethodTypeDesc MTD_VOID_INT_INT = MethodTypeDesc.of(CD_void, CD_int, CD_int);

    // Parameter slots: 0=this, 1=ctx, 2=dConsts, 3=iConsts
    private static final int SLOT_CTX = 1;
    private static final int SLOT_DCONSTS = 2;
    private static final int SLOT_ICONSTS = 3;

    private static final Cache<String, CompiledTriggerHandler> ARCHETYPE_CACHE =
            Caffeine.newBuilder().weakValues().maximumSize(2048).build();

    private FoldBytecodeCompiler() {}

    public record CompileOutcome(CompiledTriggerHandler handler, boolean cacheHit) {}

    public static CompileOutcome compile(LiftedProgram program) {
        if (program.root() instanceof DagNode.Noop) {
            return new CompileOutcome(CompiledTriggerHandler.NOOP, true);
        }
        CompiledTriggerHandler existing = ARCHETYPE_CACHE.getIfPresent(program.shapeKey());
        if (existing != null) {
            return new CompileOutcome(existing, true);
        }
        byte[] bytes = generateClassBytes(program);
        CompiledTriggerHandler instance = defineHidden(bytes, program.classData());
        CompiledTriggerHandler raced = ARCHETYPE_CACHE.asMap().putIfAbsent(program.shapeKey(), instance);
        return new CompileOutcome(raced != null ? raced : instance, raced != null);
    }

    public static void clearCache() {
        ARCHETYPE_CACHE.invalidateAll();
    }

    public static long cacheSize() {
        ARCHETYPE_CACHE.cleanUp();
        return ARCHETYPE_CACHE.estimatedSize();
    }

    static byte[] generateClassBytes(LiftedProgram program) {
        ClassDesc className = ClassDesc.ofInternalName(GENERATED_PKG + "/FoldProg$" + CLASS_SEQ.incrementAndGet());
        byte[] bytes = ClassFile.of().build(className, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
            cb.withInterfaceSymbols(CD_HANDLER);
            cb.withMethodBody(INIT_NAME, MTD_void, ClassFile.ACC_PUBLIC, code ->
                    code.aload(0).invokespecial(CD_Object, INIT_NAME, MTD_void).return_());
            cb.withMethodBody("execute", MTD_EXECUTE, ClassFile.ACC_PUBLIC, code -> {
                EmitContext ec = new EmitContext(code, program);
                ec.emitEntryPreloads(program.root());
                ec.emitDag(program.root());
                code.return_();
            });
        });
        List<VerifyError> errors = ClassFile.of().verify(bytes);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("AetherFold bytecode verification failed: " + errors);
        }
        return bytes;
    }

    private static CompiledTriggerHandler defineHidden(byte[] bytes, List<Object> classData) {
        try {
            MethodHandles.Lookup hidden = classData.isEmpty()
                    ? LOOKUP.defineHiddenClass(bytes, false)
                    : LOOKUP.defineHiddenClassWithClassData(bytes, classData, false);
            MethodHandle ctor = hidden.findConstructor(hidden.lookupClass(), MethodType.methodType(void.class));
            return (CompiledTriggerHandler) ctor.invoke();
        } catch (Throwable ex) {
            throw new IllegalStateException("Failed to define AetherFold Hidden Class", ex);
        }
    }

    static final class EmitContext implements FoldExec.BytecodeEmitHelper {
        final CodeBuilder code;
        final Map<Integer, Integer> cachedBitmaskSlots = new HashMap<>();
        final int[] hoistedSlots;
        int activeLoopBufSlot = -1;
        int activeLoopIdxLocal = -1;

        EmitContext(CodeBuilder code, LiftedProgram program) {
            this.code = code;
            this.hoistedSlots = new int[Math.max(0, program.maxHoistedRegs())];
            for (int i = 0; i < hoistedSlots.length; i++) {
                hoistedSlots[i] = code.allocateLocal(TypeKind.DOUBLE);
            }
        }

        @Override public CodeBuilder code() { return code; }
        @Override public int ctxSlot() { return SLOT_CTX; }
        @Override public int dConstsSlot() { return SLOT_DCONSTS; }
        @Override public int iConstsSlot() { return SLOT_ICONSTS; }
        @Override public int activeLoopBufSlot() { return activeLoopBufSlot; }
        @Override public int activeLoopIdxLocal() { return activeLoopIdxLocal; }

        void emitEntryPreloads(DagNode root) {
            Map<Integer, Integer> wordUses = new HashMap<>();
            countBitmaskWords(root, wordUses);
            for (var e : wordUses.entrySet()) {
                if (e.getValue() >= 2) {
                    int localSlot = code.allocateLocal(TypeKind.LONG);
                    code.aload(SLOT_CTX)
                            .loadConstant(e.getKey())
                            .invokeinterface(CD_CTX, "bitmaskWord", MTD_BITMASK_WORD)
                            .lstore(localSlot);
                    cachedBitmaskSlots.put(e.getKey(), localSlot);
                }
            }
        }

        private void countBitmaskWords(DagNode node, Map<Integer, Integer> counts) {
            switch (node) {
                case DagNode.Noop _, DagNode.Block _ -> {}
                case DagNode.Seq s -> { for (DagNode c : s.children()) countBitmaskWords(c, counts); }
                case DagNode.Branch br -> {
                    if (br.test() instanceof CompiledPred.BitmaskCheck bm) {
                        counts.merge(bm.wordIndex(), 1, Integer::sum);
                    }
                    countBitmaskWords(br.onTrue(), counts);
                    countBitmaskWords(br.onFalse(), counts);
                }
                case DagNode.SwitchInt sw -> {
                    for (DagNode b : sw.branches()) countBitmaskWords(b, counts);
                    countBitmaskWords(sw.defaultBranch(), counts);
                }
            }
        }

        void emitDag(DagNode node) {
            switch (node) {
                case DagNode.Noop _ -> {}
                case DagNode.Seq s -> { for (DagNode c : s.children()) emitDag(c); }
                case DagNode.Branch br -> emitBranch(br);
                case DagNode.SwitchInt sw -> emitSwitchInt(sw);
                case DagNode.Block blk -> {
                    for (LoweredOp op : blk.ops()) FoldActionAndQueryEmitter.emitOp(this, op);
                }
            }
        }

        private void emitBranch(DagNode.Branch br) {
            boolean hasTrue = !(br.onTrue() instanceof DagNode.Noop);
            boolean hasFalse = !(br.onFalse() instanceof DagNode.Noop);
            if (!hasTrue && !hasFalse) return;

            Label falseLabel = code.newLabel();
            Label endLabel = code.newLabel();

            FoldPredEmitter.emitPredJumpIfFalse(this, br.test(), falseLabel);
            if (hasTrue) emitDag(br.onTrue());
            if (hasFalse) {
                code.goto_(endLabel);
                code.labelBinding(falseLabel);
                emitDag(br.onFalse());
                code.labelBinding(endLabel);
            } else {
                code.labelBinding(falseLabel);
            }
        }

        private void emitSwitchInt(DagNode.SwitchInt sw) {
            int[] keys = sw.keys();
            if (keys.length == 0) {
                emitDag(sw.defaultBranch());
                return;
            }
            code.aload(SLOT_CTX).loadConstant(sw.stateSlot())
                    .invokeinterface(CD_CTX, "readPlayerInt", MTD_INT_FROM_INT);

            Label defaultLabel = code.newLabel();
            Label endLabel = code.newLabel();

            record CasePair(int key, DagNode body, Label label) {}
            List<CasePair> pairs = new ArrayList<>(keys.length);
            for (int i = 0; i < keys.length; i++) {
                pairs.add(new CasePair(keys[i], sw.branches().get(i), code.newLabel()));
            }
            pairs.sort(Comparator.comparingInt(CasePair::key));

            int min = pairs.getFirst().key();
            int max = pairs.getLast().key();
            long span = (long) max - min + 1L;
            List<SwitchCase> switchCases = new ArrayList<>(pairs.size());
            for (CasePair p : pairs) switchCases.add(SwitchCase.of(p.key(), p.label()));

            if (span <= pairs.size() * 2L + 4L && span <= 256L) {
                code.tableswitch(min, max, defaultLabel, switchCases);
            } else {
                code.lookupswitch(defaultLabel, switchCases);
            }

            for (CasePair p : pairs) {
                code.labelBinding(p.label());
                emitDag(p.body());
                code.goto_(endLabel);
            }
            code.labelBinding(defaultLabel);
            emitDag(sw.defaultBranch());
            code.labelBinding(endLabel);
        }

        void emitForEachTarget(LoweredOp.ForEachTarget fe) {
            int countLocal = code.allocateLocal(TypeKind.INT);
            int idxLocal = code.allocateLocal(TypeKind.INT);
            Label done = code.newLabel();
            Label loopHead = code.newLabel();

            code.aload(SLOT_CTX).loadConstant(fe.bufSlot())
                    .invokeinterface(CD_CTX, "targetCount", MTD_INT_FROM_INT)
                    .dup().istore(countLocal)
                    .ifle(done);

            for (var h : fe.hoisted()) {
                emitMathDouble(h.expr());
                code.dstore(hoistedSlots[h.localRegIndex()]);
            }

            code.iconst_0().istore(idxLocal);
            code.labelBinding(loopHead);
            code.iload(idxLocal).iload(countLocal).if_icmpge(done);

            code.aload(SLOT_CTX).loadConstant(fe.bufSlot()).iload(idxLocal)
                    .invokeinterface(CD_CTX, "bindCurrentTarget", MTD_VOID_INT_INT);

            int prevBuf = activeLoopBufSlot;
            int prevIdx = activeLoopIdxLocal;
            activeLoopBufSlot = fe.bufSlot();
            activeLoopIdxLocal = idxLocal;
            for (LoweredOp sub : fe.body()) FoldActionAndQueryEmitter.emitOp(this, sub);
            activeLoopBufSlot = prevBuf;
            activeLoopIdxLocal = prevIdx;

            code.iinc(idxLocal, 1).goto_(loopHead);
            code.labelBinding(done);
        }

        @Override
        public void emitEntityIdx(boolean inLoop) {
            if (inLoop && activeLoopIdxLocal >= 0) code.iload(activeLoopIdxLocal);
            else code.iconst_0();
        }

        @Override
        public void emitClassDataOrNull(int idx) {
            if (idx < 0) { code.aconst_null(); return; }
            DynamicConstantDesc<Object> condy = DynamicConstantDesc.ofNamed(
                    ConstantDescs.BSM_CLASS_DATA_AT, "_", CD_Object, idx);
            code.loadConstant(condy);
        }

        @Override
        public void emitTypedClassData(int idx, ClassDesc type) {
            DynamicConstantDesc<?> condy = DynamicConstantDesc.ofNamed(
                    ConstantDescs.BSM_CLASS_DATA_AT, "_", type, idx);
            code.loadConstant(condy);
        }

        @Override
        public void emitMathInt(MathNode node) {
            if (node instanceof MathNode.LiteralNode(double v)) {
                code.loadConstant((int) Math.round(v));
                return;
            }
            if (node instanceof MathNode.VariableNode v && FoldFormulaBinder.VAR_ICONST.equals(v.name())) {
                code.aload(SLOT_ICONSTS).loadConstant(v.index()).iaload();
                return;
            }
            emitMathDouble(node);
            code.d2i();
        }

        @Override
        public void emitMathDouble(MathNode node) {
            MathNodeEmitter.emit(node, code, varEmitter(), true);
        }

        private VariableEmitter varEmitter() {
            return (v, mv) -> {
                switch (v.name()) {
                    case FoldFormulaBinder.VAR_DCONST -> mv.aload(SLOT_DCONSTS).loadConstant(v.index()).daload();
                    case FoldFormulaBinder.VAR_ICONST -> mv.aload(SLOT_ICONSTS).loadConstant(v.index()).iaload().i2d();
                    case FoldFormulaBinder.VAR_HOIST -> mv.dload(hoistedSlots[v.index()]);
                    case FoldFormulaBinder.VAR_METRIC_CONDY -> {
                        emitTypedClassData(v.index(), CD_METRIC_READER);
                        mv.aload(SLOT_CTX).invokeinterface(CD_METRIC_READER, "read", MTD_METRIC_READ);
                    }
                    case FoldFormulaBinder.VAR_METRIC -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readMetric", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_STAT -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readStat", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_TARGET_STAT -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readTargetStat", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_RESOURCE -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readResource", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_MAX_RESOURCE -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readMaxResource", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_PLAYER_DOUBLE -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readPlayerDouble", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_PLAYER_INT -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readPlayerInt", MTD_INT_FROM_INT).i2d();
                    case FoldFormulaBinder.VAR_FRAME -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readFrameDouble", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_PAPI -> mv.aload(SLOT_CTX).loadConstant(v.index())
                            .invokeinterface(CD_CTX, "readPapiDouble", MTD_DBL_FROM_INT);
                    case FoldFormulaBinder.VAR_ENTITY_DOUBLE -> {
                        mv.aload(SLOT_CTX).loadConstant(activeLoopBufSlot);
                        if (activeLoopIdxLocal >= 0) mv.iload(activeLoopIdxLocal); else mv.iconst_0();
                        mv.loadConstant(v.index()).invokeinterface(CD_CTX, "readEntityDouble", MTD_READ_ENT_DBL);
                    }
                    case FoldFormulaBinder.VAR_ENTITY_INT -> {
                        mv.aload(SLOT_CTX).loadConstant(activeLoopBufSlot);
                        if (activeLoopIdxLocal >= 0) mv.iload(activeLoopIdxLocal); else mv.iconst_0();
                        mv.loadConstant(v.index()).invokeinterface(CD_CTX, "readEntityInt", MTD_READ_ENT_INT).i2d();
                    }
                    default -> mv.dconst_0();
                }
            };
        }
    }
}

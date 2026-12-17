package com.aether.weave.api.fold.registry;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import org.jetbrains.annotations.Nullable;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.util.Objects;

/**
 * Zero-allocation primitive functional interfaces loaded into JDK 25 Hidden Classes via
 * {@code ConstantDescs.BSM_CLASS_DATA_AT} ({@code condy}) for monomorphic {@code invokeinterface}
 * dispatch without boxing or giant switch tables.
 */
public final class FoldExec {

    private FoldExec() {}

    @FunctionalInterface
    public interface ActionExec0 {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx);
    }

    @FunctionalInterface
    public interface ActionExec1D {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, double d0);
    }

    @FunctionalInterface
    public interface ActionExec1I {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, int i0);
    }

    @FunctionalInterface
    public interface ActionExec1D1I {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, double d0, int i0);
    }

    @FunctionalInterface
    public interface ActionExec2D1I {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, double d0, double d1, int i0);
    }

    @FunctionalInterface
    public interface ActionExec1O2I {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, @Nullable Object o0, int i0, int i1);
    }

    @FunctionalInterface
    public interface ActionExec1O {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, @Nullable Object o0);
    }

    @FunctionalInterface
    public interface ActionExec1O1D1I {
        void execute(FoldRuntimeContext ctx, int bufSlot, int entityIdx, @Nullable Object o0, double d0, int i0);
    }

    /** Fallback executor used by {@code FoldReferenceInterpreter} for {@link CustomBytecodeEmitter} actions. */
    @FunctionalInterface
    public interface ActionExecRaw {
        void execute(
                FoldRuntimeContext ctx,
                int bufSlot,
                int entityIdx,
                double[] dVals,
                int[] iVals,
                Object[] handles,
                @Nullable Object metadata
        );
    }

    @FunctionalInterface
    public interface MetricReader {
        double read(FoldRuntimeContext ctx);
    }

    /** Lightweight player-only metric reader reused by reactive aura evaluators outside combat frames. */
    @FunctionalInterface
    public interface PlayerMetricReader {
        double readPlayer(Object player);
    }

    @FunctionalInterface
    public interface EntityChecker {
        boolean test(FoldRuntimeContext ctx, @Nullable Object compiledArg);
    }

    @FunctionalInterface
    public interface EventModifierApplier {
        void apply(FoldRuntimeContext ctx, int opOrdinal, double value);
    }

    @FunctionalInterface
    public interface TargetPopulator {
        int populate(FoldRuntimeContext ctx, int bufSlot, @Nullable Object compiledSpec);
    }

    @FunctionalInterface
    public interface BitmaskEvaluator {
        boolean evaluate(Object player, @Nullable Object mainHandOverride, @Nullable Object offHandOverride);
    }

    @FunctionalInterface
    public interface DeliveryExecutor {
        void deliver(
                FoldRuntimeContext ctx,
                @Nullable Object compiledDelivery,
                boolean hasAnchorSpawn,
                CompiledTriggerHandler bodyHandler,
                double[] dConsts,
                int[] iConsts
        );
    }

    /** Helper exposed to {@link CustomBytecodeEmitter} for true compiler-builtin primitives. */
    public interface BytecodeEmitHelper {
        CodeBuilder code();
        int ctxSlot();
        int dConstsSlot();
        int iConstsSlot();
        void emitMathDouble(MathNode node);
        void emitMathInt(MathNode node);
        void emitEntityIdx(boolean inTargetLoop);
        void emitClassDataOrNull(int condyIndex);
        void emitTypedClassData(int condyIndex, ClassDesc type);
        int activeLoopBufSlot();
        int activeLoopIdxLocal();
    }

    /**
     * Optional custom JDK 25 {@link CodeBuilder} emitter for genuine compiler-builtin primitives
     * (deferred coalesced damage, inline state read-modify-write, budget-gated signal emission).
     */
    @FunctionalInterface
    public interface CustomBytecodeEmitter {
        void emit(
                BytecodeEmitHelper helper,
                int bufSlot,
                boolean inTargetLoop,
                MathNode[] dArgs,
                MathNode[] iArgs,
                int[] condyHandleIndices,
                @Nullable Object metadata
        );
    }

    /** Typed execution handle bound onto every lowered {@code LoweredAction}. */
    public sealed interface ExecBinding permits
            ExecBinding.Exec0,
            ExecBinding.Exec1D,
            ExecBinding.Exec1I,
            ExecBinding.Exec1D1I,
            ExecBinding.Exec2D1I,
            ExecBinding.Exec1O2I,
            ExecBinding.Exec1O,
            ExecBinding.Exec1O1D1I,
            ExecBinding.EventMod,
            ExecBinding.CustomEmit {

        /** Returns the singleton handle object to intern into Hidden Class {@code classData}, or {@code null} for custom emitters. */
        default @Nullable Object handleObject() { return null; }

        record Exec0(ActionExec0 fn) implements ExecBinding {
            public Exec0 { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1D(ActionExec1D fn) implements ExecBinding {
            public Exec1D { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1I(ActionExec1I fn) implements ExecBinding {
            public Exec1I { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1D1I(ActionExec1D1I fn) implements ExecBinding {
            public Exec1D1I { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec2D1I(ActionExec2D1I fn) implements ExecBinding {
            public Exec2D1I { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1O2I(ActionExec1O2I fn) implements ExecBinding {
            public Exec1O2I { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1O(ActionExec1O fn) implements ExecBinding {
            public Exec1O { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record Exec1O1D1I(ActionExec1O1D1I fn) implements ExecBinding {
            public Exec1O1D1I { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record EventMod(EventModifierApplier fn) implements ExecBinding {
            public EventMod { Objects.requireNonNull(fn, "fn"); }
            @Override public Object handleObject() { return fn; }
        }

        record CustomEmit(CustomBytecodeEmitter emitter, ActionExecRaw interpreterFallback) implements ExecBinding {
            public CustomEmit {
                Objects.requireNonNull(emitter, "emitter");
                Objects.requireNonNull(interpreterFallback, "interpreterFallback");
            }
        }
    }
}

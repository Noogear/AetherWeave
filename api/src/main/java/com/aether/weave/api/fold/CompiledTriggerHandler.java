package com.aether.weave.api.fold;

/**
 * Zero-overhead SAM target interface implemented by every Java 25 {@code java.lang.classfile}
 * Hidden Class emitted by AetherFold.
 *
 * <p>Multiple players with different skill levels / rune ranks who share the same post-optimization
 * DAG structure execute the exact same Hidden Class instance parameterized by their own
 * {@code dConsts} / {@code iConsts} arrays — preventing Metaspace churn and preserving C2 monomorphism.
 */
@FunctionalInterface
public interface CompiledTriggerHandler {
    CompiledTriggerHandler NOOP = (_, _, _) -> {};

    double[] EMPTY_DOUBLES = new double[0];
    int[] EMPTY_INTS = new int[0];

    void execute(FoldRuntimeContext ctx, double[] dConsts, int[] iConsts);
}

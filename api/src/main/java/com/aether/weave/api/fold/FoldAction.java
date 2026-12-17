package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

/**
 * Open extension contract for executable {@link MutationNode} actions handled by a registered
 * {@link com.aether.weave.api.fold.registry.FoldActionType}. Built-in actions and third-party
 * addon actions share the exact same lowering, optimization, condy bytecode emission, and
 * reference interpreter pipeline.
 */
public non-sealed interface FoldAction extends MutationNode {

    /** Primary registration key in {@link com.aether.weave.api.fold.registry.FoldRegistry#actions()}. */
    String actionTypeId();

    /** Optional target expression resolved by this action, or {@code null} if targetless. */
    default @Nullable TargetExpr target() {
        return null;
    }
}

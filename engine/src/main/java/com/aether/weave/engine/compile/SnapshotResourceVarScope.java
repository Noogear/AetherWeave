package com.aether.weave.engine.compile;

import com.aether.weave.api.spi.StrandRuntime;
import org.jetbrains.annotations.Nullable;

/** Thread-local variable scope backing resource max/regen formula evaluation against a snapshot. */
final class SnapshotResourceVarScope implements StrandRuntime.VarScope {
    int masterLevel;
    double @Nullable [] statValues;

    @Override
    public double builtin(int varSlot) {
        return (varSlot == StrandRuntime.VarScope.VAR_MASTER_LEVEL || varSlot == StrandRuntime.VarScope.VAR_LEVEL)
                ? masterLevel : 0.0;
    }

    @Override
    public double statAt(int statSlot) {
        double[] s = statValues;
        return (s != null && statSlot >= 0 && statSlot < s.length) ? s[statSlot] : 0.0;
    }
}

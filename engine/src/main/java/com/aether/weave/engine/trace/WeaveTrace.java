package com.aether.weave.engine.trace;

import com.aether.common.cooldown.CostTransaction;
import com.aether.trigger.debug.ExecutionTraceRecorder;
import com.aether.weave.api.WeaveKey;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Weave-specific pipeline trace payload and enums backed by {@link ExecutionTraceRecorder}.
 */
public final class WeaveTrace {

    private WeaveTrace() {}

    public enum Outcome {
        OK,
        SKIP_CHAIN_DEPTH,
        DENY_COND,
        SKIP_PLACED,
        SKIP_INTERNAL_BREAK,
        SKIP_SPAWNER,
        SKIP_TARGET_CD,
        COUNT_ACCUM,
        NO_ITEMS,
        NO_DIRECT_COST,
        DENY_ON_COOLDOWN,
        DENY_INSUFFICIENT_RESOURCE;

        public static Outcome fromCostFailure(CostTransaction.ReserveFailure.Reason reason) {
            return switch (reason) {
                case ON_COOLDOWN -> DENY_ON_COOLDOWN;
                case INSUFFICIENT_RESOURCE -> DENY_INSUFFICIENT_RESOURCE;
            };
        }
    }

    public enum CostStatus {
        NONE,
        RESERVED,
        SETTLED,
        REFUNDED;

        public static CostStatus from(@Nullable CostTransaction.Status status) {
            if (status == null) return NONE;
            return switch (status) {
                case RESERVED -> RESERVED;
                case SETTLED -> SETTLED;
                case REFUNDED -> REFUNDED;
            };
        }
    }

    public record Entry(
            long timestampMs,
            UUID targetPlayerId,
            WeaveKey skillId,
            String behaviorId,
            String triggerKey,
            @Nullable String sourceTag,
            int chainDepth,
            Outcome outcome,
            CostStatus costStatus,
            int affectedCount,
            long elapsedMicros,
            String detail
    ) {
        public String formatCompact() {
            String tag = sourceTag != null ? " tag=" + sourceTag : "";
            String depth = chainDepth > 0 ? " d=" + chainDepth : "";
            return "<dark_gray>[</dark_gray><aqua>Trace</aqua><dark_gray>]</dark_gray> "
                    + "<yellow>" + skillId + "</yellow><gray>#" + behaviorId + "</gray> "
                    + "<white>(" + triggerKey + ")</white>" + tag + depth
                    + " -> <green>" + outcome + "</green> "
                    + "<gray>cost=" + costStatus + " hits=" + affectedCount + " " + elapsedMicros + "μs</gray>"
                    + (detail != null && !detail.isEmpty() ? " <dark_gray>| " + detail + "</dark_gray>" : "");
        }
    }

    public static ExecutionTraceRecorder<WeaveKey, Entry> newRecorder(int ringCapacity) {
        return new ExecutionTraceRecorder<>(ringCapacity, Entry::targetPlayerId, Entry::skillId);
    }
}

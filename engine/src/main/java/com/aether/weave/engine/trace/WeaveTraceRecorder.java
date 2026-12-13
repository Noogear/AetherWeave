package com.aether.weave.engine.trace;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.runtime.CostTransaction;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Zero-overhead live pipeline debugger ({@code /weave trace <player> [skill]}).
 * When no trace sessions are active, {@link #isTracing(UUID)} exits on a single {@code volatile boolean} check.
 */
public final class WeaveTraceRecorder {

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

    public record TraceEntry(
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

    private record Subscription(UUID observerId, UUID targetPlayerId, @Nullable WeaveKey skillFilter, Consumer<TraceEntry> sink) {}

    private volatile boolean active;
    private final ConcurrentHashMap<UUID, Subscription> byObserver = new ConcurrentHashMap<>();
    private final Deque<TraceEntry> ring = new ArrayDeque<>(128);
    private final int ringCapacity;

    public WeaveTraceRecorder() {
        this(128);
    }

    public WeaveTraceRecorder(int ringCapacity) {
        this.ringCapacity = Math.max(16, ringCapacity);
    }

    public boolean isAnyActive() {
        return active;
    }

    public boolean isTracing(UUID targetPlayerId) {
        if (!active) return false;
        for (Subscription sub : byObserver.values()) {
            if (sub.targetPlayerId().equals(targetPlayerId)) return true;
        }
        return false;
    }

    public void subscribe(UUID observerId, UUID targetPlayerId, @Nullable WeaveKey skillFilter, Consumer<TraceEntry> sink) {
        byObserver.put(observerId, new Subscription(observerId, targetPlayerId, skillFilter, sink));
        active = true;
    }

    public boolean unsubscribe(UUID observerId) {
        boolean removed = byObserver.remove(observerId) != null;
        active = !byObserver.isEmpty();
        return removed;
    }

    public void record(TraceEntry entry) {
        if (!active) return;
        synchronized (ring) {
            if (ring.size() >= ringCapacity) ring.pollFirst();
            ring.addLast(entry);
        }
        for (Map.Entry<UUID, Subscription> e : byObserver.entrySet()) {
            Subscription sub = e.getValue();
            if (!sub.targetPlayerId().equals(entry.targetPlayerId())) continue;
            if (sub.skillFilter() != null && !sub.skillFilter().equals(entry.skillId())) continue;
            sub.sink().accept(entry);
        }
    }

    public List<TraceEntry> recent(int max) {
        synchronized (ring) {
            List<TraceEntry> out = new ArrayList<>(Math.min(max, ring.size()));
            var it = ring.descendingIterator();
            while (it.hasNext() && out.size() < max) {
                out.add(it.next());
            }
            return out;
        }
    }

    public void clearAll() {
        byObserver.clear();
        active = false;
        synchronized (ring) { ring.clear(); }
    }
}

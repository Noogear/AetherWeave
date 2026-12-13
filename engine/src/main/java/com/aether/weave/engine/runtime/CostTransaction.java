package com.aether.weave.engine.runtime;

import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Deferred 3-phase cost &amp; multi-charge cooldown transaction ({@code reserve -> execute -> settle/refund}).
 * Prevents burning cooldown charges or mana when a skill whiffs or all targets are blocked by protection.
 */
public final class CostTransaction {

    public enum Status { RESERVED, SETTLED, REFUNDED }

    public record ReserveFailure(Reason reason, String detail, long remainingMs) {
        public enum Reason { ON_COOLDOWN, INSUFFICIENT_RESOURCE }
    }

    public record ReserveOutcome(@Nullable CostTransaction transaction, @Nullable ReserveFailure failure) {
        public boolean ok() { return transaction != null; }
        public static ReserveOutcome success(CostTransaction tx) { return new ReserveOutcome(tx, null); }
        public static ReserveOutcome fail(ReserveFailure failure) { return new ReserveOutcome(null, failure); }
    }

    /** Multi-charge rechargeable cooldown bucket stored per player. */
    public static final class ChargeCooldownStore {
        private static final class Bucket {
            int charges;
            int maxCharges;
            long rechargeMs;
            long nextRechargeAtMs;

            void refresh(long nowMs, int max, long recharge) {
                this.maxCharges = Math.max(1, max);
                this.rechargeMs = Math.max(0L, recharge);
                if (this.charges >= this.maxCharges) {
                    this.charges = this.maxCharges;
                    this.nextRechargeAtMs = 0L;
                    return;
                }
                if (this.rechargeMs == 0L) {
                    this.charges = this.maxCharges;
                    this.nextRechargeAtMs = 0L;
                    return;
                }
                if (this.nextRechargeAtMs > 0L && nowMs >= this.nextRechargeAtMs) {
                    long gained = 1L + (nowMs - this.nextRechargeAtMs) / this.rechargeMs;
                    int next = (int) Math.min(this.maxCharges, this.charges + gained);
                    this.charges = next;
                    this.nextRechargeAtMs = next < this.maxCharges ? this.nextRechargeAtMs + gained * this.rechargeMs : 0L;
                }
            }
        }

        private record Snapshot(int charges, int maxCharges, long rechargeMs, long nextRechargeAtMs) {}

        private final Map<String, Bucket> buckets = new LinkedHashMap<>();

        public long remainingMs(String key, int maxCharges, long rechargeMs, long nowMs) {
            Bucket b = buckets.get(key);
            if (b == null) return 0L;
            b.refresh(nowMs, maxCharges, rechargeMs);
            if (b.charges > 0) return 0L;
            return Math.max(0L, b.nextRechargeAtMs - nowMs);
        }

        public int availableCharges(String key, int maxCharges, long rechargeMs, long nowMs) {
            Bucket b = buckets.get(key);
            if (b == null) return Math.max(1, maxCharges);
            b.refresh(nowMs, maxCharges, rechargeMs);
            return b.charges;
        }

        @Nullable Snapshot consumeCharge(String key, int maxCharges, long rechargeMs, long nowMs) {
            if (rechargeMs <= 0L) return null;
            int safeMax = Math.max(1, maxCharges);
            Bucket b = buckets.computeIfAbsent(key, _ -> {
                Bucket nb = new Bucket();
                nb.charges = safeMax;
                nb.maxCharges = safeMax;
                nb.rechargeMs = rechargeMs;
                return nb;
            });
            b.refresh(nowMs, safeMax, rechargeMs);
            if (b.charges <= 0) return null;
            Snapshot snap = new Snapshot(b.charges, b.maxCharges, b.rechargeMs, b.nextRechargeAtMs);
            b.charges--;
            if (b.nextRechargeAtMs == 0L) {
                b.nextRechargeAtMs = nowMs + rechargeMs;
            }
            return snap;
        }

        @Nullable Bucket prepareBucket(String key, int maxCharges, long rechargeMs, long nowMs) {
            int safeMax = Math.max(1, maxCharges);
            Bucket b = buckets.get(key);
            if (b != null) {
                b.refresh(nowMs, safeMax, rechargeMs);
                return b;
            }
            return null;
        }

        Snapshot consumePrepared(String key, @Nullable Bucket existing, int maxCharges, long rechargeMs, long nowMs) {
            int safeMax = Math.max(1, maxCharges);
            Bucket b = existing != null ? existing : buckets.computeIfAbsent(key, _ -> {
                Bucket nb = new Bucket();
                nb.charges = safeMax;
                nb.maxCharges = safeMax;
                nb.rechargeMs = rechargeMs;
                return nb;
            });
            Snapshot snap = new Snapshot(b.charges, b.maxCharges, b.rechargeMs, b.nextRechargeAtMs);
            b.charges--;
            if (b.nextRechargeAtMs == 0L) {
                b.nextRechargeAtMs = nowMs + rechargeMs;
            }
            return snap;
        }

        void restore(String key, Snapshot snap) {
            Bucket b = buckets.computeIfAbsent(key, _ -> new Bucket());
            b.charges = snap.charges();
            b.maxCharges = snap.maxCharges();
            b.rechargeMs = snap.rechargeMs();
            b.nextRechargeAtMs = snap.nextRechargeAtMs();
        }

        public void clear(String key) { buckets.remove(key); }
        public void clearAll() { buckets.clear(); }
    }

    /** Computes the lowest applicable cooldown multiplier from {@code cooldown.privilege}. */
    public static double privilegeMultiplier(Map<String, Double> privileges, Predicate<String> hasPermission) {
        if (privileges == null || privileges.isEmpty() || hasPermission == null) return 1.0;
        double best = 1.0;
        for (var e : privileges.entrySet()) {
            if (e.getValue() > 0.0 && e.getValue() < best && hasPermission.test(e.getKey())) {
                best = e.getValue();
            }
        }
        return best;
    }

    private final @Nullable Map<String, Double> resourcePool;
    private final Map<String, Double> reservedResources;
    private final double @Nullable [] resourceSlots;
    private final int @Nullable [] reservedSlotIndices;
    private final double @Nullable [] reservedSlotAmounts;
    private final int reservedSlotCount;
    private final ChargeCooldownStore cooldownStore;
    private final @Nullable String cooldownKey;
    private final @Nullable ChargeCooldownStore.Snapshot cooldownBackup;
    private final boolean refundOnMiss;
    private Status status = Status.RESERVED;

    private CostTransaction(
            @Nullable Map<String, Double> resourcePool,
            Map<String, Double> reservedResources,
            double @Nullable [] resourceSlots,
            int @Nullable [] reservedSlotIndices,
            double @Nullable [] reservedSlotAmounts,
            int reservedSlotCount,
            ChargeCooldownStore cooldownStore,
            @Nullable String cooldownKey,
            @Nullable ChargeCooldownStore.Snapshot cooldownBackup,
            boolean refundOnMiss
    ) {
        this.resourcePool = resourcePool;
        this.reservedResources = reservedResources;
        this.resourceSlots = resourceSlots;
        this.reservedSlotIndices = reservedSlotIndices;
        this.reservedSlotAmounts = reservedSlotAmounts;
        this.reservedSlotCount = reservedSlotCount;
        this.cooldownStore = cooldownStore;
        this.cooldownKey = cooldownKey;
        this.cooldownBackup = cooldownBackup;
        this.refundOnMiss = refundOnMiss;
    }

    /** Zero-map overload backed directly by a player session's dense resource slot array. */
    public static ReserveOutcome reserveSlots(
            double[] resourceSlots,
            CompiledBehaviorPlan.ResourceCost[] costs,
            double[] evaluatedAmounts,
            ChargeCooldownStore cooldownStore,
            @Nullable String cooldownKey,
            int maxCharges,
            long rechargeMs,
            long nowMs,
            boolean refundOnMiss
    ) {
        ChargeCooldownStore.Bucket bucket = null;
        boolean hasCd = cooldownKey != null && rechargeMs > 0L;
        if (hasCd) {
            bucket = cooldownStore.prepareBucket(cooldownKey, maxCharges, rechargeMs, nowMs);
            if (bucket != null && bucket.charges <= 0) {
                return ReserveOutcome.fail(new ReserveFailure(ReserveFailure.Reason.ON_COOLDOWN, cooldownKey, Math.max(0L, bucket.nextRechargeAtMs - nowMs)));
            }
        }
        int len = costs.length;
        int[] indices = null;
        double[] amounts = null;
        int count = 0;
        if (len > 0) {
            for (int i = 0; i < len; i++) {
                double needed = evaluatedAmounts[i];
                if (needed <= 0.0) continue;
                int slot = costs[i].slot();
                double have = (slot >= 0 && slot < resourceSlots.length) ? resourceSlots[slot] : 0.0;
                if (have + 1e-9 < needed) {
                    return ReserveOutcome.fail(new ReserveFailure(ReserveFailure.Reason.INSUFFICIENT_RESOURCE, costs[i].resourceId(), 0L));
                }
            }
            for (int i = 0; i < len; i++) {
                double needed = evaluatedAmounts[i];
                if (needed <= 0.0) continue;
                int slot = costs[i].slot();
                if (slot < 0 || slot >= resourceSlots.length) continue;
                if (indices == null) {
                    indices = new int[len];
                    amounts = new double[len];
                }
                resourceSlots[slot] = Math.max(0.0, resourceSlots[slot] - needed);
                indices[count] = slot;
                amounts[count] = needed;
                count++;
            }
        }
        ChargeCooldownStore.Snapshot backup = hasCd
                ? cooldownStore.consumePrepared(cooldownKey, bucket, maxCharges, rechargeMs, nowMs)
                : null;
        return ReserveOutcome.success(new CostTransaction(
                null, Map.of(), resourceSlots, indices, amounts, count, cooldownStore, cooldownKey, backup, refundOnMiss
        ));
    }

    public static ReserveOutcome reserve(
            Map<String, Double> resourcePool,
            Map<String, Double> requiredResources,
            ChargeCooldownStore cooldownStore,
            @Nullable String cooldownKey,
            int maxCharges,
            long rechargeMs,
            long nowMs,
            boolean refundOnMiss
    ) {
        ChargeCooldownStore.Bucket bucket = null;
        boolean hasCd = cooldownKey != null && rechargeMs > 0L;
        if (hasCd) {
            bucket = cooldownStore.prepareBucket(cooldownKey, maxCharges, rechargeMs, nowMs);
            if (bucket != null && bucket.charges <= 0) {
                return ReserveOutcome.fail(new ReserveFailure(ReserveFailure.Reason.ON_COOLDOWN, cooldownKey, Math.max(0L, bucket.nextRechargeAtMs - nowMs)));
            }
        }
        Map<String, Double> deducted = Map.of();
        if (!requiredResources.isEmpty()) {
            for (var req : requiredResources.entrySet()) {
                double needed = req.getValue();
                if (needed <= 0.0) continue;
                double have = resourcePool.getOrDefault(req.getKey(), 0.0);
                if (have + 1e-9 < needed) {
                    return ReserveOutcome.fail(new ReserveFailure(ReserveFailure.Reason.INSUFFICIENT_RESOURCE, req.getKey(), 0L));
                }
            }
            deducted = new LinkedHashMap<>(requiredResources.size() * 2);
            for (var req : requiredResources.entrySet()) {
                double needed = req.getValue();
                if (needed <= 0.0) continue;
                double have = resourcePool.getOrDefault(req.getKey(), 0.0);
                resourcePool.put(req.getKey(), Math.max(0.0, have - needed));
                deducted.put(req.getKey(), needed);
            }
        }
        ChargeCooldownStore.Snapshot backup = hasCd
                ? cooldownStore.consumePrepared(cooldownKey, bucket, maxCharges, rechargeMs, nowMs)
                : null;
        return ReserveOutcome.success(new CostTransaction(
                resourcePool, deducted, null, null, null, 0, cooldownStore, cooldownKey, backup, refundOnMiss
        ));
    }

    public Status complete(int affectedCount, boolean cancelled) {
        if (status != Status.RESERVED) return status;
        if (cancelled || (refundOnMiss && affectedCount <= 0)) {
            refund();
        } else {
            settle();
        }
        return status;
    }

    public void settle() {
        if (status == Status.RESERVED) {
            status = Status.SETTLED;
        }
    }

    public void refund() {
        if (status != Status.RESERVED) return;
        status = Status.REFUNDED;
        if (resourceSlots != null && reservedSlotIndices != null && reservedSlotAmounts != null) {
            for (int i = 0; i < reservedSlotCount; i++) {
                int slot = reservedSlotIndices[i];
                if (slot >= 0 && slot < resourceSlots.length) {
                    resourceSlots[slot] += reservedSlotAmounts[i];
                }
            }
        } else if (resourcePool != null) {
            for (var e : reservedResources.entrySet()) {
                resourcePool.merge(e.getKey(), e.getValue(), Double::sum);
            }
        }
        if (cooldownKey != null && cooldownBackup != null) {
            cooldownStore.restore(cooldownKey, cooldownBackup);
        }
    }

    public Status status() { return status; }
}

package com.aether.weave.engine.runtime;

import java.util.HashMap;
import java.util.Map;

/**
 * Shared {@code count} + {@code count-every} batch accumulator preserving fractional remainders
 * (used identically by both skill behaviors and XP sources).
 */
public final class BatchCounterTracker {

    public record StepResult(int triggers, double consumedAmount, double remainder) {
        public boolean triggered() { return triggers > 0; }
    }

    private final Map<String, Double> remainders = new HashMap<>();

    public StepResult record(String bucketKey, double delta, double every, boolean carryRemainder) {
        if (delta <= 0.0 || every <= 0.0) {
            return new StepResult(0, 0.0, remainders.getOrDefault(bucketKey, 0.0));
        }
        double total = remainders.getOrDefault(bucketKey, 0.0) + delta;
        int triggers = (int) Math.floor(total / every);
        if (triggers <= 0) {
            remainders.put(bucketKey, total);
            return new StepResult(0, 0.0, total);
        }
        double consumed = triggers * every;
        double rem = carryRemainder ? Math.max(0.0, total - consumed) : 0.0;
        if (rem < 1e-9) {
            remainders.remove(bucketKey);
            rem = 0.0;
        } else {
            remainders.put(bucketKey, rem);
        }
        return new StepResult(triggers, consumed, rem);
    }

    public double peekRemainder(String bucketKey) {
        return remainders.getOrDefault(bucketKey, 0.0);
    }

    public void clear(String bucketKey) {
        remainders.remove(bucketKey);
    }

    public void clearAll() {
        remainders.clear();
    }
}

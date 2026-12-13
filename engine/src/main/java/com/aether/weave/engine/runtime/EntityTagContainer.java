package com.aether.weave.engine.runtime;

import com.aether.weave.api.tag.WeaveTag;
import com.aether.weave.engine.compile.SlotTables;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Entity-thread-owned hierarchical tag container backed by pre-expanded {@code long[]} bitmasks.
 * Hot-path {@link #hasTagSlot(int)} compiles down to a single bitwise AND instruction.
 */
public final class EntityTagContainer {

    public record TagInstance(WeaveTag tag, int stacks, long expiresAtTick, @Nullable String source) {
        public boolean isExpired(long currentTick) {
            return expiresAtTick > 0L && currentTick >= expiresAtTick;
        }
    }

    private SlotTables.TagIndex index;
    private long[] bits;
    private final Map<WeaveTag, TagInstance> active = new HashMap<>();
    private int timedCount;

    public EntityTagContainer(SlotTables.TagIndex index) {
        this.index = index;
        this.bits = new long[index.wordCount()];
    }

    /** Re-indexes active tags after {@code /weave reload} without dropping entity state. */
    public void reindex(SlotTables.TagIndex newIndex) {
        this.index = newIndex;
        this.bits = new long[newIndex.wordCount()];
        rebuildBits();
    }

    public TagInstance add(WeaveTag tag, int stacksDelta, int maxStacks, long durationTicks, long currentTick, @Nullable String source) {
        TagInstance existing = active.get(tag);
        int baseStacks = (existing != null && !existing.isExpired(currentTick)) ? existing.stacks() : 0;
        int nextStacks = Math.max(1, maxStacks > 0 ? Math.min(maxStacks, baseStacks + stacksDelta) : baseStacks + stacksDelta);
        long expiry = durationTicks > 0L ? currentTick + durationTicks : 0L;
        if (existing != null && existing.expiresAtTick() > 0L) timedCount--;
        TagInstance created = new TagInstance(tag, nextStacks, expiry, source);
        active.put(tag, created);
        if (expiry > 0L) timedCount++;
        applyMask(tag);
        return created;
    }

    public boolean removeIfUnchanged(WeaveTag tag, TagInstance expected) {
        TagInstance current = active.get(tag);
        if (current != expected) return false;
        active.remove(tag);
        if (current.expiresAtTick() > 0L) timedCount--;
        rebuildBits();
        return true;
    }

    public boolean remove(WeaveTag tag) {
        TagInstance prev = active.remove(tag);
        if (prev == null) return false;
        if (prev.expiresAtTick() > 0L) timedCount--;
        rebuildBits();
        return true;
    }

    /** O(1) single-instruction bitmask check for known tag slots (includes ancestor prefixes). */
    public boolean hasTagSlot(int querySlot) {
        return SlotTables.TagIndex.hasSlot(bits, querySlot);
    }

    public boolean hasTag(WeaveTag query) {
        int slot = index.slotOf(query);
        if (slot >= 0) {
            return hasTagSlot(slot);
        }
        for (WeaveTag t : active.keySet()) {
            if (t.matches(query)) return true;
        }
        return false;
    }

    public int stacks(WeaveTag tag, long currentTick) {
        TagInstance inst = active.get(tag);
        if (inst == null || inst.isExpired(currentTick)) return 0;
        return inst.stacks();
    }

    public boolean hasTimedTags() {
        return timedCount > 0;
    }

    /** Evicts expired timed tags; returns {@code true} if at least one tag was removed. */
    public boolean purgeExpired(long currentTick) {
        if (timedCount <= 0) return false;
        boolean changed = false;
        Iterator<Map.Entry<WeaveTag, TagInstance>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            TagInstance inst = it.next().getValue();
            if (inst.isExpired(currentTick)) {
                it.remove();
                timedCount--;
                changed = true;
            }
        }
        if (changed) rebuildBits();
        return changed;
    }

    public void clear() {
        active.clear();
        timedCount = 0;
        Arrays.fill(bits, 0L);
    }

    public Map<WeaveTag, TagInstance> snapshot() {
        return Map.copyOf(active);
    }

    private void applyMask(WeaveTag tag) {
        int slot = index.slotOf(tag);
        if (slot < 0) return;
        long[] m = index.expandedMask(slot);
        for (int w = 0; w < bits.length; w++) {
            bits[w] |= m[w];
        }
    }

    private void rebuildBits() {
        Arrays.fill(bits, 0L);
        for (WeaveTag t : active.keySet()) {
            applyMask(t);
        }
    }
}

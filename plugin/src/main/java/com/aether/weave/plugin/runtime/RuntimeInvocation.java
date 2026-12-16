package com.aether.weave.plugin.runtime;

import com.aether.common.math.FastNumberParser;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.function.Function;

/**
 * Pooled, zero-parse lazy {@link InvocationContext} + typed {@link VarScope}.
 *
 * <p>Uses {@link ThreadLocal} frame reuse for synchronous depth-0 execution, lazy {@link #origin()}
 * materialization, dense array resource/stat reads, per-invocation deduplicated lock-free PlaceholderAPI
 * memoization, and selective immutable freezing when forking across ticks or Folia regions.
 */
public final class RuntimeInvocation implements InvocationContext, VarScope {

    private static final int BUILTIN_COUNT = 25;
    private static final int POOL_CAPACITY = 4;
    private static final double[] EMPTY_DOUBLES = new double[0];
    private static final String[] EMPTY_STRINGS = new String[0];

    private static final class FramePool {
        final RuntimeInvocation[] stack = new RuntimeInvocation[POOL_CAPACITY];
        int depth;

        FramePool() {
            for (int i = 0; i < POOL_CAPACITY; i++) stack[i] = new RuntimeInvocation(true);
        }
    }

    private static final ThreadLocal<FramePool> POOL = ThreadLocal.withInitial(FramePool::new);

    private record FrozenFrame(
            double[] builtins,
            double[] stats,
            double[] resources,
            double[] resourceMax,
            double[] papiDoubles,
            @Nullable String[] papiStrings
    ) {}

    private final boolean pooled;
    private final TargetSet scratch = new TargetSet();
    private final Location scratchLocA = new Location(null, 0, 0, 0);
    private final Location scratchLocB = new Location(null, 0, 0, 0);

    private TriggerPayload payload;
    private WeavePlayerManager.Session session;
    private WeaveRegistrySnapshot snapshot;
    private @Nullable CompiledPlayerWeave.BoundBehavior bound;
    private CompiledPapiSlot[] papiSlots = CompiledPapiSlot.EMPTY_ARRAY;
    private WeaveServices services;
    private Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup;
    private @Nullable FrozenFrame frozen;

    private double @Nullable [] papiDoubles;
    private @Nullable String @Nullable [] papiStrings;
    private long papiDoubleMask;
    private long papiStringMask;
    private boolean @Nullable [] papiDoubleOverflow;
    private boolean @Nullable [] papiStringOverflow;

    private double countAmount;
    private double targetCount;
    private double bounceIndex;
    private double stacks;
    private double stateCurrent;
    private double stateTriggerCount;
    private double stateRemainder;

    private RuntimeInvocation(boolean pooled) {
        this.pooled = pooled;
    }

    public RuntimeInvocation(
            TriggerPayload payload,
            WeavePlayerManager.Session session,
            WeaveRegistrySnapshot snapshot,
            @Nullable CompiledPlayerWeave.BoundBehavior bound,
            WeaveServices services,
            Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup
    ) {
        this(false);
        CompiledPapiSlot[] slots = (bound != null && bound.plan() != null) ? bound.plan().papiSlots() : CompiledPapiSlot.EMPTY_ARRAY;
        reset(payload, session, snapshot, bound, slots, services, sessionLookup, null);
    }

    public static RuntimeInvocation acquire(
            TriggerPayload payload,
            WeavePlayerManager.Session session,
            WeaveRegistrySnapshot snapshot,
            @Nullable CompiledPlayerWeave.BoundBehavior bound,
            CompiledPapiSlot[] papiSlots,
            WeaveServices services,
            Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup
    ) {
        FramePool pool = POOL.get();
        RuntimeInvocation frame = pool.depth < POOL_CAPACITY
                ? pool.stack[pool.depth++]
                : new RuntimeInvocation(false);
        frame.reset(payload, session, snapshot, bound, papiSlots, services, sessionLookup, null);
        return frame;
    }

    public void reset(
            TriggerPayload payload,
            WeavePlayerManager.Session session,
            WeaveRegistrySnapshot snapshot,
            @Nullable CompiledPlayerWeave.BoundBehavior bound,
            CompiledPapiSlot[] papiSlots,
            WeaveServices services,
            Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup,
            @Nullable FrozenFrame frozen
    ) {
        this.payload = payload;
        this.session = session;
        this.snapshot = snapshot;
        this.bound = bound;
        this.papiSlots = papiSlots != null ? papiSlots : CompiledPapiSlot.EMPTY_ARRAY;
        this.services = services;
        this.sessionLookup = sessionLookup;
        this.frozen = frozen;
        this.papiDoubleMask = 0L;
        this.papiStringMask = 0L;
        if (this.papiDoubleOverflow != null) Arrays.fill(this.papiDoubleOverflow, false);
        if (this.papiStringOverflow != null) Arrays.fill(this.papiStringOverflow, false);
        this.scratch.clear();
        this.countAmount = payload.countDelta;
        this.targetCount = 0.0;
        this.bounceIndex = 0.0;
        this.stacks = 0.0;
        this.stateCurrent = 0.0;
        this.stateTriggerCount = 0.0;
        this.stateRemainder = 0.0;
    }

    public void release() {
        if (!pooled) return;
        if (papiStrings != null) {
            long mask = papiStringMask;
            while (mask != 0L) {
                int idx = Long.numberOfTrailingZeros(mask);
                if (idx < papiStrings.length) papiStrings[idx] = null;
                mask &= mask - 1L;
            }
            if (papiStringOverflow != null) {
                Arrays.fill(papiStrings, 64, papiStrings.length, null);
                Arrays.fill(papiStringOverflow, false);
            }
        }
        if (papiDoubleOverflow != null) {
            Arrays.fill(papiDoubleOverflow, false);
        }
        this.papiDoubleMask = 0L;
        this.papiStringMask = 0L;
        this.scratch.clear();
        this.scratchLocA.setWorld(null);
        this.scratchLocB.setWorld(null);
        this.payload = null;
        this.session = null;
        this.snapshot = null;
        this.bound = null;
        this.papiSlots = CompiledPapiSlot.EMPTY_ARRAY;
        this.services = null;
        this.sessionLookup = null;
        this.frozen = null;
        FramePool pool = POOL.get();
        if (pool.depth > 0 && pool.stack[pool.depth - 1] == this) {
            pool.depth--;
        }
    }

    public WeavePlayerManager.Session session() { return session; }
    public WeaveRegistrySnapshot snapshot() { return snapshot; }
    public TriggerPayload payload() { return payload; }
    public @Nullable CompiledPlayerWeave.BoundBehavior bound() { return bound; }

    @Override public Player actor() { return payload.actor; }
    @Override public String triggerKey() { return payload.triggerKey; }
    @Override public @Nullable LivingEntity primaryEntity() { return payload.primaryEntity; }
    @Override public @Nullable Block eventBlock() { return payload.eventBlock; }
    @Override
    public @Nullable Location origin() {
        Location loc = payload.origin;
        if (loc == null && frozen == null && payload.actor != null) {
            loc = payload.actor.getLocation();
            payload.origin = loc;
        }
        return loc;
    }
    @Override public @Nullable Event rawEvent() { return payload.rawEvent; }
    @Override public @Nullable Player allyPlayer() { return payload.allyPlayer; }

    @Override public @Nullable WeaveKey skillId() { return bound != null ? bound.skill().id() : null; }
    @Override public @Nullable String disciplineKey() { return bound != null ? bound.skill().disciplineId().key() : null; }
    @Override public @Nullable String skillDisplayName() { return bound != null ? bound.skill().display().name() : null; }
    @Override public String behaviorId() { return bound != null ? bound.spec().id() : ""; }
    @Override public int activeLevel() { return bound != null ? bound.activeLevel() : session.state().masterLevel(); }
    @Override public @Nullable String sourceTag() { return bound != null ? bound.spec().sourceTag() : null; }
    @Override public long currentTick() { return session.currentTick(); }

    @Override
    public int preferenceBit(String key) {
        if (bound == null) return -1;
        return snapshot.slots().preferencesFor(bound.skill().id()).slotOf(key);
    }

    @Override
    public boolean hasPreferenceBit(int bit) {
        return bound != null && bound.hasPreferenceBit(bit);
    }

    @Override public VarScope vars() { return this; }
    @Override public TargetSet scratchTargets() { return scratch; }
    @Override public Location scratchLocationA() { return scratchLocA; }
    @Override public Location scratchLocationB() { return scratchLocB; }
    @Override public void setCountAmount(double value) { this.countAmount = value; }
    @Override public void setTargetCount(double value) { this.targetCount = value; }
    @Override public void setBounceIndex(double value) { this.bounceIndex = value; }
    @Override public void setStacks(double value) { this.stacks = value; }
    @Override public void setStateValues(double current, double triggerCount, double remainder) {
        this.stateCurrent = current;
        this.stateTriggerCount = triggerCount;
        this.stateRemainder = remainder;
    }

    @Override public double eventDamage() { return payload.eventDamage; }
    @Override public void setEventDamage(double value) { payload.eventDamage = value; }
    @Override public double fallDistance() { return payload.fallDistance; }
    @Override public double playerSpeed() { return payload.playerSpeed; }
    @Override public double expAmount() { return payload.expAmount; }
    @Override public double chargePct() { return payload.chargePct; }
    @Override public double countDelta() { return payload.countDelta; }
    @Override public boolean cancelled() { return payload.cancelled; }
    @Override public void setCancelled(boolean value) { payload.cancelled = value; }
    @Override public boolean preventDeath() { return payload.preventDeath; }
    @Override public void setPreventDeath(boolean value) { payload.preventDeath = value; }
    @Override public boolean preserveExp() { return payload.preserveExp; }
    @Override public void setPreserveExp(boolean value) { payload.preserveExp = value; }
    @Override public boolean autoSmelt() { return payload.autoSmelt; }
    @Override public void setAutoSmelt(boolean value) { payload.autoSmelt = value; }
    @Override public boolean dropToInventory() { return payload.dropToInventory; }
    @Override public void setDropToInventory(boolean value) { payload.dropToInventory = value; }
    @Override public double itemDamageMod() { return payload.itemDamageMod; }
    @Override public void setItemDamageMod(double value) { payload.itemDamageMod = value; }
    @Override public double expMod() { return payload.expMod; }
    @Override public void setExpMod(double value) { payload.expMod = value; }
    @Override public double foodMod() { return payload.foodMod; }
    @Override public void setFoodMod(double value) { payload.foodMod = value; }
    @Override public double anvilCostMod() { return payload.anvilCostMod; }
    @Override public void setAnvilCostMod(double value) { payload.anvilCostMod = value; }
    @Override public double anvilMaxCost() { return payload.anvilMaxCost; }
    @Override public void setAnvilMaxCost(double value) { payload.anvilMaxCost = value; }
    @Override public double anvilMaterialRepair() { return payload.anvilMaterialRepair; }
    @Override public void setAnvilMaterialRepair(double value) { payload.anvilMaterialRepair = value; }
    @Override public double lapisRefundChance() { return payload.lapisRefundChance; }
    @Override public void setLapisRefundChance(double value) { payload.lapisRefundChance = value; }
    @Override public double potionDurationMult() { return payload.potionDurationMult; }
    @Override public void setPotionDurationMult(double value) { payload.potionDurationMult = value; }
    @Override public WeaveServices services() { return services; }

    @Override
    public double builtin(int varSlot) {
        return switch (varSlot) {
            case VarScope.VAR_COUNT_AMOUNT -> countAmount;
            case VarScope.VAR_TARGET_COUNT -> targetCount;
            case VarScope.VAR_BOUNCE_INDEX -> bounceIndex;
            case VarScope.VAR_STACKS -> stacks;
            case VarScope.VAR_STATE_CURRENT -> stateCurrent;
            case VarScope.VAR_STATE_TRIGGER_COUNT -> stateTriggerCount;
            case VarScope.VAR_STATE_REMAINDER -> stateRemainder;
            default -> {
                FrozenFrame ff = this.frozen;
                if (ff != null) {
                    yield (varSlot >= 0 && varSlot < ff.builtins.length) ? ff.builtins[varSlot] : 0.0;
                }
                yield readLiveBuiltin(varSlot);
            }
        };
    }

    private double readLiveBuiltin(int slot) {
        Player p = payload.actor;
        return switch (slot) {
            case VarScope.VAR_HP -> p.getHealth();
            case VarScope.VAR_MAX_HP -> maxHp(p);
            case VarScope.VAR_HP_PCT -> {
                double m = maxHp(p);
                yield m > 0.0 ? p.getHealth() / m : 1.0;
            }
            case VarScope.VAR_FOOD -> p.getFoodLevel();
            case VarScope.VAR_Y -> {
                Location loc = p.getLocation(scratchLocA);
                if (loc == null) loc = p.getLocation();
                yield loc != null ? loc.getY() : 0.0;
            }
            case VarScope.VAR_EVENT_DAMAGE -> payload.eventDamage;
            case VarScope.VAR_FALL_DISTANCE -> payload.fallDistance > 0.0 ? payload.fallDistance : p.getFallDistance();
            case VarScope.VAR_PLAYER_SPEED -> payload.playerSpeed > 0.0 ? payload.playerSpeed : p.getVelocity().length();
            case VarScope.VAR_EXP_AMOUNT -> payload.expAmount;
            case VarScope.VAR_CHARGE_PCT -> payload.chargePct;
            case VarScope.VAR_TARGET_HP -> payload.primaryEntity != null ? payload.primaryEntity.getHealth() : 0.0;
            case VarScope.VAR_TARGET_MAX_HP -> payload.primaryEntity != null ? maxHp(payload.primaryEntity) : 20.0;
            case VarScope.VAR_TARGET_HP_PCT -> {
                LivingEntity t = payload.primaryEntity;
                if (t == null) yield 1.0;
                double tm = maxHp(t);
                yield tm > 0.0 ? t.getHealth() / tm : 1.0;
            }
            case VarScope.VAR_DISTANCE -> {
                LivingEntity t = payload.primaryEntity;
                if (t == null || t.getWorld() != p.getWorld()) yield 0.0;
                Location pLoc = p.getLocation(scratchLocA);
                if (pLoc == null) pLoc = p.getLocation();
                Location tLoc = t.getLocation(scratchLocB);
                if (tLoc == null) tLoc = t.getLocation();
                yield (pLoc != null && tLoc != null) ? pLoc.distance(tLoc) : 0.0;
            }
            case VarScope.VAR_LEVEL -> activeLevel();
            case VarScope.VAR_MASTER_LEVEL -> session.state().masterLevel();
            case VarScope.VAR_HELD_ENCHANT_COUNT -> countHeldEnchants(p);
            case VarScope.VAR_ACTIVE_EFFECT_COUNT -> p != null ? p.getActivePotionEffects().size() : 0.0;
            default -> 0.0;
        };
    }

    @Override
    public double statAt(int statSlot) {
        double[] stats = frozen != null ? frozen.stats : session.statValues();
        return (statSlot >= 0 && statSlot < stats.length) ? stats[statSlot] : 0.0;
    }

    @Override
    public double targetStatAt(int statSlot) {
        if (frozen != null) return 0.0;
        if (payload.primaryEntity instanceof Player tp) {
            var ts = sessionLookup.apply(tp);
            if (ts != null) {
                double[] tStats = ts.statValues();
                if (statSlot >= 0 && statSlot < tStats.length) return tStats[statSlot];
            }
        }
        return 0.0;
    }

    @Override
    public double resourceAt(int resSlot) {
        if (frozen != null) {
            return (resSlot >= 0 && resSlot < frozen.resources.length) ? frozen.resources[resSlot] : 0.0;
        }
        double[] vals = session.resourceValues();
        return (resSlot >= 0 && resSlot < vals.length) ? vals[resSlot] : session.resourceMax(resSlot, snapshot);
    }

    @Override
    public double maxResourceAt(int resSlot) {
        if (frozen != null) {
            return (resSlot >= 0 && resSlot < frozen.resourceMax.length) ? frozen.resourceMax[resSlot] : 0.0;
        }
        return session.resourceMax(resSlot, snapshot);
    }

    @Override
    public double stateValue(String fullStateKey) {
        if (fullStateKey == null) return 0.0;
        return session.state().stateStore().get(fullStateKey, null, session.currentTick());
    }

    @Override
    public @Nullable String papiString(int papiSlot) {
        FrozenFrame ff = this.frozen;
        if (ff != null) {
            return (papiSlot >= 0 && papiSlot < ff.papiStrings.length) ? ff.papiStrings[papiSlot] : null;
        }
        CompiledPapiSlot[] slots = this.papiSlots;
        if (papiSlot < 0 || papiSlot >= slots.length) return null;
        if (papiSlot < 64) {
            long bit = 1L << papiSlot;
            if ((papiStringMask & bit) != 0L) return papiStrings[papiSlot];
            ensureStringBuf(slots.length);
            String val = slots[papiSlot].evaluateString(payload.actor, payload.primaryEntity);
            papiStrings[papiSlot] = val;
            papiStringMask |= bit;
            return val;
        }
        int ov = papiSlot - 64;
        ensureStringBuf(slots.length);
        if (papiStringOverflow == null || papiStringOverflow.length <= ov) {
            papiStringOverflow = papiStringOverflow == null ? new boolean[slots.length - 64] : Arrays.copyOf(papiStringOverflow, slots.length - 64);
        }
        if (papiStringOverflow[ov]) return papiStrings[papiSlot];
        String val = slots[papiSlot].evaluateString(payload.actor, payload.primaryEntity);
        papiStrings[papiSlot] = val;
        papiStringOverflow[ov] = true;
        return val;
    }

    @Override
    public double papiDouble(int papiSlot) {
        FrozenFrame ff = this.frozen;
        if (ff != null) {
            return (papiSlot >= 0 && papiSlot < ff.papiDoubles.length) ? ff.papiDoubles[papiSlot] : 0.0;
        }
        CompiledPapiSlot[] slots = this.papiSlots;
        if (papiSlot < 0 || papiSlot >= slots.length) return 0.0;
        if (papiSlot < 64) {
            long bit = 1L << papiSlot;
            if ((papiDoubleMask & bit) != 0L) return papiDoubles[papiSlot];
            ensureDoubleBuf(slots.length);
            double val = FastNumberParser.parseDouble(papiString(papiSlot), slots[papiSlot].defaultValue());
            papiDoubles[papiSlot] = val;
            papiDoubleMask |= bit;
            return val;
        }
        int ov = papiSlot - 64;
        ensureDoubleBuf(slots.length);
        if (papiDoubleOverflow == null || papiDoubleOverflow.length <= ov) {
            papiDoubleOverflow = papiDoubleOverflow == null ? new boolean[slots.length - 64] : Arrays.copyOf(papiDoubleOverflow, slots.length - 64);
        }
        if (papiDoubleOverflow[ov]) return papiDoubles[papiSlot];
        double val = FastNumberParser.parseDouble(papiString(papiSlot), slots[papiSlot].defaultValue());
        papiDoubles[papiSlot] = val;
        papiDoubleOverflow[ov] = true;
        return val;
    }

    private void ensureDoubleBuf(int required) {
        if (papiDoubles == null || papiDoubles.length < required) {
            papiDoubles = papiDoubles == null ? new double[required] : Arrays.copyOf(papiDoubles, required);
        }
    }

    private void ensureStringBuf(int required) {
        if (papiStrings == null || papiStrings.length < required) {
            papiStrings = papiStrings == null ? new String[required] : Arrays.copyOf(papiStrings, required);
        }
    }

    @Override
    public InvocationContext fork(String nextTrigger, @Nullable LivingEntity primary, @Nullable Location origin, boolean freezeVars) {
        Location resolvedOrigin = origin != null ? origin.clone() : (freezeVars && origin() != null ? origin().clone() : payload.origin);
        TriggerPayload copy = new TriggerPayload(payload.actor, nextTrigger, resolvedOrigin);
        copy.primaryEntity = primary;
        copy.eventBlock = payload.eventBlock;
        copy.rawEvent = payload.rawEvent;
        copy.eventDamage = payload.eventDamage;
        copy.fallDistance = payload.fallDistance;
        copy.playerSpeed = payload.playerSpeed;
        copy.expAmount = payload.expAmount;
        copy.chargePct = payload.chargePct;
        copy.countDelta = payload.countDelta;
        copy.dropToInventory = payload.dropToInventory;
        copy.autoSmelt = payload.autoSmelt;
        FrozenFrame nextFrozen = freezeVars ? captureFrozenFrame() : this.frozen;
        RuntimeInvocation forked = new RuntimeInvocation(false);
        forked.reset(copy, session, snapshot, bound, papiSlots, services, sessionLookup, nextFrozen);
        forked.countAmount = this.countAmount;
        forked.targetCount = this.targetCount;
        forked.bounceIndex = this.bounceIndex;
        forked.stacks = this.stacks;
        forked.stateCurrent = this.stateCurrent;
        forked.stateTriggerCount = this.stateTriggerCount;
        forked.stateRemainder = this.stateRemainder;
        return forked;
    }

    private FrozenFrame captureFrozenFrame() {
        if (this.frozen != null) return this.frozen;
        double[] b = new double[BUILTIN_COUNT];
        Player p = payload.actor;
        double mhp = maxHp(p);
        b[VarScope.VAR_HP] = p.getHealth();
        b[VarScope.VAR_MAX_HP] = mhp;
        b[VarScope.VAR_HP_PCT] = mhp > 0.0 ? p.getHealth() / mhp : 1.0;
        b[VarScope.VAR_FOOD] = p.getFoodLevel();
        var pLoc = p.getLocation();
        b[VarScope.VAR_Y] = pLoc != null ? pLoc.getY() : 0.0;
        b[VarScope.VAR_EVENT_DAMAGE] = payload.eventDamage;
        b[VarScope.VAR_FALL_DISTANCE] = payload.fallDistance > 0.0 ? payload.fallDistance : p.getFallDistance();
        var pVel = p.getVelocity();
        b[VarScope.VAR_PLAYER_SPEED] = payload.playerSpeed > 0.0 ? payload.playerSpeed : (pVel != null ? pVel.length() : 0.0);
        b[VarScope.VAR_EXP_AMOUNT] = payload.expAmount;
        b[VarScope.VAR_CHARGE_PCT] = payload.chargePct;
        LivingEntity t = payload.primaryEntity;
        if (t != null) {
            double tm = maxHp(t);
            b[VarScope.VAR_TARGET_HP] = t.getHealth();
            b[VarScope.VAR_TARGET_MAX_HP] = tm;
            b[VarScope.VAR_TARGET_HP_PCT] = tm > 0.0 ? t.getHealth() / tm : 1.0;
            var tLoc = t.getLocation();
            b[VarScope.VAR_DISTANCE] = (pLoc != null && tLoc != null && t.getWorld() == p.getWorld()) ? pLoc.distance(tLoc) : 0.0;
        } else {
            b[VarScope.VAR_TARGET_HP_PCT] = 1.0;
        }
        b[VarScope.VAR_LEVEL] = activeLevel();
        b[VarScope.VAR_MASTER_LEVEL] = session.state().masterLevel();
        b[VarScope.VAR_HELD_ENCHANT_COUNT] = countHeldEnchants(p);
        var activeEffects = p != null ? p.getActivePotionEffects() : null;
        b[VarScope.VAR_ACTIVE_EFFECT_COUNT] = activeEffects != null ? activeEffects.size() : 0.0;

        double[] stats = session.statValues().clone();
        double[] res = session.resourceValues().clone();
        double[] resMax = session.resourceMaxValues().clone();

        int pLen = papiSlots.length;
        double[] pDoubles = pLen == 0 ? EMPTY_DOUBLES : new double[pLen];
        String[] pStrings = pLen == 0 ? EMPTY_STRINGS : new String[pLen];
        for (int i = 0; i < pLen; i++) {
            pStrings[i] = papiString(i);
            pDoubles[i] = papiDouble(i);
        }
        return new FrozenFrame(b, stats, res, resMax, pDoubles, pStrings);
    }

    public static double maxHp(LivingEntity entity) {
        if (entity == null || org.bukkit.Bukkit.getServer() == null) return 20.0;
        var attr = entity.getAttribute(Attribute.MAX_HEALTH);
        return attr != null ? attr.getValue() : 20.0;
    }

    private static int countHeldEnchants(@Nullable Player player) {
        if (player == null || player.getInventory() == null) return 0;
        var hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) return 0;
        return hand.getEnchantments().size();
    }
}

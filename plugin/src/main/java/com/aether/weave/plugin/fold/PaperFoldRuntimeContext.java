package com.aether.weave.plugin.fold;

import com.aether.common.math.FastNumberParser;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.BoundTrigger;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Zero-allocation pooled implementation of {@link FoldRuntimeContext} invoked directly by generated
 * JDK 25 Hidden Classes. Carries both entity buffers and block buffers plus delivered-target overrides
 * for {@code projectile}/{@code zone}/{@code beam} deliveries, with zero giant switch tables.
 */
public final class PaperFoldRuntimeContext implements PaperContextView {

    static final int MAX_QUERY_SLOTS = 8;
    static final int MAX_TARGETS_PER_BUF = 32;
    static final int MAX_BLOCKS_PER_BUF = 128;
    private static final int MAX_STAGED_DAMAGES = 32;
    private static final int MAX_FRAME_SLOTS = 16;

    private final FoldRuntime rt;
    private Player actor;
    private PlayerSession session;
    private WeaveRegistrySnapshot snap;
    private TriggerPayload payload;
    private @Nullable PaperFoldCompileSupport support;

    private final LivingEntity[][] targetBufs = new LivingEntity[MAX_QUERY_SLOTS][MAX_TARGETS_PER_BUF];
    private final int[] targetCounts = new int[MAX_QUERY_SLOTS];
    private final Block[][] targetBlockBufs = new Block[MAX_QUERY_SLOTS][MAX_BLOCKS_PER_BUF];
    private final int[] targetBlockCounts = new int[MAX_QUERY_SLOTS];
    private final @Nullable Location[] bufOrigins = new Location[MAX_QUERY_SLOTS];
    private final double[] frameVars = new double[MAX_FRAME_SLOTS];

    private final LivingEntity[] stagedTargets = new LivingEntity[MAX_STAGED_DAMAGES];
    private final double[] stagedAmounts = new double[MAX_STAGED_DAMAGES];
    private final int[] stagedPrimaryElem = new int[MAX_STAGED_DAMAGES];
    private final int[] stagedSecondaryElem = new int[MAX_STAGED_DAMAGES];
    private final double[] stagedConv = new double[MAX_STAGED_DAMAGES];
    private final int[] stagedModuleSlot = new int[MAX_STAGED_DAMAGES];
    private int stagedCount;

    private double sigArg0, sigArg1, sigArg2, sigArg3;
    private @Nullable LivingEntity currentTarget;
    private int currentTargetIndex;
    private int currentBufSlot = -1;
    private @Nullable List<LivingEntity> deliveredTargets;
    private @Nullable Location deliveredOrigin;
    int actionCount;
    boolean gatePassed;
    boolean stateDirty;
    @Nullable WeaveKey lastModuleId;
    private final Location scratchLocA = new Location(null, 0, 0, 0);
    private final Location scratchLocB = new Location(null, 0, 0, 0);

    PaperFoldRuntimeContext(FoldRuntime rt) {
        this.rt = rt;
    }

    void reset(Player actor, PlayerSession session, WeaveRegistrySnapshot snap,
               TriggerPayload payload, double s0, double s1, double s2, double s3) {
        this.actor = actor; this.session = session; this.snap = snap; this.payload = payload;
        this.support = rt.compileSupport();
        this.sigArg0 = s0; this.sigArg1 = s1; this.sigArg2 = s2; this.sigArg3 = s3;
        this.currentTarget = payload.primaryEntity;
        this.currentTargetIndex = 0; this.currentBufSlot = -1;
        this.deliveredTargets = null; this.deliveredOrigin = null;
        this.stagedCount = 0; this.actionCount = 0; this.gatePassed = false; this.stateDirty = false;
        this.lastModuleId = null;
        Arrays.fill(targetCounts, 0);
        Arrays.fill(targetBlockCounts, 0);
        Arrays.fill(bufOrigins, null);
        Arrays.fill(frameVars, 0.0);
    }

    void releaseRefs() {
        for (int b = 0; b < MAX_QUERY_SLOTS; b++) {
            int cnt = targetCounts[b];
            if (cnt > 0) Arrays.fill(targetBufs[b], 0, cnt, null);
            targetCounts[b] = 0;
            int bcnt = targetBlockCounts[b];
            if (bcnt > 0) Arrays.fill(targetBlockBufs[b], 0, bcnt, null);
            targetBlockCounts[b] = 0;
            bufOrigins[b] = null;
        }
        if (stagedCount > 0) { Arrays.fill(stagedTargets, 0, stagedCount, null); stagedCount = 0; }
        scratchLocA.setWorld(null); scratchLocB.setWorld(null);
        this.actor = null; this.session = null; this.snap = null; this.payload = null;
        this.support = null; this.currentTarget = null; this.lastModuleId = null;
        this.deliveredTargets = null; this.deliveredOrigin = null;
    }

    // ---- Accessors for Paper open mechanic handlers ----
    public FoldRuntime runtime() { return rt; }
    public Player actor() { return actor; }
    public PlayerSession session() { return session; }
    public WeaveRegistrySnapshot snapshot() { return snap; }
    public TriggerPayload payload() { return payload; }
    public WeaveServices services() { return rt.services(); }
    public @Nullable LivingEntity currentTarget() { return currentTarget != null ? currentTarget : payload.primaryEntity; }
    public int currentTargetIndex() { return currentTargetIndex; }
    public int currentTargetCount() { return (currentBufSlot >= 0 && currentBufSlot < MAX_QUERY_SLOTS) ? targetCounts[currentBufSlot] : 0; }
    public double sigArg(int index) {
        return switch (index) {
            case 0 -> sigArg0; case 1 -> sigArg1; case 2 -> sigArg2; case 3 -> sigArg3; default -> 0.0;
        };
    }
    public double distanceToCurrentTarget() {
        LivingEntity t = currentTarget;
        if (t == null || t.getWorld() != actor.getWorld()) return 0.0;
        Location a = actor.getLocation(scratchLocA), b = t.getLocation(scratchLocB);
        return (a != null && b != null) ? a.distance(b) : 0.0;
    }
    public void recordAction() { actionCount++; }
    public RuntimeInvocation acquireInvocation() {
        return RuntimeInvocation.acquire(payload, session, snap, CompiledPapiSlot.EMPTY_ARRAY, rt.services(), rt.sessionLookup());
    }

    /** Sets delivered targets for synchronous/async delivery execution and runs {@code bodyHandler}. */
    public void runWithDeliveredTargets(
            @Nullable List<LivingEntity> targets,
            @Nullable Location origin,
            CompiledTriggerHandler bodyHandler,
            double[] dConsts,
            int[] iConsts
    ) {
        List<LivingEntity> prevTargets = this.deliveredTargets;
        Location prevOrigin = this.deliveredOrigin;
        this.deliveredTargets = targets;
        this.deliveredOrigin = origin;
        try {
            bodyHandler.execute(this, dConsts, iConsts);
        } finally {
            this.deliveredTargets = prevTargets;
            this.deliveredOrigin = prevOrigin;
        }
    }

    /** Executes another skill by ID from {@code TriggerSkillAction}. */
    public void triggerSkill(WeaveKey skillId) {
        if (skillId == null) return;
        RuntimeInvocation inv = acquireInvocation();
        try {
            if (rt.triggerSkillById(actor, skillId, inv) > 0) actionCount++;
        } finally {
            inv.release();
        }
    }

    @Override public long bitmaskWord(int wordIndex) { return session.bitmaskWord(wordIndex); }
    @Override public int readPlayerInt(int stateSlot) { return session.readPlayerInt(stateSlot); }
    @Override public double readPlayerDouble(int stateSlot) { return session.readPlayerDouble(stateSlot); }
    @Override public void writePlayerInt(int stateSlot, int value) { session.writePlayerInt(stateSlot, value); stateDirty = true; }
    @Override public void writePlayerDouble(int stateSlot, double value) { session.writePlayerDouble(stateSlot, value); stateDirty = true; }
    @Override public int readEntityInt(int bufSlot, int idx, int stateSlot) { LivingEntity le = entityAt(bufSlot, idx); return le != null ? session.readEntityInt(le.getUniqueId(), stateSlot) : 0; }
    @Override public double readEntityDouble(int bufSlot, int idx, int stateSlot) { LivingEntity le = entityAt(bufSlot, idx); return le != null ? session.readEntityDouble(le.getUniqueId(), stateSlot) : 0.0; }
    @Override public void writeEntityInt(int bufSlot, int idx, int stateSlot, int value, int durationTicks) { LivingEntity le = entityAt(bufSlot, idx); if (le != null) session.writeEntityInt(le.getUniqueId(), stateSlot, value, durationTicks); }
    @Override public void writeEntityDouble(int bufSlot, int idx, int stateSlot, double value, int durationTicks) { LivingEntity le = entityAt(bufSlot, idx); if (le != null) session.writeEntityDouble(le.getUniqueId(), stateSlot, value, durationTicks); }
    @Override public double readFrameDouble(int frameSlot) { return (frameSlot >= 0 && frameSlot < MAX_FRAME_SLOTS) ? frameVars[frameSlot] : 0.0; }
    @Override public void writeFrameDouble(int frameSlot, double value) { if (frameSlot >= 0 && frameSlot < MAX_FRAME_SLOTS) frameVars[frameSlot] = value; }

    @Override public boolean anchorExists(int anchorSlot) { return rt.anchors().exists(actor.getUniqueId(), anchorSlot); }
    @Override public void spawnAnchor(int anchorSlot, int originKind, int originAnchorSlot, int ttlTicks, double tauntRadius) {
        Location loc = FoldSpatialExecutor.resolveOrigin(originKind, originAnchorSlot, actor, payload, rt.anchors());
        if (loc != null) { rt.anchors().spawn(actor, session, snap, anchorSlot, loc, ttlTicks, tauntRadius); actionCount++; }
    }
    @Override public void clearAnchor(int anchorSlot) { rt.anchors().clear(actor, session, snap, anchorSlot, false); actionCount++; }
    @Override public void swapWithAnchor(int anchorSlot) { rt.anchors().swapWith(actor, anchorSlot); actionCount++; }
    @Override public void teleportToAnchor(int anchorSlot) { rt.anchors().teleportTo(actor, anchorSlot); actionCount++; }

    @Override
    public double readMetric(int metricId) {
        FoldMetric m = support != null ? support.foldRegistry().metricAtSlot(metricId) : null;
        return m != null ? m.reader().read(this) : 0.0;
    }

    @Override public double readResource(int resourceSlot) { double[] vals = session.resourceValues(); return (resourceSlot >= 0 && resourceSlot < vals.length) ? vals[resourceSlot] : 0.0; }
    @Override public double readMaxResource(int resourceSlot) { return session.resourceMax(resourceSlot, snap); }
    @Override public double readStat(int statSlot) { double[] stats = session.statValues(); return (statSlot >= 0 && statSlot < stats.length) ? stats[statSlot] : 0.0; }
    @Override public double readTargetStat(int statSlot) {
        if (currentTarget instanceof Player tp) {
            PlayerSession ts = rt.sessionLookup().apply(tp);
            if (ts != null) { double[] s = ts.statValues(); if (statSlot >= 0 && statSlot < s.length) return s[statSlot]; }
        }
        return 0.0;
    }
    @Override public double distanceBetween(int oAKind, int oASlot, int oBKind, int oBSlot) {
        Location a = FoldSpatialExecutor.resolveOrigin(oAKind, oASlot, actor, payload, rt.anchors());
        Location b = FoldSpatialExecutor.resolveOrigin(oBKind, oBSlot, actor, payload, rt.anchors());
        return (a == null || b == null || a.getWorld() != b.getWorld()) ? Double.MAX_VALUE : a.distance(b);
    }

    @Override public boolean checkEntity(int checkKind, int argId, @Nullable Object condyArg) { return false; }

    @Override public boolean rollChance(double probability) {
        return probability >= 1.0 || (probability > 0.0 && ThreadLocalRandom.current().nextDouble() < probability);
    }
    @Override public double readPapiDouble(int papiSlot) {
        CompiledPapiSlot slot = support != null ? support.papiSlotAt(papiSlot) : null;
        return FastNumberParser.parseDouble(readPapiString(papiSlot), slot != null ? slot.defaultValue() : 0.0);
    }
    @Override public @Nullable String readPapiString(int papiSlot) {
        CompiledPapiSlot slot = support != null ? support.papiSlotAt(papiSlot) : null;
        return slot != null ? slot.evaluateString(actor, currentTarget) : null;
    }
    @Override public boolean checkCustomCond(Object compiledCondition) {
        if (!(compiledCondition instanceof CompiledCondition cc)) return true;
        RuntimeInvocation inv = acquireInvocation();
        try { return cc.test(inv, currentTarget); } finally { inv.release(); }
    }

    @Override
    public boolean tryGate(int gateId, double cooldownMs, int maxCharges, @Nullable Object gateHandle) {
        return FoldGateExecutor.tryGate(this, gateId, cooldownMs, maxCharges, gateHandle);
    }

    @Override public boolean checkBudget() { return true; }

    @Override public int querySelf(int bufSlot) { return fillSingle(bufSlot, actor, actor.getLocation()); }
    @Override public int queryVictim(int bufSlot) {
        if (deliveredTargets != null) return fillList(bufSlot, deliveredTargets, deliveredOrigin);
        LivingEntity v = payload.primaryEntity;
        return v != null ? fillSingle(bufSlot, v, v.getLocation()) : fillEmpty(bufSlot, null);
    }
    @Override public int queryEventBlock(int bufSlot) {
        if (payload.eventBlock != null) {
            return setBlocks(bufSlot, List.of(payload.eventBlock), payload.eventBlock.getLocation().add(0.5, 0.5, 0.5));
        }
        return fillEmpty(bufSlot, actor.getLocation());
    }
    @Override public int queryAnchorPoint(int bufSlot, int anchorSlot) { return fillEmpty(bufSlot, rt.anchors().locationOf(actor.getUniqueId(), anchorSlot)); }
    @Override public int querySphere(int bufSlot, int oKind, int oSlot, double radius, int teamOrd, boolean excl, int max, int sortOrd) {
        if (deliveredTargets != null) return fillList(bufSlot, deliveredTargets, deliveredOrigin);
        Location c = FoldSpatialExecutor.resolveOrigin(oKind, oSlot, actor, payload, rt.anchors());
        return c == null ? fillEmpty(bufSlot, null) : fillList(bufSlot, FoldSpatialExecutor.querySphere(rt.services(), actor, c, radius, teamOrd, excl, max, sortOrd, MAX_TARGETS_PER_BUF, snap), c);
    }
    @Override public int queryLine(int bufSlot, int fK, int fS, int tK, int tS, double len, double wid, int teamOrd, boolean excl, int max) {
        if (deliveredTargets != null) return fillList(bufSlot, deliveredTargets, deliveredOrigin);
        Location from = FoldSpatialExecutor.resolveOrigin(fK, fS, actor, payload, rt.anchors());
        if (from == null || from.getWorld() == null) return fillEmpty(bufSlot, null);
        Location to = (tK != ORIGIN_SELF || tS >= 0) ? FoldSpatialExecutor.resolveOrigin(tK, tS, actor, payload, rt.anchors()) : null;
        return fillList(bufSlot, FoldSpatialExecutor.queryLine(rt.services(), actor, from, to, len, wid, teamOrd, excl, max, MAX_TARGETS_PER_BUF), from);
    }
    @Override public int queryCone(int bufSlot, int oK, int oS, double range, double ang, int teamOrd, boolean excl, int max) {
        if (deliveredTargets != null) return fillList(bufSlot, deliveredTargets, deliveredOrigin);
        Location origin = FoldSpatialExecutor.resolveOrigin(oK, oS, actor, payload, rt.anchors());
        return origin == null ? fillEmpty(bufSlot, null) : fillList(bufSlot, FoldSpatialExecutor.queryCone(rt.services(), actor, origin, range, ang, teamOrd, excl, max, MAX_TARGETS_PER_BUF), origin);
    }
    @Override public int queryChain(int bufSlot, int sK, int sS, int bounces, double range, int teamOrd, boolean excl) {
        LivingEntity cur = (sK == ORIGIN_VICTIM && payload.primaryEntity != null) ? payload.primaryEntity : null;
        Location startLoc = cur != null ? cur.getLocation() : FoldSpatialExecutor.resolveOrigin(sK, sS, actor, payload, rt.anchors());
        return startLoc == null ? fillEmpty(bufSlot, null) : fillList(bufSlot, FoldSpatialExecutor.queryChain(rt.services(), actor, cur, startLoc, bounces, range, excl, MAX_TARGETS_PER_BUF), startLoc);
    }
    @Override public int queryRaycast(int bufSlot, double range, boolean stopOnBlock, int teamOrd, boolean excl) {
        if (deliveredTargets != null) return fillList(bufSlot, deliveredTargets, deliveredOrigin);
        LivingEntity hit = FoldSpatialExecutor.queryRaycast(rt.services(), actor, range, excl, snap);
        if (hit != null) return fillSingle(bufSlot, hit, hit.getLocation());
        Location eye = actor.getEyeLocation();
        double clamped = Math.min(Math.max(1.0, range), snap.runtimeRules().raycastMaxDistance());
        return fillEmpty(bufSlot, eye.clone().add(eye.getDirection().multiply(clamped)));
    }
    @Override public int queryCustom(int bufSlot, Object compiledTargeter) {
        if (!(compiledTargeter instanceof CompiledTargeter tc)) return fillEmpty(bufSlot, actor.getLocation());
        RuntimeInvocation inv = acquireInvocation();
        try {
            TargetSet ts = tc.resolve(inv, payload.origin);
            if (ts.blocks != null && !ts.blocks.isEmpty()) setBlocks(bufSlot, ts.blocks, ts.resolvedLocation());
            if (ts.singleEntity != null) return fillSingle(bufSlot, ts.singleEntity, ts.resolvedLocation());
            if (ts.entities != null && !ts.entities.isEmpty()) return fillList(bufSlot, ts.entities, ts.resolvedLocation());
            if (ts.blocks != null && !ts.blocks.isEmpty()) return 0;
            return fillEmpty(bufSlot, ts.resolvedLocation());
        } finally { inv.release(); }
    }

    @Override public int setBlocks(int bufSlot, List<?> blocks, @Nullable Object originLoc) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return 0;
        targetCounts[bufSlot] = 0;
        bufOrigins[bufSlot] = originLoc instanceof Location loc ? loc : null;
        if (blocks == null || blocks.isEmpty()) { targetBlockCounts[bufSlot] = 0; return 0; }
        int n = Math.min(MAX_BLOCKS_PER_BUF, blocks.size());
        Block[] buf = targetBlockBufs[bufSlot];
        int written = 0;
        for (int i = 0; i < n; i++) {
            if (blocks.get(i) instanceof Block b) buf[written++] = b;
        }
        targetBlockCounts[bufSlot] = written;
        return written;
    }
    @Override public int blockCount(int bufSlot) { return (bufSlot >= 0 && bufSlot < MAX_QUERY_SLOTS) ? targetBlockCounts[bufSlot] : 0; }
    @Override public @Nullable Object blockAt(int bufSlot, int idx) {
        return (bufSlot >= 0 && bufSlot < MAX_QUERY_SLOTS && idx >= 0 && idx < targetBlockCounts[bufSlot]) ? targetBlockBufs[bufSlot][idx] : null;
    }
    @Override public int setEntities(int bufSlot, List<?> entities, @Nullable Object originLoc) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return 0;
        targetBlockCounts[bufSlot] = 0;
        bufOrigins[bufSlot] = originLoc instanceof Location loc ? loc : null;
        if (entities == null || entities.isEmpty()) { targetCounts[bufSlot] = 0; return 0; }
        int n = Math.min(MAX_TARGETS_PER_BUF, entities.size());
        LivingEntity[] buf = targetBufs[bufSlot];
        int written = 0;
        for (int i = 0; i < n; i++) {
            if (entities.get(i) instanceof LivingEntity le) buf[written++] = le;
        }
        targetCounts[bufSlot] = written;
        return written;
    }
    @Override public int setSingleEntity(int bufSlot, @Nullable Object entity, @Nullable Object originLoc) {
        if (entity instanceof LivingEntity le) {
            return fillSingle(bufSlot, le, originLoc instanceof Location loc ? loc : le.getLocation());
        }
        return fillEmpty(bufSlot, originLoc instanceof Location loc ? loc : null);
    }
    @Override public int setEmptyTarget(int bufSlot, @Nullable Object originLoc) {
        return fillEmpty(bufSlot, originLoc instanceof Location loc ? loc : null);
    }

    @Override public int targetCount(int bufSlot) { return (bufSlot >= 0 && bufSlot < MAX_QUERY_SLOTS) ? targetCounts[bufSlot] : 0; }
    @Override public void bindCurrentTarget(int bufSlot, int entityIdx) {
        this.currentBufSlot = bufSlot; this.currentTargetIndex = entityIdx; this.currentTarget = entityAt(bufSlot, entityIdx);
    }

    @Override public void dealDamageDirect(int bufSlot, int idx, int pElem, int sElem, double ratio, double amount, int modSlot) {
        if (amount <= 0.0) return;
        LivingEntity t = entityAt(bufSlot, idx);
        if (t == null || !t.isValid() || t.isDead() || !rt.services().canDamageEntity(actor, t)) return;
        String modId = (modSlot >= 0 && modSlot < snap.slots().modules().size()) ? snap.slots().modules().keyAt(modSlot) : "weave";
        rt.services().dealSkillDamage(null, actor, t, amount, pElem, sElem, ratio, modId, null);
        actionCount++;
    }
    @Override public void stageDamage(int bufSlot, int idx, int pElem, int sElem, double ratio, double amount, int modSlot) {
        if (amount <= 0.0) return;
        LivingEntity t = entityAt(bufSlot, idx);
        if (t == null || !t.isValid() || t.isDead()) return;
        for (int i = 0; i < stagedCount; i++) {
            if (stagedTargets[i] == t && stagedPrimaryElem[i] == pElem && stagedSecondaryElem[i] == sElem) { stagedAmounts[i] += amount; return; }
        }
        if (stagedCount < MAX_STAGED_DAMAGES) {
            int i = stagedCount++;
            stagedTargets[i] = t; stagedAmounts[i] = amount; stagedPrimaryElem[i] = pElem;
            stagedSecondaryElem[i] = sElem; stagedConv[i] = ratio; stagedModuleSlot[i] = modSlot;
        } else dealDamageDirect(bufSlot, idx, pElem, sElem, ratio, amount, modSlot);
    }
    @Override public void flushStagedDamage() {
        int count = this.stagedCount;
        if (count == 0) return;
        this.stagedCount = 0;
        for (int i = 0; i < count; i++) {
            LivingEntity t = stagedTargets[i]; stagedTargets[i] = null;
            double amt = stagedAmounts[i];
            if (t == null || amt <= 0.0 || !t.isValid() || t.isDead() || !rt.services().canDamageEntity(actor, t)) continue;
            int mSlot = stagedModuleSlot[i];
            String modId = (mSlot >= 0 && mSlot < snap.slots().modules().size()) ? snap.slots().modules().keyAt(mSlot) : "weave";
            rt.services().dealSkillDamage(null, actor, t, amt, stagedPrimaryElem[i], stagedSecondaryElem[i], stagedConv[i], modId, null);
            actionCount++;
        }
    }

    @Override public void applyPotion(int b, int i, @Nullable Object pt, int amp, int dur) { if (FoldActionExecutor.applyPotion(rt.services(), actor, entityAt(b, i), pt, amp, dur)) actionCount++; }
    @Override public void heal(int b, int i, double amt) { if (FoldActionExecutor.heal(rt.services(), entityAt(b, i), amt)) actionCount++; }
    @Override public void shield(int b, int i, double amt, int dur) { if (FoldActionExecutor.shield(rt.services(), rt.shieldTracker(), entityAt(b, i), amt, dur)) actionCount++; }
    @Override public void ignite(int b, int i, int dur) { if (FoldActionExecutor.ignite(rt.services(), actor, entityAt(b, i), dur)) actionCount++; }
    @Override public void velocity(int b, int i, int mode, double pwr, double y) { if (FoldActionExecutor.velocity(rt.services(), actor, entityAt(b, i), mode, pwr, y)) actionCount++; }
    @Override public void cleanse(int b, int i, boolean debuffs, boolean curses) { if (FoldActionExecutor.cleanse(entityAt(b, i), debuffs, curses)) actionCount++; }
    @Override public void entityTag(int b, int i, Object tag, boolean rem, int dur) { if (FoldActionExecutor.entityTag(rt.services(), entityAt(b, i), tag, rem, dur)) actionCount++; }
    @Override public void applyEventModifier(int fieldId, int opOrd, double val) { /* Handled directly via condy EventModifierApplier */ }

    @Override public void playCue(int bufSlot, Object compiledCueBatch) {
        if (!(compiledCueBatch instanceof CompiledCueBatch batch) || batch.isEmpty()) return;
        Location loc = (bufSlot >= 0 && bufSlot < MAX_QUERY_SLOTS && bufOrigins[bufSlot] != null)
                ? bufOrigins[bufSlot] : (currentTarget != null ? currentTarget.getLocation() : actor.getLocation());
        RuntimeInvocation inv = acquireInvocation();
        try { rt.services().playCues(batch, loc, actor, null, inv); actionCount++; } finally { inv.release(); }
    }
    @Override public void invokeAtomicEffect(int bufSlot, Object compiledEffect) {
        if (!(compiledEffect instanceof CompiledEffect fx)) return;
        RuntimeInvocation inv = acquireInvocation();
        try {
            TargetSet ts = inv.scratchTargets();
            ts.clear();
            if (bufSlot >= 0 && bufSlot < MAX_QUERY_SLOTS) {
                int cnt = targetCounts[bufSlot];
                int bcnt = targetBlockCounts[bufSlot];
                ts.location = bufOrigins[bufSlot];
                if (cnt == 1) ts.singleEntity = targetBufs[bufSlot][0];
                else if (cnt > 1) {
                    List<LivingEntity> list = new ArrayList<>(cnt);
                    for (int i = 0; i < cnt; i++) list.add(targetBufs[bufSlot][i]);
                    ts.entities = list;
                }
                if (bcnt > 0) {
                    List<Block> blist = new ArrayList<>(bcnt);
                    for (int i = 0; i < bcnt; i++) blist.add(targetBlockBufs[bufSlot][i]);
                    ts.blocks = blist;
                }
            } else ts.singleEntity = currentTarget != null ? currentTarget : actor;
            actionCount += fx.execute(inv, ts);
        } finally { inv.release(); }
    }
    @Override public void emitSignal(int signalSlot, double a0, double a1, double a2, double a3) {
        CompiledPlayerBrain brain = session.compiled();
        if (brain == null) return;
        BoundTrigger sigTrigger = brain.signalAt(signalSlot);
        if (sigTrigger == null) return;
        flushStagedDamage();
        rt.executeTrigger(actor, session, snap, sigTrigger, payload, a0, a1, a2, a3);
    }

    private @Nullable LivingEntity entityAt(int bufSlot, int idx) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return currentTarget != null ? currentTarget : actor;
        return (idx >= 0 && idx < targetCounts[bufSlot]) ? targetBufs[bufSlot][idx] : null;
    }
    private int fillSingle(int bufSlot, LivingEntity e, @Nullable Location loc) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return 0;
        targetBlockCounts[bufSlot] = 0;
        targetBufs[bufSlot][0] = e; targetCounts[bufSlot] = 1; bufOrigins[bufSlot] = loc; return 1;
    }
    private int fillEmpty(int bufSlot, @Nullable Location loc) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return 0;
        targetBlockCounts[bufSlot] = 0;
        targetCounts[bufSlot] = 0; bufOrigins[bufSlot] = loc; return 0;
    }
    private int fillList(int bufSlot, List<LivingEntity> list, @Nullable Location loc) {
        if (bufSlot < 0 || bufSlot >= MAX_QUERY_SLOTS) return 0;
        targetBlockCounts[bufSlot] = 0;
        int n = Math.min(MAX_TARGETS_PER_BUF, list.size());
        LivingEntity[] buf = targetBufs[bufSlot];
        for (int i = 0; i < n; i++) buf[i] = list.get(i);
        targetCounts[bufSlot] = n; bufOrigins[bufSlot] = loc; return n;
    }
}

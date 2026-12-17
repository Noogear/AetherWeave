package com.aether.weave.plugin.combat;

import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.fold.RuntimeInvocation;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;

/** Evaluates and applies compiled skill damage, armor penetration, lifesteal, and crit cascades. */
public final class CombatDamageService {

    private static final ThreadLocal<DamagePipeline.CompiledEvalOut> EVAL_OUT =
            ThreadLocal.withInitial(DamagePipeline.CompiledEvalOut::new);

    private final @Nullable Plugin plugin;
    private final @Nullable AetherScheduler scheduler;
    private final Function<UUID, @Nullable PlayerSession> sessionLookup;
    private final EntityTagService tagService;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private volatile @Nullable TriggerSink critEventSink;

    public CombatDamageService(
            @Nullable Plugin plugin,
            @Nullable AetherScheduler scheduler,
            Function<UUID, @Nullable PlayerSession> sessionLookup,
            EntityTagService tagService,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.sessionLookup = sessionLookup;
        this.tagService = tagService;
        this.snapshotSupplier = snapshotSupplier;
    }

    public void bindCritSink(@Nullable TriggerSink sink) {
        this.critEventSink = sink;
    }

    public void dealSkillDamage(
            @Nullable InvocationContext invocation,
            Player actor, LivingEntity target, double amount,
            int primaryElementSlot, int secondaryElementSlot, double convertRatio,
            String skillId, @Nullable String sourceTag
    ) {
        RuntimeInvocation frame = invocation instanceof RuntimeInvocation ri ? ri : null;
        PlayerSession session = frame != null ? frame.session() : sessionLookup.apply(actor.getUniqueId());
        WeaveRegistrySnapshot snap = frame != null ? frame.snapshot() : snapshotSupplier.get();
        if (session == null || snap == null || amount <= 0.0) return;

        CompiledDamageType primaryDt = snap.damageTypeAt(primaryElementSlot);
        CompiledDamageType secondaryDt = secondaryElementSlot >= 0 ? snap.damageTypeAt(secondaryElementSlot) : null;
        var rules = snap.runtimeRules();
        double[] stats = session.statValues();
        int ccSlot = snap.critChanceStatSlot();
        int cdSlot = snap.critDamageStatSlot();
        double cc = (ccSlot >= 0 && ccSlot < stats.length) ? stats[ccSlot] : rules.defaultCritChance();
        double cd = (cdSlot >= 0 && cdSlot < stats.length) ? stats[cdSlot] : rules.defaultCritDamage();
        int lsSlot = snap.lifestealStatSlot();
        double lifestealRatio = (lsSlot >= 0 && lsSlot < stats.length) ? Math.max(0.0, Math.min(0.50, stats[lsSlot])) : 0.0;
        int penSlot = snap.armorPenStatSlot();
        double armorPen = (penSlot >= 0 && penSlot < stats.length) ? Math.max(0.0, Math.min(0.85, stats[penSlot])) : 0.0;
        double critRoll = ThreadLocalRandom.current().nextDouble();
        int nextDepth = DamagePipeline.currentChainDepth() + 1;

        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
            applySkillDamage(snap, session, actor, target, amount, primaryDt, secondaryDt, convertRatio,
                    cc, cd, critRoll, lifestealRatio, armorPen, nextDepth, skillId, sourceTag);
        } else if (plugin != null) {
            target.getScheduler().execute(plugin, () -> applySkillDamage(
                    snap, session, actor, target, amount, primaryDt, secondaryDt, convertRatio,
                    cc, cd, critRoll, lifestealRatio, armorPen, nextDepth, skillId, sourceTag), null, 1L);
        }
    }

    private void applySkillDamage(
            WeaveRegistrySnapshot snap,
            PlayerSession session,
            Player actor,
            LivingEntity target,
            double amount,
            CompiledDamageType primaryDt,
            @Nullable CompiledDamageType secondaryDt,
            double convertRatio,
            double cc,
            double cd,
            double critRoll,
            double lifestealRatio,
            double armorPen,
            int nextDepth,
            String skillId,
            @Nullable String sourceTag
    ) {
        if (!target.isValid() || target.isDead()) return;
        double primaryRes = readTargetResistance(target, primaryDt.resistanceStatSlot());
        double secondaryRes = secondaryDt != null ? readTargetResistance(target, secondaryDt.resistanceStatSlot()) : 0.0;

        double eveDamageMult = 0.0;
        if (tagService.hasEntityTag(target, snap.sunderTag())) eveDamageMult += 0.15;
        if (tagService.hasEntityTag(target, snap.arcaneEchoTag())) eveDamageMult += 0.15;
        CompiledTag galeTag = snap.galeCritTag();
        boolean hasGale = galeTag.actorSlot() >= 0
                ? session.tags().hasTagSlot(galeTag.actorSlot())
                : session.tags().hasTag(galeTag.tag());
        double eveCrit = hasGale ? 0.25 : 0.0;

        DamagePipeline.CompiledEvalOut out = EVAL_OUT.get();
        DamagePipeline.evaluateCompiled(
                amount, 0.0, primaryDt, secondaryDt, convertRatio,
                cc, cd, critRoll,
                0.0, 1.0, 0.0, primaryRes, secondaryRes, target.getAbsorptionAmount(),
                lifestealRatio, 0.0,
                0.0, eveCrit, eveDamageMult, out
        );
        double totalToApply = out.finalDamage + out.absorbedByShield;
        if (totalToApply <= 0.0) return;
        double primaryDmg = out.primaryDamage;
        double secondaryDmg = out.secondaryDamage;
        boolean pBypass = primaryDt.bypassArmor() || out.primaryBypassArmor;
        boolean hasSec = secondaryDt != null && secondaryDmg > 0.0;
        boolean sBypass = hasSec && (secondaryDt.bypassArmor() || out.secondaryBypassArmor);
        boolean critical = out.critical;
        double lifestealHeal = out.lifestealHeal;

        UUID actorId = actor.getUniqueId();
        DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
            if (pBypass && (!hasSec || sBypass)) {
                DamageSource src = DamageSource.builder(DamageType.GENERIC)
                        .withCausingEntity(actor).withDirectEntity(actor).build();
                target.damage(totalToApply, src);
            } else {
                double bypassAmt = (pBypass ? primaryDmg : 0.0) + (sBypass ? secondaryDmg : 0.0);
                double normalAmt = Math.max(0.0, totalToApply - bypassAmt);
                if (armorPen > 0.0 && normalAmt > 0.0) {
                    double penetrated = normalAmt * armorPen;
                    bypassAmt += penetrated;
                    normalAmt -= penetrated;
                }
                if (normalAmt > 0.0) {
                    target.damage(normalAmt, actor);
                }
                if (bypassAmt > 0.0 && target.isValid() && !target.isDead()) {
                    int prevNoDmg = target.getNoDamageTicks();
                    target.setNoDamageTicks(0);
                    DamageSource src = DamageSource.builder(DamageType.GENERIC)
                            .withCausingEntity(actor).withDirectEntity(actor).build();
                    target.damage(bypassAmt, src);
                    target.setNoDamageTicks(prevNoDmg);
                }
            }
        });
        if (lifestealHeal > 0.05) {
            if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(actor)) {
                if (actor.isOnline() && !actor.isDead()) {
                    actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + lifestealHeal));
                }
            } else if (scheduler != null) {
                scheduler.runForEntity(actor, () -> {
                    if (!actor.isOnline() || actor.isDead()) return;
                    actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + lifestealHeal));
                }, null);
            }
        }

        int critSlot = snap.critTriggerSlot();
        TriggerSink sink = this.critEventSink;
        if (critical && critSlot >= 0 && sink != null) {
            if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(actor)) {
                if (actor.isOnline()) {
                    DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
                        TriggerPayload critPayload = EventSubscriptionHub.borrowPayload(actor, "crit", target.getLocation());
                        try {
                            critPayload.primaryEntity = target;
                            critPayload.eventDamage = totalToApply;
                            sink.dispatchSlot(actor, critSlot, critPayload);
                        } finally {
                            EventSubscriptionHub.releasePayload(critPayload);
                        }
                    });
                }
            } else if (scheduler != null) {
                Location targetLoc = target.getLocation();
                scheduler.runForEntity(actor, () -> {
                    if (!actor.isOnline()) return;
                    DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
                        TriggerPayload critPayload = new TriggerPayload(actor, "crit", targetLoc);
                        critPayload.primaryEntity = target;
                        critPayload.eventDamage = totalToApply;
                        sink.dispatchSlot(actor, critSlot, critPayload);
                    });
                }, null);
            }
        }
    }

    private double readTargetResistance(LivingEntity target, int resistanceStatSlot) {
        if (resistanceStatSlot < 0 || !(target instanceof Player tp)) return 0.0;
        PlayerSession ts = sessionLookup.apply(tp.getUniqueId());
        if (ts == null) return 0.0;
        double[] tStats = ts.statValues();
        return resistanceStatSlot < tStats.length ? tStats[resistanceStatSlot] : 0.0;
    }
}

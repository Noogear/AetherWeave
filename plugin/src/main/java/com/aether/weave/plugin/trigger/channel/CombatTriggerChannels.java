package com.aether.weave.plugin.trigger.channel;

import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.TeamRelation;
import com.aether.runtime.slot.IndexTable;
import com.aether.trigger.filter.SpawnerEntityTracker;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.combat.CombatStateTracker;
import com.aether.weave.plugin.combat.EntityTagService;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.sandbox.SandboxServices;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Combat damage, crit, dodge, parry, and knockback trigger channels extracted from {@link BuiltinTriggerChannels}.
 */
final class CombatTriggerChannels {

    private final Plugin plugin;
    private final PlayerSessionStore sessions;
    private final CombatStateTracker combatState;
    private final EntityTagService entityTags;
    private final SandboxServices sandbox;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;

    CombatTriggerChannels(
            Plugin plugin,
            PlayerSessionStore sessions,
            CombatStateTracker combatState,
            EntityTagService entityTags,
            SandboxServices sandbox,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier
    ) {
        this.plugin = plugin;
        this.sessions = sessions;
        this.combatState = combatState;
        this.entityTags = entityTags;
        this.sandbox = sandbox;
        this.snapshotSupplier = snapshotSupplier;
    }

    void stageCombat(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, IndexTable trig, TriggerSink sink) {
        if (snap.usesCancelKnockback()) {
            hub.subscribe(EntityKnockbackEvent.class, EventPriority.HIGH, true, event -> {
                if (event.getEntity() instanceof Player p && combatState.isKnockbackImmune(p.getUniqueId())) {
                    event.setCancelled(true);
                }
            });
        }

        boolean aAttack = active.contains("attack");
        boolean aMelee = active.contains("melee_attack");
        boolean aCrit = active.contains("crit");
        boolean aDodge = active.contains("dodge");
        boolean aDamaged = active.contains("damaged");
        boolean aParry = active.contains("parry");
        boolean aAlly = active.contains("ally_damaged");
        boolean aDeathPrev = active.contains("death_prevent");
        boolean aFall = active.contains("fall_land");
        boolean anyEntityDamage = aAttack || aMelee || aCrit || aDodge || aDamaged || aParry || aAlly || aDeathPrev;

        int sAttack = trig.slotOf("attack");
        int sMelee = trig.slotOf("melee_attack");
        int sCrit = trig.slotOf("crit");
        int sDodge = trig.slotOf("dodge");
        int sDamaged = trig.slotOf("damaged");
        int sParry = trig.slotOf("parry");
        int sAlly = trig.slotOf("ally_damaged");
        int sDeathPrev = trig.slotOf("death_prevent");
        int sFall = trig.slotOf("fall_land");

        boolean aNegateFall = snap.usesNegateFall();
        if (aFall || aDeathPrev || aNegateFall || anyEntityDamage) {
            boolean needGeneric = aFall || aDeathPrev || aNegateFall;
            if (needGeneric) {
                hub.subscribe(EntityDamageEvent.class, EventPriority.HIGH, true, event -> {
                    if (event instanceof EntityDamageByEntityEvent edbe && anyEntityDamage) {
                        handleDamageByEntity(edbe, hub, sink, sAttack, sMelee, sCrit, sDodge, sDamaged, sParry, sAlly, sDeathPrev);
                        if (event.isCancelled()) return;
                    }
                    if (!(event.getEntity() instanceof Player p)) return;
                    if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                        if (combatState.isFallImmune(p.getUniqueId())) {
                            event.setCancelled(true);
                            return;
                        }
                        if (aFall && hub.hasDemand(sFall)) {
                            TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "fall_land", null);
                            try {
                                ctx.eventDamage = event.getDamage();
                                ctx.fallDistance = p.getFallDistance();
                                ctx.rawEvent = event;
                                sink.dispatchSlot(p, sFall, ctx);
                                event.setDamage(Math.max(0.0, ctx.eventDamage));
                                if (ctx.cancelled) {
                                    event.setCancelled(true);
                                    return;
                                }
                            } finally {
                                EventSubscriptionHub.releasePayload(ctx);
                            }
                        }
                    }
                    if (aDeathPrev && !(event instanceof EntityDamageByEntityEvent) && hub.hasDemand(sDeathPrev)
                            && p.getHealth() - event.getFinalDamage() <= 0.0) {
                        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "death_prevent", null);
                        try {
                            ctx.eventDamage = event.getDamage();
                            ctx.fallDistance = p.getFallDistance();
                            ctx.rawEvent = event;
                            sink.dispatchSlot(p, sDeathPrev, ctx);
                            if (ctx.preventDeath || ctx.cancelled) {
                                event.setCancelled(true);
                                p.setHealth(Math.max(1.0, p.getHealth()));
                            }
                        } finally {
                            EventSubscriptionHub.releasePayload(ctx);
                        }
                    }
                });
            } else {
                hub.subscribe(EntityDamageByEntityEvent.class, EventPriority.HIGH, true,
                        edbe -> handleDamageByEntity(edbe, hub, sink, sAttack, sMelee, sCrit, sDodge, sDamaged, sParry, sAlly, sDeathPrev));
            }
        }
    }

    private void handleDamageByEntity(
            EntityDamageByEntityEvent event, EventSubscriptionHub hub, TriggerSink sink,
            int sAttack, int sMelee, int sCrit, int sDodge, int sDamaged, int sParry, int sAlly, int sDeathPrev
    ) {
        if (!(event.getEntity() instanceof LivingEntity victim)) return;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        Player attacker = null;
        boolean melee = false;
        Entity damager = event.getDamager();
        boolean insideSkill = DamagePipeline.isInsideSkillDamage();
        if (damager instanceof Player p) {
            attacker = p;
            melee = !insideSkill;
        } else if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            attacker = p;
        }

        if (attacker != null && !attacker.getUniqueId().equals(victim.getUniqueId())) {
            combatState.markInCombat(attacker.getUniqueId());
            boolean isCrit = event.isCritical();
            double baseDmg = event.getDamage();
            if (!insideSkill && snap != null) {
                var aSess = sessions.session(attacker.getUniqueId());
                if (aSess != null) {
                    double[] stats = aSess.statValues();
                    int ccSlot = snap.critChanceStatSlot();
                    int cdSlot = snap.critDamageStatSlot();
                    double cc = (ccSlot >= 0 && ccSlot < stats.length) ? stats[ccSlot] : snap.runtimeRules().defaultCritChance();
                    int galeSlot = snap.galeCritTag().actorSlot();
                    if (galeSlot >= 0 && aSess.tags().hasTagSlot(galeSlot)) cc += 0.25;
                    if (!isCrit && cc > 0.0 && ThreadLocalRandom.current().nextDouble() < Math.min(1.0, cc)) {
                        double cd = (cdSlot >= 0 && cdSlot < stats.length) ? stats[cdSlot] : snap.runtimeRules().defaultCritDamage();
                        baseDmg *= Math.max(1.0, cd);
                        event.setDamage(baseDmg);
                        isCrit = true;
                        victim.getWorld().spawnParticle(Particle.CRIT, victim.getX(), victim.getY() + 1.0, victim.getZ(), 6, 0.25, 0.25, 0.25, 0.1);
                    }
                    if (entityTags.hasEntityTag(victim, snap.sunderTag())) {
                        baseDmg *= 1.15;
                        event.setDamage(baseDmg);
                    }
                }
            }
            if (hub.hasAnyDemand(sAttack, sMelee, sCrit)) {
                boolean fromSpawner = snap != null && snap.usesIgnoreSpawner() && SpawnerEntityTracker.isSpawnerMob(victim);
                final boolean finalCrit = isCrit;
                if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(attacker)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(attacker, "attack", null);
                    try {
                        ctx.primaryEntity = victim;
                        ctx.eventDamage = event.getDamage();
                        ctx.fromSpawner = fromSpawner;
                        ctx.rawEvent = event;
                        if (hub.hasDemand(sAttack)) sink.dispatchSlot(attacker, sAttack, ctx);
                        if (melee && hub.hasDemand(sMelee)) {
                            ctx.triggerKey = "melee_attack";
                            sink.dispatchSlot(attacker, sMelee, ctx);
                        }
                        if (finalCrit && hub.hasDemand(sCrit)) {
                            ctx.triggerKey = "crit";
                            sink.dispatchSlot(attacker, sCrit, ctx);
                        }
                        event.setDamage(Math.max(0.0, ctx.eventDamage));
                        if (ctx.cancelled) {
                            event.setCancelled(true);
                            return;
                        }
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    Player remote = attacker;
                    Location victimLoc = victim.getLocation();
                    double dmg = event.getDamage();
                    remote.getScheduler().execute(plugin, () -> {
                        if (!remote.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(remote, "attack", victimLoc);
                        ctx.primaryEntity = victim;
                        ctx.eventDamage = dmg;
                        ctx.fromSpawner = fromSpawner;
                        if (hub.hasDemand(sAttack)) sink.dispatchSlot(remote, sAttack, ctx);
                        if (finalCrit && hub.hasDemand(sCrit)) {
                            ctx.triggerKey = "crit";
                            sink.dispatchSlot(remote, sCrit, ctx);
                        }
                    }, null, 1L);
                }
            }
        }

        if (victim instanceof Player defender) {
            combatState.markInCombat(defender.getUniqueId());
            LivingEntity damagerLiving = damager instanceof LivingEntity le ? le
                    : (damager instanceof Projectile proj && proj.getShooter() instanceof LivingEntity sle ? sle : null);
            if (rollDodge(defender, snap)) {
                event.setCancelled(true);
                if (hub.hasDemand(sDodge)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(defender, "dodge", null);
                    try {
                        ctx.primaryEntity = damagerLiving;
                        ctx.eventDamage = event.getDamage();
                        ctx.rawEvent = event;
                        sink.dispatchSlot(defender, sDodge, ctx);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                }
                return;
            }
            if (hub.hasAnyDemand(sDamaged, sParry, sDeathPrev)) {
                TriggerPayload dCtx = EventSubscriptionHub.borrowPayload(defender, "damaged", null);
                try {
                    dCtx.primaryEntity = damagerLiving;
                    dCtx.eventDamage = event.getDamage();
                    dCtx.rawEvent = event;
                    if (hub.hasDemand(sDamaged)) sink.dispatchSlot(defender, sDamaged, dCtx);
                    if (defender.isBlocking() && hub.hasDemand(sParry)) {
                        dCtx.triggerKey = "parry";
                        sink.dispatchSlot(defender, sParry, dCtx);
                    }
                    event.setDamage(Math.max(0.0, dCtx.eventDamage));
                    if (dCtx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    if (hub.hasDemand(sAlly) && snap != null) {
                        if (dispatchAllyDamaged(defender, event, snap, sink, sAlly)) return;
                    }
                    if (hub.hasDemand(sDeathPrev) && defender.getHealth() - event.getFinalDamage() <= 0.0) {
                        dCtx.triggerKey = "death_prevent";
                        dCtx.eventDamage = event.getDamage();
                        sink.dispatchSlot(defender, sDeathPrev, dCtx);
                        if (dCtx.preventDeath || dCtx.cancelled) {
                            event.setCancelled(true);
                            defender.setHealth(Math.max(1.0, defender.getHealth()));
                        }
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(dCtx);
                }
            } else if (hub.hasDemand(sAlly) && snap != null) {
                dispatchAllyDamaged(defender, event, snap, sink, sAlly);
            }
        }
    }

    private boolean dispatchAllyDamaged(Player defender, EntityDamageByEntityEvent event, WeaveRegistrySnapshot snap, TriggerSink sink, int sAlly) {
        double r = snap.runtimeRules().allyDamageRadius();
        double ry = snap.runtimeRules().allyDamageVerticalRadius();
        for (Entity near : defender.getNearbyEntities(r, ry, r)) {
            if (!(near instanceof Player ally) || ally.getUniqueId().equals(defender.getUniqueId())) continue;
            if ((FoldRuntime.IS_FOLIA && !Bukkit.isOwnedByCurrentRegion(ally))
                    || sandbox.combatProtection().relation(ally, defender) != TeamRelation.ALLY) continue;
            TriggerPayload aCtx = EventSubscriptionHub.borrowPayload(ally, "ally_damaged", null);
            try {
                aCtx.allyPlayer = defender;
                aCtx.primaryEntity = defender;
                aCtx.eventDamage = event.getDamage();
                aCtx.rawEvent = event;
                sink.dispatchSlot(ally, sAlly, aCtx);
                event.setDamage(Math.max(0.0, aCtx.eventDamage));
                if (aCtx.cancelled) {
                    event.setCancelled(true);
                    return true;
                }
            } finally {
                EventSubscriptionHub.releasePayload(aCtx);
            }
        }
        return false;
    }

    private boolean rollDodge(Player defender, WeaveRegistrySnapshot snap) {
        if (snap == null) return false;
        int slot = snap.dodgeStatSlot();
        if (slot < 0) return false;
        var session = sessions.session(defender.getUniqueId());
        if (session == null || slot >= session.statValues().length) return false;
        double chance = Math.min(snap.runtimeRules().maxDodgeChance(), session.statValues()[slot]);
        return chance > 0.0 && ThreadLocalRandom.current().nextDouble() < chance;
    }
}

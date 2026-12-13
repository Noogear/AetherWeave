package com.aether.weave.plugin.runtime.triggers;

import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.api.tag.WeaveTag;
import com.aether.weave.engine.combat.DamagePipeline;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.runtime.ChargeStateMachine;
import com.aether.weave.plugin.runtime.EventSubscriptionHub;
import com.aether.weave.plugin.runtime.HostWeaveServices;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Combat, death, and projectile trigger channels extracted from {@link BuiltinTriggerChannels}.
 */
final class CombatTriggerChannels {

    private final Plugin plugin;
    private final HostWeaveServices services;
    private final WeavePlayerManager players;
    private final WorldSandboxService worldSandbox;
    private final ChargeStateMachine chargeMachine;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final NamespacedKey spawnerKey;

    CombatTriggerChannels(
            Plugin plugin,
            HostWeaveServices services,
            WeavePlayerManager players,
            WorldSandboxService worldSandbox,
            ChargeStateMachine chargeMachine,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            NamespacedKey spawnerKey
    ) {
        this.plugin = plugin;
        this.services = services;
        this.players = players;
        this.worldSandbox = worldSandbox;
        this.chargeMachine = chargeMachine;
        this.snapshotSupplier = snapshotSupplier;
        this.spawnerKey = spawnerKey;
    }

    void stageCombat(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        if (snap.usesIgnoreSpawner()) {
            hub.subscribe(CreatureSpawnEvent.class, EventPriority.MONITOR, true, event -> {
                if (event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.SPAWNER) {
                    event.getEntity().getPersistentDataContainer().set(spawnerKey, PersistentDataType.BYTE, (byte) 1);
                }
            });
        }
        if (snap.usesCancelKnockback()) {
            hub.subscribe(EntityKnockbackEvent.class, EventPriority.HIGH, true, event -> {
                if (event.getEntity() instanceof Player p && services.isKnockbackImmune(p.getUniqueId())) {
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
                        if (services.isFallImmune(p.getUniqueId())) {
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

        boolean aKill = active.contains("kill");
        boolean aNearDeath = active.contains("entity_death_near");
        if (aKill || aNearDeath) {
            int sKill = trig.slotOf("kill");
            int sNear = trig.slotOf("entity_death_near");
            boolean checkSpawner = snap.usesIgnoreSpawner();
            double nearR = snap.runtimeRules().deathNearRadius();
            double nearY = snap.runtimeRules().deathNearVerticalRadius();
            hub.subscribe(EntityDeathEvent.class, EventPriority.MONITOR, false, event -> {
                boolean wantKill = aKill && hub.hasDemand(sKill);
                boolean wantNear = aNearDeath && hub.hasDemand(sNear);
                if (!wantKill && !wantNear) return;
                LivingEntity victim = event.getEntity();
                boolean fromSpawner = checkSpawner && isSpawnerMob(victim);
                Location deathLoc = victim.getLocation();
                Player killer = wantKill ? victim.getKiller() : null;
                if (killer != null) {
                    if (Bukkit.isOwnedByCurrentRegion(killer)) {
                        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(killer, "kill", deathLoc);
                        try {
                            ctx.primaryEntity = victim;
                            ctx.fromSpawner = fromSpawner;
                            ctx.rawEvent = event;
                            sink.dispatchSlot(killer, sKill, ctx);
                        } finally {
                            EventSubscriptionHub.releasePayload(ctx);
                        }
                    } else {
                        killer.getScheduler().execute(plugin, () -> {
                            if (!killer.isOnline()) return;
                            TriggerPayload ctx = new TriggerPayload(killer, "kill", deathLoc);
                            ctx.primaryEntity = victim;
                            ctx.fromSpawner = fromSpawner;
                            sink.dispatchSlot(killer, sKill, ctx);
                        }, null, 1L);
                    }
                }
                if (wantNear) {
                    for (Entity near : victim.getNearbyEntities(nearR, nearY, nearR)) {
                        if (near instanceof Player p && Bukkit.isOwnedByCurrentRegion(p)) {
                            TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "entity_death_near", deathLoc);
                            try {
                                ctx.primaryEntity = victim;
                                ctx.fromSpawner = fromSpawner;
                                ctx.rawEvent = event;
                                sink.dispatchSlot(p, sNear, ctx);
                            } finally {
                                EventSubscriptionHub.releasePayload(ctx);
                            }
                        }
                    }
                }
            });
        }

        int sDeath = trig.slotOf("death");
        boolean aDeath = active.contains("death");
        hub.subscribe(PlayerDeathEvent.class, EventPriority.HIGH, false, event -> {
            Player p = event.getEntity();
            worldSandbox.releaseEscrowOnDeath(p, event.getKeepInventory(), event.getDrops());
            services.clearRewind(p.getUniqueId());
            chargeMachine.cancel(p, false);
            if (!aDeath || !hub.hasDemand(sDeath)) return;
            TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "death", null);
            try {
                ctx.rawEvent = event;
                sink.dispatchSlot(p, sDeath, ctx);
                if (ctx.preserveExp) {
                    event.setKeepLevel(true);
                    event.setDroppedExp(0);
                }
            } finally {
                EventSubscriptionHub.releasePayload(ctx);
            }
        });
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
            services.markInCombat(attacker.getUniqueId());
            boolean isCrit = event.isCritical();
            double baseDmg = event.getDamage();
            if (!insideSkill && snap != null) {
                var aSess = players.session(attacker.getUniqueId());
                if (aSess != null) {
                    double[] stats = aSess.statValues();
                    int ccSlot = snap.critChanceStatSlot();
                    int cdSlot = snap.critDamageStatSlot();
                    double cc = (ccSlot >= 0 && ccSlot < stats.length) ? stats[ccSlot] : snap.runtimeRules().defaultCritChance();
                    int galeSlot = snap.slots().tags().slotOf("state.gale_crit");
                    if (galeSlot >= 0 && aSess.tags().hasTagSlot(galeSlot)) cc += 0.25;
                    if (!isCrit && cc > 0.0 && ThreadLocalRandom.current().nextDouble() < Math.min(1.0, cc)) {
                        double cd = (cdSlot >= 0 && cdSlot < stats.length) ? stats[cdSlot] : snap.runtimeRules().defaultCritDamage();
                        baseDmg *= Math.max(1.0, cd);
                        event.setDamage(baseDmg);
                        isCrit = true;
                        victim.getWorld().spawnParticle(Particle.CRIT, victim.getLocation().add(0, 1.0, 0), 6, 0.25, 0.25, 0.25, 0.1);
                    }
                    CompiledTag sunderTag = new CompiledTag(WeaveTag.of("state.marked.sunder"),
                            snap.slots().tags().slotOf("state.marked.sunder"),
                            snap.runtimeRules().entityTagPrefix() + "state.marked.sunder");
                    if (services.hasEntityTag(victim, sunderTag)) {
                        baseDmg *= 1.15;
                        event.setDamage(baseDmg);
                    }
                }
            }
            if (hub.hasAnyDemand(sAttack, sMelee, sCrit)) {
                boolean fromSpawner = snap != null && snap.usesIgnoreSpawner() && isSpawnerMob(victim);
                final boolean finalCrit = isCrit;
                if (Bukkit.isOwnedByCurrentRegion(attacker)) {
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
            services.markInCombat(defender.getUniqueId());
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
            if (!Bukkit.isOwnedByCurrentRegion(ally) || !services.isAlly(ally, defender)) continue;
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
        var session = players.session(defender.getUniqueId());
        if (session == null || slot >= session.statValues().length) return false;
        double chance = Math.min(snap.runtimeRules().maxDodgeChance(), session.statValues()[slot]);
        return chance > 0.0 && ThreadLocalRandom.current().nextDouble() < chance;
    }

    void stageProjectiles(EventSubscriptionHub hub, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        if (active.contains("shoot_bow")) {
            int slot = trig.slotOf("shoot_bow");
            hub.subscribe(EntityShootBowEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity() instanceof Player p)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "shoot_bow", null);
                try {
                    ctx.chargePct = event.getForce();
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("projectile_launch")) {
            int slot = trig.slotOf("projectile_launch");
            hub.subscribe(ProjectileLaunchEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getEntity().getLocation();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "projectile_launch", loc);
                    try {
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (p.isOnline()) sink.dispatchSlot(p, slot, new TriggerPayload(p, "projectile_launch", loc));
                    }, null, 1L);
                }
            });
        }
        if (active.contains("projectile_hit")) {
            int slot = trig.slotOf("projectile_hit");
            hub.subscribe(ProjectileHitEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getEntity().getLocation();
                LivingEntity hitEnt = event.getHitEntity() instanceof LivingEntity le ? le : null;
                Block hitBlock = event.getHitBlock();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "projectile_hit", loc);
                    try {
                        ctx.primaryEntity = hitEnt;
                        ctx.eventBlock = hitBlock;
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(p, "projectile_hit", loc);
                        ctx.primaryEntity = hitEnt;
                        ctx.eventBlock = hitBlock;
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
    }

    private boolean isSpawnerMob(Entity entity) {
        return entity.getPersistentDataContainer().has(spawnerKey, PersistentDataType.BYTE);
    }
}

package com.aether.weave.plugin.trigger.channel;

import com.aether.runtime.slot.IndexTable;
import com.aether.trigger.filter.SpawnerEntityTracker;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.sandbox.SandboxServices;
import com.aether.weave.plugin.trigger.ChargeStateMachine;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.plugin.Plugin;

import java.util.Set;

/**
 * Death, kill, and projectile trigger channels extracted from {@link CombatTriggerChannels}.
 */
final class DeathAndProjectileChannels {

    private final Plugin plugin;
    private final SandboxServices sandbox;
    private final ChargeStateMachine chargeMachine;

    DeathAndProjectileChannels(Plugin plugin, SandboxServices sandbox, ChargeStateMachine chargeMachine) {
        this.plugin = plugin;
        this.sandbox = sandbox;
        this.chargeMachine = chargeMachine;
    }

    void stageDeathAndKill(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, IndexTable trig, TriggerSink sink) {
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
                boolean fromSpawner = checkSpawner && SpawnerEntityTracker.isSpawnerMob(victim);
                Location deathLoc = victim.getLocation();
                Player killer = wantKill ? victim.getKiller() : null;
                if (killer != null) {
                    if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(killer)) {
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
                        if (near instanceof Player p && (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(p))) {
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
            sandbox.worldSandbox().releaseEscrowOnDeath(p, event.getKeepInventory(), event.getDrops());
            sandbox.rewindBuffer().clear(p.getUniqueId());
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

    void stageProjectiles(EventSubscriptionHub hub, Set<String> active, IndexTable trig, TriggerSink sink) {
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
                if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(p)) {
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
                if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(p)) {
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
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
    }
}

package com.aether.weave.plugin.runtime.triggers;

import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.runtime.spatial.AsyncSpatialEngine;
import com.aether.runtime.spatial.PlayerPose;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.tag.WeaveTag;
import com.aether.weave.engine.combat.DamagePipeline;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.plugin.runtime.ChargeStateMachine;
import com.aether.weave.plugin.runtime.EventSubscriptionHub;
import com.aether.weave.plugin.runtime.HostWeaveServices;
import com.aether.weave.plugin.runtime.MidairJumpGuard;
import com.aether.weave.plugin.runtime.VanillaSmeltResolver;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.plugin.sandbox.TempBlockService;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.keys.tags.EnchantmentTagKeys;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.Levelled;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.LingeringPotionSplashEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.GrindstoneInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionType;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Granular single-event-class trigger registrar staged into {@link EventSubscriptionHub}.
 *
 * <ul>
 *   <li>Every Bukkit event class registers strictly when at least one trigger it feeds is active in the snapshot;</li>
 *   <li>{@link EntityDamageEvent} and {@link EntityDamageByEntityEvent} merge into a single Bukkit registration whenever both apply;</li>
 *   <li>{@code CreatureSpawnEvent} binds strictly when {@code ignore-spawner} is used (no high-frequency redstone hooks);</li>
 *   <li>Movement and {@code midair_jump} re-arming subscribe off-thread via {@link AsyncSpatialEngine} (zero {@code PlayerMoveEvent});</li>
 *   <li>Every handler exits in O(1) via {@link EventSubscriptionHub#hasDemand(int)} and reuses pooled {@link TriggerPayload}s.</li>
 * </ul>
 */
public final class BuiltinTriggerChannels {

    private static final Runnable NOOP = () -> {};

    private record PrevPose(UUID worldId, double x, double y, double z) {}

    private final Plugin plugin;
    private final AetherScheduler scheduler;
    private final HostWeaveServices services;
    private final WeavePlayerManager players;
    private final PlacedBlockTracker placedBlocks;
    private final TempBlockService tempBlocks;
    private final WorldSandboxService worldSandbox;
    private final VanillaSmeltResolver smeltResolver;
    private final ChargeStateMachine chargeMachine;
    private final MidairJumpGuard midairGuard;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final NamespacedKey spawnerKey;
    private final ConcurrentHashMap<UUID, Long> lastSneakMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PrevPose> lastPoses = new ConcurrentHashMap<>();

    public BuiltinTriggerChannels(
            Plugin plugin,
            AetherScheduler scheduler,
            HostWeaveServices services,
            WeavePlayerManager players,
            PlacedBlockTracker placedBlocks,
            TempBlockService tempBlocks,
            WorldSandboxService worldSandbox,
            VanillaSmeltResolver smeltResolver,
            ChargeStateMachine chargeMachine,
            MidairJumpGuard midairGuard,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.services = services;
        this.players = players;
        this.placedBlocks = placedBlocks;
        this.tempBlocks = tempBlocks;
        this.worldSandbox = worldSandbox;
        this.smeltResolver = smeltResolver;
        this.chargeMachine = chargeMachine;
        this.midairGuard = midairGuard;
        this.snapshotSupplier = snapshotSupplier;
        this.spawnerKey = new NamespacedKey(plugin, "spawner_mob");
    }

    public void forgetPlayer(UUID playerId) {
        lastSneakMs.remove(playerId);
        lastPoses.remove(playerId);
    }

    public void clearTransientState() {
        lastSneakMs.clear();
        lastPoses.clear();
    }

    public void stageInto(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, TriggerSink sink) {
        clearTransientState();
        Set<String> active = snap.activeTriggerKeys();
        SlotTables.IndexTable trig = snap.slots().triggers();

        stageCombat(hub, snap, active, trig, sink);
        stageProjectiles(hub, active, trig, sink);
        stageBlocks(hub, snap, active, trig, sink);
        stageInputs(hub, snap, active, trig, sink);
        stageMovement(hub, snap, active, trig, sink);
        stageMisc(hub, active, trig, sink);
    }

    private void stageCombat(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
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

        // Merge EntityDamageEvent & EntityDamageByEntityEvent into one listener whenever generic damage is needed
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

    private void stageProjectiles(EventSubscriptionHub hub, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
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

    private void stageBlocks(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        boolean aBreak = active.contains("block_break");
        boolean aHarvest = active.contains("harvest");
        if (aBreak || aHarvest) {
            int sBreak = trig.slotOf("block_break");
            int sHarvest = trig.slotOf("harvest");
            boolean checkPlaced = snap.usesIgnorePlaced();
            hub.subscribe(BlockBreakEvent.class, EventPriority.HIGH, true, event -> {
                Block b = event.getBlock();
                if (hub.hasAnyDemand(sBreak, sHarvest)) {
                    Player p = event.getPlayer();
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "block_break", b.getLocation().add(0.5, 0.5, 0.5));
                    try {
                        ctx.eventBlock = b;
                        ctx.placedBlock = checkPlaced && (placedBlocks.isPlaced(b) || placedBlocks.wasPlacedRecently(b));
                        ctx.internalBreak = PlacedBlockTracker.isInternalBreak();
                        ctx.rawEvent = event;
                        if (aBreak && hub.hasDemand(sBreak)) sink.dispatchSlot(p, sBreak, ctx);
                        if (aHarvest && hub.hasDemand(sHarvest) && b.getBlockData() instanceof Ageable ag && ag.getAge() >= ag.getMaximumAge()) {
                            ctx.triggerKey = "harvest";
                            sink.dispatchSlot(p, sHarvest, ctx);
                        }
                        if (ctx.cancelled) {
                            event.setCancelled(true);
                            return;
                        }
                        if ((ctx.autoSmelt || ctx.dropToInventory) && event.isDropItems()
                                && p.getGameMode() != GameMode.CREATIVE && !(b.getState(false) instanceof TileState)) {
                            ItemStack tool = p.getInventory().getItemInMainHand();
                            var drops = b.getDrops(tool, p);
                            event.setDropItems(false);
                            for (ItemStack d : drops) {
                                ItemStack out = ctx.autoSmelt ? smeltResolver.smeltIfPossible(d) : d;
                                if (ctx.dropToInventory) {
                                    var left = p.getInventory().addItem(out);
                                    left.values().forEach(rem -> b.getWorld().dropItemNaturally(b.getLocation(), rem));
                                } else {
                                    b.getWorld().dropItemNaturally(b.getLocation(), out);
                                }
                            }
                        }
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                }
            });
        }
        if (active.contains("block_damage")) {
            int slot = trig.slotOf("block_damage");
            hub.subscribe(BlockDamageEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                Block b = event.getBlock();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "block_damage", b.getLocation().add(0.5, 0.5, 0.5));
                try {
                    ctx.eventBlock = b;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("block_place")) {
            int slot = trig.slotOf("block_place");
            hub.subscribe(BlockPlaceEvent.class, EventPriority.MONITOR, true, event -> {
                if (!hub.hasDemand(slot)) return;
                Block b = event.getBlockPlaced();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "block_place", b.getLocation().add(0.5, 0.5, 0.5));
                try {
                    ctx.eventBlock = b;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
    }

    private void stageInputs(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        boolean aRc = active.contains("right_click"), aSrc = active.contains("shift_right_click");
        boolean aLc = active.contains("left_click"), aSlc = active.contains("shift_left_click");
        boolean aInt = active.contains("interact"), aComp = active.contains("compost");
        if (aRc || aSrc || aLc || aSlc || aInt || aComp) {
            int sRc = trig.slotOf("right_click"), sSrc = trig.slotOf("shift_right_click");
            int sLc = trig.slotOf("left_click"), sSlc = trig.slotOf("shift_left_click");
            int sInt = trig.slotOf("interact"), sComp = trig.slotOf("compost");
            hub.subscribe(PlayerInteractEvent.class, EventPriority.HIGH, false, event -> {
                if (event.getHand() != EquipmentSlot.HAND) return;
                Action a = event.getAction();
                Player p = event.getPlayer();
                int primarySlot;
                String primaryKey;
                if (a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK) {
                    boolean snk = p.isSneaking();
                    primarySlot = snk ? sSrc : sRc;
                    primaryKey = snk ? "shift_right_click" : "right_click";
                } else if (a == Action.LEFT_CLICK_AIR || a == Action.LEFT_CLICK_BLOCK) {
                    boolean snk = p.isSneaking();
                    primarySlot = snk ? sSlc : sLc;
                    primaryKey = snk ? "shift_left_click" : "left_click";
                } else {
                    return;
                }
                if (!hub.hasAnyDemand(primarySlot, sInt, sComp)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, primaryKey, null);
                try {
                    ctx.eventBlock = event.getClickedBlock();
                    ctx.rawEvent = event;
                    if (hub.hasDemand(primarySlot)) sink.dispatchSlot(p, primarySlot, ctx);
                    if (aInt && hub.hasDemand(sInt)) {
                        ctx.triggerKey = "interact";
                        sink.dispatchSlot(p, sInt, ctx);
                    }
                    if (aComp && hub.hasDemand(sComp) && a == Action.RIGHT_CLICK_BLOCK
                            && event.getClickedBlock() != null && event.getClickedBlock().getType() == Material.COMPOSTER
                            && isValidCompostAction(event)) {
                        ctx.triggerKey = "compost";
                        sink.dispatchSlot(p, sComp, ctx);
                    }
                    if (ctx.cancelled) event.setCancelled(true);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("interact_entity")) {
            int slot = trig.slotOf("interact_entity");
            hub.subscribe(PlayerInteractEntityEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || event.getHand() != EquipmentSlot.HAND) return;
                Player p = event.getPlayer();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "interact_entity", event.getRightClicked().getLocation());
                try {
                    if (event.getRightClicked() instanceof LivingEntity le) ctx.primaryEntity = le;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) event.setCancelled(true);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("swap_hand") || active.contains("shift_swap_hand")) {
            int sSwap = trig.slotOf("swap_hand");
            int sShiftSwap = trig.slotOf("shift_swap_hand");
            hub.subscribe(PlayerSwapHandItemsEvent.class, EventPriority.HIGH, true, event -> {
                Player p = event.getPlayer();
                boolean snk = p.isSneaking();
                int slot = snk ? sShiftSwap : sSwap;
                if (!hub.hasDemand(slot)) return;
                String key = snk ? "shift_swap_hand" : "swap_hand";
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, key, null);
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) event.setCancelled(true);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("drop_key")) {
            int slot = trig.slotOf("drop_key");
            hub.subscribe(PlayerDropItemEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "drop_key", null);
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                    if (ctx.cancelled) event.setCancelled(true);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        boolean aSnk = active.contains("sneak"), aUnsnk = active.contains("unsneak"), aDbl = active.contains("double_sneak");
        if (aSnk || aUnsnk || aDbl) {
            int sSnk = trig.slotOf("sneak"), sUnsnk = trig.slotOf("unsneak"), sDbl = trig.slotOf("double_sneak");
            long doubleWindow = snap.runtimeRules().doubleSneakWindowMs();
            hub.subscribe(PlayerToggleSneakEvent.class, EventPriority.MONITOR, true, event -> {
                Player p = event.getPlayer();
                if (event.isSneaking()) {
                    if (aSnk && hub.hasDemand(sSnk)) {
                        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "sneak", null);
                        try {
                            ctx.rawEvent = event;
                            sink.dispatchSlot(p, sSnk, ctx);
                        } finally {
                            EventSubscriptionHub.releasePayload(ctx);
                        }
                    }
                    if (aDbl && hub.hasDemand(sDbl)) {
                        long now = System.currentTimeMillis();
                        Long prev = lastSneakMs.put(p.getUniqueId(), now);
                        if (prev != null && (now - prev) <= doubleWindow) {
                            lastSneakMs.remove(p.getUniqueId());
                            TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "double_sneak", null);
                            try {
                                ctx.rawEvent = event;
                                sink.dispatchSlot(p, sDbl, ctx);
                            } finally {
                                EventSubscriptionHub.releasePayload(ctx);
                            }
                        }
                    }
                } else {
                    chargeMachine.releaseIfInputMatches(p, "sneak");
                    if (aUnsnk && hub.hasDemand(sUnsnk)) {
                        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "unsneak", null);
                        try {
                            ctx.rawEvent = event;
                            sink.dispatchSlot(p, sUnsnk, ctx);
                        } finally {
                            EventSubscriptionHub.releasePayload(ctx);
                        }
                    }
                }
            });
        }
        hub.subscribe(PlayerItemHeldEvent.class, EventPriority.MONITOR, true, event ->
                chargeMachine.cancel(event.getPlayer(), true));
    }

    private void stageMovement(EventSubscriptionHub hub, WeaveRegistrySnapshot snap, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        if (active.contains("jump")) {
            int slot = trig.slotOf("jump");
            hub.subscribe(PlayerJumpEvent.class, EventPriority.MONITOR, true, event -> {
                if (!hub.hasDemand(slot)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "jump", null);
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        boolean aMidair = active.contains("midair_jump");
        boolean aMove = active.contains("move");
        int sMidair = trig.slotOf("midair_jump");
        int sMove = trig.slotOf("move");
        if (aMidair) {
            hub.subscribe(PlayerToggleFlightEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(sMidair)) return;
                Player p = event.getPlayer();
                if (!event.isFlying() || !midairGuard.consumeIfArmed(p)) return;
                if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) return;
                event.setCancelled(true);
                p.setFlying(false);
                p.setAllowFlight(false);
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "midair_jump", null);
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, sMidair, ctx);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
            hub.subscribe(PlayerGameModeChangeEvent.class, EventPriority.MONITOR, true, event -> {
                Player p = event.getPlayer();
                if (event.getNewGameMode() == GameMode.CREATIVE || event.getNewGameMode() == GameMode.SPECTATOR) {
                    midairGuard.disarmFlagOnly(p.getUniqueId());
                } else if (hub.hasDemand(sMidair)) {
                    scheduler.runForEntityLater(p, () -> midairGuard.sync(p), null, 1L);
                }
            });
        }
        // Off-thread spatial movement tracking replacing PlayerMoveEvent completely (ADR A2)
        if ((aMove || aMidair) && Bukkit.getServer() != null) {
            boolean moveHasXp = sMove >= 0 && snap.xpSourcesForTriggerSlot(sMove).length > 0;
            var rules = snap.runtimeRules();
            AsyncSpatialEngine spatial = AsyncSpatialEngine.sharedOrLocal(plugin);
            var handle = spatial.subscribeAsync(plugin, rules.moveMinBlocks(), rules.moveMinIntervalMs(), null, pose -> {
                boolean wantMidair = aMidair && hub.hasDemand(sMidair);
                boolean wantMove = aMove && hub.hasDemand(sMove);
                if (!wantMidair && !wantMove) return;
                UUID pid = pose.playerId();
                boolean needRearm = wantMidair && (pose.flags() & PlayerPose.FLAG_ON_GROUND) != 0 && midairGuard.needsRearm(pid);
                double moveDist = 0.0;
                if (wantMove && playerWantsMove(pid, sMove, moveHasXp)) {
                    PrevPose cur = new PrevPose(pose.worldId(), pose.x(), pose.y(), pose.z());
                    PrevPose prev = lastPoses.put(pid, cur);
                    if (prev != null && prev.worldId().equals(cur.worldId())
                            && (pose.flags() & (PlayerPose.FLAG_TELEPORT | PlayerPose.FLAG_WORLD_CHANGE)) == 0) {
                        double dx = cur.x() - prev.x();
                        double dy = cur.y() - prev.y();
                        double dz = cur.z() - prev.z();
                        double distSq = dx * dx + dy * dy + dz * dz;
                        if (distSq >= 0.0025 && distSq <= 256.0) {
                            moveDist = Math.sqrt(distSq);
                        }
                    }
                }
                if (!needRearm && moveDist <= 0.0) return;
                final double finalDist = moveDist;
                spatial.runOnPlayer(plugin, pid, player -> {
                    if (needRearm) midairGuard.syncOnGround(player);
                    if (finalDist > 0.0) {
                        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(player, "move", null);
                        try {
                            ctx.countDelta = finalDist;
                            ctx.playerSpeed = finalDist;
                            sink.dispatchSlot(player, sMove, ctx);
                        } finally {
                            EventSubscriptionHub.releasePayload(ctx);
                        }
                    }
                }, NOOP);
            });
            hub.trackAuxiliary(handle);
        }
    }

    private boolean playerWantsMove(UUID playerId, int moveSlot, boolean moveHasXp) {
        if (moveHasXp) return true;
        var session = players.session(playerId);
        CompiledPlayerWeave weave = session != null ? session.compiled() : null;
        return weave != null && weave.hasTriggerSlot(moveSlot);
    }

    private void stageMisc(EventSubscriptionHub hub, Set<String> active, SlotTables.IndexTable trig, TriggerSink sink) {
        boolean aFish = active.contains("fish");
        boolean aFishReel = active.contains("fish_reel_entity");
        if (aFish || aFishReel) {
            int sFish = trig.slotOf("fish");
            int sFishReel = trig.slotOf("fish_reel_entity");
            hub.subscribe(PlayerFishEvent.class, EventPriority.HIGH, true, event -> {
                PlayerFishEvent.State st = event.getState();
                if (st == PlayerFishEvent.State.CAUGHT_FISH && aFish && hub.hasDemand(sFish)) {
                    dispatchSimple(event.getPlayer(), "fish", sFish, event, sink);
                } else if (st == PlayerFishEvent.State.CAUGHT_ENTITY && aFishReel && hub.hasDemand(sFishReel)) {
                    Player p = event.getPlayer();
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "fish_reel_entity", null);
                    try {
                        if (event.getCaught() instanceof LivingEntity le) ctx.primaryEntity = le;
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, sFishReel, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                }
            });
        }
        if (active.contains("drink_potion")) {
            int slot = trig.slotOf("drink_potion");
            hub.subscribe(PlayerItemConsumeEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || event.getItem().getType() != Material.POTION) return;
                if (!isRealEffectPotion(event.getItem())) return;
                Player p = event.getPlayer();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "drink_potion", null);
                double mult;
                try {
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    mult = ctx.potionDurationMult;
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
                if (Math.abs(mult - 1.0) > 0.01 && mult > 0.0) {
                    Map<PotionEffectType, Integer> before = new HashMap<>();
                    for (PotionEffect pe : p.getActivePotionEffects()) before.put(pe.getType(), pe.getDuration());
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        for (PotionEffect pe : List.copyOf(p.getActivePotionEffects())) {
                            if (pe.getDuration() <= 0 || pe.isInfinite()) continue;
                            if (pe.getDuration() > before.getOrDefault(pe.getType(), 0)) {
                                p.addPotionEffect(pe.withDuration(Math.max(1, (int) Math.round(pe.getDuration() * mult))));
                            }
                        }
                    }, null, 1L);
                }
            });
        }
        if (active.contains("potion_splash")) {
            int slot = trig.slotOf("potion_splash");
            hub.subscribe(PotionSplashEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getEntity().getLocation();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "potion_splash", loc);
                    try {
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(p, "potion_splash", loc);
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
        if (active.contains("lingering_splash")) {
            int slot = trig.slotOf("lingering_splash");
            hub.subscribe(LingeringPotionSplashEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity().getShooter() instanceof Player p)) return;
                Location loc = event.getAreaEffectCloud().getLocation();
                if (Bukkit.isOwnedByCurrentRegion(p)) {
                    TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "lingering_splash", loc);
                    try {
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                        if (ctx.cancelled) event.setCancelled(true);
                    } finally {
                        EventSubscriptionHub.releasePayload(ctx);
                    }
                } else {
                    p.getScheduler().execute(plugin, () -> {
                        if (!p.isOnline()) return;
                        TriggerPayload ctx = new TriggerPayload(p, "lingering_splash", loc);
                        ctx.rawEvent = event;
                        sink.dispatchSlot(p, slot, ctx);
                    }, null, 1L);
                }
            });
        }
        if (active.contains("enchant")) {
            int slot = trig.slotOf("enchant");
            hub.subscribe(EnchantItemEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                Player p = event.getEnchanter();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "enchant", null);
                try {
                    ctx.countDelta = event.getExpLevelCost();
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    if (ctx.lapisRefundChance > 0.0 && ThreadLocalRandom.current().nextDouble() < ctx.lapisRefundChance) {
                        var left = p.getInventory().addItem(new ItemStack(Material.LAPIS_LAZULI, event.whichButton() + 1));
                        if (!left.isEmpty()) {
                            Location dropLoc = p.getLocation();
                            left.values().forEach(rem -> p.getWorld().dropItemNaturally(dropLoc, rem));
                        }
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("enchant_prepare")) {
            int slot = trig.slotOf("enchant_prepare");
            hub.subscribe(PrepareItemEnchantEvent.class, EventPriority.MONITOR, true, event -> {
                if (!hub.hasDemand(slot)) return;
                dispatchSimple(event.getEnchanter(), "enchant_prepare", slot, event, sink);
            });
        }
        if (active.contains("anvil")) {
            int slot = trig.slotOf("anvil");
            hub.subscribe(PrepareAnvilEvent.class, EventPriority.HIGH, false, event -> {
                if (!hub.hasDemand(slot) || !(event.getView().getPlayer() instanceof Player p)) return;
                var view = event.getView();
                int original = view.getRepairCost();
                int originalMax = view.getMaximumRepairCost();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "anvil", null);
                try {
                    ctx.anvilCostMod = original;
                    ctx.anvilMaxCost = originalMax;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    int nextMax = Math.max(1, (int) Math.round(ctx.anvilMaxCost));
                    if (nextMax != originalMax) view.setMaximumRepairCost(nextMax);
                    int next = Math.max(0, (int) Math.round(ctx.anvilCostMod));
                    if (next != original) view.setRepairCost(next);
                    if (ctx.anvilMaterialRepair > 0.0) {
                        applyAnvilMaterialRepair(event, ctx.anvilMaterialRepair);
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("anvil_take")) {
            int slot = trig.slotOf("anvil_take");
            hub.subscribe(InventoryClickEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                if (event.getRawSlot() != 2 || !(event.getView().getTopInventory() instanceof AnvilInventory inv)) return;
                if (!(event.getWhoClicked() instanceof Player p)) return;
                ItemStack result = inv.getItem(2);
                if (result == null || result.getType().isAir()) return;
                if (!canTakeGrindstoneResult(event, p, result)) return;
                if (event.getView() instanceof AnvilView av && p.getGameMode() != GameMode.CREATIVE && p.getLevel() < av.getRepairCost()) return;
                dispatchSimple(p, "anvil_take", slot, event, sink);
            });
        }
        if (active.contains("grindstone")) {
            int slot = trig.slotOf("grindstone");
            hub.subscribe(PrepareGrindstoneEvent.class, EventPriority.HIGH, false, event -> {
                if (!hub.hasDemand(slot) || !(event.getView().getPlayer() instanceof Player p)) return;
                dispatchSimple(p, "grindstone", slot, event, sink);
            });
        }
        if (active.contains("grindstone_take")) {
            int slot = trig.slotOf("grindstone_take");
            hub.subscribe(InventoryClickEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                if (event.getRawSlot() != 2 || !(event.getView().getTopInventory() instanceof GrindstoneInventory inv)) return;
                if (!(event.getWhoClicked() instanceof Player p)) return;
                ItemStack result = inv.getItem(2);
                if (result == null || result.getType().isAir()) return;
                if (!canTakeGrindstoneResult(event, p, result)) return;
                int baseExp = computeGrindstoneBaseExp(inv.getItem(0), inv.getItem(1));
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "grindstone_take", null);
                try {
                    ctx.expAmount = baseExp;
                    ctx.expMod = baseExp;
                    ctx.countDelta = baseExp;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    if (baseExp > 0) {
                        int next = Math.max(0, (int) Math.round(ctx.expMod));
                        int extra = next - baseExp;
                        if (extra == 0 && ctx.expMod > baseExp + 1e-6) extra = 1;
                        if (extra > 0) p.giveExp(extra);
                    }
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("exp_change")) {
            int slot = trig.slotOf("exp_change");
            hub.subscribe(PlayerExpChangeEvent.class, EventPriority.HIGH, false, event -> {
                int original = event.getAmount();
                if (original <= 0 || !hub.hasDemand(slot)) return;
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "exp_change", null);
                try {
                    ctx.expAmount = original;
                    ctx.expMod = original;
                    ctx.countDelta = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                    int next = Math.max(0, (int) Math.round(ctx.expMod));
                    if (next != original) event.setAmount(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("item_damage")) {
            int slot = trig.slotOf("item_damage");
            hub.subscribe(PlayerItemDamageEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot)) return;
                int original = event.getDamage();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(event.getPlayer(), "item_damage", null);
                try {
                    ctx.itemDamageMod = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(event.getPlayer(), slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    int next = Math.max(0, (int) Math.round(ctx.itemDamageMod));
                    if (next != original) event.setDamage(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
        if (active.contains("food_change")) {
            int slot = trig.slotOf("food_change");
            hub.subscribe(FoodLevelChangeEvent.class, EventPriority.HIGH, true, event -> {
                if (!hub.hasDemand(slot) || !(event.getEntity() instanceof Player p)) return;
                int original = event.getFoodLevel();
                TriggerPayload ctx = EventSubscriptionHub.borrowPayload(p, "food_change", null);
                try {
                    ctx.foodMod = original;
                    ctx.rawEvent = event;
                    sink.dispatchSlot(p, slot, ctx);
                    if (ctx.cancelled) {
                        event.setCancelled(true);
                        return;
                    }
                    int next = Math.max(0, Math.min(20, (int) Math.round(ctx.foodMod)));
                    if (next != original) event.setFoodLevel(next);
                } finally {
                    EventSubscriptionHub.releasePayload(ctx);
                }
            });
        }
    }

    private static void dispatchSimple(Player player, String key, int slot, org.bukkit.event.Event raw, TriggerSink sink) {
        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(player, key, null);
        try {
            ctx.rawEvent = raw;
            sink.dispatchSlot(player, slot, ctx);
        } finally {
            EventSubscriptionHub.releasePayload(ctx);
        }
    }

    private boolean isSpawnerMob(Entity entity) {
        return entity.getPersistentDataContainer().has(spawnerKey, PersistentDataType.BYTE);
    }

    private static boolean isRealEffectPotion(ItemStack item) {
        if (!(item.getItemMeta() instanceof PotionMeta pm)) return false;
        if (pm.hasCustomEffects()) return true;
        PotionType base = pm.getBasePotionType();
        if (base == null) return false;
        return base != PotionType.WATER && base != PotionType.AWKWARD && base != PotionType.MUNDANE && base != PotionType.THICK;
    }

    private static boolean isValidCompostAction(PlayerInteractEvent event) {
        Block b = event.getClickedBlock();
        if (b == null || !(b.getBlockData() instanceof Levelled lvl)) return false;
        if (lvl.getLevel() >= lvl.getMaximumLevel()) return true;
        ItemStack hand = event.getItem();
        return hand != null && !hand.getType().isAir() && hand.getType().isCompostable();
    }

    private static void applyAnvilMaterialRepair(PrepareAnvilEvent event, double extraFraction) {
        ItemStack first = event.getInventory().getItem(0);
        ItemStack second = event.getInventory().getItem(1);
        ItemStack result = event.getResult();
        if (first == null || second == null || result == null) return;
        if (first.getType().isAir() || second.getType().isAir() || result.getType().isAir()) return;
        if (first.getType() != result.getType()) return;
        if (second.getType() == first.getType() || second.getType() == Material.ENCHANTED_BOOK) return;
        if (!(first.getItemMeta() instanceof Damageable firstDmg) || !(result.getItemMeta() instanceof Damageable resDmg)) return;
        int vanillaRepaired = firstDmg.getDamage() - resDmg.getDamage();
        if (vanillaRepaired <= 0 || resDmg.getDamage() <= 0) return;
        int extra = Math.max(1, (int) Math.round(vanillaRepaired * extraFraction));
        ItemStack clone = result.clone();
        if (clone.getItemMeta() instanceof Damageable dm) {
            dm.setDamage(Math.max(0, resDmg.getDamage() - extra));
            clone.setItemMeta(dm);
            event.setResult(clone);
        }
    }

    private static boolean canTakeGrindstoneResult(InventoryClickEvent event, Player player, ItemStack result) {
        InventoryAction action = event.getAction();
        return switch (action) {
            case PICKUP_ALL, PICKUP_HALF, PICKUP_SOME, PICKUP_ONE -> {
                ItemStack cursor = event.getCursor();
                yield cursor.getType().isAir()
                        || (cursor.isSimilar(result) && cursor.getAmount() + result.getAmount() <= result.getMaxStackSize());
            }
            case MOVE_TO_OTHER_INVENTORY -> hasInventorySpace(player.getInventory(), result);
            case HOTBAR_SWAP -> {
                if (event.getClick() == ClickType.SWAP_OFFHAND) {
                    yield player.getInventory().getItemInOffHand().getType().isAir();
                }
                int btn = event.getHotbarButton();
                if (btn < 0 || btn > 8) yield false;
                ItemStack hb = player.getInventory().getItem(btn);
                yield hb == null || hb.getType().isAir();
            }
            case DROP_ALL_SLOT, DROP_ONE_SLOT -> true;
            default -> false;
        };
    }

    private static boolean hasInventorySpace(PlayerInventory inv, ItemStack item) {
        if (inv.firstEmpty() != -1) return true;
        int need = item.getAmount();
        int maxStack = item.getMaxStackSize();
        for (ItemStack slot : inv.getStorageContents()) {
            if (slot != null && slot.isSimilar(item)) {
                need -= (maxStack - slot.getAmount());
                if (need <= 0) return true;
            }
        }
        return false;
    }

    private static int computeGrindstoneBaseExp(ItemStack top, ItemStack bottom) {
        int totalMinCost = enchantMinCostSum(top) + enchantMinCostSum(bottom);
        if (totalMinCost <= 0) return 0;
        int half = (totalMinCost + 1) / 2;
        return half + (half > 0 ? ThreadLocalRandom.current().nextInt(half) : 0);
    }

    private static int enchantMinCostSum(ItemStack item) {
        if (item == null || item.getType().isAir()) return 0;
        var curseTag = RegistryAccess.registryAccess()
                .getRegistry(RegistryKey.ENCHANTMENT)
                .getTag(EnchantmentTagKeys.CURSE);
        int sum = 0;
        for (var entry : item.getEnchantments().entrySet()) {
            Enchantment ench = entry.getKey();
            if (!curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) {
                sum += Math.max(0, ench.getMinModifiedCost(entry.getValue()));
            }
        }
        if (item.getItemMeta() instanceof EnchantmentStorageMeta esm) {
            for (var entry : esm.getStoredEnchants().entrySet()) {
                Enchantment ench = entry.getKey();
                if (!curseTag.contains(TypedKey.create(RegistryKey.ENCHANTMENT, ench.key()))) {
                    sum += Math.max(0, ench.getMinModifiedCost(entry.getValue()));
                }
            }
        }
        return sum;
    }
}

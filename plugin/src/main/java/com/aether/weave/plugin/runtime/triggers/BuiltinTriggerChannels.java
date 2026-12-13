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
    private final CombatTriggerChannels combatChannels;
    private final WorldMiscTriggerChannels miscChannels;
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
        this.combatChannels = new CombatTriggerChannels(plugin, services, players, worldSandbox, chargeMachine, snapshotSupplier, spawnerKey);
        this.miscChannels = new WorldMiscTriggerChannels(plugin);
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

        combatChannels.stageCombat(hub, snap, active, trig, sink);
        combatChannels.stageProjectiles(hub, active, trig, sink);
        stageBlocks(hub, snap, active, trig, sink);
        stageInputs(hub, snap, active, trig, sink);
        stageMovement(hub, snap, active, trig, sink);
        miscChannels.stageMisc(hub, active, trig, sink);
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

    private static void dispatchSimple(Player player, String key, int slot, org.bukkit.event.Event raw, TriggerSink sink) {
        WorldMiscTriggerChannels.dispatchSimple(player, key, slot, raw, sink);
    }

    private static boolean isValidCompostAction(PlayerInteractEvent event) {
        Block b = event.getClickedBlock();
        if (b == null || !(b.getBlockData() instanceof Levelled lvl)) return false;
        if (lvl.getLevel() >= lvl.getMaximumLevel()) return true;
        ItemStack hand = event.getItem();
        return hand != null && !hand.getType().isAir() && hand.getType().isCompostable();
    }
}

package com.aether.weave.plugin.fold;

import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.BoundTrigger;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.FoldViewModels.ReactiveAuraEntry;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.sandbox.VirtualDecoyService;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Manages named spatial-temporal anchors ({@code AnchorDecl}) per player.
 * Completely dormant (0 tick cost) whenever {@code activeCount == 0}. Decoupled from
 * {@link ReactiveAuraManager} and {@link FoldRuntime} via {@link AuraDirtySink} and {@link TriggerInvoker}.
 */
public final class AnchorRuntime {

    public static final class AnchorInstance {
        public final int anchorSlot;
        public final String anchorKey;
        public Location location;
        public long expiresAtTick;
        public boolean hasDecoy;

        AnchorInstance(int anchorSlot, String anchorKey, Location location, long expiresAtTick, boolean hasDecoy) {
            this.anchorSlot = anchorSlot;
            this.anchorKey = anchorKey;
            this.location = location;
            this.expiresAtTick = expiresAtTick;
            this.hasDecoy = hasDecoy;
        }
    }

    private static final class PlayerAnchors {
        @Nullable AnchorInstance[] slots;
        int activeCount;

        PlayerAnchors(int capacity) {
            this.slots = new AnchorInstance[Math.max(4, capacity)];
        }

        void ensureCapacity(int slot) {
            if (slot >= slots.length) {
                slots = Arrays.copyOf(slots, Math.max(slot + 1, slots.length * 2));
            }
        }
    }

    private final @Nullable VirtualDecoyService decoyService;
    private final Supplier<@Nullable AuraDirtySink> auraDirtySupplier;
    private final Supplier<@Nullable TriggerInvoker> triggerInvokerSupplier;
    private final ConcurrentHashMap<UUID, PlayerAnchors> byPlayer = new ConcurrentHashMap<>();

    public AnchorRuntime(
            @Nullable VirtualDecoyService decoyService,
            Supplier<@Nullable AuraDirtySink> auraDirtySupplier,
            Supplier<@Nullable TriggerInvoker> triggerInvokerSupplier
    ) {
        this.decoyService = decoyService;
        this.auraDirtySupplier = auraDirtySupplier;
        this.triggerInvokerSupplier = triggerInvokerSupplier;
    }

    public boolean exists(UUID playerId, int anchorSlot) {
        if (anchorSlot < 0) return false;
        PlayerAnchors pa = byPlayer.get(playerId);
        return pa != null && anchorSlot < pa.slots.length && pa.slots[anchorSlot] != null;
    }

    public boolean hasAnyActive(UUID playerId) {
        PlayerAnchors pa = byPlayer.get(playerId);
        return pa != null && pa.activeCount > 0;
    }

    public @Nullable Location locationOf(UUID playerId, int anchorSlot) {
        if (anchorSlot < 0) return null;
        PlayerAnchors pa = byPlayer.get(playerId);
        if (pa == null || anchorSlot >= pa.slots.length) return null;
        AnchorInstance inst = pa.slots[anchorSlot];
        return inst != null ? inst.location : null;
    }

    public void spawn(
            Player player,
            PlayerSession session,
            WeaveRegistrySnapshot snap,
            int anchorSlot,
            Location location,
            int ttlTicks,
            double tauntRadius
    ) {
        if (anchorSlot < 0 || location == null || location.getWorld() == null) return;
        String anchorKey = snap.slots().anchors().keyAt(anchorSlot);
        PlayerAnchors pa = byPlayer.computeIfAbsent(player.getUniqueId(), _ -> new PlayerAnchors(snap.slots().anchors().size()));
        pa.ensureCapacity(anchorSlot);
        boolean existed = pa.slots[anchorSlot] != null;
        if (existed && pa.slots[anchorSlot].hasDecoy && decoyService != null) {
            decoyService.remove(player.getUniqueId());
        }
        long dur = ttlTicks > 0 ? ttlTicks : 200L;
        boolean spawnedDecoy = false;
        if (tauntRadius > 0.0 && decoyService != null) {
            decoyService.spawn(player, location, dur, tauntRadius);
            spawnedDecoy = true;
        }
        long expires = session.currentTick() + dur;
        pa.slots[anchorSlot] = new AnchorInstance(anchorSlot, anchorKey, location.clone(), expires, spawnedDecoy);
        if (!existed) pa.activeCount++;
        AuraDirtySink sink = auraDirtySupplier.get();
        if (sink != null) sink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_ANCHOR);
        fireAnchorTrigger(player, session, snap, "anchor:spawn:" + anchorKey, location);
    }

    public void clear(Player player, PlayerSession session, WeaveRegistrySnapshot snap, int anchorSlot, boolean expired) {
        if (anchorSlot < 0) return;
        PlayerAnchors pa = byPlayer.get(player.getUniqueId());
        if (pa == null || anchorSlot >= pa.slots.length) return;
        AnchorInstance prev = pa.slots[anchorSlot];
        if (prev == null) return;
        pa.slots[anchorSlot] = null;
        pa.activeCount = Math.max(0, pa.activeCount - 1);
        if (prev.hasDecoy && decoyService != null) decoyService.remove(player.getUniqueId());
        AuraDirtySink sink = auraDirtySupplier.get();
        if (sink != null) sink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_ANCHOR);
        String trig = (expired ? "anchor:expire:" : "anchor:clear:") + prev.anchorKey;
        fireAnchorTrigger(player, session, snap, trig, prev.location);
    }

    public void swapWith(Player player, int anchorSlot) {
        PlayerAnchors pa = byPlayer.get(player.getUniqueId());
        if (pa == null || anchorSlot < 0 || anchorSlot >= pa.slots.length) return;
        AnchorInstance inst = pa.slots[anchorSlot];
        if (inst == null || inst.location == null || inst.location.getWorld() != player.getWorld()) return;
        Location playerPrev = player.getLocation().clone();
        Location target = inst.location.clone();
        target.setYaw(playerPrev.getYaw());
        target.setPitch(playerPrev.getPitch());
        inst.location = playerPrev;
        player.teleportAsync(target);
    }

    public void teleportTo(Player player, int anchorSlot) {
        Location loc = locationOf(player.getUniqueId(), anchorSlot);
        if (loc == null || loc.getWorld() != player.getWorld()) return;
        Location dest = loc.clone();
        dest.setYaw(player.getYaw());
        dest.setPitch(player.getPitch());
        player.teleportAsync(dest);
    }

    public void tickPlayer(Player player, PlayerSession session, WeaveRegistrySnapshot snap, long currentTick) {
        PlayerAnchors pa = byPlayer.get(player.getUniqueId());
        if (pa == null || pa.activeCount == 0) return;
        for (int i = 0; i < pa.slots.length; i++) {
            AnchorInstance inst = pa.slots[i];
            if (inst == null) continue;
            if (currentTick >= inst.expiresAtTick) {
                clear(player, session, snap, i, true);
            } else {
                fireAnchorTrigger(player, session, snap, "anchor:tick:" + inst.anchorKey, inst.location);
            }
        }
    }

    public void forgetPlayer(UUID playerId) {
        PlayerAnchors removed = byPlayer.remove(playerId);
        if (removed != null && removed.activeCount > 0 && decoyService != null) {
            decoyService.remove(playerId);
        }
    }

    public void clearAll() {
        byPlayer.clear();
    }

    private void fireAnchorTrigger(
            Player player,
            PlayerSession session,
            WeaveRegistrySnapshot snap,
            String triggerKey,
            Location anchorLoc
    ) {
        TriggerInvoker invoker = triggerInvokerSupplier.get();
        CompiledPlayerBrain brain = session.compiled();
        if (invoker == null || brain == null) return;
        int slot = snap.slots().triggers().slotOf(triggerKey);
        if (slot < 0) return;
        BoundTrigger bt = brain.triggerAt(slot);
        if (bt == null) return;
        TriggerPayload payload = EventSubscriptionHub.borrowPayload(player, triggerKey, anchorLoc);
        try {
            invoker.execute(player, session, snap, bt, payload);
        } finally {
            EventSubscriptionHub.releasePayload(payload);
        }
    }
}

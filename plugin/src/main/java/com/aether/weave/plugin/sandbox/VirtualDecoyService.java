package com.aether.weave.plugin.sandbox;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.PlayerInventory;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Folia-safe player-skin decoy host service backing the Tier 3 {@code weave:shadow_decoy}
 * {@code MechanicModule}. Uses Paper 26.3's native {@link Mannequin} entity with the owner's
 * {@link ResolvableProfile} skin, mirrored equipment &amp; main hand, active hostile-mob taunt
 * pulse, instant owner swap, and guaranteed non-persistent cleanup on expiry or shutdown.
 */
public final class VirtualDecoyService implements AutoCloseable {

    private record ActiveDecoy(
            LivingEntity entity,
            Location spawnLocation,
            @Nullable ScheduledTask expireTask,
            @Nullable ScheduledTask tauntTask
    ) {}

    private final AetherScheduler scheduler;
    private final Supplier<MessageBundle> messagesSupplier;
    private final ConcurrentHashMap<UUID, ActiveDecoy> decoys = new ConcurrentHashMap<>();

    public VirtualDecoyService(AetherScheduler scheduler, Supplier<MessageBundle> messagesSupplier) {
        this.scheduler = scheduler;
        this.messagesSupplier = messagesSupplier;
    }

    public @Nullable LivingEntity spawn(Player owner, Location loc, long durationTicks, double tauntRadius) {
        if (owner == null || loc == null || loc.getWorld() == null) return null;
        UUID ownerId = owner.getUniqueId();
        Location spawnLoc = loc.clone();
        Component label = resolveDecoyLabel(owner);
        remove(ownerId);
        Mannequin decoy = spawnLoc.getWorld().spawn(spawnLoc, Mannequin.class, m -> {
            m.setPersistent(false);
            m.setInvulnerable(true);
            m.setImmovable(true);
            m.setProfile(ResolvableProfile.resolvableProfile(owner.getPlayerProfile()));
            m.setMainHand(owner.getMainHand());
            m.setDescription(label);
            m.customName(Component.text(owner.getName(), NamedTextColor.DARK_PURPLE));
            m.setCustomNameVisible(true);
            m.setPose(owner.getPose(), true);
            EntityEquipment eq = m.getEquipment();
            if (eq != null) {
                PlayerInventory inv = owner.getInventory();
                if (inv.getHelmet() != null) eq.setHelmet(inv.getHelmet().clone(), true);
                if (inv.getChestplate() != null) eq.setChestplate(inv.getChestplate().clone(), true);
                if (inv.getLeggings() != null) eq.setLeggings(inv.getLeggings().clone(), true);
                if (inv.getBoots() != null) eq.setBoots(inv.getBoots().clone(), true);
                eq.setItemInMainHand(inv.getItemInMainHand().clone(), true);
                eq.setItemInOffHand(inv.getItemInOffHand().clone(), true);
            }
        });

        pulseTaunt(decoy, tauntRadius);
        loc.getWorld().spawnParticle(Particle.LARGE_SMOKE, loc.clone().add(0, 1, 0), 16, 0.4, 0.6, 0.4, 0.03);

        ActiveDecoy[] holder = new ActiveDecoy[1];
        ScheduledTask tauntTask = tauntRadius > 0.0
                ? scheduler.runForEntityTimer(decoy, _ -> pulseTaunt(decoy, tauntRadius), null, 20L, 20L)
                : null;
        ScheduledTask expire = scheduler.runForEntityLater(decoy,
                () -> {
                    ActiveDecoy current = holder[0];
                    if (current != null && decoys.remove(ownerId, current)) {
                        despawn(current);
                    }
                },
                () -> {
                    ActiveDecoy current = holder[0];
                    if (current != null) decoys.remove(ownerId, current);
                },
                Math.max(10L, durationTicks));
        ActiveDecoy created = new ActiveDecoy(decoy, spawnLoc, expire, tauntTask);
        holder[0] = created;
        decoys.put(ownerId, created);
        return decoy;
    }

    private Component resolveDecoyLabel(Player owner) {
        MessageBundle msgs = messagesSupplier.get();
        if (msgs != null) {
            Locale locale = msgs.resolveLocale(owner);
            String raw = msgs.raw(locale, "hud.decoy-label");
            if (raw != null && !raw.isBlank()) {
                return WeaveTextHelper.render(msgs, locale, raw);
            }
        }
        return Component.text("Shadow Decoy", NamedTextColor.DARK_PURPLE);
    }

    private static void pulseTaunt(LivingEntity decoy, double tauntRadius) {
        if (!decoy.isValid() || tauntRadius <= 0.0) return;
        for (Entity near : decoy.getNearbyEntities(tauntRadius, tauntRadius, tauntRadius)) {
            if (near instanceof Mob mob && Bukkit.isOwnedByCurrentRegion(mob)) {
                mob.setTarget(decoy);
            }
        }
    }

    public @Nullable Location locationOf(UUID ownerId) {
        ActiveDecoy active = decoys.get(ownerId);
        if (active == null) return null;
        if (Bukkit.isOwnedByCurrentRegion(active.entity()) && !active.entity().isValid()) {
            decoys.remove(ownerId, active);
            return null;
        }
        return active.spawnLocation().clone();
    }

    public void remove(UUID ownerId) {
        ActiveDecoy prev = decoys.remove(ownerId);
        if (prev != null) despawn(prev);
    }

    private void despawn(ActiveDecoy prev) {
        if (prev.tauntTask() != null) prev.tauntTask().cancel();
        if (prev.expireTask() != null) prev.expireTask().cancel();
        LivingEntity entity = prev.entity();
        scheduler.runHereOrForEntity(entity, () -> {
            if (entity.isValid()) {
                entity.getWorld().spawnParticle(Particle.SMOKE, entity.getLocation().add(0, 1, 0), 10, 0.3, 0.5, 0.3, 0.02);
                entity.remove();
            }
        }, null);
    }

    @Override
    public void close() {
        for (UUID id : decoys.keySet().toArray(UUID[]::new)) {
            ActiveDecoy prev = decoys.remove(id);
            if (prev == null) continue;
            if (prev.tauntTask() != null) prev.tauntTask().cancel();
            if (prev.expireTask() != null) prev.expireTask().cancel();
            if (prev.entity().isValid() && (Bukkit.getServer() == null || Bukkit.isOwnedByCurrentRegion(prev.entity()))) {
                prev.entity().remove();
            }
        }
    }
}

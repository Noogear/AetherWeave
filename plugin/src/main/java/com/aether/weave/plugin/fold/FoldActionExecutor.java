package com.aether.weave.plugin.fold;

import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.plugin.combat.ShieldTokenTracker;
import org.bukkit.Bukkit;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** Stateless Folia-safe action executor backing {@link PaperFoldRuntimeContext} (zero switch tables). */
public final class FoldActionExecutor {

    private FoldActionExecutor() {}

    public static boolean applyPotion(WeaveServices services, Player actor, @Nullable LivingEntity t,
                                      @Nullable Object potionType, int amplifier, int durationTicks) {
        if (!(potionType instanceof PotionEffectType pet) || durationTicks <= 0 || t == null || !t.isValid() || t.isDead()) return false;
        boolean harmful = pet.getEffectCategory() == PotionEffectType.Category.HARMFUL;
        if (harmful && !t.getUniqueId().equals(actor.getUniqueId()) && !services.canDamageEntity(actor, t)) return false;
        PotionEffect fx = new PotionEffect(pet, durationTicks, Math.max(0, amplifier), false, true, true);
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(t)) t.addPotionEffect(fx);
        else services.scheduleEntity(t, () -> { if (t.isValid() && !t.isDead()) t.addPotionEffect(fx); });
        return true;
    }

    public static boolean heal(WeaveServices services, @Nullable LivingEntity t, double amount) {
        if (amount <= 0.0 || t == null || !t.isValid() || t.isDead()) return false;
        Runnable doHeal = () -> {
            if (t.isValid() && !t.isDead()) t.setHealth(Math.min(RuntimeInvocation.maxHp(t), t.getHealth() + amount));
        };
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(t)) doHeal.run();
        else services.scheduleEntity(t, doHeal);
        return true;
    }

    public static boolean shield(WeaveServices services, @Nullable ShieldTokenTracker tracker,
                                 @Nullable LivingEntity t, double amount, int durationTicks) {
        if (amount <= 0.0 || t == null || !t.isValid() || t.isDead()) return false;
        Runnable doShield = () -> {
            if (!t.isValid() || t.isDead()) return;
            if (tracker != null) {
                tracker.grant(services, t, amount, 40.0, durationTicks);
            } else {
                t.setAbsorptionAmount(Math.min(40.0, Math.max(t.getAbsorptionAmount(), amount)));
                if (durationTicks > 0) {
                    services.scheduleEntityLater(t, durationTicks, () -> {
                        if (t.isValid() && !t.isDead()) t.setAbsorptionAmount(Math.max(0.0, t.getAbsorptionAmount() - amount));
                    });
                }
            }
        };
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(t)) doShield.run();
        else services.scheduleEntity(t, doShield);
        return true;
    }

    public static boolean ignite(WeaveServices services, Player actor, @Nullable LivingEntity t, int durationTicks) {
        if (durationTicks <= 0 || t == null || !t.isValid() || t.isDead()) return false;
        if (!t.getUniqueId().equals(actor.getUniqueId()) && !services.canDamageEntity(actor, t)) return false;
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(t)) t.setFireTicks(Math.max(t.getFireTicks(), durationTicks));
        else services.scheduleEntity(t, () -> { if (t.isValid() && !t.isDead()) t.setFireTicks(Math.max(t.getFireTicks(), durationTicks)); });
        return true;
    }

    public static boolean velocity(WeaveServices services, Player actor, @Nullable LivingEntity t,
                                   int modeOrdinal, double power, double y) {
        if (t == null || !t.isValid() || t.isDead()) return false;
        if (!t.getUniqueId().equals(actor.getUniqueId()) && !services.canKnockbackEntity(actor, t)) return false;
        MutationNode.Velocity.Mode mode = MutationNode.Velocity.Mode.values()[Math.max(0, Math.min(MutationNode.Velocity.Mode.values().length - 1, modeOrdinal))];
        Vector vel;
        if (mode == MutationNode.Velocity.Mode.DASH || mode == MutationNode.Velocity.Mode.LAUNCH) {
            Vector dir = t.getLocation().getDirection().setY(0);
            if (dir.lengthSquared() > 1e-6) dir.normalize();
            vel = dir.multiply(power).setY(y);
        } else {
            Vector diff = t.getLocation().toVector().subtract(actor.getLocation().toVector()).setY(0);
            if (diff.lengthSquared() > 1e-6) diff.normalize();
            else diff = actor.getLocation().getDirection().setY(0).normalize();
            vel = diff.multiply((mode == MutationNode.Velocity.Mode.PULL ? -1.0 : 1.0) * power).setY(y);
        }
        if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(t)) t.setVelocity(vel);
        else services.scheduleEntity(t, () -> { if (t.isValid()) t.setVelocity(vel); });
        return true;
    }

    public static boolean cleanse(@Nullable LivingEntity t, boolean debuffs, boolean curses) {
        if (t == null || !t.isValid() || t.isDead()) return false;
        if (debuffs) {
            for (PotionEffect pe : List.copyOf(t.getActivePotionEffects())) {
                if (pe.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) t.removePotionEffect(pe.getType());
            }
        }
        if (curses && t instanceof Player p) {
            ItemStack hand = p.getInventory().getItemInMainHand();
            if (!hand.getType().isAir() && !hand.getEnchantments().isEmpty()) {
                var curseTag = io.papermc.paper.registry.RegistryAccess.registryAccess()
                        .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT)
                        .getTag(io.papermc.paper.registry.keys.tags.EnchantmentTagKeys.CURSE);
                for (Enchantment ench : new ArrayList<>(hand.getEnchantments().keySet())) {
                    if (curseTag.contains(io.papermc.paper.registry.TypedKey.create(
                            io.papermc.paper.registry.RegistryKey.ENCHANTMENT, ench.key()))) {
                        hand.removeEnchantment(ench);
                    }
                }
            }
        }
        return true;
    }

    public static boolean entityTag(WeaveServices services, @Nullable LivingEntity t,
                                    Object compiledTag, boolean remove, int durationTicks) {
        if (!(compiledTag instanceof CompiledTag ct) || t == null) return false;
        if (remove) services.removeEntityTag(t, ct);
        else services.applyEntityTag(t, ct, durationTicks, "weave");
        return true;
    }
}

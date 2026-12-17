package com.aether.weave.plugin.fold;

import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.plugin.player.PlayerSession;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/** Builtin live variable evaluation and frozen snapshot capture backing {@link RuntimeInvocation}. */
final class InvocationVarReader {

    static final int BUILTIN_COUNT = 25;
    static final double[] EMPTY_DOUBLES = new double[0];
    static final String[] EMPTY_STRINGS = new String[0];

    record FrozenFrame(
            double[] builtins,
            double[] stats,
            double[] resources,
            double[] resourceMax,
            double[] papiDoubles,
            @Nullable String[] papiStrings
    ) {}

    private InvocationVarReader() {}

    static double readLiveBuiltin(
            int slot, TriggerPayload payload, PlayerSession session,
            int activeLevel, Location scratchLocA, Location scratchLocB
    ) {
        Player p = payload.actor;
        return switch (slot) {
            case VarScope.VAR_HP -> p.getHealth();
            case VarScope.VAR_MAX_HP -> maxHp(p);
            case VarScope.VAR_HP_PCT -> { double m = maxHp(p); yield m > 0.0 ? p.getHealth() / m : 1.0; }
            case VarScope.VAR_FOOD -> p.getFoodLevel();
            case VarScope.VAR_Y -> {
                Location loc = p.getLocation(scratchLocA);
                if (loc == null) loc = p.getLocation();
                yield loc != null ? loc.getY() : 0.0;
            }
            case VarScope.VAR_EVENT_DAMAGE -> payload.eventDamage;
            case VarScope.VAR_FALL_DISTANCE -> payload.fallDistance > 0.0 ? payload.fallDistance : p.getFallDistance();
            case VarScope.VAR_PLAYER_SPEED -> payload.playerSpeed > 0.0 ? payload.playerSpeed : p.getVelocity().length();
            case VarScope.VAR_EXP_AMOUNT -> payload.expAmount;
            case VarScope.VAR_CHARGE_PCT -> payload.chargePct;
            case VarScope.VAR_TARGET_HP -> payload.primaryEntity != null ? payload.primaryEntity.getHealth() : 0.0;
            case VarScope.VAR_TARGET_MAX_HP -> payload.primaryEntity != null ? maxHp(payload.primaryEntity) : 20.0;
            case VarScope.VAR_TARGET_HP_PCT -> {
                LivingEntity t = payload.primaryEntity;
                if (t == null) yield 1.0;
                double tm = maxHp(t);
                yield tm > 0.0 ? t.getHealth() / tm : 1.0;
            }
            case VarScope.VAR_DISTANCE -> {
                LivingEntity t = payload.primaryEntity;
                if (t == null || t.getWorld() != p.getWorld()) yield 0.0;
                Location pLoc = p.getLocation(scratchLocA);
                if (pLoc == null) pLoc = p.getLocation();
                Location tLoc = t.getLocation(scratchLocB);
                if (tLoc == null) tLoc = t.getLocation();
                yield (pLoc != null && tLoc != null) ? pLoc.distance(tLoc) : 0.0;
            }
            case VarScope.VAR_LEVEL -> activeLevel;
            case VarScope.VAR_MASTER_LEVEL -> session.state().masterLevel();
            case VarScope.VAR_HELD_ENCHANT_COUNT -> countHeldEnchants(p);
            case VarScope.VAR_ACTIVE_EFFECT_COUNT -> p != null ? p.getActivePotionEffects().size() : 0.0;
            default -> 0.0;
        };
    }

    static FrozenFrame captureFrozenFrame(
            RuntimeInvocation inv, TriggerPayload payload, PlayerSession session,
            CompiledPapiSlot[] papiSlots, int activeLevel
    ) {
        double[] b = new double[BUILTIN_COUNT];
        Player p = payload.actor;
        double mhp = maxHp(p);
        b[VarScope.VAR_HP] = p.getHealth();
        b[VarScope.VAR_MAX_HP] = mhp;
        b[VarScope.VAR_HP_PCT] = mhp > 0.0 ? p.getHealth() / mhp : 1.0;
        b[VarScope.VAR_FOOD] = p.getFoodLevel();
        var pLoc = p.getLocation();
        b[VarScope.VAR_Y] = pLoc != null ? pLoc.getY() : 0.0;
        b[VarScope.VAR_EVENT_DAMAGE] = payload.eventDamage;
        b[VarScope.VAR_FALL_DISTANCE] = payload.fallDistance > 0.0 ? payload.fallDistance : p.getFallDistance();
        var pVel = p.getVelocity();
        b[VarScope.VAR_PLAYER_SPEED] = payload.playerSpeed > 0.0 ? payload.playerSpeed : (pVel != null ? pVel.length() : 0.0);
        b[VarScope.VAR_EXP_AMOUNT] = payload.expAmount;
        b[VarScope.VAR_CHARGE_PCT] = payload.chargePct;
        LivingEntity t = payload.primaryEntity;
        if (t != null) {
            double tm = maxHp(t);
            b[VarScope.VAR_TARGET_HP] = t.getHealth();
            b[VarScope.VAR_TARGET_MAX_HP] = tm;
            b[VarScope.VAR_TARGET_HP_PCT] = tm > 0.0 ? t.getHealth() / tm : 1.0;
            var tLoc = t.getLocation();
            b[VarScope.VAR_DISTANCE] = (pLoc != null && tLoc != null && t.getWorld() == p.getWorld()) ? pLoc.distance(tLoc) : 0.0;
        } else {
            b[VarScope.VAR_TARGET_HP_PCT] = 1.0;
        }
        b[VarScope.VAR_LEVEL] = activeLevel;
        b[VarScope.VAR_MASTER_LEVEL] = session.state().masterLevel();
        b[VarScope.VAR_HELD_ENCHANT_COUNT] = countHeldEnchants(p);
        var activeEffects = p != null ? p.getActivePotionEffects() : null;
        b[VarScope.VAR_ACTIVE_EFFECT_COUNT] = activeEffects != null ? activeEffects.size() : 0.0;

        int pLen = papiSlots.length;
        double[] pDoubles = pLen == 0 ? EMPTY_DOUBLES : new double[pLen];
        String[] pStrings = pLen == 0 ? EMPTY_STRINGS : new String[pLen];
        for (int i = 0; i < pLen; i++) {
            pStrings[i] = inv.papiString(i);
            pDoubles[i] = inv.papiDouble(i);
        }
        return new FrozenFrame(b, session.statValues().clone(), session.resourceValues().clone(),
                session.resourceMaxValues().clone(), pDoubles, pStrings);
    }

    static double maxHp(LivingEntity entity) {
        if (entity == null || org.bukkit.Bukkit.getServer() == null) return 20.0;
        var attr = entity.getAttribute(Attribute.MAX_HEALTH);
        return attr != null ? attr.getValue() : 20.0;
    }

    private static int countHeldEnchants(@Nullable Player player) {
        if (player == null || player.getInventory() == null) return 0;
        var hand = player.getInventory().getItemInMainHand();
        return (hand == null || hand.getType().isAir()) ? 0 : hand.getEnchantments().size();
    }
}

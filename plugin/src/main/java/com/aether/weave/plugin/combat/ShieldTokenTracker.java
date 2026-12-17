package com.aether.weave.plugin.combat;

import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.entity.LivingEntity;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Instance-scoped absorption shield tracker with monotonic token guards so expiring older
 * shields never strip refreshed absorption barriers (replaces {@code DamageAndShieldEffects.activeShields}).
 */
public final class ShieldTokenTracker implements AutoCloseable {

    private record ShieldGrant(long token, double granted) {}

    private final Cache<UUID, ShieldGrant> activeShields = Caffeine.newBuilder()
            .maximumSize(4096)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();
    private final AtomicLong shieldSeq = new AtomicLong(0L);

    public void grant(WeaveServices services, LivingEntity le, double amount, double cap, long durationTicks) {
        if (le == null || !le.isValid() || le.isDead() || amount <= 0.0) return;
        double effectiveCap = Math.max(amount, cap > 0.0 ? cap : 40.0);
        double before = le.getAbsorptionAmount();
        double next = Math.min(effectiveCap, Math.max(before, amount));
        double added = Math.max(0.0, next - before);
        le.setAbsorptionAmount(next);
        if (durationTicks > 0L && next > 0.0 && services != null) {
            UUID eid = le.getUniqueId();
            var shieldMap = activeShields.asMap();
            ShieldGrant prev = shieldMap.get(eid);
            double tracked = Math.min(next, (prev != null ? prev.granted() : 0.0) + added);
            if (tracked <= 0.0) tracked = Math.min(next, amount);
            ShieldGrant grant = new ShieldGrant(shieldSeq.incrementAndGet(), tracked);
            shieldMap.put(eid, grant);
            services.scheduleEntityLater(le, durationTicks, () -> {
                if (!shieldMap.remove(eid, grant) || !le.isValid() || le.isDead()) return;
                double cur = le.getAbsorptionAmount();
                if (cur > 0.0) le.setAbsorptionAmount(Math.max(0.0, cur - grant.granted()));
            }, () -> shieldMap.remove(eid, grant));
        }
    }

    public void forgetEntity(UUID entityId) {
        activeShields.invalidate(entityId);
    }

    public void clear() {
        activeShields.invalidateAll();
    }

    @Override
    public void close() {
        clear();
    }
}

package com.aether.weave.plugin.runtime;

import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;

/**
 * Dynamic third-party Bukkit event binder for {@code event-mapping.yml}.
 * Stages handlers straight into {@link EventSubscriptionHub} so identical
 * {@code (eventClass, priority, ignoreCancelled)} tuples share one Bukkit listener registration
 * with built-in channels and bail out in O(1) when online trigger demand is zero.
 */
public final class EventMappingBinder {

    @FunctionalInterface
    public interface MappedEventSink {
        void onMappedEvent(String alias, int triggerSlot, Player player, @Nullable Entity target, double damage, Event rawEvent);
    }

    private static final MethodType EVENT_GETTER_TYPE = MethodType.methodType(Object.class, Event.class);

    private final Plugin plugin;
    private final Logger logger;

    public EventMappingBinder(Plugin plugin, Logger logger) {
        this.plugin = plugin;
        this.logger = logger;
    }

    public int stageInto(
            EventSubscriptionHub hub,
            WeaveRegistrySnapshot snapshot,
            MappedEventSink sink
    ) {
        Map<String, EventMappingSpec> mappings = snapshot.eventMappings();
        if (mappings.isEmpty()) return 0;
        Set<String> activeTriggerKeys = snapshot.activeTriggerKeys();
        int bound = 0;
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        for (EventMappingSpec spec : mappings.values()) {
            if (!activeTriggerKeys.contains(spec.alias())) {
                continue;
            }
            int triggerSlot = snapshot.slots().triggers().slotOf(spec.alias());
            if (triggerSlot < 0) continue;
            try {
                Class<?> rawClass = Class.forName(spec.eventClassName(), false, plugin.getClass().getClassLoader());
                if (!Event.class.isAssignableFrom(rawClass)) {
                    logger.warn("event-mapping '{}': {} is not a Bukkit Event", spec.alias(), spec.eventClassName());
                    continue;
                }
                @SuppressWarnings("unchecked")
                Class<? extends Event> eventClass = (Class<? extends Event>) rawClass;
                MethodHandle playerHandle = resolveZeroArg(lookup, eventClass, spec.playerGetter());
                if (playerHandle == null) {
                    logger.warn("event-mapping '{}': player getter '{}()' not found on {}",
                            spec.alias(), spec.playerGetter(), spec.eventClassName());
                    continue;
                }
                MethodHandle targetHandle = spec.targetGetter() != null
                        ? resolveZeroArg(lookup, eventClass, spec.targetGetter()) : null;
                MethodHandle damageHandle = spec.damageGetter() != null
                        ? resolveZeroArg(lookup, eventClass, spec.damageGetter()) : null;
                EventPriority priority = spec.priority();

                hub.subscribe(eventClass, priority, spec.ignoreCancelled(), event -> {
                    if (!hub.hasDemand(triggerSlot)) return;
                    try {
                        Object pObj = playerHandle.invokeExact(event);
                        if (!(pObj instanceof Player player)) return;
                        Entity target = null;
                        if (targetHandle != null && targetHandle.invokeExact(event) instanceof Entity ent) {
                            target = ent;
                        }
                        double dmg = 0.0;
                        if (damageHandle != null && damageHandle.invokeExact(event) instanceof Number num) {
                            dmg = num.doubleValue();
                        }
                        if (!event.isAsynchronous() && Bukkit.isOwnedByCurrentRegion(player)) {
                            sink.onMappedEvent(spec.alias(), triggerSlot, player, target, dmg, event);
                        } else {
                            Entity finalTarget = target;
                            double finalDmg = dmg;
                            player.getScheduler().execute(plugin, () -> {
                                if (player.isOnline()) {
                                    sink.onMappedEvent(spec.alias(), triggerSlot, player, finalTarget, finalDmg, event);
                                }
                            }, null, 1L);
                        }
                    } catch (Throwable t) {
                        logger.error("Error invoking mapped event '{}'", spec.alias(), t);
                    }
                });
                bound++;
            } catch (ClassNotFoundException ignored) {
                logger.debug("event-mapping '{}': class {} not present (optional plugin absent)",
                        spec.alias(), spec.eventClassName());
            }
        }
        return bound;
    }

    private static @Nullable MethodHandle resolveZeroArg(MethodHandles.Lookup lookup, Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            return lookup.unreflect(m).asType(EVENT_GETTER_TYPE);
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }
}

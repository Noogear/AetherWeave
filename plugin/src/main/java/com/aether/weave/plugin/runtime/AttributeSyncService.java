package com.aether.weave.plugin.runtime;

import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Generation-fenced MC 26.3 native {@link AttributeModifier} delta synchronizer.
 * Every modifier uses namespace {@code aetherweave} for deterministic, leak-free cleanup.
 */
public final class AttributeSyncService implements AutoCloseable {

    public static final String MODIFIER_NAMESPACE = "aetherweave";
    private static final Pattern INVALID_KEY_CHARS = Pattern.compile("[^a-z0-9._/-]");

    private final Cache<String, Attribute> attrCache = Caffeine.newBuilder().maximumSize(256).build();
    private final ConcurrentHashMap<UUID, AtomicLong> generations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Map<NamespacedKey, Attribute>> applied = new ConcurrentHashMap<>();

    public long nextGeneration(UUID playerId) {
        return generations.computeIfAbsent(playerId, _ -> new AtomicLong(0L)).incrementAndGet();
    }

    /**
     * Synchronizes a player's native attributes strictly on their Folia entity thread.
     * Rejects stale out-of-order sync requests whose {@code generation} has been superseded.
     */
    public void sync(
            Player player,
            long generation,
            WeaveRegistrySnapshot snapshot,
            CompiledPlayerWeave weave,
            double[] statValues
    ) {
        AtomicLong gen = generations.computeIfAbsent(player.getUniqueId(), _ -> new AtomicLong(0L));
        if (generation < gen.get()) {
            return;
        }
        gen.set(generation);

        Map<NamespacedKey, DesiredModifier> desired = new LinkedHashMap<>();

        // 1. Direct passive attribute effects
        for (CompiledPlayerWeave.AttributeDelta delta : weave.passiveAttributes()) {
            Attribute attr = resolveAttribute(delta.attributeId());
            if (attr == null || Math.abs(delta.amount()) < 1e-9) continue;
            NamespacedKey key = new NamespacedKey(MODIFIER_NAMESPACE, sanitizeKey(delta.modifierKey()));
            desired.put(key, new DesiredModifier(attr, delta.amount(), delta.operation()));
        }

        // 2. Custom stats mapped to vanilla attributes via stats.yml
        SlotTables.IndexTable statTable = snapshot.slots().stats();
        for (int i = 0; i < statTable.size() && i < statValues.length; i++) {
            StatDefinition def = snapshot.stats().get(statTable.keyAt(i));
            if (def == null || def.vanillaAttribute() == null || def.vanillaAttribute().isBlank()) continue;
            double deltaVal = statValues[i] - def.baseValue();
            if (Math.abs(deltaVal) < 1e-9) continue;
            Attribute attr = resolveAttribute(def.vanillaAttribute());
            if (attr == null) continue;
            NamespacedKey key = new NamespacedKey(MODIFIER_NAMESPACE, sanitizeKey("stat_" + def.id()));
            desired.put(key, new DesiredModifier(attr, deltaVal, def.attributeOperation()));
        }

        Map<NamespacedKey, Attribute> prev = applied.computeIfAbsent(player.getUniqueId(), _ -> new LinkedHashMap<>());

        // Remove stale modifiers
        Set<NamespacedKey> toRemove = new LinkedHashSet<>(prev.keySet());
        toRemove.removeAll(desired.keySet());
        for (NamespacedKey staleKey : toRemove) {
            Attribute attr = prev.remove(staleKey);
            if (attr != null) {
                AttributeInstance inst = player.getAttribute(attr);
                if (inst != null) inst.removeModifier(staleKey);
            }
        }

        // Apply/update delta modifiers
        for (var entry : desired.entrySet()) {
            NamespacedKey key = entry.getKey();
            DesiredModifier target = entry.getValue();
            Attribute oldAttr = prev.get(key);
            if (oldAttr != null && !oldAttr.equals(target.attribute())) {
                AttributeInstance oldInst = player.getAttribute(oldAttr);
                if (oldInst != null) oldInst.removeModifier(key);
            }
            AttributeInstance inst = player.getAttribute(target.attribute());
            if (inst == null) {
                prev.remove(key);
                continue;
            }
            AttributeModifier current = inst.getModifier(key);
            if (current != null
                    && current.getOperation() == target.operation()
                    && Math.abs(current.getAmount() - target.amount()) < 1e-9) {
                prev.put(key, target.attribute());
                continue;
            }
            if (current != null) {
                inst.removeModifier(key);
            }
            inst.addTransientModifier(new AttributeModifier(key, target.amount(), target.operation()));
            prev.put(key, target.attribute());
        }
    }

    /** Strips all {@code aetherweave:*} transient/lingering modifiers from a player. */
    public void clearPlayer(Player player) {
        UUID pid = player.getUniqueId();
        nextGeneration(pid);
        Map<NamespacedKey, Attribute> prev = applied.remove(pid);
        if (prev != null) {
            for (var e : prev.entrySet()) {
                AttributeInstance inst = player.getAttribute(e.getValue());
                if (inst != null) inst.removeModifier(e.getKey());
            }
        }
        // Defensive sweep over attribute registry so nothing survives crashes/reloads
        Registry<Attribute> reg = RegistryAccess.registryAccess().getRegistry(RegistryKey.ATTRIBUTE);
        for (Attribute attr : reg) {
            AttributeInstance inst = player.getAttribute(attr);
            if (inst == null) continue;
            for (AttributeModifier mod : inst.getModifiers()) {
                if (MODIFIER_NAMESPACE.equals(mod.getKey().getNamespace())) {
                    inst.removeModifier(mod.getKey());
                }
            }
        }
        generations.remove(pid);
    }

    public @Nullable Attribute resolveAttribute(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Attribute cached = attrCache.getIfPresent(raw);
        if (cached != null) return cached;
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (norm.startsWith("generic.")) norm = norm.substring("generic.".length());
        if (norm.startsWith("player.")) norm = norm.substring("player.".length());
        NamespacedKey key = norm.contains(":") ? NamespacedKey.fromString(norm) : NamespacedKey.minecraft(norm);
        if (key == null) return null;
        Attribute resolved = RegistryAccess.registryAccess().getRegistry(RegistryKey.ATTRIBUTE).get(key);
        if (resolved != null) attrCache.put(raw, resolved);
        return resolved;
    }

    public void clearAttributeCache() {
        attrCache.invalidateAll();
    }

    @Override
    public void close() {
        applied.clear();
        generations.clear();
        attrCache.invalidateAll();
    }

    private static String sanitizeKey(String raw) {
        return INVALID_KEY_CHARS.matcher(raw.toLowerCase(Locale.ROOT)).replaceAll("_");
    }

    private record DesiredModifier(Attribute attribute, double amount, AttributeModifier.Operation operation) {}
}

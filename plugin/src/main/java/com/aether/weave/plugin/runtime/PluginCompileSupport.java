package com.aether.weave.plugin.runtime;

import com.aether.config.paper.MessageBundle;
import com.aether.item.ItemMatcher;
import com.aether.text.AetherText;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.engine.compile.PapiBinding;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot.RuntimeRules;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Config-driven {@link BehaviorPlanCompiler.Support} compiling block/item groups, vanilla tags,
 * status aliases, block cycles, pre-compiled cue batches, text rendering (with lock-free PAPI),
 * and compile-time host sandbox capabilities.
 */
public final class PluginCompileSupport implements BehaviorPlanCompiler.Support {

    private final RuntimeRules rules;
    private final @Nullable CuePlayer cuePlayer;
    private final @Nullable HostWeaveServices services;
    private final @Nullable Supplier<MessageBundle> messagesSupplier;
    private final PapiBinding.TextRenderer textRenderer;
    private final ConcurrentHashMap<String, Predicate<Material>> blockCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Predicate<ItemStack>> itemCache = new ConcurrentHashMap<>();
    private final Map<String, Map<Material, Material>> blockCycles;

    public PluginCompileSupport(RuntimeRules rules) {
        this(rules, null, null, null);
    }

    public PluginCompileSupport(
            RuntimeRules rules,
            @Nullable CuePlayer cuePlayer,
            @Nullable HostWeaveServices services,
            @Nullable Supplier<MessageBundle> messagesSupplier
    ) {
        this.rules = rules != null ? rules : RuntimeRules.DEFAULTS;
        this.cuePlayer = cuePlayer;
        this.services = services;
        this.messagesSupplier = messagesSupplier;
        this.textRenderer = new PapiBinding.TextRenderer() {
            @Override
            public @Nullable Component renderStatic(String markup) {
                return AetherText.renderNoItalic(null, MessageBundle.normalizePlaceholders(markup));
            }

            @Override
            public @Nullable Component renderForPlayer(Player player, @Nullable LivingEntity target, String markup) {
                MessageBundle msgs = messagesSupplier != null ? messagesSupplier.get() : null;
                if (msgs == null) {
                    return AetherText.renderNoItalic(null, MessageBundle.normalizePlaceholders(markup));
                }
                return WeaveTextHelper.renderForPlayer(msgs, player, target, markup);
            }

            @Override
            public @Nullable String resolveLang(Player player, String key) {
                MessageBundle msgs = messagesSupplier != null ? messagesSupplier.get() : null;
                return msgs != null ? msgs.raw(msgs.resolveLocale(player), key) : key;
            }
        };
        Map<String, Map<Material, Material>> cycles = new HashMap<>();
        boolean hasServer = Bukkit.getServer() != null;
        for (var entry : this.rules.blockCycles().entrySet()) {
            List<String> seq = entry.getValue();
            if (seq.size() < 2) continue;
            EnumMap<Material, Material> map = new EnumMap<>(Material.class);
            List<Material> resolved = seq.stream()
                    .map(String::trim)
                    .map(Material::matchMaterial)
                    .filter(m -> m != null && (!hasServer || m.isBlock()))
                    .toList();
            for (int i = 0; i < resolved.size(); i++) {
                map.put(resolved.get(i), resolved.get((i + 1) % resolved.size()));
            }
            if (!map.isEmpty()) {
                cycles.put(entry.getKey().toLowerCase(Locale.ROOT).replace('-', '_'), Collections.unmodifiableMap(map));
            }
        }
        this.blockCycles = Collections.unmodifiableMap(cycles);
    }

    @Override
    public Predicate<Material> blockMatcher(String spec) {
        if (spec == null || spec.isBlank()) return _ -> false;
        String key = spec.trim().toLowerCase(Locale.ROOT);
        return blockCache.computeIfAbsent(key, this::compileBlockMatcher);
    }

    @Override
    public Predicate<ItemStack> itemMatcher(String spec) {
        if (spec == null || spec.isBlank()) return _ -> false;
        String key = spec.trim();
        return itemCache.computeIfAbsent(key, this::compileItemMatcher);
    }

    @Override
    public String resolveStatusAlias(String rawName) {
        String norm = rawName.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return rules.statusAliases().getOrDefault(norm, norm);
    }

    @Override
    public Map<Material, Material> blockCycle(String cycleId) {
        if (cycleId == null || cycleId.isBlank()) return Map.of();
        return blockCycles.getOrDefault(cycleId.trim().toLowerCase(Locale.ROOT).replace('-', '_'), Map.of());
    }

    @Override
    public Set<String> allowedStations() {
        return rules.allowedStations();
    }

    @Override
    public int hardMaxBlocks() {
        return rules.hardMaxBlocks();
    }

    @Override
    public int hardMaxEntities() {
        return rules.hardMaxEntities();
    }

    @Override
    public CompiledCueBatch compileCues(List<CueSpec> cues, WeaveRegistrySnapshot snapshot, CompileContext cctx) {
        return cuePlayer != null ? cuePlayer.compileBatch(cues, snapshot, cctx) : CompiledCueBatch.EMPTY;
    }

    @Override
    public PapiBinding.TextRenderer textRenderer() {
        return textRenderer;
    }

    @Override
    public @Nullable <T> T capability(Class<T> type) {
        return services != null ? services.capabilityOrNull(type) : null;
    }

    private Predicate<Material> compileBlockMatcher(String raw) {
        if (raw.startsWith("#")) {
            String groupId = raw.substring(1).replace('-', '_');
            List<String> configured = rules.blockGroups().get(groupId);
            EnumSet<Material> set = EnumSet.noneOf(Material.class);
            if (configured != null) {
                populateMaterialSet(set, configured, Tag.REGISTRY_BLOCKS);
                return set.isEmpty() ? _ -> false : set::contains;
            }
            addVanillaTag(set, raw.substring(1), Tag.REGISTRY_BLOCKS);
            return set.isEmpty() ? _ -> false : set::contains;
        }
        Material exact = Material.matchMaterial(raw);
        if (exact != null) return m -> m == exact;
        return _ -> false;
    }

    private Predicate<ItemStack> compileItemMatcher(String raw) {
        String low = raw.toLowerCase(Locale.ROOT);
        if (low.startsWith("#")) {
            String groupId = low.substring(1).replace('-', '_');
            List<String> configured = rules.itemGroups().get(groupId);
            EnumSet<Material> set = EnumSet.noneOf(Material.class);
            if (configured != null) {
                populateMaterialSet(set, configured, Tag.REGISTRY_ITEMS);
                return set.isEmpty() ? _ -> false : s -> s != null && !s.getType().isAir() && set.contains(s.getType());
            }
            addVanillaTag(set, low.substring(1), Tag.REGISTRY_ITEMS);
            return set.isEmpty() ? _ -> false : s -> s != null && !s.getType().isAir() && set.contains(s.getType());
        }
        Material exact = Material.matchMaterial(raw);
        if (exact != null) {
            return s -> s != null && s.getType() == exact;
        }
        ItemMatcher matcher = ItemMatcher.parse(raw);
        return matcher.isValid() ? s -> s != null && !s.getType().isAir() && matcher.matches(s) : _ -> false;
    }

    private static void populateMaterialSet(EnumSet<Material> out, List<String> rules, String tagRegistry) {
        for (String entry : rules) {
            String s = entry.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("@")) {
                addVanillaTag(out, s.substring(1).trim(), tagRegistry);
            } else if (s.startsWith("suffix:")) {
                String suffix = s.substring(7).trim().toUpperCase(Locale.ROOT);
                for (Material m : Material.values()) {
                    if (!m.isLegacy() && m.name().endsWith(suffix)) out.add(m);
                }
            } else if (s.startsWith("prefix:")) {
                String prefix = s.substring(7).trim().toUpperCase(Locale.ROOT);
                for (Material m : Material.values()) {
                    if (!m.isLegacy() && m.name().startsWith(prefix)) out.add(m);
                }
            } else if ("air".equalsIgnoreCase(s)) {
                for (Material m : Material.values()) {
                    if (!m.isLegacy() && m.isAir()) out.add(m);
                }
            } else {
                Material exact = Material.matchMaterial(s);
                if (exact != null) out.add(exact);
            }
        }
    }

    private static void addVanillaTag(EnumSet<Material> out, String rawKey, String tagRegistry) {
        if (Bukkit.getServer() == null) return;
        NamespacedKey key = rawKey.contains(":")
                ? NamespacedKey.fromString(rawKey.toLowerCase(Locale.ROOT))
                : NamespacedKey.minecraft(rawKey.toLowerCase(Locale.ROOT));
        if (key == null) return;
        Tag<Material> tag = Bukkit.getTag(tagRegistry, key, Material.class);
        if (tag != null) {
            out.addAll(tag.getValues());
        }
    }
}

package com.aether.weave.plugin.runtime;

import com.aether.config.paper.MessageBundle;
import com.aether.item.MaterialGroupResolver;
import com.aether.text.AetherText;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot.RuntimeRules;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private final PapiSlotBinder.TextRenderer textRenderer;
    private final MaterialGroupResolver blockGroupResolver;
    private final MaterialGroupResolver itemGroupResolver;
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
        this.blockGroupResolver = MaterialGroupResolver.forBlocks(this.rules.blockGroups());
        this.itemGroupResolver = MaterialGroupResolver.forItems(this.rules.itemGroups());
        this.textRenderer = new PapiSlotBinder.TextRenderer() {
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
        return blockGroupResolver.materialMatcher(spec);
    }

    @Override
    public Predicate<ItemStack> itemMatcher(String spec) {
        return itemGroupResolver.itemStackMatcher(spec);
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
    public PapiSlotBinder.TextRenderer textRenderer() {
        return textRenderer;
    }

    @Override
    public @Nullable <T> T capability(Class<T> type) {
        return services != null ? services.capabilityOrNull(type) : null;
    }
}

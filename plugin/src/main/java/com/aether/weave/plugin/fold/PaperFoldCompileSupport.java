package com.aether.weave.plugin.fold;

import com.aether.common.cooldown.SlotCostSpec;
import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.item.MaterialGroupResolver;
import com.aether.math.bound.BoundNumber;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPapiSlot;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.GateSpec;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldEntityCheck;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldTargetSelector;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot.RuntimeRules;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Single-instance Paper platform bridge implementing {@link FoldCompileSupport}.
 * Binds cues, potions, tags, item/block matchers, PAPI slots, compiled gates, open {@link FoldRegistry}
 * descriptors, and Tier-3 atomic SPI primitives once at compile time for JDK 25 {@code condy} Hidden Classes.
 */
public final class PaperFoldCompileSupport implements FoldCompileSupport {

    public record ItemCost(ItemStack unit, int amount) {
        public ItemStack stackToRemove() {
            ItemStack copy = unit.clone();
            copy.setAmount(amount);
            return copy;
        }
    }

    public record ResourceCost(int slot, String resourceId, BoundNumber<VarScope> amount)
            implements SlotCostSpec<VarScope> {
        @Override public double evalAmount(VarScope scope) { return amount.eval(scope); }
    }

    public record CompiledGate(
            String cooldownKey,
            @Nullable WeaveKey moduleId,
            boolean respectPrivilege,
            ResourceCost[] resourceCosts,
            ItemCost[] itemCosts,
            BoundNumber<VarScope> healthCost,
            BoundNumber<VarScope> foodCost,
            BoundNumber<VarScope> expCost,
            boolean hasDirectCost,
            boolean refundOnMiss,
            AntiAbuseSpec antiAbuse,
            @Nullable CountSpec count
    ) {}

    final WeaveRegistrySnapshot snapshot;
    final StrandRegistry strandRegistry;
    final FoldRegistry foldRegistry;
    final @Nullable CuePlayer cuePlayer;
    final @Nullable WeaveServices services;
    final RuntimeRules rules;
    private final MaterialGroupResolver blockGroupResolver;
    private final MaterialGroupResolver itemGroupResolver;
    private final Map<String, Map<Material, Material>> blockCycles;
    final PapiSlotBinder.TextRenderer textRenderer;
    private final ConcurrentHashMap<String, Integer> papiIndex = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<CompiledPapiSlot> papiList = new CopyOnWriteArrayList<>();

    public PaperFoldCompileSupport(
            WeaveRegistrySnapshot snapshot,
            StrandRegistry strandRegistry,
            FoldRegistry foldRegistry,
            @Nullable CuePlayer cuePlayer,
            @Nullable WeaveServices services,
            @Nullable Supplier<MessageBundle> messagesSupplier
    ) {
        this.snapshot = snapshot;
        this.strandRegistry = strandRegistry;
        this.foldRegistry = foldRegistry;
        this.cuePlayer = cuePlayer;
        this.services = services;
        this.rules = snapshot.runtimeRules();
        this.blockGroupResolver = MaterialGroupResolver.forBlocks(this.rules.blockGroups());
        this.itemGroupResolver = MaterialGroupResolver.forItems(this.rules.itemGroups());
        this.textRenderer = new PapiSlotBinder.TextRenderer() {
            @Override public @Nullable Component renderStatic(String markup) {
                return AetherText.renderNoItalic(null, MessageBundle.normalizePlaceholders(markup));
            }
            @Override public @Nullable Component renderForPlayer(Player player, @Nullable LivingEntity target, String markup) {
                MessageBundle msgs = messagesSupplier != null ? messagesSupplier.get() : null;
                if (msgs == null) return AetherText.renderNoItalic(null, MessageBundle.normalizePlaceholders(markup));
                return WeaveTextHelper.renderForPlayer(msgs, player, target, markup);
            }
            @Override public @Nullable String resolveLang(Player player, String key) {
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

    public WeaveRegistrySnapshot snapshot() { return snapshot; }
    public RuntimeRules rules() { return rules; }
    public @Nullable WeaveServices services() { return services; }
    public @Nullable CuePlayer cuePlayer() { return cuePlayer; }
    public Predicate<Material> blockMatcher(String spec) { return blockGroupResolver.materialMatcher(spec); }
    public Predicate<ItemStack> itemMatcher(String spec) { return itemGroupResolver.itemStackMatcher(spec); }
    public Map<Material, Material> blockCycle(String cycleId) {
        if (cycleId == null || cycleId.isBlank()) return Map.of();
        return blockCycles.getOrDefault(cycleId.trim().toLowerCase(Locale.ROOT).replace('-', '_'), Map.of());
    }
    public @Nullable CompiledPapiSlot papiSlotAt(int slot) {
        return (slot >= 0 && slot < papiList.size()) ? papiList.get(slot) : null;
    }

    @Override public FoldRegistry foldRegistry() { return foldRegistry; }
    @Override public int statSlot(String statId) { return snapshot.slots().stats().slotOf(statId); }
    @Override public int resourceSlot(String resourceId) { return snapshot.slots().resources().slotOf(resourceId); }
    @Override public int damageTypeSlot(@Nullable String element) { return snapshot.damageTypeSlot(element); }
    @Override public int defaultDamageTypeSlot() { return snapshot.defaultDamageTypeSlot(); }
    @Override public int stateSlot(StateDecl.Scope scope, String key) { return snapshot.slots().states(scope).slotOf(key); }
    @Override public boolean isStateDouble(StateDecl.Scope scope, String key) { return snapshot.slots().isStateDouble(scope, key); }
    @Override public int anchorSlot(String key) { return snapshot.slots().anchors().slotOf(key); }
    @Override public int signalSlot(String key) { return snapshot.slots().signals().slotOf(key); }

    @Override
    public int papiSlot(String placeholder) {
        if (placeholder == null || placeholder.isBlank()) return -1;
        return papiIndex.computeIfAbsent(placeholder, key -> {
            PapiSlotCollector tmp = new PapiSlotCollector();
            PapiSlotBinder.extractFormulaTokens(key, tmp);
            CompiledPapiSlot[] parsed = tmp.toArray();
            CompiledPapiSlot slot = parsed.length > 0 ? parsed[0]
                    : new CompiledPapiSlot(key, CompiledPlaceholderTemplate.compileCached(key), 0.0, CompiledPapiSlot.SUBJECT_ACTOR);
            synchronized (papiList) {
                int idx = papiList.size();
                papiList.add(slot);
                return idx;
            }
        });
    }

    @Override
    public @Nullable Object resolvePotionHandle(String potionType) {
        if (potionType == null || potionType.isBlank()) return null;
        String norm = potionType.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (Bukkit.getServer() == null) return norm;
        NamespacedKey key = norm.contains(":") ? NamespacedKey.fromString(norm) : NamespacedKey.minecraft(norm);
        return key != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.MOB_EFFECT).get(key) : null;
    }

    @Override
    public Object compileTagHandle(String rawTag) {
        String clean = rawTag == null ? "" : rawTag.trim().toLowerCase(Locale.ROOT);
        int slot = snapshot.slots().tags().slotOf(clean);
        return CompiledTag.compile(clean, slot, rules.entityTagPrefix());
    }

    @Override
    public @Nullable Object compileEntityCheckArg(String kind, String arg) {
        if (arg == null || arg.isBlank()) return null;
        FoldEntityCheck check = foldRegistry.entityCheck(kind);
        if (check != null) return check.argCompiler().compile(arg, this);
        return arg.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public Object compileCustomCondition(String conditionId, String argument, Map<String, Double> t1Constants) {
        CompileContext cctx = newCompileContext(null, "cond:" + conditionId, t1Constants, null);
        ConditionCompiler cc = strandRegistry.conditionCompiler(conditionId);
        if (cc != null) return cc.compile(argument, cctx);
        String expr = (argument == null || argument.isBlank()) ? conditionId : (conditionId + ":" + argument);
        return FoldConditionEvaluator.compileSingle(expr, this, t1Constants);
    }

    @Override
    public Object compileCustomTargeter(TargetExpr.Custom custom, Map<String, Double> t1Constants) {
        FoldTargetSelector sel = foldRegistry.targetSelector(custom.type());
        if (sel != null && sel.compiler() != null) {
            return sel.compiler().compile(custom, t1Constants, this);
        }
        CompileContext cctx = newCompileContext(null, "target:" + custom.type(), t1Constants, null);
        TargeterCompiler tc = strandRegistry.targeterCompiler(custom.type());
        if (tc == null) return (CompiledTargeter) (ctx, _) -> TargetSet.ofEntity(ctx.actor());
        return tc.compile(new TargeterSpec(custom.type(), custom.params(), null, List.of()), cctx);
    }

    @Override
    public Object compileCueBatch(List<CueSpec> cues, Map<String, Double> t1Constants) {
        if (cues == null || cues.isEmpty() || cuePlayer == null) return CompiledCueBatch.EMPTY;
        CompileContext cctx = newCompileContext(null, "cue", t1Constants, null);
        return cuePlayer.compileBatch(cues, snapshot, cctx);
    }

    @Override
    public Object compileAtomicEffect(String effectId, Map<String, Object> params, Map<String, Double> t1Constants) {
        return compileAtomicEffect(null, effectId, params, t1Constants);
    }

    @Override
    public Object compileAtomicEffect(@Nullable WeaveKey moduleId, String effectId, Map<String, Object> params, Map<String, Double> t1Constants) {
        CompileContext cctx = newCompileContext(moduleId, "fx:" + effectId, t1Constants, null);
        EffectCompiler ec = strandRegistry.effectCompiler(effectId);
        if (ec == null) return CompiledEffect.NOOP;
        return ec.compile(new EffectNode("", effectId, params, null, List.of(), List.of(), List.of()), cctx);
    }

    @Override
    public Object compileAtomicModule(WeaveKey moduleId, Map<String, Object> config, Map<String, Double> t1Constants) {
        MechanicModule mod = strandRegistry.findModule(moduleId);
        if (mod == null) return CompiledEffect.NOOP;
        CompileContext cctx = newCompileContext(moduleId, "mod:" + moduleId.key(), t1Constants, null);
        return mod.compile(config, cctx);
    }

    @Override
    public @Nullable Object compileGateHandle(WeaveKey moduleId, String ruleId, GateSpec gate, Map<String, Double> t1Constants) {
        if (gate == null || gate.isEmpty()) return null;
        CompileContext cctx = newCompileContext(moduleId, ruleId, t1Constants, null);
        String cdKey = (gate.cooldown().group() != null && !gate.cooldown().group().isBlank())
                ? "grp:" + gate.cooldown().group()
                : moduleId.asString() + "#" + ruleId;

        List<ResourceCost> rCosts = new ArrayList<>();
        for (var e : gate.cost().resources().entrySet()) {
            int slot = resourceSlot(e.getKey());
            if (slot >= 0) rCosts.add(new ResourceCost(slot, e.getKey(), cctx.number(e.getValue(), 0.0)));
        }
        List<ItemCost> iCosts = new ArrayList<>();
        for (String rawItem : gate.cost().items()) {
            if (rawItem == null || rawItem.isBlank()) continue;
            String[] parts = rawItem.trim().split("\\s+|x(?=[0-9]+$)");
            String specStr = parts[0].trim();
            int amt = 1;
            if (parts.length >= 2) {
                try { amt = Math.max(1, Integer.parseInt(parts[parts.length - 1].replace("x", "").trim())); }
                catch (NumberFormatException ignored) {}
            }
            ItemStack unit = resolveItemUnit(specStr);
            if (unit != null && amt > 0) iCosts.add(new ItemCost(unit, amt));
        }
        BoundNumber<VarScope> hpCost = gate.cost().healthFormula() != null ? cctx.number(gate.cost().healthFormula(), 0.0) : BoundNumber.zero();
        BoundNumber<VarScope> foodCost = gate.cost().foodFormula() != null ? cctx.number(gate.cost().foodFormula(), 0.0) : BoundNumber.zero();
        BoundNumber<VarScope> expCost = gate.cost().expFormula() != null ? cctx.number(gate.cost().expFormula(), 0.0) : BoundNumber.zero();
        boolean hasDirect = gate.cost().healthFormula() != null || gate.cost().foodFormula() != null || gate.cost().expFormula() != null;

        return new CompiledGate(
                cdKey, moduleId, gate.cooldown().respectPrivilege(),
                rCosts.toArray(ResourceCost[]::new),
                iCosts.toArray(ItemCost[]::new),
                hpCost, foodCost, expCost, hasDirect,
                gate.cost().refundOnMiss(),
                gate.antiAbuse(),
                gate.count()
        );
    }

    private static @Nullable ItemStack resolveItemUnit(String spec) {
        if (spec == null || spec.isBlank()) return null;
        if (CustomItemRegistry.hasPrefix(spec)) {
            ItemStack custom = CustomItemRegistry.build(spec);
            if (custom != null && !custom.getType().isAir()) {
                custom.setAmount(1);
                return custom;
            }
        }
        Material mat = Material.matchMaterial(spec.trim().toUpperCase(Locale.ROOT));
        return mat != null && mat.isItem() ? new ItemStack(mat, 1) : null;
    }

    /** Creates a {@link CompileContext} for cues, Tier-3 atomic SPI primitives, and MechanicModules. */
    public CompileContext newCompileContext(
            @Nullable WeaveKey moduleId,
            String behaviorId,
            Map<String, Double> constantVars,
            @Nullable PapiSlotCollector papiCollector
    ) {
        return new SpiCompileContext(this, moduleId, behaviorId, constantVars, papiCollector);
    }
}

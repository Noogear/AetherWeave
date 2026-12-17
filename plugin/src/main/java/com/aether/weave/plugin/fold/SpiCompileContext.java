package com.aether.weave.plugin.fold;

import com.aether.math.bound.BoundNumber;
import com.aether.runtime.slot.IndexTable;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.WeaveSpecs.*;
import com.aether.weave.api.spi.BoundValues.*;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.engine.compile.FormulaBinder;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/** Thin {@link CompileContext} adapter backing cues, Tier-3 MechanicModules, and atomic SPI effects. */
final class SpiCompileContext implements CompileContext {

    private final PaperFoldCompileSupport owner;
    private final @Nullable WeaveKey moduleId;
    private final String behaviorId;
    private final Map<String, Double> constantVars;
    private final @Nullable PapiSlotCollector papiCollector;
    private final IndexTable prefSlots;

    SpiCompileContext(
            PaperFoldCompileSupport owner,
            @Nullable WeaveKey moduleId,
            String behaviorId,
            Map<String, Double> constantVars,
            @Nullable PapiSlotCollector papiCollector
    ) {
        this.owner = owner;
        this.moduleId = moduleId;
        this.behaviorId = behaviorId;
        this.constantVars = constantVars != null ? constantVars : Map.of();
        this.papiCollector = papiCollector;
        this.prefSlots = moduleId != null ? owner.snapshot().slots().preferencesFor(moduleId) : IndexTable.EMPTY;
    }

    @Override public @Nullable WeaveKey skillId() { return moduleId; }
    @Override public @Nullable String disciplineKey() {
        if (moduleId == null) return null;
        var mod = owner.snapshot().skill(moduleId);
        return (mod != null && mod.asSkill() != null) ? mod.asSkill().disciplineId().key() : null;
    }
    @Override public @Nullable String behaviorId() { return behaviorId; }
    @Override public int activeLevel() { return constantVars.getOrDefault("level", 1.0).intValue(); }
    @Override public Map<String, Double> constantVars() { return constantVars; }
    @Override public Map<String, String> dynamicVarExprs() { return Map.of(); }

    @Override public BoundNumber<VarScope> number(@Nullable Object raw, double fallback) {
        return FormulaBinder.bindObject(raw, fallback, false, constantVars, Map.of(), owner.snapshot().slots(), prefSlots, 0L, null, papiCollector);
    }
    @Override public BoundNumber<VarScope> number(@Nullable Object raw, double fallback, boolean timeToTicks) {
        return FormulaBinder.bindObject(raw, fallback, timeToTicks, constantVars, Map.of(), owner.snapshot().slots(), prefSlots, 0L, null, papiCollector);
    }
    @Override public BoundNumber<VarScope> durationTicks(@Nullable Object raw, long fallbackTicks) {
        return FormulaBinder.bindDurationTicks(raw, fallbackTicks, constantVars, Map.of(), owner.snapshot().slots(), prefSlots, 0L, null, papiCollector);
    }
    @Override public BoundNumber<VarScope> durationMillis(@Nullable Object raw, long fallbackMillis) {
        return FormulaBinder.bindDurationMillis(raw, fallbackMillis, constantVars, Map.of(), owner.snapshot().slots(), prefSlots, 0L, null, papiCollector);
    }
    @Override public BoundText text(@Nullable Object raw, String fallback) {
        String s = raw != null ? raw.toString() : fallback;
        String applied = PapiSlotBinder.applyStaticVars(s, constantVars);
        if (!PapiSlotBinder.hasDynamicMarkers(applied)) {
            return BoundText.literal(applied, owner.textRenderer.renderStatic(applied));
        }
        CompiledPlaceholderTemplate tpl = CompiledPlaceholderTemplate.compileCached(applied);
        return BoundText.dynamic(applied,
                ctx -> {
                    String resolved = applied.startsWith("lang:") ? owner.textRenderer.resolveLang(ctx.actor(), applied.substring(5)) : applied;
                    if (resolved == null) resolved = applied;
                    String rw = PapiSlotBinder.rewriteTargetTokens(resolved, ctx.actor(), ctx.primaryEntity());
                    return PapiSlotBinder.evaluateTemplateString(
                            rw.equals(applied) ? tpl : CompiledPlaceholderTemplate.compileCached(rw),
                            ctx.actor(), ctx.primaryEntity());
                },
                ctx -> owner.textRenderer.renderForPlayer(ctx.actor(), ctx.primaryEntity(), applied)
        );
    }
    @Override public <T> BoundValue<T> value(@Nullable Object raw, @Nullable T fallback, Function<String, @Nullable T> parser) {
        if (raw == null) return BoundValue.constant(fallback);
        String s = raw.toString().trim();
        if (s.isEmpty()) return BoundValue.constant(fallback);
        if (!PapiSlotBinder.hasDynamicMarkers(s)) {
            T parsed = parser.apply(s);
            return BoundValue.constant(parsed != null ? parsed : fallback);
        }
        BoundText bt = text(s, "");
        return BoundValue.dynamic(bt, str -> {
            T parsed = parser.apply(str);
            return parsed != null ? parsed : fallback;
        });
    }

    @Override public CompiledCondition condition(String raw) {
        return FoldConditionEvaluator.compileSingle(raw, owner, constantVars);
    }

    @Override public CompiledCondition[] conditions(List<String> raw) {
        return FoldConditionEvaluator.compileAll(raw, owner, constantVars);
    }

    @Override public CompiledTargeter targeter(@Nullable TargeterSpec spec) {
        if (spec == null) return (ctx, _) -> TargetSet.ofEntity(ctx.primaryEntity() != null ? ctx.primaryEntity() : ctx.actor());
        TargeterCompiler tc = owner.strandRegistry.targeterCompiler(spec.type());
        return tc != null ? tc.compile(spec, this) : (ctx, _) -> TargetSet.ofEntity(ctx.actor());
    }

    @Override public CompiledDelivery delivery(DeliverySpec spec) {
        DeliveryCompiler dc = owner.strandRegistry.deliveryCompiler(spec != null ? spec.type() : "instant");
        if (dc != null) return dc.compile(spec, this);
        return (ctx, tgt, fx, after) -> FoldRuntime.executeEffects(fx, ctx, tgt.resolve(ctx, ctx.origin()));
    }

    @Override public CompiledEffect[] effects(List<EffectNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return new CompiledEffect[0];
        List<CompiledEffect> list = new ArrayList<>(nodes.size());
        for (EffectNode n : nodes) {
            EffectCompiler ec = owner.strandRegistry.effectCompiler(n.type());
            if (ec != null) {
                CompiledEffect ce = ec.compile(n, this);
                if (ce != null && ce != CompiledEffect.NOOP) list.add(ce);
            }
        }
        return list.toArray(CompiledEffect[]::new);
    }

    @Override public CompiledCueBatch cues(List<CueSpec> specs) {
        return (owner.cuePlayer != null && specs != null && !specs.isEmpty())
                ? owner.cuePlayer.compileBatch(specs, owner.snapshot(), this) : CompiledCueBatch.EMPTY;
    }

    @Override public int statSlot(String statId) { return owner.statSlot(statId); }
    @Override public int resourceSlot(String resourceId) { return owner.resourceSlot(resourceId); }
    @Override public int tagSlot(String rawTag) { return owner.snapshot().slots().tags().slotOf(rawTag); }
    @Override public CompiledTag tag(String rawTag) { return (CompiledTag) owner.compileTagHandle(rawTag); }
    @Override public int damageTypeSlot(@Nullable String rawElement) { return owner.snapshot().damageTypeSlot(rawElement); }
    @Override public int defaultDamageTypeSlot() { return owner.snapshot().defaultDamageTypeSlot(); }
    @Override public BoundValue<Integer> damageType(@Nullable Object raw, int defaultSlot) {
        return value(raw, defaultSlot, s -> {
            int slot = owner.snapshot().damageTypeSlot(s);
            return slot >= 0 ? slot : defaultSlot;
        });
    }
    @Override public int preferenceBit(String prefKey) { return prefSlots.slotOf(prefKey); }
    @Override public boolean hasPreferenceBit(int bit) { return bit == 0; }
    @Override public Predicate<Material> blockMatcher(String spec) { return owner.blockMatcher(spec); }
    @Override public Predicate<ItemStack> itemMatcher(String spec) { return owner.itemMatcher(spec); }
    @Override public Map<Material, Material> blockCycle(String cycleId) { return owner.blockCycle(cycleId); }
    @Override public Set<String> allowedStations() { return owner.rules.allowedStations(); }
    @Override public int hardMaxBlocks() { return owner.rules.hardMaxBlocks(); }
    @Override public int hardMaxEntities() { return owner.rules.hardMaxEntities(); }
    @Override public long chalkMaxVolume() { return owner.rules.chalkMaxVolume(); }
    @Override public double blinkMaxDistance() { return owner.rules.blinkMaxDistance(); }
    @Override public double raycastMaxDistance() { return owner.rules.raycastMaxDistance(); }
    @Override public int locateStructureMaxRadius() { return owner.rules.locateStructureMaxRadius(); }
    @Override public @Nullable <T> T capability(Class<T> type) {
        return owner.services != null ? owner.services.capabilityOrNull(type) : null;
    }
}

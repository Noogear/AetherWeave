package com.aether.weave.engine.runtime;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.WeaveSpecs.AntiAbuseSpec;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.DeliverySpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.ModifierSpec;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledCondition;
import com.aether.weave.api.spi.StrandRuntime.CompiledDelivery;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.api.spi.StrandRuntime.CompiledTargeter;
import com.aether.weave.api.spi.StrandRuntime.ConditionCompiler;
import com.aether.weave.api.spi.StrandRuntime.DeliveryCompiler;
import com.aether.weave.api.spi.StrandRuntime.EffectCompiler;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.ModifierHandler;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TargeterCompiler;
import com.aether.weave.engine.compile.FormulaBinder;
import com.aether.weave.engine.compile.PapiBinding;
import com.aether.weave.engine.compile.PapiBinding.CompiledPapiSlot;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.CompiledModifier;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.ItemCost;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan.ResourceCost;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Single zero-parse AOT compiler translating {@link BehaviorSpec}s, compile-once Tier 3
 * {@link MechanicModule}s, and {@code XpSourceDefinition} predicates into flattened execution graphs
 * with deduplicated lock-free PlaceholderAPI slots.
 */
public final class BehaviorPlanCompiler {

    public static final CompiledCondition[] EMPTY_CONDITIONS = new CompiledCondition[0];
    public static final CompiledEffect[] EMPTY_EFFECTS = new CompiledEffect[0];
    private static final ResourceCost[] EMPTY_RESOURCE_COSTS = new ResourceCost[0];
    private static final ItemCost[] EMPTY_ITEM_COSTS = new ItemCost[0];
    private static final CompiledModifier[] EMPTY_MODIFIERS = new CompiledModifier[0];
    private static final ToIntFunction<InvocationContext> NOOP_BODY = _ -> 0;

    private static final CompiledTargeter DEFAULT_TARGETER = (ctx, _) -> {
        TargetSet tb = ctx.scratchTargets();
        tb.setEntity(ctx.primaryEntity() != null ? ctx.primaryEntity() : ctx.actor());
        return tb;
    };

    private static final CompiledTargeter SELF_TARGETER = (ctx, _) -> {
        TargetSet tb = ctx.scratchTargets();
        tb.setEntity(ctx.actor());
        return tb;
    };

    private static final CompiledDelivery DEFAULT_DELIVERY = (ctx, targeter, effects, after) -> {
        TargetSet bundle = targeter.resolve(ctx, ctx.origin());
        int hits = executeAll(effects, ctx, bundle);
        if (after.length > 0 && hits > 0) {
            ctx.setTargetCount(Math.max(bundle.entityCount(), bundle.blockCount()));
            executeAll(after, ctx, bundle);
        }
        return hits;
    };

    /** Host-provided lookup callbacks for config-driven matchers, aliases, cues, text, and capabilities. */
    public interface Support {
        Support EMPTY = new Support() {};

        default Predicate<Material> blockMatcher(String spec) {
            Material exact = Material.matchMaterial(spec.trim());
            return exact != null ? m -> m == exact : _ -> false;
        }

        default Predicate<ItemStack> itemMatcher(String spec) {
            Material exact = Material.matchMaterial(spec.trim());
            return exact != null ? s -> s != null && s.getType() == exact : _ -> false;
        }

        default String resolveStatusAlias(String rawName) {
            return rawName.trim().toLowerCase(Locale.ROOT);
        }

        default Map<Material, Material> blockCycle(String cycleId) {
            return Map.of();
        }

        default Set<String> allowedStations() {
            return Set.of();
        }

        default int hardMaxBlocks() {
            return 64;
        }

        default int hardMaxEntities() {
            return 32;
        }

        default CompiledCueBatch compileCues(List<CueSpec> cues, WeaveRegistrySnapshot snapshot, CompileContext cctx) {
            return CompiledCueBatch.EMPTY;
        }

        default @Nullable PapiBinding.TextRenderer textRenderer() {
            return null;
        }

        default @Nullable <T> T capability(Class<T> type) {
            return null;
        }
    }

    private BehaviorPlanCompiler() {}

    public static CompileContext newContext(
            WeaveRegistrySnapshot snapshot,
            StrandRegistry registry,
            @Nullable Support support,
            @Nullable SkillDefinition skill,
            @Nullable String behaviorId,
            int activeLevel,
            long preferenceBits,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs
    ) {
        return newContextImpl(snapshot, registry, support, skill, behaviorId, activeLevel, preferenceBits, Map.of(), false, constantVars, dynamicVarExprs);
    }

    /** Extracts the deduplicated PAPI placeholder slots gathered while compiling against {@code ctx}. */
    public static CompiledPapiSlot[] collectedPapiSlots(CompileContext ctx) {
        return ctx instanceof ContextImpl impl ? impl.papiCollector.toArray() : PapiBinding.EMPTY_SLOTS;
    }

    private static ContextImpl newContextImpl(
            WeaveRegistrySnapshot snapshot,
            StrandRegistry registry,
            @Nullable Support support,
            @Nullable SkillDefinition skill,
            @Nullable String behaviorId,
            int activeLevel,
            long preferenceBits,
            Map<String, Object> preferenceValues,
            boolean ignorePlacedBlocks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs
    ) {
        SlotTables slots = snapshot.slots();
        SlotTables.IndexTable prefSlots = skill != null ? slots.preferencesFor(skill.id()) : SlotTables.IndexTable.EMPTY;
        return new ContextImpl(
                snapshot,
                registry,
                support != null ? support : Support.EMPTY,
                skill != null ? skill.id() : null,
                skill != null ? skill.disciplineId().key() : null,
                behaviorId,
                activeLevel,
                preferenceBits,
                preferenceValues,
                ignorePlacedBlocks,
                constantVars,
                dynamicVarExprs,
                slots,
                prefSlots
        );
    }

    public static CompiledBehaviorPlan compileBehavior(
            WeaveRegistrySnapshot snapshot,
            StrandRegistry registry,
            @Nullable Support support,
            SkillDefinition skill,
            BehaviorSpec spec,
            int activeLevel,
            long preferenceBits,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable BoundNumber cooldownOverride,
            int charges
    ) {
        return compileBehavior(snapshot, registry, support, skill, spec, activeLevel, preferenceBits, Map.of(),
                constantVars, dynamicVarExprs, cooldownOverride, charges);
    }

    public static CompiledBehaviorPlan compileBehavior(
            WeaveRegistrySnapshot snapshot,
            StrandRegistry registry,
            @Nullable Support support,
            SkillDefinition skill,
            BehaviorSpec spec,
            int activeLevel,
            long preferenceBits,
            Map<String, Object> preferenceValues,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable BoundNumber cooldownOverride,
            int charges
    ) {
        String behaviorKey = skill.id() + "#" + spec.id();
        ContextImpl ctx = newContextImpl(snapshot, registry, support, skill, spec.id(), activeLevel, preferenceBits,
                preferenceValues != null ? preferenceValues : Map.of(), spec.antiAbuse().ignorePlaced(), constantVars, dynamicVarExprs);

        CompiledCondition[] when = ctx.conditions(spec.when());
        boolean alwaysFalse = when.length == 1 && when[0] == CompiledCondition.ALWAYS_FALSE;
        CompiledCondition[] armWhen = EMPTY_CONDITIONS;
        if (!alwaysFalse && spec.trigger() instanceof TriggerSpec.ActiveInput ai && ai.isTwoStageReady() && !spec.when().isEmpty()) {
            List<String> armRaw = new ArrayList<>(spec.when().size());
            for (String rawCond : spec.when()) {
                if (rawCond != null && isStage1ArmCondition(rawCond)) {
                    armRaw.add(rawCond);
                }
            }
            armWhen = armRaw.isEmpty() ? EMPTY_CONDITIONS : ctx.conditions(armRaw);
        }

        boolean hasCooldown = !spec.cooldown().isEmpty();
        BoundNumber cooldownTicks = cooldownOverride != null
                ? cooldownOverride
                : (hasCooldown ? ctx.durationTicks(spec.cooldown().durationFormula(), 0L) : BoundNumber.ZERO);
        if (cooldownTicks.isConstant() && cooldownTicks.constantValue() <= 0.0) {
            hasCooldown = false;
        }
        String cdKey = !hasCooldown ? null : (spec.cooldown().group() != null ? spec.cooldown().group() : behaviorKey);

        ResourceCost[] resCosts;
        if (spec.cost().resources().isEmpty()) {
            resCosts = EMPTY_RESOURCE_COSTS;
        } else {
            List<ResourceCost> rcList = new ArrayList<>(spec.cost().resources().size());
            for (var e : spec.cost().resources().entrySet()) {
                BoundNumber amt = ctx.number(e.getValue(), 0.0);
                if (amt.isConstant() && amt.constantValue() <= 0.0) continue;
                int rSlot = snapshot.slots().resources().slotOf(e.getKey());
                rcList.add(new ResourceCost(rSlot, e.getKey(), amt));
            }
            resCosts = rcList.isEmpty() ? EMPTY_RESOURCE_COSTS : rcList.toArray(ResourceCost[]::new);
        }

        ItemCost[] itemCosts = parseItemCosts(spec.cost().items());
        BoundNumber healthCost = spec.cost().healthFormula() != null
                ? ctx.number(spec.cost().healthFormula(), 0.0).clamped(0.0, Double.POSITIVE_INFINITY)
                : BoundNumber.ZERO;
        BoundNumber foodCost = spec.cost().foodFormula() != null
                ? ctx.number(spec.cost().foodFormula(), 0.0).clamped(0.0, Double.POSITIVE_INFINITY)
                : BoundNumber.ZERO;
        BoundNumber expCost = spec.cost().expFormula() != null
                ? ctx.number(spec.cost().expFormula(), 0.0).clamped(0.0, Double.POSITIVE_INFINITY)
                : BoundNumber.ZERO;
        boolean hasDirectCost = !(healthCost.isConstant() && healthCost.constantValue() <= 0.0)
                || !(foodCost.isConstant() && foodCost.constantValue() <= 0.0)
                || !(expCost.isConstant() && expCost.constantValue() <= 0.0);
        boolean hasCost = resCosts.length > 0 || itemCosts.length > 0 || hasDirectCost;

        CompiledModifier[] modifiers;
        if (spec.modifiers().isEmpty()) {
            modifiers = EMPTY_MODIFIERS;
        } else {
            List<CompiledModifier> list = new ArrayList<>(spec.modifiers().size());
            for (ModifierSpec ms : spec.modifiers()) {
                ModifierHandler handler = registry.modifierHandler(ms.field());
                if (handler == null) continue;
                CompiledCondition[] mWhen = ctx.conditions(ms.when());
                if (mWhen.length == 1 && mWhen[0] == CompiledCondition.ALWAYS_FALSE) continue;
                list.add(new CompiledModifier(mWhen, ms.op(), ctx.number(ms.valueFormula(), 0.0), handler));
            }
            modifiers = list.isEmpty() ? EMPTY_MODIFIERS : list.toArray(CompiledModifier[]::new);
        }

        String trigKey = spec.trigger().triggerKey();
        CompiledTargeter targeter = spec.targeter() != null
                ? ctx.targeter(spec.targeter())
                : (isSelfDefaultTrigger(trigKey) ? SELF_TARGETER : DEFAULT_TARGETER);
        CompiledDelivery delivery = ctx.delivery(spec.delivery());
        CompiledEffect[] effects = ctx.effects(spec.effects());
        CompiledEffect[] after = (spec.targeter() != null && !spec.targeter().after().isEmpty())
                ? ctx.effects(spec.targeter().after()) : EMPTY_EFFECTS;

        CompiledEffect compiledModule = null;
        if (spec.module() != null) {
            MechanicModule mod = registry.findModule(spec.module().moduleId());
            if (mod != null) {
                CompiledEffect ce = mod.compile(spec.module().config(), ctx);
                if (ce != null && ce != CompiledEffect.NOOP) compiledModule = ce;
            }
        }

        boolean isInstantDelivery = spec.delivery() == null || "instant".equalsIgnoreCase(spec.delivery().type());
        ToIntFunction<InvocationContext> fusedBody = buildFusedBody(compiledModule, isInstantDelivery, delivery, targeter, effects, after);
        boolean hasBody = fusedBody != NOOP_BODY;

        CompiledCueBatch compiledCues = spec.cues().isEmpty() ? CompiledCueBatch.EMPTY : ctx.cues(spec.cues());
        AntiAbuseSpec abuse = spec.antiAbuse();
        boolean hasAntiAbuse = abuse.ignorePlaced() || abuse.ignoreInternalBreaks() || abuse.ignoreSpawner() || abuse.targetCooldownMs() > 0L;
        boolean emitSkillCast = !"skill_cast".equals(trigKey) && !"preview".equals(trigKey) && !"tick".equals(trigKey)
                && (spec.trigger() instanceof TriggerSpec.ActiveInput
                || spec.trigger() instanceof TriggerSpec.Charge
                || spec.trigger() instanceof TriggerSpec.Toggle
                || hasCost);
        boolean fastDirect = !alwaysFalse && !hasAntiAbuse && spec.count() == null
                && !hasCooldown && !hasCost && modifiers.length == 0
                && compiledCues.isEmpty() && !(emitSkillCast && snapshot.usesTrigger("skill_cast")) && hasBody;

        BoundNumber countEvery = spec.count() == null ? BoundNumber.ONE
                : (spec.count().everyFormula() != null
                        ? ctx.number(spec.count().everyFormula(), spec.count().every()).clamped(0.0001, Double.POSITIVE_INFINITY)
                        : BoundNumber.constant(spec.count().every()));

        return new CompiledBehaviorPlan(
                behaviorKey,
                cdKey,
                cooldownTicks,
                countEvery,
                charges,
                hasCooldown,
                hasCost,
                hasAntiAbuse,
                alwaysFalse,
                hasBody,
                fastDirect,
                emitSkillCast,
                when,
                armWhen,
                resCosts,
                itemCosts,
                healthCost,
                foodCost,
                expCost,
                modifiers,
                delivery,
                targeter,
                effects,
                after,
                ctx.effects(spec.onStart()),
                ctx.effects(spec.onTick()),
                ctx.effects(spec.onStop()),
                ctx.effects(spec.onCancel()),
                compiledModule,
                compiledCues,
                ctx.papiCollector.toArray(),
                fusedBody
        );
    }

    private static ToIntFunction<InvocationContext> buildFusedBody(
            @Nullable CompiledEffect module,
            boolean isInstant,
            CompiledDelivery delivery,
            CompiledTargeter targeter,
            CompiledEffect[] effects,
            CompiledEffect[] after
    ) {
        if (module != null) {
            return inv -> module.execute(inv, inv.scratchTargets());
        }
        if (effects.length == 0) {
            return NOOP_BODY;
        }
        if (isInstant) {
            if (effects.length == 1 && after.length == 0) {
                CompiledEffect single = effects[0];
                return inv -> single.execute(inv, targeter.resolve(inv, null));
            }
            if (after.length == 0) {
                return inv -> executeAll(effects, inv, targeter.resolve(inv, null));
            }
            return inv -> {
                TargetSet tb = targeter.resolve(inv, null);
                int hits = executeAll(effects, inv, tb);
                if (hits > 0) {
                    inv.setTargetCount(Math.max(tb.entityCount(), tb.blockCount()));
                    executeAll(after, inv, tb);
                }
                return hits;
            };
        }
        return inv -> delivery.deliver(inv, targeter, effects, after);
    }

    public static int executeAll(CompiledEffect[] effects, InvocationContext ctx, TargetSet targets) {
        int len = effects.length;
        if (len == 0) return 0;
        if (len == 1) return effects[0].execute(ctx, targets);
        int affected = 0;
        for (int i = 0; i < len; i++) {
            affected += effects[i].execute(ctx, targets);
        }
        return affected;
    }

    public static boolean testAll(
            CompiledCondition[] conditions,
            InvocationContext ctx,
            @Nullable org.bukkit.entity.LivingEntity target
    ) {
        int len = conditions.length;
        if (len == 0) return true;
        if (len == 1) return conditions[0].test(ctx, target);
        for (int i = 0; i < len; i++) {
            if (!conditions[i].test(ctx, target)) return false;
        }
        return true;
    }

    private static ItemCost[] parseItemCosts(List<String> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) return EMPTY_ITEM_COSTS;
        boolean hasServer = Bukkit.getServer() != null;
        List<ItemCost> out = new ArrayList<>(rawItems.size());
        for (String raw : rawItems) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) continue;
            String[] parts = trimmed.split("\\s+");
            Material mat = Material.matchMaterial(parts[0]);
            if (mat == null) continue;
            int amt = 1;
            if (parts.length >= 2) {
                try {
                    amt = Math.max(1, Integer.parseInt(parts[1]));
                } catch (NumberFormatException ignored) {
                }
            }
            out.add(new ItemCost(
                    mat,
                    amt,
                    hasServer ? new ItemStack(mat, 1) : null,
                    hasServer ? new ItemStack(mat, amt) : null
            ));
        }
        return out.isEmpty() ? EMPTY_ITEM_COSTS : out.toArray(ItemCost[]::new);
    }

    private static boolean isSelfDefaultTrigger(String triggerKey) {
        return switch (triggerKey) {
            case "kill", "damaged", "parry", "dodge", "death_prevent" -> true;
            default -> false;
        };
    }

    private static boolean isStage1ArmCondition(String rawCond) {
        String s = rawCond.trim();
        while (s.startsWith("!")) s = s.substring(1).trim();
        String low = s.toLowerCase(Locale.ROOT);
        return !low.startsWith("block:")
                && !low.startsWith("block(")
                && !low.startsWith("target")
                && !low.startsWith("chance(")
                && !low.startsWith("chance:")
                && !low.startsWith("event.")
                && !low.equals("projectile-hit-block")
                && !low.equals("projectile_hit_block")
                && !low.equals("item-is-armor")
                && !low.equals("item_is_armor");
    }

    private static final class ContextImpl implements CompileContext {
        private final WeaveRegistrySnapshot snapshot;
        private final StrandRegistry registry;
        private final Support support;
        private final @Nullable WeaveKey skillId;
        private final @Nullable String disciplineKey;
        private final @Nullable String behaviorId;
        private final @Nullable String statePrefix;
        private final int activeLevel;
        private final long preferenceBits;
        private final Map<String, Object> preferenceValues;
        private final boolean ignorePlacedBlocks;
        private final Map<String, Double> constantVars;
        private final Map<String, String> dynamicVarExprs;
        private final SlotTables slots;
        private final SlotTables.IndexTable prefSlots;
        final PapiBinding.SlotCollector papiCollector = new PapiBinding.SlotCollector();

        ContextImpl(
                WeaveRegistrySnapshot snapshot,
                StrandRegistry registry,
                Support support,
                @Nullable WeaveKey skillId,
                @Nullable String disciplineKey,
                @Nullable String behaviorId,
                int activeLevel,
                long preferenceBits,
                Map<String, Object> preferenceValues,
                boolean ignorePlacedBlocks,
                Map<String, Double> constantVars,
                Map<String, String> dynamicVarExprs,
                SlotTables slots,
                SlotTables.IndexTable prefSlots
        ) {
            this.snapshot = snapshot;
            this.registry = registry;
            this.support = support;
            this.skillId = skillId;
            this.disciplineKey = disciplineKey;
            this.behaviorId = behaviorId;
            this.statePrefix = skillId != null ? skillId.asString() + ":" : null;
            this.activeLevel = activeLevel;
            this.preferenceBits = preferenceBits;
            this.preferenceValues = preferenceValues;
            this.ignorePlacedBlocks = ignorePlacedBlocks;
            this.constantVars = constantVars;
            this.dynamicVarExprs = dynamicVarExprs;
            this.slots = slots;
            this.prefSlots = prefSlots;
        }

        @Override public @Nullable WeaveKey skillId() { return skillId; }
        @Override public @Nullable String disciplineKey() { return disciplineKey; }
        @Override public @Nullable String behaviorId() { return behaviorId; }
        @Override public int activeLevel() { return activeLevel; }
        @Override public Map<String, Double> constantVars() { return constantVars; }
        @Override public Map<String, String> dynamicVarExprs() { return dynamicVarExprs; }

        @Override
        public BoundNumber number(@Nullable Object raw, double fallback) {
            return FormulaBinder.bindObject(raw, fallback, false, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
        }

        @Override
        public BoundNumber number(@Nullable Object raw, double fallback, boolean timeToTicks) {
            return FormulaBinder.bindObject(raw, fallback, timeToTicks, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
        }

        @Override
        public BoundNumber durationTicks(@Nullable Object raw, long fallbackTicks) {
            return FormulaBinder.bindDurationTicks(raw, fallbackTicks, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
        }

        @Override
        public BoundNumber durationMillis(@Nullable Object raw, long fallbackMillis) {
            return FormulaBinder.bindDurationMillis(raw, fallbackMillis, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
        }

        @Override
        public BoundText text(@Nullable Object raw, String fallback) {
            String str = raw != null ? raw.toString() : fallback;
            return PapiBinding.compileText(str, constantVars, support.textRenderer());
        }

        @Override
        public <T> BoundValue<T> value(@Nullable Object raw, @Nullable T fallback, Function<String, @Nullable T> parser) {
            if (raw == null) return BoundValue.constant(fallback);
            BoundText bt = PapiBinding.compileText(raw.toString().trim(), constantVars, support.textRenderer());
            if (bt.isStatic()) {
                T parsed = parser.apply(bt.raw());
                return BoundValue.constant(parsed != null ? parsed : fallback);
            }
            int cap = snapshot.runtimeRules().dynamicValueCacheSize();
            return BoundValue.dynamic(bt, s -> {
                T parsed = parser.apply(s != null ? s.trim() : "");
                return parsed != null ? parsed : fallback;
            }, cap);
        }

        @Override
        public CompiledCondition condition(String raw) {
            if (raw == null || raw.isBlank()) return CompiledCondition.ALWAYS_TRUE;
            String s = raw.trim();
            boolean negate = false;
            while (s.startsWith("!")) {
                negate = !negate;
                s = s.substring(1).trim();
            }
            CompiledCondition positive = compilePositiveCondition(s);
            if (!negate) return positive;
            if (positive == CompiledCondition.ALWAYS_TRUE) return CompiledCondition.ALWAYS_FALSE;
            if (positive == CompiledCondition.ALWAYS_FALSE) return CompiledCondition.ALWAYS_TRUE;
            return (ctx, target) -> !positive.test(ctx, target);
        }

        private CompiledCondition compilePositiveCondition(String s) {
            ConditionCompiler bare = registry.conditionCompiler(s);
            if (bare != null) return bare.compile("", this);

            int open = s.indexOf('(');
            if (open > 0 && s.endsWith(")") && matchingCloseAtEnd(s, open)) {
                String head = s.substring(0, open).trim();
                ConditionCompiler fn = registry.conditionCompiler(head);
                if (fn != null) {
                    return fn.compile(s.substring(open + 1, s.length() - 1).trim(), this);
                }
            }
            int colon = s.indexOf(':');
            if (colon > 0 && s.charAt(0) != '%' && !containsWhitespace(s, colon)) {
                String head = s.substring(0, colon).trim();
                ConditionCompiler prefixed = registry.conditionCompiler(head);
                if (prefixed != null) {
                    return prefixed.compile(s.substring(colon + 1).trim(), this);
                }
            }
            // String comparison support (e.g. %lands_land_name% == "spawn", %player_world% contains "nether")
            CompiledCondition strCmp = tryCompileStringComparison(s);
            if (strCmp != null) return strCmp;

            // Numeric & inline PAPI numeric comparison expression (folded algebraically via FormulaBinder)
            String rewritten = s.replace("target.hp-pct", "target_hp_pct")
                    .replace("target.hp_pct", "target_hp_pct")
                    .replace("hp-pct", "hp_pct");
            BoundNumber expr = FormulaBinder.bind(rewritten, 0.0, false, constantVars, dynamicVarExprs, slots, prefSlots, preferenceBits, statePrefix, papiCollector);
            if (expr.isConstant()) {
                return expr.constantValue() != 0.0 ? CompiledCondition.ALWAYS_TRUE : CompiledCondition.ALWAYS_FALSE;
            }
            return (ctx, _) -> expr.eval(ctx.vars()) != 0.0;
        }

        private @Nullable CompiledCondition tryCompileStringComparison(String s) {
            String[] ops = {"==", "!=", " contains ", " starts-with ", " ends-with "};
            for (String op : ops) {
                int idx = findOperatorOutsideQuotes(s, op);
                if (idx <= 0) continue;
                String leftRaw = s.substring(0, idx).trim();
                String rightRaw = s.substring(idx + op.length()).trim();
                boolean explicitString = isQuoted(leftRaw) || isQuoted(rightRaw) || op.charAt(0) == ' ';
                if (!explicitString) continue;
                BoundText left = text(unquote(leftRaw), "");
                BoundText right = text(unquote(rightRaw), "");
                String trimmedOp = op.trim();
                if (left.isStatic() && right.isStatic()) {
                    return evalStringOp(left.raw(), right.raw(), trimmedOp)
                            ? CompiledCondition.ALWAYS_TRUE : CompiledCondition.ALWAYS_FALSE;
                }
                return (ctx, _) -> evalStringOp(left.evalPlain(ctx), right.evalPlain(ctx), trimmedOp);
            }
            return null;
        }

        private static boolean evalStringOp(String a, String b, String op) {
            return switch (op) {
                case "==" -> a.equalsIgnoreCase(b);
                case "!=" -> !a.equalsIgnoreCase(b);
                case "contains" -> a.toLowerCase(Locale.ROOT).contains(b.toLowerCase(Locale.ROOT));
                case "starts-with" -> a.regionMatches(true, 0, b, 0, b.length());
                case "ends-with" -> a.length() >= b.length() && a.regionMatches(true, a.length() - b.length(), b, 0, b.length());
                default -> false;
            };
        }

        private static int findOperatorOutsideQuotes(String s, String op) {
            char quote = 0;
            int limit = s.length() - op.length();
            for (int i = 0; i <= limit; i++) {
                char c = s.charAt(i);
                if (quote != 0) {
                    if (c == quote) quote = 0;
                } else if (c == '"' || c == '\'') {
                    quote = c;
                } else if (s.regionMatches(true, i, op, 0, op.length())) {
                    return i;
                }
            }
            return -1;
        }

        private static boolean isQuoted(String s) {
            return s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")));
        }

        private static String unquote(String s) {
            return isQuoted(s) ? s.substring(1, s.length() - 1) : s;
        }

        private static boolean matchingCloseAtEnd(String s, int openIdx) {
            int depth = 0;
            for (int i = openIdx; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(') depth++;
                else if (c == ')') {
                    depth--;
                    if (depth == 0) return i == s.length() - 1;
                }
            }
            return false;
        }

        private static boolean containsWhitespace(String s, int limit) {
            for (int i = 0; i < limit; i++) {
                if (Character.isWhitespace(s.charAt(i))) return true;
            }
            return false;
        }

        @Override
        public CompiledCondition[] conditions(List<String> raw) {
            if (raw == null || raw.isEmpty()) return EMPTY_CONDITIONS;
            List<CompiledCondition> list = new ArrayList<>(raw.size());
            for (String item : raw) {
                CompiledCondition compiled = condition(item);
                if (compiled == CompiledCondition.ALWAYS_FALSE) {
                    return new CompiledCondition[]{CompiledCondition.ALWAYS_FALSE};
                }
                if (compiled != CompiledCondition.ALWAYS_TRUE) {
                    list.add(compiled);
                }
            }
            return list.isEmpty() ? EMPTY_CONDITIONS : list.toArray(CompiledCondition[]::new);
        }

        @Override
        public CompiledTargeter targeter(@Nullable TargeterSpec spec) {
            if (spec == null) return DEFAULT_TARGETER;
            TargeterCompiler tc = registry.targeterCompiler(spec.type());
            CompiledTargeter base = tc != null ? tc.compile(spec, this) : DEFAULT_TARGETER;
            Object rawChain = spec.params().get("augment_chain_bounces");
            if (rawChain == null) return base;
            BoundNumber bounces = number(rawChain, 0.0);
            if (bounces.isConstant() && bounces.constantValue() <= 0.0) return base;
            BoundNumber radius = number(spec.params().get("augment_chain_radius"), 5.0).clamped(1.0, 24.0);
            return (ctx, originOverride) -> {
                TargetSet tb = base.resolve(ctx, originOverride);
                int extra = Math.max(0, (int) Math.round(bounces.eval(ctx.vars())));
                if (extra <= 0 || tb.entityCount() <= 0) return tb;
                double cRad = radius.eval(ctx.vars());
                List<org.bukkit.entity.LivingEntity> chain = new ArrayList<>(tb.entityCount() + extra);
                Set<java.util.UUID> seen = new java.util.HashSet<>();
                org.bukkit.entity.LivingEntity seed = tb.singleEntity != null ? tb.singleEntity : tb.entities.getFirst();
                chain.add(seed);
                seen.add(seed.getUniqueId());
                if (tb.entities != null) {
                    for (var e : tb.entities) {
                        if (seen.add(e.getUniqueId())) chain.add(e);
                    }
                }
                org.bukkit.entity.LivingEntity cursor = seed;
                for (int b = 0; b < extra; b++) {
                    var next = ctx.services().findNearestEnemy(ctx.actor(), cursor.getLocation(), cRad, seen);
                    if (next == null) break;
                    chain.add(next);
                    seen.add(next.getUniqueId());
                    cursor = next;
                }
                tb.singleEntity = null;
                tb.entities = chain;
                return tb;
            };
        }

        @Override
        public CompiledDelivery delivery(DeliverySpec spec) {
            if (spec == null) return DEFAULT_DELIVERY;
            DeliveryCompiler dc = registry.deliveryCompiler(spec.type());
            return dc != null ? dc.compile(spec, this) : DEFAULT_DELIVERY;
        }

        @Override
        public CompiledEffect[] effects(List<EffectNode> nodes) {
            if (nodes == null || nodes.isEmpty()) return EMPTY_EFFECTS;
            List<CompiledEffect> list = new ArrayList<>(nodes.size());
            for (EffectNode node : nodes) {
                EffectCompiler ec = registry.effectCompiler(DefaultStrandRegistry.normalize(node.type()));
                if (ec == null) continue;
                CompiledEffect compiled = ec.compile(node, this);
                if (compiled != null && compiled != CompiledEffect.NOOP) {
                    list.add(compiled);
                }
            }
            return list.isEmpty() ? EMPTY_EFFECTS : list.toArray(CompiledEffect[]::new);
        }

        @Override
        public CompiledCueBatch cues(List<CueSpec> specs) {
            if (specs == null || specs.isEmpty()) return CompiledCueBatch.EMPTY;
            return support.compileCues(specs, snapshot, this);
        }

        @Override public int statSlot(String statId) { return slots.stats().slotOf(statId); }
        @Override public int resourceSlot(String resourceId) { return slots.resources().slotOf(resourceId); }
        @Override public int tagSlot(String rawTag) { return slots.tags().slotOf(rawTag); }
        @Override public CompiledTag tag(String rawTag) {
            String trimmed = rawTag.trim();
            return CompiledTag.compile(trimmed, slots.tags().slotOf(trimmed), snapshot.runtimeRules().entityTagPrefix());
        }
        @Override public int damageTypeSlot(@Nullable String rawElement) { return snapshot.damageTypeSlot(rawElement); }
        @Override public int defaultDamageTypeSlot() { return snapshot.defaultDamageTypeSlot(); }
        @Override public BoundValue<Integer> damageType(@Nullable Object raw, int defaultSlot) {
            return value(raw, defaultSlot, s -> {
                if (s.isEmpty()) return defaultSlot;
                int slot = snapshot.damageTypeSlot(s);
                return slot >= 0 ? slot : defaultSlot;
            });
        }
        @Override public int preferenceBit(String prefKey) { return prefSlots.slotOf(prefKey); }
        @Override public boolean hasPreferenceBit(int bit) { return bit >= 0 && bit < 64 && (preferenceBits & (1L << bit)) != 0L; }
        @Override public String preferenceChoice(String prefKey, String fallback) {
            Object val = preferenceValues.get(prefKey);
            if (val == null) return fallback;
            String s = val.toString().trim();
            return s.isEmpty() ? fallback : s;
        }
        @Override public double preferenceNumber(String prefKey, double fallback) {
            Object val = preferenceValues.get(prefKey);
            if (val instanceof Number n) return n.doubleValue();
            if (val != null) {
                try {
                    return Double.parseDouble(val.toString().trim());
                } catch (NumberFormatException ignored) {
                }
            }
            return fallback;
        }
        @Override public boolean ignorePlacedBlocks() { return ignorePlacedBlocks; }
        @Override public Predicate<Material> blockMatcher(String spec) { return support.blockMatcher(spec); }
        @Override public Predicate<ItemStack> itemMatcher(String spec) { return support.itemMatcher(spec); }
        @Override public String resolveStatusAlias(String rawName) { return support.resolveStatusAlias(rawName); }
        @Override public Map<Material, Material> blockCycle(String cycleId) { return support.blockCycle(cycleId); }
        @Override public Set<String> allowedStations() { return support.allowedStations(); }
        @Override public int hardMaxBlocks() { return snapshot.runtimeRules().hardMaxBlocks(); }
        @Override public int hardMaxEntities() { return snapshot.runtimeRules().hardMaxEntities(); }
        @Override public long chalkMaxVolume() { return snapshot.runtimeRules().chalkMaxVolume(); }
        @Override public double blinkMaxDistance() { return snapshot.runtimeRules().blinkMaxDistance(); }
        @Override public double raycastMaxDistance() { return snapshot.runtimeRules().raycastMaxDistance(); }
        @Override public int locateStructureMaxRadius() { return snapshot.runtimeRules().locateStructureMaxRadius(); }
        @Override public @Nullable <T> T capability(Class<T> type) { return support.capability(type); }
    }
}

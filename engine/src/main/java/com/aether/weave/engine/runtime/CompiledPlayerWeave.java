package com.aether.weave.engine.runtime;

import com.aether.math.MathEngine;
import com.aether.math.bound.BoundNumber;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.stat.StatAggregator;
import com.aether.runtime.stat.StatOperation;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.VarSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.PreferenceSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.FormulaBinder;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.loom.LoomGridCompiler;
import org.bukkit.attribute.AttributeModifier;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;

/**
 * Immutable per-player derived runtime snapshot (ADR-06).
 *
 * <p>Rebuilt atomically on login, learn/upgrade/unlearn, equip toggle, world change, preference change,
 * or {@code /weave reload}. Folds all player-constant variables (emitting zero hidden classes), preserves
 * unresolved dynamic {@code vars:} for inline substitution inside {@link FormulaBinder}, and compiles every
 * active {@link BehaviorSpec} into an allocation-free {@link CompiledBehaviorPlan}.
 */
public final class CompiledPlayerWeave {

    private static final BoundBehavior[] EMPTY_BEHAVIORS = new BoundBehavior[0];
    private static final long[] EMPTY_BITSET = new long[0];

    public record AttributeDelta(String modifierKey, String attributeId, AttributeModifier.Operation operation, double amount) {}

    public record ResolvedVars(Map<String, Double> constants, Map<String, String> dynamicExprs) {}

    public record BoundBehavior(
            SkillDefinition skill,
            BehaviorSpec spec,
            int activeLevel,
            int triggerSlot,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            BoundNumber<VarScope> cooldownTicks,
            int charges,
            long preferenceBits,
            @Nullable CompiledBehaviorPlan plan
    ) {
        public boolean hasPreferenceBit(int bitIndex) {
            return bitIndex >= 0 && bitIndex < 64 && (preferenceBits & (1L << bitIndex)) != 0L;
        }
    }

    private final long snapshotGeneration;
    private final long buildGeneration;
    private final @Nullable String worldName;
    private final BoundBehavior[][] dispatchByTrigger;
    private final long[] triggerSlotBitset;
    private final Map<String, BoundBehavior> toggleByKey;
    private final Map<WeaveKey, BoundBehavior> primaryActiveBySkill;
    private final Map<WeaveKey, Integer> activeLevels;
    private final Map<WeaveKey, Long> preferenceBitsets;
    private final Map<WeaveKey, Map<String, Double>> constantVarsBySkill;
    private final List<StatAggregator.StatModifier> passiveStatModifiers;
    private final List<AttributeDelta> passiveAttributes;
    private final boolean needsPulseTask;
    private final boolean needsHistoryRewind;
    private final @Nullable LoomGridCompiler.CompiledBoard compiledBoard;

    private CompiledPlayerWeave(
            long snapshotGeneration,
            long buildGeneration,
            @Nullable String worldName,
            BoundBehavior[][] dispatchByTrigger,
            long[] triggerSlotBitset,
            Map<String, BoundBehavior> toggleByKey,
            Map<WeaveKey, BoundBehavior> primaryActiveBySkill,
            Map<WeaveKey, Integer> activeLevels,
            Map<WeaveKey, Long> preferenceBitsets,
            Map<WeaveKey, Map<String, Double>> constantVarsBySkill,
            List<StatAggregator.StatModifier> passiveStatModifiers,
            List<AttributeDelta> passiveAttributes,
            boolean needsPulseTask,
            boolean needsHistoryRewind,
            @Nullable LoomGridCompiler.CompiledBoard compiledBoard
    ) {
        this.snapshotGeneration = snapshotGeneration;
        this.buildGeneration = buildGeneration;
        this.worldName = worldName;
        this.dispatchByTrigger = dispatchByTrigger;
        this.triggerSlotBitset = triggerSlotBitset;
        this.toggleByKey = toggleByKey;
        this.primaryActiveBySkill = primaryActiveBySkill;
        this.activeLevels = activeLevels;
        this.preferenceBitsets = preferenceBitsets;
        this.constantVarsBySkill = constantVarsBySkill;
        this.passiveStatModifiers = passiveStatModifiers;
        this.passiveAttributes = passiveAttributes;
        this.needsPulseTask = needsPulseTask;
        this.needsHistoryRewind = needsHistoryRewind;
        this.compiledBoard = compiledBoard;
    }

    public @Nullable LoomGridCompiler.CompiledBoard compiledBoard() {
        return compiledBoard;
    }

    public static CompiledPlayerWeave compile(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            @Nullable String worldName,
            long buildGeneration
    ) {
        return compile(snapshot, profile, worldName, buildGeneration, null, null);
    }

    public static CompiledPlayerWeave compile(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            @Nullable String worldName,
            long buildGeneration,
            @Nullable StrandRegistry registry,
            @Nullable BehaviorPlanCompiler.Support support
    ) {
        SlotTables slots = snapshot.slots();
        int trigCount = slots.triggers().size();
        @SuppressWarnings("unchecked")
        List<BoundBehavior>[] buckets = new List[trigCount];
        Map<String, BoundBehavior> toggles = new HashMap<>();
        Map<WeaveKey, BoundBehavior> primaryActive = new HashMap<>();

        Map<WeaveKey, Integer> activeLevels = new LinkedHashMap<>();
        Map<WeaveKey, Long> prefBitsMap = new LinkedHashMap<>();
        Map<WeaveKey, Map<String, Double>> constVarsMap = new LinkedHashMap<>();
        List<StatAggregator.StatModifier> passiveStats = new ArrayList<>();
        List<AttributeDelta> passiveAttrs = new ArrayList<>();
        boolean needsPulse = false;
        boolean needsRewind = false;

        int totalLevel = 0;
        for (DisciplineProgress dp : profile.disciplines().values()) {
            totalLevel += dp.level();
        }
        boolean usesLoomBoard = !profile.activeLoomBoard().isEmpty();
        LoomGridCompiler.CompiledBoard compiledBoard = usesLoomBoard
                ? LoomGridCompiler.compile(snapshot, profile)
                : null;
        boolean augmentDiscount = LearningTransactionEngine.hasSynergyTag(snapshot, profile, snapshot.augmentDiscountTag())
                || (compiledBoard != null && compiledBoard.activeResonance() != null
                && compiledBoard.activeResonance().tags().stream().anyMatch(t -> t.matches(snapshot.augmentDiscountTag())));

        for (SkillDefinition skill : snapshot.skills().values()) {
            DisciplineDefinition disc = snapshot.discipline(skill.disciplineId());
            if (disc != null && !disc.enabled()) continue;
            if (skill.isWorldDisabled(worldName)) continue;

            LoomGridCompiler.ResolvedForm loomForm = compiledBoard != null ? compiledBoard.formsBySkill().get(skill.id()) : null;
            boolean activeResonanceOnBoard = compiledBoard != null
                    && compiledBoard.activeResonance() != null
                    && compiledBoard.activeResonance().id().equals(skill.id());
            var tempGrant = profile.tempSkills().get(skill.id());
            boolean hasActiveTemp = tempGrant != null && !tempGrant.isExpired(System.currentTimeMillis()) && tempGrant.level() > 0;

            int effLevel;
            if (usesLoomBoard) {
                if (loomForm != null && compiledBoard.withinCapacity()) {
                    effLevel = loomForm.skillLevel();
                } else if (activeResonanceOnBoard && compiledBoard.withinCapacity()) {
                    effLevel = 1;
                } else if (hasActiveTemp) {
                    effLevel = tempGrant.level();
                } else {
                    continue;
                }
            } else {
                effLevel = profile.effectiveLevel(skill.id());
                if (effLevel <= 0 || !profile.isEquippedOrTemp(skill.id())) continue;
            }

            SkillProgress sp = profile.skills().get(skill.id());
            Map<String, Object> savedPrefs = sp != null ? sp.preferences() : Map.of();
            IndexTable prefTable = slots.preferencesFor(skill.id());
            long prefBits = packPreferences(skill, savedPrefs, prefTable);
            prefBitsMap.put(skill.id(), prefBits);

            // Bit 0 is always the built-in 'enabled' master toggle; dead-eliminate if disabled.
            if ((prefBits & 1L) == 0L) continue;
            Map<String, Object> resolvedPrefs = resolveValuePreferences(skill, savedPrefs);

            activeLevels.put(skill.id(), effLevel);
            DisciplineProgress dp = profile.disciplines().get(skill.disciplineId());
            int discLv = dp != null ? dp.level() : 1;
            int masteryLv = sp != null ? sp.masteryLevel() : 0;

            ResolvedVars resolvedVars = resolveSkillVars(
                    skill, effLevel, masteryLv, discLv, profile.masterLevel(), totalLevel, profile.prestigeCount()
            );
            Map<String, Double> constVars = resolvedVars.constants();
            Map<String, String> dynVars = resolvedVars.dynamicExprs();
            constVarsMap.put(skill.id(), constVars);

            List<AugmentDefinition> socketed;
            if (loomForm != null) {
                socketed = loomForm.effectiveAugments();
            } else if (!usesLoomBoard && sp != null && !sp.socketedAugments().isEmpty()) {
                socketed = LearningTransactionEngine.resolveSocketedAugments(snapshot, sp.socketedAugments());
            } else {
                socketed = List.of();
            }

            for (BehaviorSpec rawBehavior : skill.behaviors()) {
                if (!rawBehavior.activeAtLevel(effLevel)) continue;
                BehaviorSpec b = socketed.isEmpty()
                        ? rawBehavior
                        : AugmentCompiler.applyAll(rawBehavior, socketed, augmentDiscount, snapshot.runtimeRules().augmentPenaltyDiscount());
                if (loomForm != null && !loomForm.outgoingConduits().isEmpty()) {
                    b = LoomGridCompiler.applyConduits(b, loomForm.outgoingConduits());
                }

                if (b.trigger() instanceof TriggerSpec.PassiveState) {
                    collectPassiveEffects(skill, b, constVars, slots, passiveStats, passiveAttrs);
                    continue;
                }
                if (b.trigger() instanceof TriggerSpec.Periodic || b.trigger() instanceof TriggerSpec.Toggle) {
                    needsPulse = true;
                }
                if (!needsRewind && (containsEffectType(b.effects(), "history_rewind")
                        || containsEffectType(b.onStart(), "history_rewind")
                        || containsEffectType(b.onTick(), "history_rewind"))) {
                    needsRewind = true;
                }

                int charges = 1;
                if (b.cooldown().chargesFormula() != null) {
                    BoundNumber<VarScope> chNum = FormulaBinder.bind(b.cooldown().chargesFormula(), 1.0, false, constVars, dynVars, slots, prefTable);
                    charges = Math.max(1, (int) Math.floor(chNum.isConstant() ? chNum.constantValue() : 1.0));
                }

                CompiledBehaviorPlan plan = registry != null
                        ? BehaviorPlanCompiler.compileBehavior(snapshot, registry, support, skill, b, effLevel, prefBits, resolvedPrefs, worldName, constVars, dynVars, null, charges)
                        : null;
                if (plan != null && plan.alwaysFalse()) {
                    continue;
                }
                BoundNumber<VarScope> cooldownTicks = plan != null
                        ? plan.cooldownTicks()
                        : (b.cooldown().durationFormula() != null
                                ? FormulaBinder.bindDurationTicks(b.cooldown().durationFormula(), 0L, constVars, dynVars, slots, prefTable)
                                : BoundNumber.zero());

                int tSlot = slots.triggers().slotOf(b.trigger().triggerKey());
                BoundBehavior primary = new BoundBehavior(skill, b, effLevel, tSlot, constVars, dynVars, cooldownTicks, charges, prefBits, plan);
                if (tSlot >= 0) {
                    addBucket(buckets, tSlot, primary);
                }
                if (b.trigger() instanceof TriggerSpec.Toggle) {
                    toggles.put(skill.id() + "#" + b.id(), primary);
                }
                if (b.trigger() instanceof TriggerSpec.ActiveInput
                        || b.trigger() instanceof TriggerSpec.Toggle
                        || b.trigger() instanceof TriggerSpec.Charge) {
                    primaryActive.putIfAbsent(skill.id(), primary);
                }
                if (b.trigger() instanceof TriggerSpec.ActiveInput ai && ai.isTwoStageReady()) {
                    int rtSlot = slots.triggers().slotOf(ai.readyTargetEvent());
                    if (rtSlot >= 0 && rtSlot != tSlot) {
                        addBucket(buckets, rtSlot, new BoundBehavior(skill, b, effLevel, rtSlot, constVars, dynVars, cooldownTicks, charges, prefBits, plan));
                    }
                }
                if (b.trigger() instanceof TriggerSpec.Charge ch) {
                    int inSlot = slots.triggers().slotOf(ch.inputId());
                    if (inSlot >= 0 && inSlot != tSlot) {
                        addBucket(buckets, inSlot, new BoundBehavior(skill, b, effLevel, inSlot, constVars, dynVars, cooldownTicks, charges, prefBits, plan));
                    }
                }
            }
        }

        BoundBehavior[][] dispatch = new BoundBehavior[trigCount][];
        long[] bitset = trigCount == 0 ? EMPTY_BITSET : new long[(trigCount + 63) >>> 6];
        Comparator<BoundBehavior> byPriority = Comparator.comparingInt((BoundBehavior b) -> b.spec().priority()).reversed()
                .thenComparing(b -> b.skill().id());
        for (int i = 0; i < trigCount; i++) {
            if (buckets[i] == null || buckets[i].isEmpty()) {
                dispatch[i] = EMPTY_BEHAVIORS;
            } else {
                buckets[i].sort(byPriority);
                dispatch[i] = buckets[i].toArray(BoundBehavior[]::new);
                bitset[i >>> 6] |= (1L << (i & 63));
            }
        }

        return new CompiledPlayerWeave(
                snapshot.generation(),
                buildGeneration,
                worldName,
                dispatch,
                bitset,
                Collections.unmodifiableMap(toggles),
                Collections.unmodifiableMap(primaryActive),
                Collections.unmodifiableMap(activeLevels),
                Collections.unmodifiableMap(prefBitsMap),
                Collections.unmodifiableMap(constVarsMap),
                List.copyOf(passiveStats),
                List.copyOf(passiveAttrs),
                needsPulse,
                needsRewind,
                compiledBoard
        );
    }

    private static boolean containsEffectType(List<EffectNode> nodes, String type) {
        for (EffectNode n : nodes) {
            if (type.equals(n.type()) || containsEffectType(n.children(), type) || containsEffectType(n.elseChildren(), type)) {
                return true;
            }
            if (n.targetOverride() != null && containsEffectType(n.targetOverride().after(), type)) return true;
        }
        return false;
    }

    private static void addBucket(List<BoundBehavior>[] buckets, int slot, BoundBehavior bb) {
        if (buckets[slot] == null) buckets[slot] = new ArrayList<>(4);
        buckets[slot].add(bb);
    }

    /**
     * Separates purely static variables (folded via {@link MathEngine#tryFoldConstant}) from dynamic
     * variables referencing stats/resources/event scalars so dynamic {@code vars:} inline cleanly at AOT time.
     */
    public static ResolvedVars resolveSkillVars(
            SkillDefinition skill,
            int level,
            int masteryLevel,
            int disciplineLevel,
            int masterLevel,
            int totalLevel,
            int prestige
    ) {
        Map<String, Double> env = new HashMap<>();
        int maxLv = skill.progression().maxLevel();
        env.put("level", (double) level);
        env.put("max_level", (double) maxLv);
        env.put("level_pct", maxLv > 0 ? (double) level / maxLv : 1.0);
        env.put("mastery_level", (double) masteryLevel);
        env.put("discipline_level", (double) disciplineLevel);
        env.put("master_level", (double) masterLevel);
        env.put("total_level", (double) totalLevel);
        env.put("prestige", (double) prestige);

        int varCount = skill.vars().size();
        Map<String, String> normalized = varCount == 0 ? Map.of() : new LinkedHashMap<>(varCount * 2);
        for (VarSpec vs : skill.vars().values()) {
            String rawExpr = vs.expressionForLevel(level);
            String expr = PapiSlotBinder.hasFormulaTokens(rawExpr)
                    ? rawExpr.trim()
                    : FormulaBinder.normalizeWeaveFormula(rawExpr, false);
            normalized.put(vs.name(), expr);
        }
        int passes = Math.max(1, varCount);
        for (int p = 0; p < passes; p++) {
            boolean progressed = false;
            for (var e : normalized.entrySet()) {
                if (env.containsKey(e.getKey())) continue;
                OptionalDouble folded = tryFold(e.getValue(), env);
                if (folded.isPresent()) {
                    env.put(e.getKey(), folded.getAsDouble());
                    progressed = true;
                }
            }
            if (!progressed) break;
        }

        Map<String, String> dynamic = Map.of();
        for (var e : normalized.entrySet()) {
            if (!env.containsKey(e.getKey())) {
                if (dynamic.isEmpty()) dynamic = new LinkedHashMap<>();
                dynamic.put(e.getKey(), e.getValue());
            }
        }
        return new ResolvedVars(
                Collections.unmodifiableMap(env),
                dynamic.isEmpty() ? Map.of() : Collections.unmodifiableMap(dynamic)
        );
    }

    public static Map<String, Double> evaluateStaticVars(
            SkillDefinition skill,
            int level,
            int masteryLevel,
            int disciplineLevel,
            int masterLevel,
            int totalLevel,
            int prestige
    ) {
        return resolveSkillVars(skill, level, masteryLevel, disciplineLevel, masterLevel, totalLevel, prestige).constants();
    }

    /** Formats a skill's {@code {var}} placeholder map at {@code level} (or {@code cur -> next} upgrade preview). */
    public static Map<String, String> formatVarPlaceholders(
            SkillDefinition skill,
            int currentLevel,
            @Nullable Integer nextLevel,
            int disciplineLevel,
            int masterLevel
    ) {
        Map<String, Double> curEnv = evaluateStaticVars(skill, Math.max(1, currentLevel), 0, disciplineLevel, masterLevel, disciplineLevel, 0);
        Map<String, Double> nextEnv = nextLevel != null
                ? evaluateStaticVars(skill, nextLevel, 0, disciplineLevel, masterLevel, disciplineLevel, 0)
                : null;
        Map<String, String> out = new LinkedHashMap<>();
        for (VarSpec vs : skill.vars().values()) {
            Double cv = curEnv.get(vs.name());
            String curStr = cv != null ? vs.format(cv) : (vs.rawDisplay() != null ? vs.rawDisplay() : vs.expressionForLevel(Math.max(1, currentLevel)));
            if (nextEnv != null && currentLevel > 0) {
                Double nv = nextEnv.get(vs.name());
                String nextStr = nv != null ? vs.format(nv) : vs.expressionForLevel(nextLevel);
                if (!curStr.equals(nextStr)) {
                    out.put(vs.name(), curStr + " <#64748b>→</#64748b> <#4ade80>" + nextStr + "</#4ade80>");
                    continue;
                }
            }
            out.put(vs.name(), curStr);
        }
        return out;
    }

    private static void collectPassiveEffects(
            SkillDefinition skill,
            BehaviorSpec b,
            Map<String, Double> constVars,
            SlotTables slots,
            List<StatAggregator.StatModifier> outStats,
            List<AttributeDelta> outAttrs
    ) {
        int idx = 0;
        for (EffectNode e : b.effects()) {
            String type = e.type();
            if ("stat".equals(type)) {
                Object sid = e.params().get("id");
                if (sid == null) continue;
                int slot = slots.stats().slotOf(sid.toString());
                if (slot < 0) continue;
                if (e.params().containsKey("add")) {
                    double v = evalPassiveAmount(e.params().get("add"), constVars);
                    outStats.add(new StatAggregator.StatModifier(
                            skill.id() + ":" + b.id() + ":" + idx, slot,
                            StatOperation.ADD_FLAT, v, 1, 1, StatAggregator.StackingPolicy.REFRESH, 0L));
                } else if (e.params().containsKey("add-percent") || e.params().containsKey("percent")) {
                    Object raw = e.params().getOrDefault("add-percent", e.params().get("percent"));
                    double v = evalPassiveAmount(raw, constVars);
                    outStats.add(new StatAggregator.StatModifier(
                            skill.id() + ":" + b.id() + ":" + idx, slot,
                            StatOperation.ADD_PERCENT, v, 1, 1, StatAggregator.StackingPolicy.REFRESH, 0L));
                } else if (e.params().containsKey("multiply")) {
                    double v = evalPassiveAmount(e.params().get("multiply"), constVars);
                    outStats.add(new StatAggregator.StatModifier(
                            skill.id() + ":" + b.id() + ":" + idx, slot,
                            StatOperation.MULTIPLY_FINAL, v, 1, 1, StatAggregator.StackingPolicy.REFRESH, 0L));
                }
            } else if ("attribute".equals(type)) {
                Object aid = e.params().get("id");
                if (aid == null) continue;
                AttributeModifier.Operation op = AttributeModifier.Operation.ADD_NUMBER;
                Object rawAmt = e.params().get("add");
                if (rawAmt == null && e.params().containsKey("multiply")) {
                    op = AttributeModifier.Operation.MULTIPLY_SCALAR_1;
                    rawAmt = e.params().get("multiply");
                } else if (rawAmt == null && e.params().containsKey("scalar")) {
                    op = AttributeModifier.Operation.ADD_SCALAR;
                    rawAmt = e.params().get("scalar");
                }
                if (rawAmt != null) {
                    double v = evalPassiveAmount(rawAmt, constVars);
                    String modKey = skill.id().namespace() + "_" + skill.id().key() + "_" + b.id() + "_" + idx;
                    outAttrs.add(new AttributeDelta(modKey, aid.toString().trim(), op, v));
                }
            }
            idx++;
        }
    }

    private static double evalPassiveAmount(Object raw, Map<String, Double> constVars) {
        if (raw instanceof Number n) return n.doubleValue();
        String norm = FormulaBinder.normalizeWeaveFormula(raw.toString(), false);
        return tryFold(norm, constVars).orElse(0.0);
    }

    private static long packPreferences(SkillDefinition skill, Map<String, Object> saved, IndexTable table) {
        long bits = 0L;
        Object en = saved.get("enabled");
        boolean enabled = en == null || toBool(en, true);
        if (enabled) bits |= 1L;
        for (PreferenceSpec ps : skill.preferences()) {
            if (ps.type() != PreferenceSpec.Kind.TOGGLE) continue;
            int bit = table.slotOf(ps.key());
            if (bit < 0 || bit >= 64) continue;
            Object val = saved.containsKey(ps.key()) ? saved.get(ps.key()) : ps.defaultValue();
            if (toBool(val, true)) {
                bits |= (1L << bit);
            }
        }
        return bits;
    }

    private static Map<String, Object> resolveValuePreferences(SkillDefinition skill, Map<String, Object> saved) {
        if (skill.preferences().isEmpty()) return Map.of();
        Map<String, Object> out = null;
        for (PreferenceSpec ps : skill.preferences()) {
            if (ps.type() == PreferenceSpec.Kind.TOGGLE) continue;
            Object val = saved.containsKey(ps.key()) ? saved.get(ps.key()) : ps.defaultValue();
            if (val != null) {
                if (out == null) out = new HashMap<>(4);
                out.put(ps.key(), val);
            }
        }
        return out != null ? Collections.unmodifiableMap(out) : Map.of();
    }

    private static boolean toBool(Object v, boolean fallback) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0.0;
        String s = v.toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "yes".equals(s) || "on".equals(s) || "1".equals(s)) return true;
        if ("false".equals(s) || "no".equals(s) || "off".equals(s) || "0".equals(s)) return false;
        return fallback;
    }

    private static OptionalDouble tryFold(String expr, Map<String, Double> constants) {
        try {
            return MathEngine.tryFoldConstant(expr, constants, true);
        } catch (RuntimeException ex) {
            return OptionalDouble.empty();
        }
    }

    /** O(1) zero-allocation trigger dispatch lookup. */
    public BoundBehavior[] behaviorsForTriggerSlot(int triggerSlot) {
        if (triggerSlot < 0 || triggerSlot >= dispatchByTrigger.length) return EMPTY_BEHAVIORS;
        return dispatchByTrigger[triggerSlot];
    }

    /** O(1) trigger-slot presence check used to update global online trigger refcounts. */
    public boolean hasTriggerSlot(int triggerSlot) {
        int word = triggerSlot >>> 6;
        return triggerSlot >= 0 && word < triggerSlotBitset.length && (triggerSlotBitset[word] & (1L << (triggerSlot & 63))) != 0L;
    }

    /** Total number of dense trigger slots in the snapshot this player profile was compiled against. */
    public int triggerSlotCount() {
        return dispatchByTrigger.length;
    }

    /** O(1) lookup for an active {@code on-toggle} behavior by {@code skillId#behaviorId}. */
    public @Nullable BoundBehavior toggleByKey(String behaviorKey) {
        return toggleByKey.get(behaviorKey);
    }

    /** O(1) lookup for a skill's primary active/toggle/charge behavior (for slot casting &amp; {@code trigger_skill}). */
    public @Nullable BoundBehavior primaryActiveBehavior(WeaveKey skillId) {
        return primaryActiveBySkill.get(skillId);
    }

    public long snapshotGeneration() { return snapshotGeneration; }
    public long buildGeneration() { return buildGeneration; }
    public @Nullable String worldName() { return worldName; }
    public int activeLevel(WeaveKey skillId) { return activeLevels.getOrDefault(skillId, 0); }
    public Map<WeaveKey, Integer> activeLevels() { return activeLevels; }
    public long preferenceBits(WeaveKey skillId) { return preferenceBitsets.getOrDefault(skillId, 1L); }
    public Map<String, Double> constantVars(WeaveKey skillId) { return constantVarsBySkill.getOrDefault(skillId, Map.of()); }
    public List<StatAggregator.StatModifier> passiveStatModifiers() { return passiveStatModifiers; }
    public List<AttributeDelta> passiveAttributes() { return passiveAttributes; }
    public boolean needsPulseTask() { return needsPulseTask; }
    public boolean needsHistoryRewind() { return needsHistoryRewind; }
}

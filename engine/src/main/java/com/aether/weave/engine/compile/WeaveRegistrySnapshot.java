package com.aether.weave.engine.compile;

import com.aether.math.bound.BoundNumber;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.AugmentDefinition;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.api.model.DomainDefinitions.LootPoolDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition;
import com.aether.weave.api.model.LoomModels.ConduitDefinition;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable global registry snapshot swapped atomically on startup and {@code /weave reload}.
 * Carries pre-indexed XP source dispatch arrays, AOT-bound resource formulas, and config-driven {@link RuntimeRules}.
 */
public final class WeaveRegistrySnapshot {

    private static final XpSourceDefinition[] EMPTY_XP_SOURCES = new XpSourceDefinition[0];

    /** Trigger flag: trigger key is eligible for slot-bind input routing ({@code drop_key}/{@code swap_hand}/{@code shift_swap_hand}). */
    public static final int TRIGGER_FLAG_BIND_INPUT = 1;
    /** Trigger flag: trigger key consumes the first matching active-input behavior exclusively. */
    public static final int TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT = 2;

    private static final ThreadLocal<ResourceVarScope> RESOURCE_VAR_SCOPE = ThreadLocal.withInitial(ResourceVarScope::new);

    private static final class ResourceVarScope implements StrandRuntime.VarScope {
        int masterLevel;
        double @Nullable [] statValues;

        @Override
        public double builtin(int varSlot) {
            return (varSlot == StrandRuntime.VarScope.VAR_MASTER_LEVEL || varSlot == StrandRuntime.VarScope.VAR_LEVEL) ? masterLevel : 0.0;
        }

        @Override
        public double statAt(int statSlot) {
            double[] s = statValues;
            return (s != null && statSlot >= 0 && statSlot < s.length) ? s[statSlot] : 0.0;
        }
    }

    public record GlobalSettings(
            String locale,
            BudgetMode defaultBudgetMode,
            String globalCapacityFormula,
            String masterXpFormula,
            String masterPointsPerLevelFormula,
            double defaultRefundRatio,
            boolean cascadeUnlearnByDefault,
            String advancementNamespace,
            boolean advancementsEnabled,
            boolean advancementTabHintEnabled,
            Map<String, Double> cooldownPrivileges,
            Map<String, Integer> conflictGroupLimits,
            long autoSaveSeconds,
            long pulseTickBudgetMicros
    ) {
        public static final GlobalSettings DEFAULTS = new GlobalSettings(
                "zh_CN",
                BudgetMode.SKILL_POINTS,
                "6 + floor(master_level / 2)",
                "250 * (level ^ 1.4)",
                "1",
                1.0,
                false,
                "aetherweave",
                true,
                true,
                Map.of(),
                Map.of("resonance", 1),
                30L,
                1500L
        );
    }

    /** Data-driven gameplay/runtime constants loaded from {@code config.yml -> runtime:}. */
    public record RuntimeRules(
            long combatTimeoutMs,
            long doubleSneakWindowMs,
            String defaultElement,
            String entityTagPrefix,
            int maxEntityTagStacks,
            long pulsePeriodTicks,
            long advSyncDebounceTicks,
            int historyRewindMaxEntries,
            long historyRewindMinAgoMs,
            int maxPrivateHighlightsPerViewer,
            long chalkMaxVolume,
            double blinkMaxDistance,
            double raycastMaxDistance,
            int locateStructureMaxRadius,
            double moveMinBlocks,
            long moveMinIntervalMs,
            int actionCacheSize,
            int dynamicValueCacheSize,
            String augmentDiscountTag,
            String bonusSocketTag,
            List<String> bindSlots,
            String critChanceStat,
            String critDamageStat,
            double defaultCritChance,
            double defaultCritDamage,
            String dodgeStat,
            double maxDodgeChance,
            String cooldownHasteStat,
            double maxCooldownHaste,
            int hardMaxBlocks,
            int hardMaxEntities,
            int maxMasterLevel,
            double augmentPenaltyDiscount,
            double allyDamageRadius,
            double allyDamageVerticalRadius,
            double deathNearRadius,
            double deathNearVerticalRadius,
            double snareScanRadius,
            double snareScanVerticalRadius,
            Set<String> excludedShareXpDisciplines,
            Set<String> allowedStations,
            Map<String, String> statusAliases,
            Map<String, List<String>> blockCycles,
            Map<String, List<String>> blockGroups,
            Map<String, List<String>> itemGroups
    ) {
        public static final RuntimeRules DEFAULTS = new RuntimeRules(
                10_000L,
                350L,
                "physical",
                "aw_tag:",
                10,
                20L,
                80L,
                16,
                500L,
                64,
                4096L,
                48.0,
                48.0,
                48,
                0.08,
                100L,
                512,
                256,
                "synergy.augment_discount",
                "synergy.bonus_socket",
                List.of("1", "2", "3", "4", "5", "6", "7"),
                "crit_chance",
                "crit_damage",
                0.05,
                1.5,
                "dodge_chance",
                0.75,
                "cooldown_haste",
                0.80,
                64,
                32,
                1000,
                0.80,
                7.0,
                5.0,
                12.0,
                8.0,
                16.0,
                6.0,
                Set.of("codex"),
                Set.of("anvil", "grindstone", "stonecutter", "loom", "cartography_table", "smithing"),
                Map.of("bleed", "wither", "stun", "slowness", "freeze", "slowness", "root", "slowness", "silence", "weakness"),
                Map.of(),
                Map.of(),
                Map.of()
        );
    }

    public record StrandLibrary(
            Map<String, List<String>> conditions,
            Map<String, TargeterSpec> targets,
            Map<String, List<EffectNode>> effects,
            Map<String, List<CueSpec>> cues
    ) {
        public static final StrandLibrary EMPTY = new StrandLibrary(Map.of(), Map.of(), Map.of(), Map.of());
    }

    private final long generation;
    private final GlobalSettings settings;
    private final RuntimeRules runtimeRules;
    private final Map<WeaveKey, DisciplineDefinition> disciplines;
    private final Map<WeaveKey, SkillDefinition> skills;
    private final Map<WeaveKey, List<SkillDefinition>> skillsByDiscipline;
    private final Map<String, List<WeaveKey>> skillsByConflictGroup;
    private final Map<WeaveKey, List<WeaveKey>> dependentsBySkill;
    private final Map<WeaveKey, Set<WeaveKey>> symmetricConflictsBySkill;
    private final Map<WeaveKey, AugmentDefinition> augments;
    private final Map<WeaveKey, ConduitDefinition> conduits;
    private final Map<WeaveKey, RuneRecipeSpec> recipes;
    private final Map<String, StatDefinition> stats;
    private final Map<String, DamageTypeDefinition> damageTypes;
    private final CompiledDamageType[] damageTypesBySlot;
    private final Map<String, Integer> damageTypeSlots;
    private final int defaultDamageTypeSlot;
    private final Map<WeaveKey, LootPoolDefinition> lootPools;
    private final Map<String, ResourceDefinition> resources;
    private final ResourceDefinition[] resourcesBySlot;
    private final BoundNumber<StrandRuntime.VarScope>[] resourceMaxFormulas;
    private final BoundNumber<StrandRuntime.VarScope>[] resourceRegenFormulas;
    private final List<XpSourceDefinition> xpSources;
    private final XpSourceDefinition[][] xpSourcesByTrigger;
    private final Map<String, EventMappingSpec> eventMappings;
    private final StrandLibrary strands;
    private final SlotTables slots;
    private final Set<String> activeTriggerKeys;
    private final int critChanceStatSlot;
    private final int critDamageStatSlot;
    private final int dodgeStatSlot;
    private final int cooldownHasteStatSlot;
    private final int lifestealStatSlot;
    private final int armorPenStatSlot;
    private final int critTriggerSlot;
    private final int skillCastTriggerSlot;
    private final int skillXpGainTriggerSlot;
    private final int midairJumpTriggerSlot;
    private final CompiledTag sunderTag;
    private final CompiledTag arcaneEchoTag;
    private final CompiledTag galeCritTag;
    private final byte[] triggerFlagsBySlot;
    private final boolean hasCooldownPrivileges;
    private final HierarchicalTag augmentDiscountTag;
    private final HierarchicalTag bonusSocketTag;
    private final boolean usesIgnoreSpawner;
    private final boolean usesIgnorePlaced;
    private final boolean hasManagedBlocks;
    private final boolean usesCancelKnockback;
    private final boolean usesNegateFall;

    public WeaveRegistrySnapshot(
            long generation,
            GlobalSettings settings,
            RuntimeRules runtimeRules,
            Map<WeaveKey, DisciplineDefinition> disciplines,
            Map<WeaveKey, SkillDefinition> skills,
            Map<WeaveKey, AugmentDefinition> augments,
            Map<String, StatDefinition> stats,
            Map<String, DamageTypeDefinition> damageTypes,
            Map<WeaveKey, LootPoolDefinition> lootPools,
            Map<String, ResourceDefinition> resources,
            List<XpSourceDefinition> xpSources,
            Map<String, EventMappingSpec> eventMappings,
            StrandLibrary strands,
            SlotTables slots,
            Set<String> activeTriggerKeys
    ) {
        this(generation, settings, runtimeRules, disciplines, skills, augments, Map.of(), Map.of(),
                stats, damageTypes, lootPools, resources, xpSources, eventMappings, strands, slots, activeTriggerKeys);
    }

    public WeaveRegistrySnapshot(
            long generation,
            GlobalSettings settings,
            RuntimeRules runtimeRules,
            Map<WeaveKey, DisciplineDefinition> disciplines,
            Map<WeaveKey, SkillDefinition> skills,
            Map<WeaveKey, AugmentDefinition> augments,
            Map<WeaveKey, ConduitDefinition> conduits,
            Map<WeaveKey, RuneRecipeSpec> recipes,
            Map<String, StatDefinition> stats,
            Map<String, DamageTypeDefinition> damageTypes,
            Map<WeaveKey, LootPoolDefinition> lootPools,
            Map<String, ResourceDefinition> resources,
            List<XpSourceDefinition> xpSources,
            Map<String, EventMappingSpec> eventMappings,
            StrandLibrary strands,
            SlotTables slots,
            Set<String> activeTriggerKeys
    ) {
        this.generation = generation;
        this.settings = settings;
        this.runtimeRules = runtimeRules != null ? runtimeRules : RuntimeRules.DEFAULTS;
        this.disciplines = Collections.unmodifiableMap(new LinkedHashMap<>(disciplines));
        this.skills = Collections.unmodifiableMap(new LinkedHashMap<>(skills));
        this.augments = Collections.unmodifiableMap(new LinkedHashMap<>(augments));
        this.conduits = conduits != null ? Collections.unmodifiableMap(new LinkedHashMap<>(conduits)) : Map.of();
        this.recipes = recipes != null ? Collections.unmodifiableMap(new LinkedHashMap<>(recipes)) : Map.of();
        this.stats = Collections.unmodifiableMap(new LinkedHashMap<>(stats));
        this.damageTypes = damageTypes != null ? Collections.unmodifiableMap(new LinkedHashMap<>(damageTypes)) : Map.of();
        this.lootPools = lootPools != null ? Collections.unmodifiableMap(new LinkedHashMap<>(lootPools)) : Map.of();
        this.resources = Collections.unmodifiableMap(new LinkedHashMap<>(resources));
        this.xpSources = List.copyOf(xpSources);
        this.eventMappings = Collections.unmodifiableMap(new LinkedHashMap<>(eventMappings));
        this.strands = strands;
        this.slots = slots;
        this.activeTriggerKeys = Set.copyOf(activeTriggerKeys);

        // Pre-bind resource max/regen formulas once per reload
        int resCount = slots.resources().size();
        this.resourcesBySlot = new ResourceDefinition[resCount];
        @SuppressWarnings("unchecked")
        BoundNumber<StrandRuntime.VarScope>[] maxFormulas = (BoundNumber<StrandRuntime.VarScope>[]) new BoundNumber[resCount];
        @SuppressWarnings("unchecked")
        BoundNumber<StrandRuntime.VarScope>[] regenFormulas = (BoundNumber<StrandRuntime.VarScope>[]) new BoundNumber[resCount];
        this.resourceMaxFormulas = maxFormulas;
        this.resourceRegenFormulas = regenFormulas;
        for (ResourceDefinition r : this.resources.values()) {
            int slot = slots.resources().slotOf(r.id());
            if (slot < 0) continue;
            this.resourcesBySlot[slot] = r;
            this.resourceMaxFormulas[slot] = FormulaBinder.bind(r.maxFormula(), 100.0, false, Map.of(), Map.of(), slots, IndexTable.EMPTY);
            this.resourceRegenFormulas[slot] = FormulaBinder.bind(r.regenFormula(), 2.0, false, Map.of(), Map.of(), slots, IndexTable.EMPTY);
        }

        // Dense trigger-slot indexing for XP sources (O(1) lookup, eliminating full list scans)
        int trigCount = slots.triggers().size();
        @SuppressWarnings("unchecked")
        List<XpSourceDefinition>[] xpBuckets = new List[trigCount];
        for (XpSourceDefinition xs : this.xpSources) {
            int tSlot = slots.triggers().slotOf(xs.triggerEvent());
            if (tSlot < 0) continue;
            if (xpBuckets[tSlot] == null) xpBuckets[tSlot] = new ArrayList<>(4);
            xpBuckets[tSlot].add(xs);
        }
        this.xpSourcesByTrigger = new XpSourceDefinition[trigCount][];
        for (int i = 0; i < trigCount; i++) {
            this.xpSourcesByTrigger[i] = xpBuckets[i] == null ? EMPTY_XP_SOURCES : xpBuckets[i].toArray(XpSourceDefinition[]::new);
        }

        // Pre-index damage types into a dense array for O(1) combat reads
        String defElem = this.runtimeRules.defaultElement().trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (defElem.isEmpty()) defElem = "physical";
        List<CompiledDamageType> dtList = new ArrayList<>(this.damageTypes.size() + 1);
        Map<String, Integer> dtSlotMap = new HashMap<>(Math.max(4, this.damageTypes.size() * 2));
        for (DamageTypeDefinition dt : this.damageTypes.values()) {
            int idx = dtList.size();
            int resSlot = dt.resistanceStat() != null ? slots.stats().slotOf(dt.resistanceStat()) : -1;
            dtList.add(new CompiledDamageType(idx, dt.id(), dt.bypassArmor(), resSlot, "true".equals(dt.id())));
            dtSlotMap.put(dt.id(), idx);
        }
        Integer defSlot = dtSlotMap.get(defElem);
        if (defSlot == null) {
            defSlot = dtList.size();
            dtList.add(new CompiledDamageType(defSlot, defElem, false, -1, "true".equals(defElem)));
            dtSlotMap.put(defElem, defSlot);
        }
        this.damageTypesBySlot = dtList.toArray(CompiledDamageType[]::new);
        this.damageTypeSlots = Map.copyOf(dtSlotMap);
        this.defaultDamageTypeSlot = defSlot;

        this.critChanceStatSlot = slots.stats().slotOf(this.runtimeRules.critChanceStat());
        this.critDamageStatSlot = slots.stats().slotOf(this.runtimeRules.critDamageStat());
        this.dodgeStatSlot = slots.stats().slotOf(this.runtimeRules.dodgeStat());
        this.cooldownHasteStatSlot = slots.stats().slotOf(this.runtimeRules.cooldownHasteStat());
        this.lifestealStatSlot = slots.stats().slotOf("lifesteal");
        this.armorPenStatSlot = slots.stats().slotOf("armor_pen");
        this.critTriggerSlot = this.activeTriggerKeys.contains("crit") ? slots.triggers().slotOf("crit") : -1;
        this.skillCastTriggerSlot = this.activeTriggerKeys.contains("skill_cast") ? slots.triggers().slotOf("skill_cast") : -1;
        this.skillXpGainTriggerSlot = this.activeTriggerKeys.contains("skill_xp_gain") ? slots.triggers().slotOf("skill_xp_gain") : -1;
        this.midairJumpTriggerSlot = slots.triggers().slotOf("midair_jump");
        String tagPrefix = this.runtimeRules.entityTagPrefix();
        this.sunderTag = CompiledTag.compile("state.marked.sunder", slots.tags().slotOf("state.marked.sunder"), tagPrefix);
        this.arcaneEchoTag = CompiledTag.compile("state.marked.arcane_echo", slots.tags().slotOf("state.marked.arcane_echo"), tagPrefix);
        this.galeCritTag = CompiledTag.compile("state.gale_crit", slots.tags().slotOf("state.gale_crit"), tagPrefix);
        this.hasCooldownPrivileges = settings != null && settings.cooldownPrivileges() != null && !settings.cooldownPrivileges().isEmpty();

        byte[] trigFlags = new byte[trigCount];
        for (int i = 0; i < trigCount; i++) {
            String key = slots.triggers().keyAt(i);
            int f = 0;
            if ("drop_key".equals(key) || "swap_hand".equals(key) || "shift_swap_hand".equals(key)) {
                f |= TRIGGER_FLAG_BIND_INPUT | TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT;
            } else if ("right_click".equals(key) || "shift_right_click".equals(key)
                    || "left_click".equals(key) || "shift_left_click".equals(key)
                    || "double_sneak".equals(key)) {
                f |= TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT;
            }
            trigFlags[i] = (byte) f;
        }
        this.triggerFlagsBySlot = trigFlags;

        this.augmentDiscountTag = HierarchicalTag.of(this.runtimeRules.augmentDiscountTag());
        this.bonusSocketTag = HierarchicalTag.of(this.runtimeRules.bonusSocketTag());

        boolean ignoreSpawner = false;
        boolean ignorePlaced = false;
        boolean managedBlocks = false;
        boolean cancelKnockback = false;
        boolean negateFall = false;
        for (XpSourceDefinition xs : this.xpSources) {
            if (xs.antiAbuse().ignoreSpawner()) ignoreSpawner = true;
            if (xs.antiAbuse().ignorePlaced()) ignorePlaced = true;
        }
        for (SkillDefinition s : this.skills.values()) {
            for (BehaviorSpec b : s.behaviors()) {
                if (b.antiAbuse().ignoreSpawner()) ignoreSpawner = true;
                if (b.antiAbuse().ignorePlaced()) ignorePlaced = true;
                if (!managedBlocks) {
                    managedBlocks = mentionsManagedBlock(b);
                }
                if (!cancelKnockback) {
                    cancelKnockback = hasEffectTypeInBehavior(b, "cancel_knockback");
                }
                if (!negateFall) {
                    negateFall = hasEffectTypeInBehavior(b, "negate_fall");
                }
            }
        }
        this.usesIgnoreSpawner = ignoreSpawner;
        this.usesIgnorePlaced = ignorePlaced;
        this.hasManagedBlocks = managedBlocks;
        this.usesCancelKnockback = cancelKnockback;
        this.usesNegateFall = negateFall;

        Map<WeaveKey, List<SkillDefinition>> byDisc = new LinkedHashMap<>();
        Map<String, List<WeaveKey>> byGroup = new LinkedHashMap<>();
        for (SkillDefinition s : this.skills.values()) {
            byDisc.computeIfAbsent(s.disciplineId(), _ -> new ArrayList<>()).add(s);
            if (s.graph().conflictGroup() != null && !s.graph().conflictGroup().isBlank()) {
                byGroup.computeIfAbsent(s.graph().conflictGroup(), _ -> new ArrayList<>()).add(s.id());
            }
        }
        Map<WeaveKey, List<SkillDefinition>> frozenByDisc = new LinkedHashMap<>();
        byDisc.forEach((k, v) -> frozenByDisc.put(k, List.copyOf(v)));
        this.skillsByDiscipline = Collections.unmodifiableMap(frozenByDisc);

        Map<String, List<WeaveKey>> frozenByGroup = new LinkedHashMap<>();
        byGroup.forEach((k, v) -> frozenByGroup.put(k, List.copyOf(v)));
        this.skillsByConflictGroup = Collections.unmodifiableMap(frozenByGroup);

        Map<WeaveKey, List<WeaveKey>> depMap = new LinkedHashMap<>();
        Map<WeaveKey, Set<WeaveKey>> confMap = new LinkedHashMap<>();
        for (SkillDefinition s : this.skills.values()) {
            for (WeaveKey p : s.graph().parents()) {
                depMap.computeIfAbsent(p, _ -> new ArrayList<>()).add(s.id());
            }
            for (WeaveKey r : s.unlockGate().requiredSkills()) {
                List<WeaveKey> dl = depMap.computeIfAbsent(r, _ -> new ArrayList<>());
                if (!dl.contains(s.id())) dl.add(s.id());
            }
            for (WeaveKey c : s.graph().conflicts()) {
                confMap.computeIfAbsent(s.id(), _ -> new java.util.LinkedHashSet<>()).add(c);
                confMap.computeIfAbsent(c, _ -> new java.util.LinkedHashSet<>()).add(s.id());
            }
        }
        Map<WeaveKey, List<WeaveKey>> frozenDeps = new LinkedHashMap<>();
        depMap.forEach((k, v) -> frozenDeps.put(k, List.copyOf(v)));
        this.dependentsBySkill = Collections.unmodifiableMap(frozenDeps);
        Map<WeaveKey, Set<WeaveKey>> frozenConf = new LinkedHashMap<>();
        confMap.forEach((k, v) -> frozenConf.put(k, Set.copyOf(v)));
        this.symmetricConflictsBySkill = Collections.unmodifiableMap(frozenConf);
    }

    public double evalResourceMax(int slot, int masterLevel, double[] statValues) {
        if (slot < 0 || slot >= resourceMaxFormulas.length || resourceMaxFormulas[slot] == null) return 100.0;
        BoundNumber<StrandRuntime.VarScope> formula = resourceMaxFormulas[slot];
        if (formula.isConstant()) return Math.max(0.0, formula.constantValue());
        ResourceVarScope scope = RESOURCE_VAR_SCOPE.get();
        scope.masterLevel = masterLevel;
        scope.statValues = statValues;
        try {
            return Math.max(0.0, formula.eval(scope));
        } finally {
            scope.statValues = null;
        }
    }

    public double evalResourceRegen(int slot, int masterLevel, double[] statValues) {
        if (slot < 0 || slot >= resourceRegenFormulas.length || resourceRegenFormulas[slot] == null) return 2.0;
        BoundNumber<StrandRuntime.VarScope> formula = resourceRegenFormulas[slot];
        if (formula.isConstant()) return Math.max(0.0, formula.constantValue());
        ResourceVarScope scope = RESOURCE_VAR_SCOPE.get();
        scope.masterLevel = masterLevel;
        scope.statValues = statValues;
        try {
            return Math.max(0.0, formula.eval(scope));
        } finally {
            scope.statValues = null;
        }
    }

    private static boolean mentionsManagedBlock(BehaviorSpec b) {
        for (String cond : b.when()) {
            if (cond != null && (cond.contains("managed:") || cond.contains("managed_block") || cond.contains("managed-block"))) {
                return true;
            }
        }
        if (b.targeter() != null) {
            if (b.targeter().type() != null && b.targeter().type().contains("managed")) return true;
            Object match = b.targeter().params().get("match");
            if (match != null && match.toString().contains("managed:")) return true;
        }
        return hasEffectTypeInBehavior(b, "mark_block")
                || hasEffectTypeInBehavior(b, "unmark_block")
                || hasEffectTypeInBehavior(b, "managed_block");
    }

    private static boolean hasEffectTypeInBehavior(BehaviorSpec b, String type) {
        return hasEffectType(b.effects(), type)
                || hasEffectType(b.onStart(), type)
                || hasEffectType(b.onTick(), type)
                || hasEffectType(b.onStop(), type)
                || hasEffectType(b.onCancel(), type);
    }

    private static boolean hasEffectType(List<EffectNode> nodes, String type) {
        for (EffectNode n : nodes) {
            if (type.equals(n.type()) || hasEffectType(n.children(), type) || hasEffectType(n.elseChildren(), type)) {
                return true;
            }
            if (n.targetOverride() != null && hasEffectType(n.targetOverride().after(), type)) {
                return true;
            }
        }
        return false;
    }

    public XpSourceDefinition[] xpSourcesForTriggerSlot(int triggerSlot) {
        if (triggerSlot < 0 || triggerSlot >= xpSourcesByTrigger.length) return EMPTY_XP_SOURCES;
        return xpSourcesByTrigger[triggerSlot];
    }

    public long generation() { return generation; }
    public GlobalSettings settings() { return settings; }
    public RuntimeRules runtimeRules() { return runtimeRules; }
    public Map<WeaveKey, DisciplineDefinition> disciplines() { return disciplines; }
    public @Nullable DisciplineDefinition discipline(WeaveKey id) { return disciplines.get(id); }
    public Map<WeaveKey, SkillDefinition> skills() { return skills; }
    public @Nullable SkillDefinition skill(WeaveKey id) { return skills.get(id); }
    public List<SkillDefinition> skillsInDiscipline(WeaveKey disciplineId) {
        return skillsByDiscipline.getOrDefault(disciplineId, List.of());
    }
    public List<WeaveKey> skillsInConflictGroup(String group) {
        return skillsByConflictGroup.getOrDefault(group, List.of());
    }
    public int maxInConflictGroup(String group, int fallback) {
        Integer configured = settings.conflictGroupLimits().get(group.toLowerCase(Locale.ROOT));
        return configured != null ? Math.max(1, configured) : Math.max(1, fallback);
    }
    public Map<WeaveKey, AugmentDefinition> augments() { return augments; }
    public @Nullable AugmentDefinition augment(WeaveKey id) { return augments.get(id); }
    public Map<WeaveKey, ConduitDefinition> conduits() { return conduits; }
    public @Nullable ConduitDefinition conduit(WeaveKey id) { return conduits.get(id); }
    public Map<WeaveKey, RuneRecipeSpec> recipes() { return recipes; }
    public @Nullable RuneRecipeSpec recipe(WeaveKey id) { return recipes.get(id); }
    public Map<String, StatDefinition> stats() { return stats; }
    public Map<String, DamageTypeDefinition> damageTypes() { return damageTypes; }
    public int damageTypeSlot(@Nullable String rawElement) {
        if (rawElement == null || rawElement.isBlank()) return defaultDamageTypeSlot;
        Integer slot = damageTypeSlots.get(rawElement.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
        return slot != null ? slot : -1;
    }
    public int defaultDamageTypeSlot() { return defaultDamageTypeSlot; }
    public CompiledDamageType damageTypeAt(int slot) {
        if (slot < 0 || slot >= damageTypesBySlot.length) {
            return defaultDamageTypeSlot < damageTypesBySlot.length
                    ? damageTypesBySlot[defaultDamageTypeSlot]
                    : CompiledDamageType.PHYSICAL_FALLBACK;
        }
        return damageTypesBySlot[slot];
    }
    public Map<WeaveKey, LootPoolDefinition> lootPools() { return lootPools; }
    public @Nullable LootPoolDefinition lootPool(WeaveKey id) { return lootPools.get(id); }
    public Map<String, ResourceDefinition> resources() { return resources; }
    public ResourceDefinition[] resourcesBySlot() { return resourcesBySlot; }
    public List<XpSourceDefinition> xpSources() { return xpSources; }
    public Map<String, EventMappingSpec> eventMappings() { return eventMappings; }
    public StrandLibrary strands() { return strands; }
    public SlotTables slots() { return slots; }
    public Set<String> activeTriggerKeys() { return activeTriggerKeys; }
    public boolean usesTrigger(String triggerKey) { return activeTriggerKeys.contains(triggerKey); }
    public int critChanceStatSlot() { return critChanceStatSlot; }
    public int critDamageStatSlot() { return critDamageStatSlot; }
    public int dodgeStatSlot() { return dodgeStatSlot; }
    public int cooldownHasteStatSlot() { return cooldownHasteStatSlot; }
    public int lifestealStatSlot() { return lifestealStatSlot; }
    public int armorPenStatSlot() { return armorPenStatSlot; }
    public int critTriggerSlot() { return critTriggerSlot; }
    public int skillCastTriggerSlot() { return skillCastTriggerSlot; }
    public boolean usesSkillCastTrigger() { return skillCastTriggerSlot >= 0; }
    public int skillXpGainTriggerSlot() { return skillXpGainTriggerSlot; }
    public int midairJumpTriggerSlot() { return midairJumpTriggerSlot; }
    public CompiledTag sunderTag() { return sunderTag; }
    public CompiledTag arcaneEchoTag() { return arcaneEchoTag; }
    public CompiledTag galeCritTag() { return galeCritTag; }
    public boolean hasCooldownPrivileges() { return hasCooldownPrivileges; }
    public int triggerFlags(int triggerSlot) {
        return (triggerSlot >= 0 && triggerSlot < triggerFlagsBySlot.length) ? (triggerFlagsBySlot[triggerSlot] & 0xFF) : 0;
    }
    public HierarchicalTag augmentDiscountTag() { return augmentDiscountTag; }
    public HierarchicalTag bonusSocketTag() { return bonusSocketTag; }
    public boolean usesIgnoreSpawner() { return usesIgnoreSpawner; }
    public boolean usesIgnorePlaced() { return usesIgnorePlaced; }
    public boolean hasManagedBlocks() { return hasManagedBlocks; }
    public boolean usesCancelKnockback() { return usesCancelKnockback; }
    public boolean usesNegateFall() { return usesNegateFall; }

    public Collection<DisciplineDefinition> sortedDisciplines() {
        List<DisciplineDefinition> list = new ArrayList<>(disciplines.values());
        list.sort((a, b) -> {
            int cmp = Integer.compare(a.order(), b.order());
            return cmp != 0 ? cmp : a.id().compareTo(b.id());
        });
        return list;
    }

    public List<WeaveKey> dependentsOf(WeaveKey skillId) {
        return dependentsBySkill.getOrDefault(skillId, List.of());
    }

    public Set<WeaveKey> allConflictsOf(WeaveKey skillId) {
        return symmetricConflictsBySkill.getOrDefault(skillId, Set.of());
    }
}

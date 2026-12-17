package com.aether.weave.engine.compile;

import com.aether.math.bound.BoundNumber;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.DomainDefinitions.*;
import com.aether.weave.api.model.LoomModels.RuneRecipeSpec;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.StrandRuntime;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Immutable global registry snapshot swapped atomically on startup and {@code /weave reload}.
 */
public final class WeaveRegistrySnapshot {

    private static final XpSourceDefinition[] EMPTY_XP_SOURCES = new XpSourceDefinition[0];

    public static final int TRIGGER_FLAG_BIND_INPUT = 1;
    public static final int TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT = 2;

    private static final ThreadLocal<SnapshotResourceVarScope> RESOURCE_VAR_SCOPE = ThreadLocal.withInitial(SnapshotResourceVarScope::new);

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
                "zh_CN", BudgetMode.SKILL_POINTS, "6 + floor(master_level / 2)", "250 * (level ^ 1.4)",
                "1", 1.0, false, "aetherweave", true, true,
                Map.of(), Map.of("resonance", 1), 30L, 1500L
        );
    }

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
            Map<String, List<String>> blockCycles,
            Map<String, List<String>> blockGroups,
            Map<String, List<String>> itemGroups
    ) {
        public static final RuntimeRules DEFAULTS = new RuntimeRules(
                10_000L, 350L, "physical", "aw_tag:", 10, 20L, 80L, 16, 500L, 64,
                4096L, 48.0, 48.0, 48, 0.08, 100L, 512, 256,
                "synergy.augment_discount", "synergy.bonus_socket",
                List.of("1", "2", "3", "4", "5", "6", "7"),
                "crit_chance", "crit_damage", 0.05, 1.5, "dodge_chance", 0.75, "cooldown_haste", 0.80,
                64, 32, 1000, 0.80, 7.0, 5.0, 12.0, 8.0, 16.0, 6.0,
                Set.of("codex"),
                Set.of("anvil", "grindstone", "stonecutter", "loom", "cartography_table", "smithing"),
                Map.of(), Map.of(), Map.of()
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
    private final Map<WeaveKey, FoldModule> modules;
    private final Map<WeaveKey, FoldModule> skills;
    private final Map<WeaveKey, FoldModule> runes;
    private final Map<WeaveKey, FoldModule> conduits;
    private final List<FoldModule> passiveCarrierModules; // ITEM / ITEM_SET / STATUS / ENTITY / GLOBAL
    private final Map<WeaveKey, List<FoldModule>> skillsByDiscipline;
    private final Map<String, List<WeaveKey>> skillsByConflictGroup;
    private final Map<WeaveKey, List<WeaveKey>> dependentsBySkill;
    private final Map<WeaveKey, Set<WeaveKey>> symmetricConflictsBySkill;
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

    @SuppressWarnings("unchecked")
    public WeaveRegistrySnapshot(
            long generation,
            GlobalSettings settings,
            RuntimeRules runtimeRules,
            Map<WeaveKey, DisciplineDefinition> disciplines,
            Map<WeaveKey, FoldModule> modules,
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
        this.modules = Collections.unmodifiableMap(new LinkedHashMap<>(modules));

        var buckets = SnapshotIndexBuilder.bucketModules(this.modules.values());
        this.skills = buckets.skills();
        this.runes = buckets.runes();
        this.conduits = buckets.conduits();
        this.passiveCarrierModules = buckets.passiveCarriers();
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

        var resIdx = SnapshotIndexBuilder.buildResourceIndex(this.resources.values(), slots);
        this.resourcesBySlot = resIdx.bySlot();
        this.resourceMaxFormulas = resIdx.maxFormulas();
        this.resourceRegenFormulas = resIdx.regenFormulas();
        this.xpSourcesByTrigger = SnapshotIndexBuilder.buildXpByTrigger(this.xpSources, slots);

        var dtIdx = SnapshotIndexBuilder.buildDamageTypes(this.damageTypes.values(), this.runtimeRules.defaultElement(), slots);
        this.damageTypesBySlot = dtIdx.bySlot();
        this.damageTypeSlots = dtIdx.slotById();
        this.defaultDamageTypeSlot = dtIdx.defaultSlot();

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

        this.triggerFlagsBySlot = SnapshotIndexBuilder.buildTriggerFlags(slots.triggers());
        this.augmentDiscountTag = HierarchicalTag.of(this.runtimeRules.augmentDiscountTag());
        this.bonusSocketTag = HierarchicalTag.of(this.runtimeRules.bonusSocketTag());

        var caps = SnapshotIndexBuilder.scanCapabilities(this.xpSources, this.modules.values());
        this.usesIgnoreSpawner = caps.usesIgnoreSpawner();
        this.usesIgnorePlaced = caps.usesIgnorePlaced();
        this.hasManagedBlocks = caps.hasManagedBlocks();
        this.usesCancelKnockback = caps.usesCancelKnockback();
        this.usesNegateFall = caps.usesNegateFall();

        var graph = SnapshotIndexBuilder.buildSkillGraph(this.skills.values());
        this.skillsByDiscipline = graph.skillsByDiscipline();
        this.skillsByConflictGroup = graph.skillsByConflictGroup();
        this.dependentsBySkill = graph.dependentsBySkill();
        this.symmetricConflictsBySkill = graph.symmetricConflictsBySkill();
    }

    public double evalResourceMax(int slot, int masterLevel, double[] statValues) {
        if (slot < 0 || slot >= resourceMaxFormulas.length || resourceMaxFormulas[slot] == null) return 100.0;
        BoundNumber<StrandRuntime.VarScope> formula = resourceMaxFormulas[slot];
        if (formula.isConstant()) return Math.max(0.0, formula.constantValue());
        SnapshotResourceVarScope scope = RESOURCE_VAR_SCOPE.get();
        scope.masterLevel = masterLevel;
        scope.statValues = statValues;
        try { return Math.max(0.0, formula.eval(scope)); }
        finally { scope.statValues = null; }
    }

    public double evalResourceRegen(int slot, int masterLevel, double[] statValues) {
        if (slot < 0 || slot >= resourceRegenFormulas.length || resourceRegenFormulas[slot] == null) return 2.0;
        BoundNumber<StrandRuntime.VarScope> formula = resourceRegenFormulas[slot];
        if (formula.isConstant()) return Math.max(0.0, formula.constantValue());
        SnapshotResourceVarScope scope = RESOURCE_VAR_SCOPE.get();
        scope.masterLevel = masterLevel;
        scope.statValues = statValues;
        try { return Math.max(0.0, formula.eval(scope)); }
        finally { scope.statValues = null; }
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
    public Map<WeaveKey, FoldModule> modules() { return modules; }
    public @Nullable FoldModule module(WeaveKey id) { return modules.get(id); }
    public Map<WeaveKey, FoldModule> skills() { return skills; }
    public @Nullable FoldModule skill(WeaveKey id) { return skills.get(id); }
    public Map<WeaveKey, FoldModule> runes() { return runes; }
    public @Nullable FoldModule rune(WeaveKey id) { return runes.get(id); }
    public Map<WeaveKey, FoldModule> conduits() { return conduits; }
    public @Nullable FoldModule conduit(WeaveKey id) { return conduits.get(id); }
    public List<FoldModule> passiveCarrierModules() { return passiveCarrierModules; }
    public List<FoldModule> skillsInDiscipline(WeaveKey disciplineId) { return skillsByDiscipline.getOrDefault(disciplineId, List.of()); }
    public List<WeaveKey> skillsInConflictGroup(String group) { return skillsByConflictGroup.getOrDefault(group, List.of()); }
    public int maxInConflictGroup(String group, int fallback) {
        Integer configured = settings.conflictGroupLimits().get(group.toLowerCase(Locale.ROOT));
        return configured != null ? Math.max(1, configured) : Math.max(1, fallback);
    }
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
            return defaultDamageTypeSlot < damageTypesBySlot.length ? damageTypesBySlot[defaultDamageTypeSlot] : CompiledDamageType.PHYSICAL_FALLBACK;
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
    public int critChanceStatSlot() { return critChanceStatSlot; }
    public int critDamageStatSlot() { return critDamageStatSlot; }
    public int dodgeStatSlot() { return dodgeStatSlot; }
    public int cooldownHasteStatSlot() { return cooldownHasteStatSlot; }
    public int lifestealStatSlot() { return lifestealStatSlot; }
    public int armorPenStatSlot() { return armorPenStatSlot; }
    public int critTriggerSlot() { return critTriggerSlot; }
    public int skillCastTriggerSlot() { return skillCastTriggerSlot; }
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

    public List<WeaveKey> dependentsOf(WeaveKey skillId) { return dependentsBySkill.getOrDefault(skillId, List.of()); }
    public Set<WeaveKey> allConflictsOf(WeaveKey skillId) { return symmetricConflictsBySkill.getOrDefault(skillId, Set.of()); }
}

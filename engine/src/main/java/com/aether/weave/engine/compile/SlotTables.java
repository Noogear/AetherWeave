package com.aether.weave.engine.compile;

import com.aether.runtime.slot.IndexTable;
import com.aether.runtime.tag.HierarchicalTag;
import com.aether.runtime.tag.TagIndex;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.BitmaskRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;

import java.util.*;

/**
 * Dense {@code int} slot indexers, {@link BitmaskRegistry}, signal/state/anchor slot tables,
 * and pre-expanded {@code long[]} hierarchical tag bitmasks compiled once per reload.
 */
public final class SlotTables implements AetherFoldCompiler.SlotLookup {

    private final IndexTable statSlots;
    private final double[] statBaseValues;
    private final double[] statMinValues;
    private final double[] statMaxValues;
    private final IndexTable resourceSlots;
    private final IndexTable triggerSlots;
    private final IndexTable signalSlots;
    private final IndexTable anchorSlots;
    private final IndexTable moduleSlots;
    private final Map<StateDecl.Scope, IndexTable> stateSlotsByScope;
    private final Map<StateDecl.Scope, Set<String>> doubleStatesByScope;
    private final BitmaskRegistry bitmasks;
    private final TagIndex tagIndex;
    private final Map<WeaveKey, IndexTable> preferenceSlots;

    private SlotTables(
            IndexTable statSlots,
            double[] statBaseValues,
            double[] statMinValues,
            double[] statMaxValues,
            IndexTable resourceSlots,
            IndexTable triggerSlots,
            IndexTable signalSlots,
            IndexTable anchorSlots,
            IndexTable moduleSlots,
            Map<StateDecl.Scope, IndexTable> stateSlotsByScope,
            Map<StateDecl.Scope, Set<String>> doubleStatesByScope,
            BitmaskRegistry bitmasks,
            TagIndex tagIndex,
            Map<WeaveKey, IndexTable> preferenceSlots
    ) {
        this.statSlots = statSlots;
        this.statBaseValues = statBaseValues;
        this.statMinValues = statMinValues;
        this.statMaxValues = statMaxValues;
        this.resourceSlots = resourceSlots;
        this.triggerSlots = triggerSlots;
        this.signalSlots = signalSlots;
        this.anchorSlots = anchorSlots;
        this.moduleSlots = moduleSlots;
        this.stateSlotsByScope = stateSlotsByScope;
        this.doubleStatesByScope = doubleStatesByScope;
        this.bitmasks = bitmasks;
        this.tagIndex = tagIndex;
        this.preferenceSlots = preferenceSlots;
    }

    public static SlotTables build(
            Collection<StatDefinition> stats,
            Collection<ResourceDefinition> resources,
            Collection<String> triggers,
            Collection<HierarchicalTag> knownTags,
            Collection<FoldModule> modules
    ) {
        return build(stats, resources, triggers, knownTags, modules, BuiltinFoldRegistry.sharedDefaults());
    }

    public static SlotTables build(
            Collection<StatDefinition> stats,
            Collection<ResourceDefinition> resources,
            Collection<String> triggers,
            Collection<HierarchicalTag> knownTags,
            Collection<FoldModule> modules,
            FoldRegistry foldRegistry
    ) {
        List<String> statIds = new ArrayList<>(stats.size());
        Map<String, StatDefinition> statsByNorm = new LinkedHashMap<>(Math.max(4, stats.size() * 2));
        for (StatDefinition s : stats) {
            if (s.id() == null || s.id().isBlank()) continue;
            String norm = s.id().trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (!statsByNorm.containsKey(norm)) {
                statsByNorm.put(norm, s);
                statIds.add(norm);
            }
        }
        IndexTable statTable = IndexTable.of(statIds);
        int statCount = statTable.size();
        double[] bases = new double[statCount];
        double[] mins = new double[statCount];
        double[] maxs = new double[statCount];
        for (int i = 0; i < statCount; i++) {
            StatDefinition s = statsByNorm.get(statTable.keyAt(i));
            if (s != null) {
                bases[i] = s.baseValue();
                mins[i] = s.minValue();
                maxs[i] = s.maxValue();
            } else {
                mins[i] = Double.NEGATIVE_INFINITY;
                maxs[i] = Double.POSITIVE_INFINITY;
            }
        }

        List<String> resIds = new ArrayList<>(resources.size());
        for (ResourceDefinition r : resources) resIds.add(r.id());

        Set<String> allTriggers = new LinkedHashSet<>(triggers);
        Set<String> allSignals = new LinkedHashSet<>();
        Set<String> allAnchors = new LinkedHashSet<>();
        List<String> modKeys = new ArrayList<>(modules.size());
        EnumMap<StateDecl.Scope, Set<String>> stateNames = new EnumMap<>(StateDecl.Scope.class);
        EnumMap<StateDecl.Scope, Set<String>> doubleStates = new EnumMap<>(StateDecl.Scope.class);
        for (StateDecl.Scope sc : StateDecl.Scope.values()) {
            stateNames.put(sc, new LinkedHashSet<>());
            doubleStates.put(sc, new LinkedHashSet<>());
        }
        BitmaskRegistry.Builder bmBuilder = BitmaskRegistry.builder(foldRegistry);
        List<HierarchicalTag> allTags = new ArrayList<>(knownTags);
        Map<WeaveKey, IndexTable> prefMap = new LinkedHashMap<>();

        for (FoldModule mod : modules) {
            modKeys.add(mod.id().asString());
            allTags.addAll(mod.baseTags());

            // Register carrier-implicit T2 bitmasks
            if (mod.attachment() instanceof AttachmentSpec.Item it && !it.itemMatcher().isEmpty()) {
                String kind = switch (it.slot()) {
                    case OFF_HAND -> "offhand";
                    case ARMOR -> "wearing";
                    default -> "holding";
                };
                bmBuilder.register(new PredicateNode.BitmaskFact(kind, it.itemMatcher()));
            } else if (mod.attachment() instanceof AttachmentSpec.ItemSet is && !is.itemGroupTag().isEmpty()) {
                bmBuilder.register(new PredicateNode.BitmaskFact("wearing", is.itemGroupTag()));
            } else if (mod.attachment() instanceof AttachmentSpec.Global g) {
                for (String w : g.worlds()) bmBuilder.register(new PredicateNode.BitmaskFact("in_world", w));
            } else if (mod.attachment() instanceof AttachmentSpec.Rune r) {
                allTags.addAll(r.compatibleTags());
                allTags.addAll(r.incompatibleTags());
            }

            List<String> prefKeys = new ArrayList<>();
            prefKeys.add("enabled");
            for (StateDecl st : mod.states()) {
                stateNames.get(st.scope()).add(st.key());
                if (st.valueKind() == StateDecl.ValueKind.DOUBLE) doubleStates.get(st.scope()).add(st.key());
                if (st.scope() == StateDecl.Scope.PLAYER && st.ui() != null && !prefKeys.contains(st.key())) {
                    prefKeys.add(st.key());
                }
            }
            prefMap.put(mod.id(), IndexTable.of(prefKeys));

            for (AnchorDecl anc : mod.anchors()) {
                allAnchors.add(anc.key());
            }

            for (FoldRule r : mod.rules()) {
                FoldTrigger t = r.trigger();
                if (t instanceof FoldTrigger.Signal(String sk)) {
                    allSignals.add(sk);
                } else {
                    allTriggers.add(t.triggerKey());
                }
                for (PredicateNode p : r.predicates()) {
                    collectFromPredicate(p, bmBuilder, stateNames, allAnchors, allTags);
                }
                for (MutationNode m : r.mutations()) {
                    collectFromMutation(m, foldRegistry, stateNames, allAnchors, allSignals, allTags);
                }
            }
        }

        EnumMap<StateDecl.Scope, IndexTable> builtStates = new EnumMap<>(StateDecl.Scope.class);
        EnumMap<StateDecl.Scope, Set<String>> frozenDoubles = new EnumMap<>(StateDecl.Scope.class);
        for (StateDecl.Scope sc : StateDecl.Scope.values()) {
            builtStates.put(sc, IndexTable.of(new ArrayList<>(stateNames.get(sc))));
            frozenDoubles.put(sc, Set.copyOf(doubleStates.get(sc)));
        }

        return new SlotTables(
                statTable, bases, mins, maxs,
                IndexTable.of(resIds),
                IndexTable.of(new ArrayList<>(allTriggers)),
                IndexTable.of(new ArrayList<>(allSignals)),
                IndexTable.of(new ArrayList<>(allAnchors)),
                IndexTable.of(modKeys),
                Collections.unmodifiableMap(builtStates),
                Collections.unmodifiableMap(frozenDoubles),
                bmBuilder.build(),
                TagIndex.build(allTags),
                Collections.unmodifiableMap(prefMap)
        );
    }

    private static void collectFromPredicate(
            PredicateNode p,
            BitmaskRegistry.Builder bm,
            EnumMap<StateDecl.Scope, Set<String>> states,
            Set<String> anchors,
            List<HierarchicalTag> tags
    ) {
        switch (p) {
            case PredicateNode.BitmaskFact bf -> bm.register(bf);
            case PredicateNode.StateCompare sc -> states.get(sc.scope()).add(sc.stateKey());
            case PredicateNode.AnchorExists ae -> anchors.add(ae.anchorKey());
            case PredicateNode.EntityCheck ec when (ec.kind().equals("target_tag") || ec.kind().equals("actor_tag")) && !ec.arg().isEmpty() -> {
                try { tags.add(HierarchicalTag.of(ec.arg())); } catch (IllegalArgumentException ignored) {}
            }
            case PredicateNode.Not(PredicateNode inner) -> collectFromPredicate(inner, bm, states, anchors, tags);
            case PredicateNode.And(List<PredicateNode> ch) -> { for (PredicateNode c : ch) collectFromPredicate(c, bm, states, anchors, tags); }
            case PredicateNode.Or(List<PredicateNode> ch) -> { for (PredicateNode c : ch) collectFromPredicate(c, bm, states, anchors, tags); }
            default -> {}
        }
    }

    private static void collectFromMutation(
            MutationNode m,
            FoldRegistry foldRegistry,
            EnumMap<StateDecl.Scope, Set<String>> states,
            Set<String> anchors,
            Set<String> signals,
            List<HierarchicalTag> tags
    ) {
        if (m instanceof MutationNode.ViewMutation vm
                && vm.field() == MutationNode.ViewMutation.Field.ADD_TAG
                && !vm.value().isBlank()) {
            try { tags.add(HierarchicalTag.of(vm.value())); } catch (IllegalArgumentException ignored) {}
            return;
        }
        if (m instanceof FoldAction fa) {
            FoldActionType<FoldAction> type = foldRegistry.action(fa.actionTypeId());
            if (type != null) {
                type.collectSlots(fa, new FoldActionType.SlotCollector() {
                    @Override public void addState(StateDecl.Scope scope, String key) { states.get(scope).add(key); }
                    @Override public void addAnchor(String key) { anchors.add(key); }
                    @Override public void addSignal(String key) { signals.add(key); }
                    @Override public void addTag(String rawTag) {
                        if (rawTag != null && !rawTag.isBlank()) {
                            try { tags.add(HierarchicalTag.of(rawTag)); } catch (IllegalArgumentException ignored) {}
                        }
                    }
                });
            }
        }
    }

    public IndexTable stats() { return statSlots; }
    public double[] statBaseValues() { return statBaseValues; }
    public double[] statMinValues() { return statMinValues; }
    public double[] statMaxValues() { return statMaxValues; }
    public IndexTable resources() { return resourceSlots; }
    public IndexTable triggers() { return triggerSlots; }
    public IndexTable signals() { return signalSlots; }
    public IndexTable anchors() { return anchorSlots; }
    public IndexTable modules() { return moduleSlots; }
    public IndexTable states(StateDecl.Scope scope) { return stateSlotsByScope.getOrDefault(scope, IndexTable.EMPTY); }
    public boolean isStateDouble(StateDecl.Scope scope, String key) {
        return doubleStatesByScope.getOrDefault(scope, Set.of()).contains(key);
    }
    public TagIndex tags() { return tagIndex; }
    public IndexTable preferencesFor(WeaveKey moduleId) {
        return preferenceSlots.getOrDefault(moduleId, IndexTable.EMPTY);
    }

    // ---- AetherFoldCompiler.SlotLookup ----
    @Override public int triggerSlot(String triggerKey) { return triggerSlots.slotOf(triggerKey); }
    @Override public int triggerSlotCount() { return triggerSlots.size(); }
    @Override public int signalSlot(String signalKey) { return signalSlots.slotOf(signalKey); }
    @Override public int signalSlotCount() { return signalSlots.size(); }
    @Override public BitmaskRegistry bitmasks() { return bitmasks; }
}

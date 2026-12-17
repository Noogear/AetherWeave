package com.aether.weave.engine.compile;

import com.aether.math.bound.BoundNumber;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.slot.IndexTable;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.fold.FoldRule;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition;
import com.aether.weave.api.spi.StrandRuntime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Pre-computes dense slot tables, capability flags, and skill graph indices for {@link WeaveRegistrySnapshot}. */
final class SnapshotIndexBuilder {

    private static final XpSourceDefinition[] EMPTY_XP_SOURCES = new XpSourceDefinition[0];

    record ModuleBuckets(
            Map<WeaveKey, FoldModule> skills,
            Map<WeaveKey, FoldModule> runes,
            Map<WeaveKey, FoldModule> conduits,
            List<FoldModule> passiveCarriers
    ) {}

    record ResourceIndex(
            ResourceDefinition[] bySlot,
            BoundNumber<StrandRuntime.VarScope>[] maxFormulas,
            BoundNumber<StrandRuntime.VarScope>[] regenFormulas
    ) {}

    record DamageTypeIndex(
            CompiledDamageType[] bySlot,
            Map<String, Integer> slotById,
            int defaultSlot
    ) {}

    record CapabilityFlags(
            boolean usesIgnoreSpawner,
            boolean usesIgnorePlaced,
            boolean hasManagedBlocks,
            boolean usesCancelKnockback,
            boolean usesNegateFall
    ) {}

    record SkillGraphIndex(
            Map<WeaveKey, List<FoldModule>> skillsByDiscipline,
            Map<String, List<WeaveKey>> skillsByConflictGroup,
            Map<WeaveKey, List<WeaveKey>> dependentsBySkill,
            Map<WeaveKey, Set<WeaveKey>> symmetricConflictsBySkill
    ) {}

    private SnapshotIndexBuilder() {}

    static ModuleBuckets bucketModules(Collection<FoldModule> modules) {
        Map<WeaveKey, FoldModule> skMap = new LinkedHashMap<>();
        Map<WeaveKey, FoldModule> rnMap = new LinkedHashMap<>();
        Map<WeaveKey, FoldModule> cdMap = new LinkedHashMap<>();
        List<FoldModule> carriers = new ArrayList<>();
        for (FoldModule m : modules) {
            switch (m.attachment().kind()) {
                case SKILL -> skMap.put(m.id(), m);
                case RUNE -> rnMap.put(m.id(), m);
                case CONDUIT -> cdMap.put(m.id(), m);
                default -> carriers.add(m);
            }
        }
        return new ModuleBuckets(
                Collections.unmodifiableMap(skMap),
                Collections.unmodifiableMap(rnMap),
                Collections.unmodifiableMap(cdMap),
                List.copyOf(carriers));
    }

    @SuppressWarnings("unchecked")
    static ResourceIndex buildResourceIndex(Collection<ResourceDefinition> resources, SlotTables slots) {
        int resCount = slots.resources().size();
        ResourceDefinition[] bySlot = new ResourceDefinition[resCount];
        BoundNumber<StrandRuntime.VarScope>[] maxF = (BoundNumber<StrandRuntime.VarScope>[]) new BoundNumber[resCount];
        BoundNumber<StrandRuntime.VarScope>[] regenF = (BoundNumber<StrandRuntime.VarScope>[]) new BoundNumber[resCount];
        for (ResourceDefinition r : resources) {
            int slot = slots.resources().slotOf(r.id());
            if (slot < 0) continue;
            bySlot[slot] = r;
            maxF[slot] = FormulaBinder.bind(r.maxFormula(), 100.0, false, Map.of(), Map.of(), slots, IndexTable.EMPTY);
            regenF[slot] = FormulaBinder.bind(r.regenFormula(), 2.0, false, Map.of(), Map.of(), slots, IndexTable.EMPTY);
        }
        return new ResourceIndex(bySlot, maxF, regenF);
    }

    @SuppressWarnings("unchecked")
    static XpSourceDefinition[][] buildXpByTrigger(List<XpSourceDefinition> xpSources, SlotTables slots) {
        int trigCount = slots.triggers().size();
        List<XpSourceDefinition>[] buckets = new List[trigCount];
        for (XpSourceDefinition xs : xpSources) {
            int tSlot = slots.triggers().slotOf(xs.triggerEvent());
            if (tSlot < 0) continue;
            if (buckets[tSlot] == null) buckets[tSlot] = new ArrayList<>(4);
            buckets[tSlot].add(xs);
        }
        XpSourceDefinition[][] out = new XpSourceDefinition[trigCount][];
        for (int i = 0; i < trigCount; i++) {
            out[i] = buckets[i] == null ? EMPTY_XP_SOURCES : buckets[i].toArray(XpSourceDefinition[]::new);
        }
        return out;
    }

    static DamageTypeIndex buildDamageTypes(Collection<DamageTypeDefinition> defs, String defaultElementRaw, SlotTables slots) {
        String defElem = defaultElementRaw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (defElem.isEmpty()) defElem = "physical";
        List<CompiledDamageType> dtList = new ArrayList<>(defs.size() + 1);
        Map<String, Integer> dtSlotMap = new HashMap<>(Math.max(4, defs.size() * 2));
        for (DamageTypeDefinition dt : defs) {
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
        return new DamageTypeIndex(dtList.toArray(CompiledDamageType[]::new), Map.copyOf(dtSlotMap), defSlot);
    }

    static byte[] buildTriggerFlags(IndexTable triggers) {
        int count = triggers.size();
        byte[] flags = new byte[count];
        for (int i = 0; i < count; i++) {
            String key = triggers.keyAt(i);
            int f = 0;
            if ("drop_key".equals(key) || "swap_hand".equals(key) || "shift_swap_hand".equals(key)) {
                f |= WeaveRegistrySnapshot.TRIGGER_FLAG_BIND_INPUT | WeaveRegistrySnapshot.TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT;
            } else if ("right_click".equals(key) || "shift_right_click".equals(key)
                    || "left_click".equals(key) || "shift_left_click".equals(key)
                    || "double_sneak".equals(key)) {
                f |= WeaveRegistrySnapshot.TRIGGER_FLAG_EXCLUSIVE_ACTIVE_INPUT;
            }
            flags[i] = (byte) f;
        }
        return flags;
    }

    static CapabilityFlags scanCapabilities(List<XpSourceDefinition> xpSources, Collection<FoldModule> modules) {
        boolean ignoreSpawner = false, ignorePlaced = false, managedBlocks = false, cancelKnockback = false, negateFall = false;
        for (XpSourceDefinition xs : xpSources) {
            if (xs.antiAbuse().ignoreSpawner()) ignoreSpawner = true;
            if (xs.antiAbuse().ignorePlaced()) ignorePlaced = true;
        }
        for (FoldModule m : modules) {
            for (StateDecl st : m.states()) {
                if (st.scope() == StateDecl.Scope.BLOCK) managedBlocks = true;
            }
            for (FoldRule r : m.rules()) {
                if (r.gate().antiAbuse().ignoreSpawner()) ignoreSpawner = true;
                if (r.gate().antiAbuse().ignorePlaced()) ignorePlaced = true;
                for (MutationNode mut : r.mutations()) {
                    if (mut instanceof MutationNode.AtomicEffect ae) {
                        if ("cancel_knockback".equals(ae.effectId())) cancelKnockback = true;
                        if ("negate_fall".equals(ae.effectId())) negateFall = true;
                        if ("mark_block".equals(ae.effectId()) || "managed_block".equals(ae.effectId())) managedBlocks = true;
                    }
                }
            }
        }
        return new CapabilityFlags(ignoreSpawner, ignorePlaced, managedBlocks, cancelKnockback, negateFall);
    }

    static SkillGraphIndex buildSkillGraph(Collection<FoldModule> skills) {
        Map<WeaveKey, List<FoldModule>> byDisc = new LinkedHashMap<>();
        Map<String, List<WeaveKey>> byGroup = new LinkedHashMap<>();
        Map<WeaveKey, List<WeaveKey>> depMap = new LinkedHashMap<>();
        Map<WeaveKey, Set<WeaveKey>> confMap = new LinkedHashMap<>();
        for (FoldModule s : skills) {
            AttachmentSpec.Skill sk = s.asSkill();
            if (sk == null) continue;
            byDisc.computeIfAbsent(sk.disciplineId(), _ -> new ArrayList<>()).add(s);
            if (sk.graph().conflictGroup() != null && !sk.graph().conflictGroup().isBlank()) {
                byGroup.computeIfAbsent(sk.graph().conflictGroup(), _ -> new ArrayList<>()).add(s.id());
            }
            for (WeaveKey p : sk.graph().parents()) {
                depMap.computeIfAbsent(p, _ -> new ArrayList<>()).add(s.id());
            }
            for (WeaveKey r : sk.unlockGate().requiredSkills()) {
                List<WeaveKey> dl = depMap.computeIfAbsent(r, _ -> new ArrayList<>());
                if (!dl.contains(s.id())) dl.add(s.id());
            }
            for (WeaveKey c : sk.graph().conflicts()) {
                confMap.computeIfAbsent(s.id(), _ -> new LinkedHashSet<>()).add(c);
                confMap.computeIfAbsent(c, _ -> new LinkedHashSet<>()).add(s.id());
            }
        }
        Map<WeaveKey, List<FoldModule>> frozenByDisc = new LinkedHashMap<>();
        byDisc.forEach((k, v) -> frozenByDisc.put(k, List.copyOf(v)));
        Map<String, List<WeaveKey>> frozenByGroup = new LinkedHashMap<>();
        byGroup.forEach((k, v) -> frozenByGroup.put(k, List.copyOf(v)));
        Map<WeaveKey, List<WeaveKey>> frozenDeps = new LinkedHashMap<>();
        depMap.forEach((k, v) -> frozenDeps.put(k, List.copyOf(v)));
        Map<WeaveKey, Set<WeaveKey>> frozenConf = new LinkedHashMap<>();
        confMap.forEach((k, v) -> frozenConf.put(k, Set.copyOf(v)));
        return new SkillGraphIndex(
                Collections.unmodifiableMap(frozenByDisc),
                Collections.unmodifiableMap(frozenByGroup),
                Collections.unmodifiableMap(frozenDeps),
                Collections.unmodifiableMap(frozenConf));
    }
}

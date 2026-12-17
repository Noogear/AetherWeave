package com.aether.weave.plugin.studio;

import com.aether.action.meta.ParamSpec;
import com.aether.registry.StudioManifestHub;
import com.aether.weave.api.fold.FoldTrigger;
import com.aether.weave.api.fold.registry.FoldDeliveryType;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldTargetSelector;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.LoomModels.RuneTopology;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;

import java.util.*;

/**
 * Publishes AetherWeave's open-registry contract schema ({@link FoldRegistry} + {@link StrandRegistry})
 * and live workspace catalogs into the unified {@link StudioManifestHub}.
 */
public record WeaveStudioManifestContributor(
        FoldRegistry foldRegistry,
        StrandRegistry strandRegistry,
        WeaveRegistrySnapshot snapshot,
        WeaveMenuAndDialogHost ui
) implements StudioManifestHub.ManifestSectionContributor {

    @Override
    public void contribute(StudioManifestHub.ManifestBuilder builder) {
        builder.addUniqueStrings("dialogIds", ui.dialogIds());
        builder.addUniqueStrings("menuIds", ui.menuIds());
        builder.addUniqueStrings("dialogActions", ui.dialogActionIds());
        builder.putExtra("weave", describe(foldRegistry, strandRegistry, snapshot));
    }

    /**
     * Pure engine contract schema (zero workspace sample entities) exported offline to
     * {@code AetherStudio/src/generated/weaveSchema.json}.
     */
    public static Map<String, Object> describeEngineSchema(FoldRegistry foldRegistry, StrandRegistry strandRegistry) {
        var result = new LinkedHashMap<String, Object>();
        result.put("engineVersion", 3);
        var primitives = new LinkedHashMap<String, Object>();
        for (var category : Category.values()) {
            Map<String, Map<String, Object>> byId = new TreeMap<>();
            for (PrimitiveMetadata meta : strandRegistry.all(category)) {
                byId.put(meta.id(), primitive(meta));
            }
            if (category == Category.DELIVERY) {
                for (FoldDeliveryType del : foldRegistry.deliveries().values()) {
                    byId.computeIfAbsent(del.id(), _ -> foldDescriptor(del.id(), del.description()));
                }
            } else if (category == Category.TARGETER) {
                for (FoldTargetSelector sel : foldRegistry.targetSelectors().values()) {
                    byId.computeIfAbsent(sel.id(), _ -> foldDescriptor(sel.id(), sel.description()));
                }
            }
            primitives.put(category.name().toLowerCase(Locale.ROOT), List.copyOf(byId.values()));
        }
        result.put("primitives", primitives);
        result.put("disciplines", List.of());
        result.put("skills", List.of());
        result.put("modules", List.of());
        result.put("resources", List.of());
        result.put("stats", List.of());
        result.put("damageTypes", List.of());
        result.put("cues", List.of());
        result.put("lootPools", List.of());
        result.put("runes", List.of());
        result.put("conduits", List.of());
        result.put("augmentTopologies", names(RuneTopology.values()));
        result.put("budgetModes", names(BudgetMode.values()));
        result.put("carriers", List.of("SKILL", "RUNE", "CONDUIT", "ITEM", "ITEM_SET", "STATUS", "ENTITY", "GLOBAL"));

        var triggers = new LinkedHashMap<String, Object>();
        triggers.put("persistent", List.of("always", "tick", "charge", "toggle", "anchor", "signal"));
        triggers.put("input", FoldTrigger.builtinInputIds());
        triggers.put("reactive", FoldTrigger.builtinReactiveIds());
        triggers.put("lifecycle", FoldTrigger.builtinLifecycleIds());
        triggers.put("mapped", List.of());
        triggers.put("registered", strandRegistry.ids(Category.TRIGGER).stream().sorted().toList());
        result.put("triggers", triggers);

        // SSOT open-registry schemas consumed directly by AetherStudio forms, validators, and summaries
        result.put("metrics", foldRegistry.metricSchemas());
        result.put("entityChecks", foldRegistry.entityCheckSchemas());
        result.put("bitmaskFacts", foldRegistry.bitmaskFactSchemas());
        result.put("profilePreds", foldRegistry.profilePredSchemas());
        result.put("modifiers", foldRegistry.eventModifierSchemas());
        result.put("nativeMutations", foldRegistry.stepSchemaList());
        return result;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> describe(
            FoldRegistry foldRegistry,
            StrandRegistry strandRegistry,
            WeaveRegistrySnapshot snapshot
    ) {
        var result = describeEngineSchema(foldRegistry, strandRegistry);
        result.put("disciplines", keys(snapshot.disciplines()));
        result.put("skills", keys(snapshot.skills()));
        result.put("modules", keys(snapshot.modules()));
        result.put("resources", keys(snapshot.resources()));
        result.put("stats", keys(snapshot.stats()));
        result.put("damageTypes", keys(snapshot.damageTypes()));
        result.put("cues", keys(snapshot.strands().cues()));
        result.put("lootPools", keys(snapshot.lootPools()));
        result.put("runes", keys(snapshot.runes()));
        result.put("conduits", keys(snapshot.conduits()));
        var triggers = new LinkedHashMap<>((Map<String, Object>) result.get("triggers"));
        triggers.put("mapped", keys(snapshot.eventMappings()));
        result.put("triggers", triggers);
        return result;
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    private static List<String> keys(Map<?, ?> map) {
        return map.keySet().stream().map(Object::toString).sorted().toList();
    }

    private static Map<String, Object> primitive(PrimitiveMetadata metadata) {
        var item = new LinkedHashMap<String, Object>();
        item.put("id", metadata.id());
        item.put("description", metadata.description());
        item.put("params", metadata.params().stream().map(ParamSpec::toManifestMap).toList());
        if (metadata.shorthandParamKey() != null) item.put("shorthandParamKey", metadata.shorthandParamKey());
        return item;
    }

    private static Map<String, Object> foldDescriptor(String id, String description) {
        var item = new LinkedHashMap<String, Object>();
        item.put("id", id);
        item.put("description", description);
        item.put("params", List.of());
        return item;
    }
}

package com.aether.weave.plugin.studio;

import com.aether.trigger.meta.StudioManifestContributor;
import com.aether.trigger.meta.StudioManifestJson;
import com.aether.weave.api.model.BudgetMode;
import com.aether.weave.api.model.LoomModels.RuneTopology;
import com.aether.weave.api.model.ProgressionMode;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.ui.WeaveMenuAndDialogHost;

import java.util.*;

public record WeaveStudioManifestContributor(StrandRegistry registry, WeaveRegistrySnapshot snapshot,
                                              WeaveMenuAndDialogHost ui) implements StudioManifestContributor {
    @Override public void contribute(Builder builder) {
        builder.addDialogIds(ui.dialogIds());
        builder.addMenuIds(ui.menuIds());
        builder.addDialogActions(ui.dialogActionIds());
        builder.putExtra("weave", describe(registry, snapshot));
    }

    public static Map<String, Object> describe(StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        var result = new LinkedHashMap<String, Object>();
        var primitives = new LinkedHashMap<String, Object>();
        for (var category : Category.values()) {
            primitives.put(category.name().toLowerCase(Locale.ROOT), registry.all(category).stream()
                    .sorted(Comparator.comparing(PrimitiveMetadata::id))
                    .map(WeaveStudioManifestContributor::primitive).toList());
        }
        result.put("primitives", primitives);
        result.put("disciplines", keys(snapshot.disciplines()));
        result.put("skills", keys(snapshot.skills()));
        result.put("resources", keys(snapshot.resources()));
        result.put("stats", keys(snapshot.stats()));
        result.put("damageTypes", keys(snapshot.damageTypes()));
        result.put("cues", keys(snapshot.strands().cues()));
        result.put("lootPools", keys(snapshot.lootPools()));
        result.put("augments", keys(snapshot.augments()));
        result.put("conduits", keys(snapshot.conduits()));
        result.put("augmentTopologies", names(RuneTopology.values()));
        result.put("budgetModes", names(BudgetMode.values()));
        result.put("skillModes", names(ProgressionMode.values()));
        result.put("triggers", Map.of("persistent", List.of("passive", "tick", "charge", "toggle"),
                "input", TriggerSpec.builtinInputIds(), "reactive", TriggerSpec.builtinReactiveIds(),
                "lifecycle", TriggerSpec.builtinLifecycleIds(), "mapped", keys(snapshot.eventMappings()),
                "registered", registry.ids(Category.TRIGGER).stream().sorted().toList()));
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
        item.put("params", metadata.params().stream().map(StudioManifestJson::serializeParam).toList());
        if (metadata.shorthandParamKey() != null) item.put("shorthandParamKey", metadata.shorthandParamKey());
        return item;
    }
}

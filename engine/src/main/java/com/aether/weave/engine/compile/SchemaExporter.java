package com.aether.weave.engine.compile;

import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Dynamic JSON Schema exporter ({@code /weave schema}) generated directly from the active
 * {@link PrimitiveMetadata.StrandRegistry} and {@link WeaveRegistrySnapshot} with zero hardcoded tables.
 */
public final class SchemaExporter {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private SchemaExporter() {}

    public static List<Path> exportAll(
            Path schemaDir,
            PrimitiveMetadata.StrandRegistry registry,
            WeaveRegistrySnapshot snapshot
    ) throws IOException {
        Files.createDirectories(schemaDir);
        List<Path> written = new ArrayList<>();
        written.add(writeJson(schemaDir.resolve("skill.schema.json"), buildSkillSchema(registry, snapshot)));
        written.add(writeJson(schemaDir.resolve("discipline.schema.json"), buildDisciplineSchema()));
        written.add(writeJson(schemaDir.resolve("augment.schema.json"), buildAugmentSchema(registry)));
        written.add(writeJson(schemaDir.resolve("source.schema.json"), buildSourceSchema(registry, snapshot)));
        return written;
    }

    private static Map<String, Object> buildSkillSchema(PrimitiveMetadata.StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        root.put("title", "AetherWeave Skill Definition (YAML DSL v2)");
        root.put("type", "object");

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "string", "description", "Optional explicit namespaced ID (defaults to file path)"));
        props.put("tree", propEnum("Discipline tree ID", snapshot.disciplines().keySet().stream().map(Object::toString).toList()));
        props.put("extends", Map.of("oneOf", List.of(Map.of("type", "string"), Map.of("type", "array", "items", Map.of("type", "string")))));
        props.put("abstract", Map.of("type", "boolean"));
        props.put("name", Map.of("type", "string", "description", "MiniMessage display name or lang:<key>"));
        props.put("lore", Map.of("description", "Scalar string, list of lines, or { brief, detail }"));
        props.put("icon", Map.of("type", "string", "description", "Vanilla Material or CraftEngine custom item spec (craftengine:/ce:)"));
        props.put("max-level", Map.of("type", "integer", "minimum", 1));
        props.put("mode", propEnum("Progression mode (auto-inferred if omitted)", List.of("FIXED", "LEVELED", "TIERED", "MASTERY")));
        props.put("sockets", Map.of("oneOf", List.of(Map.of("type", "integer", "minimum", 0), Map.of("type", "string"))));
        props.put("capacity-cost", Map.of("type", "integer", "minimum", 0));
        props.put("priority", Map.of("type", "integer"));
        props.put("parents", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("conflicts", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("conflict-group", Map.of("type", "string"));
        props.put("vars", Map.of("type", "object", "description", "Single-source variables (formula, a~b range, or level table)"));
        props.put("tags", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("managed-blocks", Map.of("type", "object"));
        props.put("preferences", Map.of("type", "object"));
        props.put("milestones", Map.of("type", "object"));
        props.put("advancement", Map.of(
                "type", "object",
                "properties", Map.of(
                        "frame", propEnum("Advancement frame", List.of("AUTO", "TASK", "GOAL", "CHALLENGE")),
                        "hidden", Map.of("type", "boolean"),
                        "toast", Map.of("type", "boolean"),
                        "background", Map.of("type", "string")
                )
        ));

        Map<String, Object> behaviorSchema = buildBehaviorSchema(registry, snapshot);
        Set<String> triggers = new LinkedHashSet<>();
        triggers.add("passive");
        triggers.add("toggle");
        triggers.add("charge");
        triggers.add("tick");
        triggers.addAll(TriggerSpec.builtinReactiveIds());
        triggers.addAll(TriggerSpec.builtinInputIds());
        triggers.addAll(TriggerSpec.builtinLifecycleIds());
        triggers.addAll(snapshot.eventMappings().keySet());
        triggers.addAll(registry.ids(Category.TRIGGER));

        for (String t : triggers) {
            props.put("on-" + t.replace('_', '-'), behaviorSchema);
        }
        root.put("properties", props);
        root.put("patternProperties", Map.of("^on-.*$", behaviorSchema));
        return root;
    }

    private static Map<String, Object> buildBehaviorSchema(PrimitiveMetadata.StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        Map<String, Object> bProps = new LinkedHashMap<>();
        bProps.put("min-level", Map.of("type", "integer", "minimum", 1));
        bProps.put("max-level", Map.of("type", "integer", "minimum", 1));
        bProps.put("priority", Map.of("type", "integer"));
        bProps.put("max-chain-depth", Map.of("type", "integer", "minimum", 0));
        bProps.put("source-tag", Map.of("type", "string"));
        bProps.put("when", Map.of("description", "Condition expression list or named map"));
        bProps.put("cd", Map.of("description", "Duration (e.g. 4s) or { time, charges, group }"));
        bProps.put("cost", Map.of("type", "object", "description", "Resources: " + snapshot.resources().keySet()));
        bProps.put("modifiers", Map.of("type", "object"));
        bProps.put("delivery", propEnum("Delivery carrier", new ArrayList<>(registry.ids(Category.DELIVERY))));
        bProps.put("target", Map.of("description", "Shorthand or Map targeter. Known: " + registry.ids(Category.TARGETER)));
        bProps.put("do", Map.of("description", "Effect list or named map. Known effects: " + registry.ids(Category.EFFECT)));
        bProps.put("vfx", Map.of("description", "Cue list (sound, particle, ref). Known cues: " + registry.ids(Category.CUE)));
        bProps.put("module", propEnum("Tier 3 MechanicModule ID", registry.allModules().stream().map(m -> m.id().asString()).toList()));
        bProps.put("config", Map.of("type", "object"));
        bProps.put("on-start", Map.of("type", "object"));
        bProps.put("on-tick", Map.of("type", "object"));
        bProps.put("on-stop", Map.of("type", "object"));
        bProps.put("on-cancel", Map.of("type", "object"));
        return Map.of("type", "object", "properties", bProps);
    }

    private static Map<String, Object> buildDisciplineSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "string"));
        props.put("domain", Map.of("type", "string"));
        props.put("name", Map.of("type", "string"));
        props.put("lore", Map.of("description", "String, list, or { brief, detail }"));
        props.put("icon", Map.of("type", "string"));
        props.put("order", Map.of("type", "integer"));
        props.put("max-level", Map.of("type", "integer", "minimum", 1));
        props.put("xp-formula", Map.of("type", "string"));
        props.put("points-per-level", Map.of("type", "string"));
        props.put("budget-mode", propEnum("Progression budget mode", List.of("SKILL_POINTS", "CAPACITY", "HYBRID")));
        props.put("capacity-formula", Map.of("type", "string"));
        props.put("bossbar-color", propEnum("BossBar color", List.of("PINK", "BLUE", "RED", "GREEN", "YELLOW", "PURPLE", "WHITE")));
        props.put("advancement-background", Map.of("type", "string"));
        props.put("advancement-enabled", Map.of("type", "boolean"));
        props.put("enabled", Map.of("type", "boolean"));
        return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "title", "AetherWeave Discipline", "type", "object", "properties", props);
    }

    private static Map<String, Object> buildAugmentSchema(PrimitiveMetadata.StrandRegistry registry) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "string"));
        props.put("name", Map.of("type", "string"));
        props.put("lore", Map.of("description", "String or list"));
        props.put("icon", Map.of("type", "string"));
        props.put("compatible-tags", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("incompatible-tags", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("unique-group", Map.of("type", "string"));
        props.put("multipliers", Map.of("type", "object"));
        props.put("convert-damage-type", Map.of("type", "string"));
        props.put("append-effects", Map.of("description", "Known effects: " + registry.ids(Category.EFFECT)));
        props.put("vfx-append", Map.of("type", "array"));
        props.put("vfx-override", Map.of("type", "array"));
        return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "title", "AetherWeave Augment", "type", "object", "properties", props);
    }

    private static Map<String, Object> buildSourceSchema(PrimitiveMetadata.StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("discipline", propEnum("Target discipline", snapshot.disciplines().keySet().stream().map(Object::toString).toList()));
        props.put("progress-feedback", Map.of("type", "object"));
        props.put("default", Map.of("type", "object"));
        props.put("sources", Map.of("type", "object", "description", "Known triggers: " + registry.ids(Category.TRIGGER)));
        return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "title", "AetherWeave XP Sources", "type", "object", "properties", props);
    }

    private static Map<String, Object> propEnum(String desc, List<String> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "string");
        m.put("description", desc);
        if (!values.isEmpty()) m.put("enum", values);
        return m;
    }

    private static Path writeJson(Path file, Map<String, Object> data) throws IOException {
        Files.writeString(file, GSON.toJson(data), StandardCharsets.UTF_8);
        return file;
    }
}

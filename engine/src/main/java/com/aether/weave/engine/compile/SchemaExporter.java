package com.aether.weave.engine.compile;

import com.aether.weave.api.fold.FoldTrigger;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Dynamic JSON Schema exporter ({@code /weave schema}).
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
        written.add(writeJson(schemaDir.resolve("module.schema.json"), buildModuleSchema(registry, snapshot)));
        written.add(writeJson(schemaDir.resolve("discipline.schema.json"), buildDisciplineSchema()));
        written.add(writeJson(schemaDir.resolve("source.schema.json"), buildSourceSchema(registry, snapshot)));
        return written;
    }

    private static Map<String, Object> buildModuleSchema(PrimitiveMetadata.StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        Set<String> triggers = new LinkedHashSet<>();
        triggers.add("always");
        triggers.add("tick");
        triggers.addAll(FoldTrigger.builtinReactiveIds());
        triggers.addAll(FoldTrigger.builtinInputIds());
        triggers.addAll(FoldTrigger.builtinLifecycleIds());
        triggers.addAll(snapshot.eventMappings().keySet());
        triggers.addAll(registry.ids(Category.TRIGGER));

        Map<String, Object> ruleProps = new LinkedHashMap<>();
        ruleProps.put("id", Map.of("type", "string"));
        ruleProps.put("on", Map.of("type", "string", "description", "Trigger (always, tick(1s), slot_cast, attack, signal(key), anchor.spawn(k)...)", "examples", new ArrayList<>(triggers)));
        ruleProps.put("priority", Map.of("type", "integer"));
        ruleProps.put("when", Map.of("type", "array", "items", Map.of("type", "string")));
        ruleProps.put("cd", Map.of("description", "Cooldown formula or { time, charges, group }"));
        ruleProps.put("cost", Map.of("type", "object"));
        ruleProps.put("locked-preview", Map.of("type", "string"));
        ruleProps.put("do", Map.of("type", "array"));
        ruleProps.put("modifiers", Map.of("type", "object"));
        ruleProps.put("vfx", Map.of("type", "array"));

        Map<String, Object> modProps = new LinkedHashMap<>();
        modProps.put("id", Map.of("type", "string"));
        modProps.put("name", Map.of("type", "string"));
        modProps.put("icon", Map.of("type", "string"));
        modProps.put("lore", Map.of("description", "String, list, or { brief, detail }"));
        modProps.put("max-level", Map.of("type", "integer", "minimum", 1));
        modProps.put("tags", Map.of("type", "array", "items", Map.of("type", "string")));
        modProps.put("states", Map.of("type", "object"));
        modProps.put("anchors", Map.of("type", "object"));
        modProps.put("rules", Map.of("type", "array", "items", Map.of("type", "object", "properties", ruleProps)));

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        root.put("title", "AetherWeave Module Definition");
        root.put("type", "object");
        root.put("properties", modProps);
        return root;
    }

    private static Map<String, Object> buildDisciplineSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "string"));
        props.put("name", Map.of("type", "string"));
        props.put("icon", Map.of("type", "string"));
        props.put("max-level", Map.of("type", "integer", "minimum", 1));
        props.put("xp-formula", Map.of("type", "string"));
        return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "title", "AetherWeave Discipline", "type", "object", "properties", props);
    }

    private static Map<String, Object> buildSourceSchema(PrimitiveMetadata.StrandRegistry registry, WeaveRegistrySnapshot snapshot) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("discipline", Map.of("type", "string"));
        props.put("sources", Map.of("type", "object"));
        return Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "title", "AetherWeave XP Sources", "type", "object", "properties", props);
    }

    private static Path writeJson(Path file, Map<String, Object> data) throws IOException {
        Files.writeString(file, GSON.toJson(data), StandardCharsets.UTF_8);
        return file;
    }
}

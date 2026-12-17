package com.aether.weave.plugin.studio;

import com.aether.action.Action;
import com.aether.action.ActionKeys;
import com.aether.action.ActionRegistry;
import com.aether.action.ActionType;
import com.aether.registry.StudioManifestHub;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.CompiledEffect;
import com.aether.weave.engine.compile.SchemaExporter;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.plugin.content.FoldRegistryBootstrap;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class WeaveStudioManifestTest {

    @Test
    void staticActionsBindOnlyOnce() {
        var calls = new AtomicInteger();
        var actions = ActionRegistry.createDefault();
        actions.register(ActionType.state(ActionKeys.aether("probe"), payload -> {
            assertEquals("fixed", payload);
            calls.incrementAndGet();
            return Action.NOOP;
        }));
        var context = (CompileContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{CompileContext.class}, (_, method, args) -> switch (method.getName()) {
                    case "capability" -> actions;
                    case "text" -> BoundText.literal((String) args[0], null);
                    default -> throw new AssertionError(method);
                });
        ParamKey.actionLine("line").read(Map.of("line", "probe: fixed"), context);
        assertEquals(1, calls.get());
    }

    @Test
    void extensionShorthandBindsDeclaredKey() {
        var registry = new DefaultStrandRegistry();
        var distance = ParamKey.integer("distance", 0, 0, 100);
        registry.effect("custom").describe("test").params(distance).shorthand("distance").bind((node, ctx) -> {
            assertEquals(7, distance.read(node.params(), ctx));
            return CompiledEffect.NOOP;
        });
        var node = new EffectNode("", "custom", Map.of("value", 7), null, List.of(), List.of(), List.of());
        assertSame(CompiledEffect.NOOP, registry.effectCompiler("custom").compile(node, null));
    }

    @Test
    void exportRealDefaults(@TempDir Path temp) throws Exception {
        var foldRegistry = new FoldRegistry();
        var registry = new DefaultStrandRegistry();
        FoldRegistryBootstrap.registerPaperDefaults(foldRegistry, registry);

        var result = new WeaveCompiler(registry, foldRegistry).compile(Path.of("../content/src/main/resources/defaults"));
        assertTrue(result.isSuccess(), () -> result.diagnostics().formatAll());
        assertFalse(result.snapshot().skills().isEmpty());

        var json = StudioManifestHub.toJson(WeaveStudioManifestContributor.describe(foldRegistry, registry, result.snapshot()));
        var root = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(3, root.get("engineVersion").getAsInt());

        var primitives = root.getAsJsonObject("primitives");
        assertEquals(16, primitives.getAsJsonArray("module").size());
        assertTrue(root.getAsJsonArray("carriers").size() >= 6);
        assertTrue(root.getAsJsonObject("triggers").has("persistent"));

        for (var category : Category.values()) {
            for (var meta : registry.all(category)) {
                assertEquals(meta.params().size(), meta.params().stream().map(p -> p.key()).distinct().count(), meta.id());
                boolean noParams = switch (category) {
                    case TRIGGER, COST -> true;
                    case CONDITION -> meta.shorthandParamKey() == null;
                    case DELIVERY -> meta.id().equals("instant");
                    case TARGETER -> Set.of("self", "attacker", "event_block", "hooked_entity", "killer", "victim").contains(meta.id());
                    case EFFECT -> Set.of("cancel", "auto_smelt", "drop_to_inventory", "evoker_fangs", "lightning",
                            "place_from_inventory", "preserve_exp", "replant", "silk_spawner", "smart_tool_swap",
                            "swap_health", "teleport_top", "unmark_block").contains(meta.id());
                    default -> false;
                };
                if (!noParams) assertFalse(meta.params().isEmpty(), meta.id());
            }
        }

        // Open Fold registries expose native deliveries, custom targeters, absorption_damage, and trigger_skill
        Set<String> deliveryIds = primitives.getAsJsonArray("delivery").asList().stream()
                .map(el -> el.getAsJsonObject().get("id").getAsString()).collect(Collectors.toSet());
        assertTrue(deliveryIds.containsAll(Set.of("instant", "projectile", "zone", "beam")));

        Set<String> targeterIds = primitives.getAsJsonArray("targeter").asList().stream()
                .map(el -> el.getAsJsonObject().get("id").getAsString()).collect(Collectors.toSet());
        assertTrue(targeterIds.containsAll(Set.of("self", "victim", "attacker", "vein", "column_up", "ground_sphere")));

        assertNotNull(foldRegistry.action("damage"));
        assertNotNull(foldRegistry.action("trigger_skill"));
        assertNotNull(foldRegistry.eventModifier("absorption_damage"));

        var schemas = SchemaExporter.exportAll(temp, registry, result.snapshot());
        assertEquals(3, schemas.size());
        for (var path : schemas) assertTrue(JsonParser.parseString(Files.readString(path)).isJsonObject());

        var borrowed = result.snapshot().skills().get(com.aether.weave.api.WeaveKey.parse("chronos:borrowed_time"));
        assertNotNull(borrowed);
        assertFalse(borrowed.rules().isEmpty());
        assertTrue(root.getAsJsonArray("metrics").size() >= 20);
        assertTrue(root.getAsJsonArray("entityChecks").size() >= 10);
        assertTrue(root.getAsJsonArray("bitmaskFacts").size() >= 20);
        assertTrue(root.getAsJsonArray("modifiers").size() >= 15);
        assertTrue(root.getAsJsonArray("nativeMutations").size() >= 36);

        String export = System.getenv("WEAVE_STUDIO_CATALOG");
        if (export != null) Files.writeString(Path.of(export), json);
    }

    @Test
    void generatedStudioSchemaIsInSync() throws Exception {
        Path generated = Path.of("../../AetherStudio/src/generated/weaveSchema.json").toAbsolutePath().normalize();
        if (!Files.exists(generated)) return;
        String expected = StudioSchemaExportMain.renderSchemaJson().replace("\r\n", "\n");
        String actual = Files.readString(generated).replace("\r\n", "\n");
        assertEquals(expected, actual,
                "AetherStudio/src/generated/weaveSchema.json is out of sync! Run `:plugin:exportStudioSchema`.");
    }
}

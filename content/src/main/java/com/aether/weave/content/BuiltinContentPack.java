package com.aether.weave.content;

import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.WeaveContentPack;

import com.aether.weave.content.modules.AdvancedMechanicModules;
import com.aether.weave.content.modules.CoreMechanicModules;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Built-in dogfood content pack depending strictly on {@code :api}.
 * Registers metadata for every core DSL v2 primitive and exposes bundled default YAML resources.
 */
public final class BuiltinContentPack implements WeaveContentPack {

    public static final String PACK_ID = "aetherweave:core";

    private volatile List<String> cachedResources;

    @Override
    public String packId() {
        return PACK_ID;
    }

    /** Dynamically reads the Gradle-generated {@code defaults/manifest.txt} — zero hardcoded file lists. */
    @Override
    public List<String> defaultYamlResources() {
        List<String> cached = this.cachedResources;
        if (cached != null) return cached;
        List<String> out = new ArrayList<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("defaults/manifest.txt")) {
            if (in != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("#")) out.add(trimmed);
                    }
                }
            }
        } catch (IOException ignored) {
        }
        List<String> frozen = List.copyOf(out);
        this.cachedResources = frozen;
        return frozen;
    }

    @Override
    public void registerPrimitives(StrandRegistry registry) {
        // Triggers
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "passive", "Event-driven permanent state diff", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "toggle", "3-phase toggle aura (on-start/on-tick/on-stop)", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "charge", "3-phase charge skill with ActionBar meter", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "tick", "Periodic pulse coordinated by OwnerPulseCoordinator", false));
        for (String id : TriggerSpec.builtinReactiveIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Reactive trigger: " + id, false));
        }
        for (String id : TriggerSpec.builtinInputIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Active input gesture: " + id, false));
        }
        for (String id : TriggerSpec.builtinLifecycleIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Lifecycle trigger: " + id, false));
        }

        // Passive attributes are applied by CompiledPlayerWeave. Executable primitives
        // register their own contracts alongside their compilers in the host.
        registry.register(PrimitiveMetadata.of(Category.EFFECT, "attribute", "Native entity attribute", null,
                ParamKey.string("id", "").required(), ParamKey.formula("add", 0),
                ParamKey.formula("multiply", 1), ParamKey.formula("scalar", 0)));
        registry.register(PrimitiveMetadata.of(Category.CUE, "particle", "Particle", "type",
                ParamKey.particle("type"), ParamKey.formula("points", 8).alias("count"), ParamKey.string("shape", "point"),
                ParamKey.formula("radius", 1.2), ParamKey.formula("speed", 0.02).advanced(),
                ParamKey.formula("height", 2.2).advanced(), ParamKey.formula("spread", 0.25).advanced(),
                ParamKey.string("material", "").advanced(), ParamKey.string("color", "").advanced()));
        registry.register(PrimitiveMetadata.of(Category.CUE, "sound", "Sound", "value",
                ParamKey.sound("value").alias("id"), ParamKey.formula("volume", 0.8, 0, 4), ParamKey.formula("pitch", 1, 0.5, 2)));
        registry.register(PrimitiveMetadata.of(Category.CUE, "ref", "Reusable cue", "value", ParamKey.cue("value")));
        registry.register(PrimitiveMetadata.of(Category.CUE, "actionbar", "Action bar", "value", ParamKey.text("value", "")));
        registry.register(PrimitiveMetadata.of(Category.CUE, "title", "Title", "title",
                ParamKey.text("title", ""), ParamKey.text("subtitle", ""),
                ParamKey.millis("fade-in", 200).advanced(), ParamKey.millis("stay", 1600).advanced(),
                ParamKey.millis("fade-out", 300).advanced()));

        // Tier 3 stateful MechanicModule kernels (registered via public SPI)
        CoreMechanicModules.registerAll(registry);
        AdvancedMechanicModules.registerAll(registry);
    }
}

package com.aether.weave.content;

import com.aether.weave.api.fold.FoldTrigger;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.PrimitiveMetadata.WeaveContentPack;

import com.aether.weave.content.modules.BuilderMechanicModules;
import com.aether.weave.content.modules.CoreMechanicModules;
import com.aether.weave.content.modules.NecroMovementModules;
import com.aether.weave.content.modules.ProjectileCombatModules;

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
 * Registers metadata for built-in weave primitives and exposes bundled default YAML resources.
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
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "always", "Declarative static/reactive view & aura (0 tick cost)", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "toggle", "Toggleable active stance/aura", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "charge", "Hold-to-charge active skill with ActionBar meter", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "tick", "Gate-driven periodic pulse (0 idle tick cost)", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "anchor", "Named spatial-temporal anchor lifecycle hook", false));
        registry.register(PrimitiveMetadata.simple(Category.TRIGGER, "signal", "Typed cross-rule/cross-module signal bus trigger", false));
        for (String id : FoldTrigger.builtinReactiveIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Reactive trigger: " + id, false));
        }
        for (String id : FoldTrigger.builtinInputIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Active input gesture: " + id, false));
        }
        for (String id : FoldTrigger.builtinLifecycleIds()) {
            registry.register(PrimitiveMetadata.simple(Category.TRIGGER, id, "Lifecycle trigger: " + id, false));
        }

        // Cue primitives and Tier-3 stateful MechanicModule kernels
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
        BuilderMechanicModules.registerAll(registry);
        ProjectileCombatModules.registerAll(registry);
        NecroMovementModules.registerAll(registry);
    }
}

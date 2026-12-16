package com.aether.weave.plugin.runtime;

import com.aether.action.ActionKeys;
import com.aether.action.ActionType;
import com.aether.action.meta.ParamSpec;
import com.aether.advancement.AdvancementService;
import com.aether.objective.SampleResult;
import com.aether.trigger.TriggerService;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.bus.TriggerBus;
import com.aether.trigger.meta.TriggerType;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave.BoundBehavior;
import com.aether.weave.plugin.AetherWeavePlugin;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class WeaveAdvancementSignals {
    private static final String CAST = "weave:skill_cast";
    private static final String LEVEL = "weave:skill_level";
    private static final String RESONANCE = "weave:resonance_activate";
    private static final String FORGE = "weave:rune_forge";
    private static final String RUNES = "weave:owned_runes";

    private final AetherWeavePlugin plugin;
    private final @Nullable AdvancementService engine;
    private final TriggerBus bus;
    private final AetherScheduler scheduler;

    public WeaveAdvancementSignals(AetherWeavePlugin plugin, @Nullable AdvancementService engine, WeavePlayerManager players) {
        this.plugin = plugin;
        this.engine = engine;
        scheduler = plugin.scheduler();
        var triggers = TriggerService.sharedOrLocal(plugin);
        bus = triggers.bus();
        var channels = bus.registrar(plugin);
        channels.register(TriggerType.builder(CAST, "weave")
                .owner("aetherweave").modes(TriggerType.MODE_INCREMENTAL)
                .facts(Map.of("skill", "string", "aspect", "string", "tier", "number")).build());
        channels.register(TriggerType.builder(LEVEL, "weave")
                .owner("aetherweave").modes(TriggerType.MODE_ALL)
                .extra(ParamSpec.string("skill", false))
                .facts(Map.of("skill", "string", "aspect", "string", "level", "number")).build());
        channels.register(TriggerType.builder(RESONANCE, "weave")
                .owner("aetherweave").modes(TriggerType.MODE_INCREMENTAL)
                .facts(Map.of("resonance", "string", "count", "number")).build());
        channels.register(TriggerType.builder(FORGE, "weave")
                .owner("aetherweave").modes(TriggerType.MODE_INCREMENTAL)
                .facts(Map.of("rune", "string", "tier", "string")).build());
        channels.register(TriggerType.builder(RUNES, "weave")
                .owner("aetherweave").modes(TriggerType.MODE_ALL)
                .facts(Map.of("count", "number")).build());
        var registry = triggers.actions().registry();
        var hub = AetherServiceHub.forPlugin(plugin);
        hub.track(plugin, registry.register(ActionType.reward(ActionKeys.of("aetherweave", "weave_rune"), raw -> {
            var id = WeaveKey.tryParse(raw, WeaveKey.DEFAULT_NAMESPACE);
            if (id == null) throw new IllegalArgumentException("Invalid rune reward: " + raw);
            return (com.aether.action.delivery.ItemReward) ctx -> {
                var stack = plugin.runeItems().createTileItem(plugin.snapshot(), id, 1);
                if (stack == null) throw new IllegalArgumentException("Unknown rune reward: " + id);
                return stack;
            };
        }, ParamSpec.string("rune", true))));
        hub.track(plugin, registry.register(ActionType.reward(ActionKeys.of("aetherweave", "weave_dust"), raw -> {
            int amount = Integer.parseInt(raw);
            if (amount <= 0) throw new IllegalArgumentException("Invalid loom dust reward");
            return ctx -> {
                var session = ctx.player() == null ? null : players.session(ctx.player().getUniqueId());
                if (session == null) return com.aether.action.ActionResult.fail("WEAVE_NOT_LOADED", null);
                session.state().addLoomDust(amount);
                players.markDirtyAndRefresh(ctx.player().getUniqueId(), com.aether.weave.engine.runtime.ProfileState.DIRTY_PLAYER);
                return com.aether.action.ActionResult.CONTINUE;
            };
        }, ParamSpec.integer("amount", true, 10, 1.0, 100000.0))));
        if (engine == null) return;
        hub.track(plugin, engine.messages().mountNamespace("weave", plugin.messages()));
        engine.objectives().registerStateful(plugin, LEVEL, (player, params) -> {
            var session = players.session(player.getUniqueId());
            if (session == null) return null;
            var view = session.viewSnapshot();
            String skillFilter = Objects.toString(params.get("skill"), "");
            var skillId = WeaveKey.tryParse(skillFilter, WeaveKey.DEFAULT_NAMESPACE);
            SkillProgress progress = skillFilter.isBlank()
                    ? view.skills().values().stream().max(java.util.Comparator.comparingInt(SkillProgress::learnedLevel)).orElse(null)
                    : skillId == null ? null : view.skills().get(skillId);
            if (progress == null) return null;
            var skill = plugin.snapshot().skill(progress.skillId());
            return skill == null ? null : new SampleResult(progress.learnedLevel(), skillFacts(skill, progress.learnedLevel(), "level"));
        });
        engine.objectives().registerStateful(plugin, RUNES, (player, params) -> {
            var session = players.session(player.getUniqueId());
            if (session == null) return null;
            int count = session.viewSnapshot().runes().size();
            return new SampleResult(count, Map.of("count", Integer.toString(count)));
        });
    }

    public void reload() {
        if (engine == null) return;
        var root = plugin.getDataPath().resolve("advancements");
        var file = root.resolve("tabs/weave_loom_journey.yml");
        try {
            if (Files.notExists(file)) {
                Files.createDirectories(file.getParent());
                try (var input = plugin.getResource("defaults/advancements/weave_loom_journey.yml")) {
                    if (input == null) throw new java.io.IOException("Missing default Weave advancement pack");
                    Files.copy(input, file);
                }
            }
            var loader = new DeclarativeAdvancementLoader(engine.triggers().actions().registry());
            var settings = engine.settings();
            engine.registerPack(plugin, "aetherweave", loader.directory(root, "aetherweave", settings), settings);
        } catch (Exception error) {
            plugin.getSLF4JLogger().warn("Weave advancement pack was rejected", error);
        }
    }

    public void scan(Player player) { if (engine != null) engine.scan(player); }

    public boolean tracksCasts() { return bus.demand(CAST) != 0; }

    public void cast(Player player, BoundBehavior behavior) {
        if (!tracksCasts()) return;
        scheduler.runForEntity(player, () -> bus.publish(CAST, player,
                skillFacts(behavior.skill(), behavior.activeLevel(), "tier"), 1), null);
    }

    public void level(Player player, SkillDefinition skill, int level) {
        if (bus.demand(LEVEL) > 0) bus.publish(LEVEL, player, skillFacts(skill, level, "level"), 1);
    }

    private static Map<String, String> skillFacts(SkillDefinition skill, int value, String key) {
        return Map.of("skill", skill.id().asString(), "aspect", skill.disciplineId().asString(), key, Integer.toString(value));
    }

    public void resonance(Player player, WeaveKey resonance) {
        if (bus.demand(RESONANCE) > 0) bus.publish(RESONANCE, player,
                Map.of("resonance", resonance.asString(), "count", "1"), 1);
    }

    public void forge(Player player, WeaveRegistrySnapshot snapshot, WeaveKey rune) {
        if (bus.demand(FORGE) == 0) return;
        var augment = snapshot.augment(rune);
        var conduit = augment == null ? snapshot.conduit(rune) : null;
        String tier = augment != null ? augment.rarity().name() : conduit != null ? conduit.rarity().name() : "";
        bus.publish(FORGE, player, Map.of("rune", rune.asString(), "tier", tier.toLowerCase(java.util.Locale.ROOT)), 1);
    }

    public void runes(Player player, int count) {
        if (bus.demand(RUNES) > 0) bus.publish(RUNES, player, Map.of("count", Integer.toString(count)), 1);
    }
}

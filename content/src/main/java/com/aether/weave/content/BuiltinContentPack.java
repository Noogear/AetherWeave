package com.aether.weave.content;

import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.ParamSchema;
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

        // Conditions
        for (String c : List.of(
                "chance", "has_tag", "target.has_tag", "event.has_tag", "tag_stacks", "state",
                "holding", "wearing", "standing_on", "pref", "in_water", "in_lava", "on_ladder",
                "on_ground", "in_air", "falling", "is_riding", "blocking", "sliding",
                "empty_hand", "dual_wielding", "in_nether", "in_end", "target_burning", "target_boss",
                "sneaking", "sprinting", "flying", "in_combat", "is_night", "is_raining", "in_rain", "in_water_or_rain",
                "in_biome", "block", "pvp_allowed", "perm", "world", "advancement",
                "clicked_air", "projectile_hit_block", "item_is_armor", "has_absorption", "has_hooked_entity",
                "has_target", "hit_entity", "projectile_is_arrow", "holding_cursed"
        )) {
            registry.register(PrimitiveMetadata.simple(Category.CONDITION, c, "Condition predicate: " + c, true));
        }

        // Deliveries
        registry.register(PrimitiveMetadata.simple(Category.DELIVERY, "instant", "Immediate target resolution", true));
        registry.register(PrimitiveMetadata.simple(Category.DELIVERY, "projectile", "Lightweight virtual or native projectile", false));
        registry.register(PrimitiveMetadata.simple(Category.DELIVERY, "zone", "Region-scheduled persistent area zone", false));
        registry.register(PrimitiveMetadata.simple(Category.DELIVERY, "beam", "Piercing raycast beam", false));

        // Targeters
        for (String t : List.of(
                "self", "victim", "attacker", "killer", "hooked_entity", "sphere", "ground_sphere", "cone",
                "raycast", "chain", "event_block", "vein", "box", "column_up", "column_down"
        )) {
            registry.register(PrimitiveMetadata.simple(Category.TARGETER, t, "Targeter: " + t, true));
        }

        // Modifiers
        for (String m : List.of(
                "damage", "item_damage", "food", "exp", "potion_duration",
                "anvil_cost", "anvil_max_cost", "anvil_material_repair", "absorption_damage",
                "lapis_refund", "enchant_level", "cancel", "prevent_death"
        )) {
            registry.register(PrimitiveMetadata.simple(Category.MODIFIER, m, "Event value modifier: " + m, true));
        }

        // Effects (including all 6 stress-test DSL micro-patches; zero recipe/storage/minion/pet overlap)
        registry.register(new PrimitiveMetadata("attribute", Category.EFFECT, "Modify MC 26.3 native entity attribute",
                Map.of("id", ParamSchema.of("string", "Attribute key", true),
                        "add", ParamSchema.of("string", "Additive formula", false),
                        "multiply", ParamSchema.of("string", "Multiplicative scalar formula", false)), false));
        registry.register(new PrimitiveMetadata("stat", Category.EFFECT, "Modify custom AetherWeave stat",
                Map.of("id", ParamSchema.of("string", "Stat key from stats.yml", true),
                        "add", ParamSchema.of("string", "Flat bonus formula", false),
                        "add-percent", ParamSchema.of("string", "Percent bonus formula", false)), false));
        registry.register(new PrimitiveMetadata("damage", Category.EFFECT, "Deal typed damage through DamagePipeline",
                Map.of("amount", ParamSchema.of("string", "Damage formula", true),
                        "element", ParamSchema.enumOf("Damage element", false, "physical", "magic", "fire", "frost", "lightning", "poison", "void", "true"),
                        "source-tag", ParamSchema.of("string", "Re-entrancy source tag", false)), true));
        for (String e : List.of(
                "eve_stat", "tag", "potion", "extend_potions", "status", "allow_flight",
                "heal", "shield", "knockback", "pull", "velocity", "blink",
                "swap_locations", "swap_health", "lifesteal", "negate_fall", "sonic_boom",
                "evoker_fangs", "preserve_exp",
                "break_blocks", "temp_block", "replace_blocks_temp", "place_from_inventory", "replant", "bonemeal",
                "auto_smelt", "roll_loot", "lightning", "ignite", "totem",
                "teleport_top", "drop_to_inventory", "silk_spawner", "mark_block", "unmark_block",
                "open_station", "packet_glow", "scan_blocks_glow", "history_rewind", "locate_structure",
                "bounce_velocity", "deflect_projectiles", "smart_tool_swap", "disarm",
                "spread_tag", "record_corpse", "spawn_blood_globe", "place_snare",
                "repair_inventory", "repair_mending", "share_xp_all", "redirect_ally_damage", "launch_projectile",
                "absorb_with_resource", "boost_projectile_by_resource", "retrieve_arrow", "damage_armor",
                "give_exp", "cancel_knockback", "scale_hook_velocity", "scale_cloud_duration",
                "extend_splash_by_allies", "pause_resource_regen",
                "cleanse_curses", "morph", "pin_to_wall",
                "cleanse_debuffs", "feed",
                "inc_counter", "grant_milestone", "grant_xp", "hud_timer", "clear_hud",
                "delay", "repeat", "if", "any_of", "state", "trigger_skill", "action"
        )) {
            registry.register(PrimitiveMetadata.simple(Category.EFFECT, e, "Effect primitive: " + e, true));
        }

        // Cues
        registry.register(PrimitiveMetadata.simple(Category.CUE, "particle", "Packet particle cue (supports material: ground-below)", false));
        registry.register(PrimitiveMetadata.simple(Category.CUE, "sound", "Sound cue or multi-sound chord array (supports formula pitch)", true));
        registry.register(PrimitiveMetadata.simple(Category.CUE, "ref", "Reference reusable cue from strands/", true));
        registry.register(PrimitiveMetadata.simple(Category.CUE, "actionbar", "Priority ActionBar hint", true));
        registry.register(PrimitiveMetadata.simple(Category.CUE, "title", "Title/subtitle visual cue", false));

        // Tier 3 stateful MechanicModule kernels (registered via public SPI)
        CoreMechanicModules.registerAll(registry);
        AdvancedMechanicModules.registerAll(registry);
    }
}

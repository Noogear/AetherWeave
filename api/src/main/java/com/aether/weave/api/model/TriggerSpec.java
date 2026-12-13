package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Axis 1 open trigger specification (6 first-class trigger families + charge).
 * Uses open string identifiers so {@code event-mapping.yml} and Addons never require core edits.
 */
public sealed interface TriggerSpec permits
        TriggerSpec.PassiveState,
        TriggerSpec.Reactive,
        TriggerSpec.ActiveInput,
        TriggerSpec.Charge,
        TriggerSpec.Toggle,
        TriggerSpec.Periodic,
        TriggerSpec.Lifecycle {

    /** Canonical trigger key used for dispatch indexing (e.g. {@code melee_attack}, {@code swap_hand}). */
    String triggerKey();

    @Nullable String label();

    record PassiveState(@Nullable String label) implements TriggerSpec {
        @Override public String triggerKey() { return "passive"; }
    }

    record Reactive(String eventId, @Nullable String label) implements TriggerSpec {
        @Override public String triggerKey() { return eventId; }
    }

    record ActiveInput(
            String inputId,
            @Nullable String readyTargetEvent,
            long readyWindowTicks,
            @Nullable String label
    ) implements TriggerSpec {
        public boolean isTwoStageReady() {
            return readyTargetEvent != null && !readyTargetEvent.isBlank();
        }
        @Override public String triggerKey() { return inputId; }
    }

    record Charge(
            String inputId,
            long maxChargeTicks,
            long tickIntervalTicks,
            @Nullable String label
    ) implements TriggerSpec {
        @Override public String triggerKey() { return "charge:" + inputId; }
    }

    record Toggle(
            String gestureId,
            long intervalTicks,
            Map<String, String> reserveResources,
            @Nullable String label
    ) implements TriggerSpec {
        public Toggle {
            reserveResources = reserveResources != null ? Map.copyOf(reserveResources) : Map.of();
        }
        @Override public String triggerKey() { return gestureId; }
    }

    record Periodic(long intervalTicks, @Nullable String label) implements TriggerSpec {
        @Override public String triggerKey() { return "tick"; }
    }

    record Lifecycle(String phaseId, @Nullable String label) implements TriggerSpec {
        @Override public String triggerKey() { return "lifecycle:" + phaseId; }
    }

    static List<String> builtinReactiveIds() {
        return List.of(
                "attack", "melee_attack", "damaged", "ally_damaged", "kill", "death", "entity_death_near",
                "crit", "parry", "dodge", "death_prevent",
                "shoot_bow", "projectile_launch", "projectile_hit", "skill_cast",
                "block_break", "block_damage", "block_place", "interact", "interact_entity",
                "fish", "fish_reel_entity", "harvest", "compost", "exp_change",
                "skill_xp_gain", "item_damage", "food_change",
                "drink_potion", "potion_splash", "lingering_splash",
                "enchant", "enchant_prepare", "anvil", "anvil_take", "grindstone", "grindstone_take",
                "move", "jump", "sneak", "unsneak", "fall_land"
        );
    }

    static List<String> builtinInputIds() {
        return List.of(
                "right_click", "shift_right_click", "left_click", "shift_left_click",
                "swap_hand", "shift_swap_hand", "double_sneak", "midair_jump", "drop_key", "slot_cast"
        );
    }

    static List<String> builtinLifecycleIds() {
        return List.of("learn", "upgrade", "unlearn", "equip", "unequip", "respawn");
    }
}

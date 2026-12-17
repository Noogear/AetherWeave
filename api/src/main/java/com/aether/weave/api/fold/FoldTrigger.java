package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Unified trigger specification for {@link FoldRule}.
 * Strictly separates declarative {@link Always} views/auras from gate-driven {@link Tick} pulses,
 * reactive events, active inputs, anchor lifecycles, and typed internal {@link Signal}s.
 */
public sealed interface FoldTrigger permits
        FoldTrigger.Always,
        FoldTrigger.Tick,
        FoldTrigger.Event,
        FoldTrigger.ActiveInput,
        FoldTrigger.Charge,
        FoldTrigger.Toggle,
        FoldTrigger.AnchorEvent,
        FoldTrigger.Signal,
        FoldTrigger.Lifecycle {

    /** Canonical trigger dispatch key mapped to dense {@code int} slots in {@code SlotTables}. */
    String triggerKey();

    /** Declarative display views & reactive stat/attribute auras (never polled on tick). */
    record Always() implements FoldTrigger {
        public static final Always INSTANCE = new Always();
        @Override public String triggerKey() { return "always"; }
    }

    /** Periodic pulse effect; automatically paused (0 tick cost) while its T2/trackable-T3 guards are false. */
    record Tick(long intervalTicks) implements FoldTrigger {
        public Tick { intervalTicks = Math.max(1L, intervalTicks); }
        @Override public String triggerKey() { return "tick"; }
    }

    /** Reactive game/combat/world event (e.g. attack, melee_attack, damaged, kill, block_break, harvest, anvil). */
    record Event(String eventId) implements FoldTrigger {
        public Event { eventId = normalize(eventId); }
        @Override public String triggerKey() { return eventId; }
    }

    /** Player active cast input (slot_cast, right_click, shift_right_click, swap_hand, double_sneak, etc.). */
    record ActiveInput(
            String inputId,
            @Nullable String readyTargetEvent,
            long readyWindowTicks
    ) implements FoldTrigger {
        public ActiveInput {
            inputId = normalize(inputId);
            readyTargetEvent = (readyTargetEvent == null || readyTargetEvent.isBlank()) ? null : normalize(readyTargetEvent);
            readyWindowTicks = Math.max(0L, readyWindowTicks);
        }

        public boolean isTwoStageReady() {
            return readyTargetEvent != null;
        }

        @Override public String triggerKey() { return inputId; }
    }

    /** Hold-to-charge active input. */
    record Charge(String inputId, long maxChargeTicks, long tickIntervalTicks) implements FoldTrigger {
        public Charge {
            inputId = normalize(inputId);
            maxChargeTicks = Math.max(1L, maxChargeTicks);
            tickIntervalTicks = Math.max(1L, tickIntervalTicks);
        }
        @Override public String triggerKey() { return "charge:" + inputId; }
    }

    /** Toggleable active stance/aura with optional resource reservation. */
    record Toggle(String gestureId, long intervalTicks, Map<String, String> reserveResources) implements FoldTrigger {
        public Toggle {
            gestureId = normalize(gestureId);
            intervalTicks = Math.max(1L, intervalTicks);
            reserveResources = reserveResources != null ? Map.copyOf(reserveResources) : Map.of();
        }
        @Override public String triggerKey() { return gestureId; }
    }

    /** Named anchor lifecycle hook (dormant / 0 cost when no anchor of that key exists). */
    record AnchorEvent(String anchorKey, Phase phase, long tickIntervalTicks) implements FoldTrigger {
        public enum Phase { SPAWN, TICK, EXPIRE, CLEAR }

        public AnchorEvent {
            anchorKey = normalize(anchorKey);
            phase = phase != null ? phase : Phase.SPAWN;
            tickIntervalTicks = Math.max(1L, tickIntervalTicks);
        }

        @Override
        public String triggerKey() {
            return "anchor:" + phase.name().toLowerCase(Locale.ROOT) + ":" + anchorKey;
        }
    }

    /** Typed cross-rule/cross-module internal signal bus trigger (bound to dense {@code int signalSlot}). */
    record Signal(String signalKey) implements FoldTrigger {
        public Signal { signalKey = normalize(signalKey); }
        @Override public String triggerKey() { return "signal:" + signalKey; }
    }

    /** Module progression lifecycle hook (learn, upgrade, unlearn, equip, unequip, respawn). */
    record Lifecycle(String phaseId) implements FoldTrigger {
        public Lifecycle { phaseId = normalize(phaseId); }
        @Override public String triggerKey() { return "lifecycle:" + phaseId; }
    }

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return "unknown";
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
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

package com.aether.weave.api.fold;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Strongly-typed, algebraic-law-annotated mutation AST covering display views, passive auras,
 * variable algebra, Loom rune compile-time patches, states, anchors, combat actions, signals,
 * and atomic Tier 3 mechanic modules.
 */
public sealed interface MutationNode permits
        MutationNode.ViewMutation,
        MutationNode.AuraMutation,
        MutationNode.VarMutation,
        MutationNode.PatchMutation,
        FoldAction {

    AlgebraicLaw algebraicLaw();

    /** Display-layer mutations routed strictly to {@code ViewBaker} (0 combat hot-path cost). */
    record ViewMutation(Field field, String value) implements MutationNode {
        public enum Field { NAME, ICON, GLOW, APPEND_LORE, SET_LORE, ADD_TAG, ACTIONBAR_HINT }

        public ViewMutation {
            Objects.requireNonNull(field, "field");
            value = value != null ? value : "";
        }

        @Override
        public AlgebraicLaw algebraicLaw() {
            return switch (field) {
                case NAME, ICON, GLOW, SET_LORE, ACTIONBAR_HINT -> AlgebraicLaw.PURE_OVERRIDE;
                case APPEND_LORE -> AlgebraicLaw.COMMUTATIVE_ADD;
                case ADD_TAG -> AlgebraicLaw.IDEMPOTENT_SET;
            };
        }
    }

    /**
     * Continuous passive stat/attribute/potion-aura mutation valid on {@link FoldTrigger.Always}.
     * T0/T1 folded statically; T2/trackable-T3 compiled to reactive apply/revoke diff evaluator (0 tick cost).
     */
    record AuraMutation(Kind kind, String key, ModifierOp op, String amountExpr) implements MutationNode {
        public enum Kind { STAT, ATTRIBUTE, POTION, TAG }

        public AuraMutation {
            Objects.requireNonNull(kind, "kind");
            key = key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            op = op != null ? op : ModifierOp.ADD;
            amountExpr = amountExpr != null ? amountExpr.trim() : "0";
        }

        @Override
        public AlgebraicLaw algebraicLaw() {
            if (kind == Kind.TAG) return AlgebraicLaw.IDEMPOTENT_SET;
            if (kind == Kind.POTION) return AlgebraicLaw.FUSABLE_POTION;
            return op == ModifierOp.MUL ? AlgebraicLaw.COMMUTATIVE_MUL : AlgebraicLaw.COMMUTATIVE_ADD;
        }
    }

    /** Algebraic variable mutation coalesced across cards in Pass 4 via {@code MathSimplifier}. */
    record VarMutation(String varName, Op op, String expr) implements MutationNode {
        public enum Op { SET, ADD, SUB, MUL, DIV, MIN, MAX }

        public VarMutation {
            varName = varName.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            op = op != null ? op : Op.SET;
            expr = expr != null ? expr.trim() : "0";
        }

        @Override
        public AlgebraicLaw algebraicLaw() {
            return switch (op) {
                case SET -> AlgebraicLaw.PURE_OVERRIDE;
                case ADD, SUB -> AlgebraicLaw.COMMUTATIVE_ADD;
                case MUL, DIV -> AlgebraicLaw.COMMUTATIVE_MUL;
                case MIN, MAX -> AlgebraicLaw.ORDERED_BARRIER;
            };
        }
    }

    /**
     * Compile-time rule rewrite emitted by {@link AttachmentSpec.Rune} modules and folded away in Pass 0 (Loom Binding).
     * Never exists at runtime!
     */
    record PatchMutation(Kind kind, double value, @Nullable String stringArg, Map<String, Object> extra) implements MutationNode {
        public enum Kind {
            DAMAGE_MULT,
            COOLDOWN_MULT,
            COST_MULT,
            RADIUS_MULT,
            DURATION_MULT,
            CHARGE_BONUS,
            CONVERT_DAMAGE_TYPE,
            SPLIT_PROJECTILE,
            PIERCE,
            HOMING,
            CHAIN_ENTITIES,
            EXPAND_AOE,
            ECHO_RECAST
        }

        public PatchMutation {
            Objects.requireNonNull(kind, "kind");
            extra = extra != null ? Collections.unmodifiableMap(new LinkedHashMap<>(extra)) : Map.of();
        }

        @Override
        public AlgebraicLaw algebraicLaw() {
            return switch (kind) {
                case DAMAGE_MULT, COOLDOWN_MULT, COST_MULT, RADIUS_MULT, DURATION_MULT -> AlgebraicLaw.COMMUTATIVE_MUL;
                case CHARGE_BONUS, SPLIT_PROJECTILE, PIERCE, CHAIN_ENTITIES -> AlgebraicLaw.COMMUTATIVE_ADD;
                case CONVERT_DAMAGE_TYPE, HOMING, EXPAND_AOE -> AlgebraicLaw.PURE_OVERRIDE;
                case ECHO_RECAST -> AlgebraicLaw.ORDERED_BARRIER;
            };
        }
    }

    /** Event field mutation (event damage, anvil cost, exp mod, lapis refund, cancel, auto-smelt, etc.). */
    record EventModifier(String field, ModifierOp op, String valueExpr) implements FoldAction {
        public EventModifier {
            field = field.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            op = op != null ? op : ModifierOp.SET;
            valueExpr = valueExpr != null ? valueExpr.trim() : "0";
        }

        @Override public String actionTypeId() { return "event_modifier"; }

        @Override
        public AlgebraicLaw algebraicLaw() {
            return switch (op) {
                case ADD, SUB -> AlgebraicLaw.COMMUTATIVE_ADD;
                case MUL -> AlgebraicLaw.COMMUTATIVE_MUL;
                case SET -> AlgebraicLaw.PURE_OVERRIDE;
            };
        }
    }

    /** Controlled state slot write (PLAYER / ENTITY / BLOCK / FRAME). */
    record StateWrite(
            StateDecl.Scope scope,
            String stateKey,
            Op op,
            String valueExpr,
            @Nullable TargetExpr target,
            @Nullable String durationExpr
    ) implements FoldAction {
        public enum Op { SET, ADD, CLEAR }

        public StateWrite {
            scope = scope != null ? scope : StateDecl.Scope.PLAYER;
            stateKey = stateKey.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            op = op != null ? op : Op.SET;
            valueExpr = valueExpr != null ? valueExpr.trim() : "0";
        }

        @Override public String actionTypeId() { return "state." + op.name().toLowerCase(Locale.ROOT); }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    /** Named spatial-temporal anchor lifecycle operation. */
    record AnchorOp(
            String anchorKey,
            Action action,
            @Nullable TargetExpr at,
            @Nullable String ttlExpr,
            @Nullable String tauntRadiusExpr
    ) implements FoldAction {
        public enum Action { SPAWN, CLEAR, SWAP_SELF, TELEPORT_SELF }

        public AnchorOp {
            anchorKey = anchorKey.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            Objects.requireNonNull(action, "action");
        }

        @Override public String actionTypeId() {
            return switch (action) {
                case SPAWN -> "anchor.spawn";
                case CLEAR -> "anchor.clear";
                case SWAP_SELF -> "anchor.swap";
                case TELEPORT_SELF -> "anchor.teleport";
            };
        }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    /** First-class fusable combat damage node (supports static Tier-A fusion + dynamic Tier-B frame coalescing). */
    record DealDamage(
            TargetExpr target,
            String element,
            @Nullable String secondaryElement,
            double convertRatio,
            String amountExpr
    ) implements FoldAction {
        public DealDamage {
            target = target != null ? target : TargetExpr.Victim.INSTANCE;
            element = (element == null || element.isBlank()) ? "physical" : element.trim().toLowerCase(Locale.ROOT);
            secondaryElement = (secondaryElement == null || secondaryElement.isBlank()) ? null : secondaryElement.trim().toLowerCase(Locale.ROOT);
            convertRatio = Math.max(0.0, Math.min(1.0, convertRatio));
            amountExpr = amountExpr != null ? amountExpr.trim() : "0";
        }

        @Override public String actionTypeId() { return "damage"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.FUSABLE_DAMAGE; }
    }

    /** First-class fusable potion application (same target+type collapses to max amplifier & max duration). */
    record ApplyPotion(TargetExpr target, String potionType, String amplifierExpr, String durationExpr) implements FoldAction {
        public ApplyPotion {
            target = target != null ? target : TargetExpr.Self.INSTANCE;
            potionType = potionType.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            amplifierExpr = (amplifierExpr == null || amplifierExpr.isBlank()) ? "0" : amplifierExpr.trim();
            durationExpr = (durationExpr == null || durationExpr.isBlank()) ? "3s" : durationExpr.trim();
        }

        @Override public String actionTypeId() { return "potion"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.FUSABLE_POTION; }
    }

    record Heal(TargetExpr target, String amountExpr) implements FoldAction {
        public Heal {
            target = target != null ? target : TargetExpr.Self.INSTANCE;
            amountExpr = amountExpr != null ? amountExpr.trim() : "0";
        }
        @Override public String actionTypeId() { return "heal"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.COMMUTATIVE_ADD; }
    }

    record Shield(TargetExpr target, String amountExpr, @Nullable String durationExpr) implements FoldAction {
        public Shield {
            target = target != null ? target : TargetExpr.Self.INSTANCE;
            amountExpr = amountExpr != null ? amountExpr.trim() : "0";
        }
        @Override public String actionTypeId() { return "shield"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.COMMUTATIVE_ADD; }
    }

    record Ignite(TargetExpr target, String durationExpr) implements FoldAction {
        public Ignite {
            target = target != null ? target : TargetExpr.Victim.INSTANCE;
            durationExpr = durationExpr != null ? durationExpr.trim() : "3s";
        }
        @Override public String actionTypeId() { return "ignite"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.FUSABLE_POTION; }
    }

    record Velocity(TargetExpr target, Mode mode, String powerExpr, String yExpr) implements FoldAction {
        public enum Mode { DASH, PUSH, PULL, LAUNCH }

        public Velocity {
            target = target != null ? target : TargetExpr.Self.INSTANCE;
            mode = mode != null ? mode : Mode.DASH;
            powerExpr = (powerExpr == null || powerExpr.isBlank()) ? "1.0" : powerExpr.trim();
            yExpr = (yExpr == null || yExpr.isBlank()) ? "0.2" : yExpr.trim();
        }
        @Override public String actionTypeId() { return "velocity"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    record Cleanse(TargetExpr target, boolean debuffs, boolean curses) implements FoldAction {
        public Cleanse { target = target != null ? target : TargetExpr.Self.INSTANCE; }
        @Override public String actionTypeId() { return "cleanse"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.IDEMPOTENT_SET; }
    }

    record EntityTagOp(TargetExpr target, String tag, boolean remove, @Nullable String durationExpr) implements FoldAction {
        public EntityTagOp {
            target = target != null ? target : TargetExpr.Victim.INSTANCE;
            tag = tag.trim().toLowerCase(Locale.ROOT);
        }
        @Override public String actionTypeId() { return "tag"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.IDEMPOTENT_SET; }
    }

    /** Co-located particles/sounds/actionbar/title cues batched into a single {@code CompiledCueBatch}. */
    record PlayCue(@Nullable TargetExpr at, List<WeaveSpecs.CueSpec> cues) implements FoldAction {
        public PlayCue { cues = cues != null ? List.copyOf(cues) : List.of(); }
        @Override public String actionTypeId() { return "vfx"; }
        @Override public @Nullable TargetExpr target() { return at; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.FUSABLE_VFX; }
    }

    /** Typed internal signal emission (bound to dense {@code int signalSlot} + fixed {@code double[]} payload). */
    record EmitSignal(String signalKey, Map<String, String> fields) implements FoldAction {
        public EmitSignal {
            signalKey = FoldTrigger.normalize(signalKey);
            fields = fields != null ? Collections.unmodifiableMap(new LinkedHashMap<>(fields)) : Map.of();
        }
        @Override public String actionTypeId() { return "emit"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    /** Generic built-in or addon atomic effect primitive (e.g. open_station, repair_inventory, roll_loot, lightning, vein_mine). */
    record AtomicEffect(
            String effectId,
            @Nullable TargetExpr target,
            Map<String, Object> params,
            AlgebraicLaw law
    ) implements FoldAction {
        public AtomicEffect {
            effectId = effectId.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            params = params != null ? Collections.unmodifiableMap(new LinkedHashMap<>(params)) : Map.of();
            law = law != null ? law : AlgebraicLaw.ORDERED_BARRIER;
        }
        @Override public String actionTypeId() { return "__atomic_effect"; }
        @Override public AlgebraicLaw algebraicLaw() { return law; }
    }

    /** Tier 3 heavy algorithmic atomic module (e.g. {@code weave:chalk_fill}, {@code weave:surface_swap}, {@code weave:history_rewind}). */
    record AtomicModule(WeaveKey moduleId, Map<String, Object> config) implements FoldAction {
        public AtomicModule {
            Objects.requireNonNull(moduleId, "moduleId");
            config = config != null ? Collections.unmodifiableMap(new LinkedHashMap<>(config)) : Map.of();
        }
        @Override public String actionTypeId() { return "module"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }
}

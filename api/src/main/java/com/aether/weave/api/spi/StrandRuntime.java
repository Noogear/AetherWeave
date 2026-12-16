package com.aether.weave.api.spi;

import com.aether.math.bound.BoundNumber;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.DeliverySpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.TargeterSpec;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Zero-parse executable primitive contracts shared identically by built-in primitives,
 * Tier 3 {@link PrimitiveMetadata.MechanicModule}s, and third-party addon packs.
 */
public final class StrandRuntime {
    private StrandRuntime() {}

    /**
     * Direct typed variable scope backing {@link BoundNumber.DoubleInput}.
     * Avoids outer kind/slot branching and exposes per-invocation memoized PlaceholderAPI slots.
     */
    public interface VarScope {
        int VAR_HP = 0;
        int VAR_MAX_HP = 1;
        int VAR_HP_PCT = 2;
        int VAR_FOOD = 3;
        int VAR_Y = 4;
        int VAR_EVENT_DAMAGE = 5;
        int VAR_FALL_DISTANCE = 6;
        int VAR_PLAYER_SPEED = 7;
        int VAR_EXP_AMOUNT = 8;
        int VAR_CHARGE_PCT = 9;
        int VAR_COUNT_AMOUNT = 10;
        int VAR_TARGET_HP = 11;
        int VAR_TARGET_MAX_HP = 12;
        int VAR_TARGET_HP_PCT = 13;
        int VAR_DISTANCE = 14;
        int VAR_TARGET_COUNT = 15;
        int VAR_BOUNCE_INDEX = 16;
        int VAR_STACKS = 17;
        int VAR_STATE_CURRENT = 18;
        int VAR_STATE_TRIGGER_COUNT = 19;
        int VAR_STATE_REMAINDER = 20;
        int VAR_LEVEL = 21;
        int VAR_MASTER_LEVEL = 22;
        int VAR_HELD_ENCHANT_COUNT = 23;
        int VAR_ACTIVE_EFFECT_COUNT = 24;

        VarScope EMPTY = new VarScope() {};

        default double builtin(int varSlot) { return 0.0; }
        default double statAt(int statSlot) { return 0.0; }
        default double targetStatAt(int statSlot) { return 0.0; }
        default double resourceAt(int resSlot) { return 0.0; }
        default double maxResourceAt(int resSlot) { return 0.0; }
        default double stateValue(String fullStateKey) { return 0.0; }
        default double papiDouble(int papiSlot) { return 0.0; }
        default @Nullable String papiString(int papiSlot) { return null; }

        static int builtinSlot(String name) {
            return switch (name) {
                case "hp" -> VAR_HP;
                case "max_hp" -> VAR_MAX_HP;
                case "hp_pct" -> VAR_HP_PCT;
                case "food" -> VAR_FOOD;
                case "y" -> VAR_Y;
                case "event_damage" -> VAR_EVENT_DAMAGE;
                case "fall_distance" -> VAR_FALL_DISTANCE;
                case "player_speed", "vel_speed" -> VAR_PLAYER_SPEED;
                case "exp_amount" -> VAR_EXP_AMOUNT;
                case "charge_pct", "bow_force" -> VAR_CHARGE_PCT;
                case "count_amount" -> VAR_COUNT_AMOUNT;
                case "target_hp" -> VAR_TARGET_HP;
                case "target_max_hp" -> VAR_TARGET_MAX_HP;
                case "target_hp_pct" -> VAR_TARGET_HP_PCT;
                case "distance" -> VAR_DISTANCE;
                case "target_count" -> VAR_TARGET_COUNT;
                case "bounce_index" -> VAR_BOUNCE_INDEX;
                case "stacks" -> VAR_STACKS;
                case "state_current" -> VAR_STATE_CURRENT;
                case "state_trigger_count" -> VAR_STATE_TRIGGER_COUNT;
                case "state_remainder" -> VAR_STATE_REMAINDER;
                case "level" -> VAR_LEVEL;
                case "master_level" -> VAR_MASTER_LEVEL;
                case "held_enchant_count" -> VAR_HELD_ENCHANT_COUNT;
                case "active_effect_count" -> VAR_ACTIVE_EFFECT_COUNT;
                default -> -1;
            };
        }
    }

    /** Reusable single-target fast-path bundle avoiding list allocation on 1v1 hits. */
    public static final class TargetSet {
        public @Nullable LivingEntity singleEntity;
        public @Nullable List<LivingEntity> entities;
        public @Nullable List<Block> blocks;
        public @Nullable Location location;

        public void clear() {
            singleEntity = null;
            entities = null;
            blocks = null;
            location = null;
        }

        public void setEntity(@Nullable LivingEntity entity) {
            clear();
            if (entity != null) {
                singleEntity = entity;
                location = entity.getLocation();
            }
        }

        /** Zero-allocation fast-path entity setter deferring {@link Entity#getLocation()} until {@link #resolvedLocation()}. */
        public void setEntityLazy(@Nullable LivingEntity entity) {
            clear();
            singleEntity = entity;
        }

        /** Returns the explicit {@link #location}, or lazily resolves {@link #singleEntity}'s location if unset. */
        public @Nullable Location resolvedLocation() {
            if (location != null) return location;
            if (singleEntity != null) {
                Location loc = singleEntity.getLocation();
                location = loc;
                return loc;
            }
            return null;
        }

        public int entityCount() {
            if (entities != null) return entities.size();
            return singleEntity != null ? 1 : 0;
        }

        public int blockCount() {
            return blocks != null ? blocks.size() : 0;
        }

        public boolean isEmpty() {
            return singleEntity == null
                    && (entities == null || entities.isEmpty())
                    && (blocks == null || blocks.isEmpty())
                    && location == null;
        }

        public TargetSet snapshot() {
            TargetSet copy = new TargetSet();
            copy.singleEntity = this.singleEntity;
            copy.entities = this.entities != null ? new java.util.ArrayList<>(this.entities) : null;
            copy.blocks = this.blocks != null ? new java.util.ArrayList<>(this.blocks) : null;
            Location loc = this.location != null ? this.location : (this.singleEntity != null ? this.singleEntity.getLocation() : null);
            copy.location = loc != null ? loc.clone() : null;
            return copy;
        }

        public static TargetSet ofEntity(@Nullable LivingEntity entity) {
            TargetSet set = new TargetSet();
            set.setEntity(entity);
            return set;
        }

        public static TargetSet ofLocation(@Nullable Location loc) {
            TargetSet set = new TargetSet();
            set.location = loc;
            return set;
        }
    }

    public record StateMutation(double current, int triggerCount, double remainder, boolean triggered) {}

    /** Mutable per-invocation runtime handle passed to all compiled primitives and modules. */
    public interface InvocationContext {
        Player actor();
        String triggerKey();
        @Nullable LivingEntity primaryEntity();
        @Nullable Block eventBlock();
        @Nullable Location origin();
        @Nullable Event rawEvent();
        @Nullable Player allyPlayer();

        @Nullable WeaveKey skillId();
        @Nullable String disciplineKey();
        @Nullable String skillDisplayName();
        String behaviorId();
        int activeLevel();
        @Nullable String sourceTag();
        long currentTick();
        int preferenceBit(String key);
        boolean hasPreferenceBit(int bit);

        VarScope vars();
        void setCountAmount(double value);
        void setTargetCount(double value);
        void setBounceIndex(double value);
        void setStacks(double value);
        void setStateValues(double current, double triggerCount, double remainder);

        double eventDamage();
        void setEventDamage(double value);
        double fallDistance();
        double playerSpeed();
        double expAmount();
        double chargePct();
        double countDelta();
        boolean cancelled();
        void setCancelled(boolean value);
        boolean preventDeath();
        void setPreventDeath(boolean value);
        boolean preserveExp();
        void setPreserveExp(boolean value);
        boolean autoSmelt();
        void setAutoSmelt(boolean value);
        boolean dropToInventory();
        void setDropToInventory(boolean value);
        double itemDamageMod();
        void setItemDamageMod(double value);
        double expMod();
        void setExpMod(double value);
        double foodMod();
        void setFoodMod(double value);
        double anvilCostMod();
        void setAnvilCostMod(double value);
        default double anvilMaxCost() { return -1.0; }
        default void setAnvilMaxCost(double value) {}
        default double anvilMaterialRepair() { return 0.0; }
        default void setAnvilMaterialRepair(double value) {}
        double lapisRefundChance();
        void setLapisRefundChance(double value);
        double potionDurationMult();
        void setPotionDurationMult(double value);

        /** Reusable scratch target bundle safe strictly during the synchronous single-level invocation. */
        default TargetSet scratchTargets() { return new TargetSet(); }

        /** Optional reusable scratch location A for synchronous zero-alloc coordinate reads (never retain across calls). */
        default @Nullable Location scratchLocationA() { return null; }

        /** Optional reusable scratch location B for synchronous zero-alloc coordinate reads (never retain across calls). */
        default @Nullable Location scratchLocationB() { return null; }

        /** Forks an independent snapshot context for delayed or cross-region asynchronous continuations. */
        InvocationContext fork(String triggerKey, @Nullable LivingEntity primary, @Nullable Location origin, boolean freezeVars);
        WeaveServices services();
    }

    /** Host compile-time environment provided when specializing a primitive or Tier 3 module. */
    public interface CompileContext {
        @Nullable WeaveKey skillId();
        @Nullable String disciplineKey();
        @Nullable String behaviorId();
        int activeLevel();
        Map<String, Double> constantVars();
        Map<String, String> dynamicVarExprs();

        default ParamReader params(Map<String, Object> raw) {
            return new ParamReader(raw, this);
        }

        BoundNumber<VarScope> number(@Nullable Object raw, double fallback);
        BoundNumber<VarScope> number(@Nullable Object raw, double fallback, boolean timeToTicks);
        BoundNumber<VarScope> durationTicks(@Nullable Object raw, long fallbackTicks);
        BoundNumber<VarScope> durationMillis(@Nullable Object raw, long fallbackMillis);
        BoundText text(@Nullable Object raw, String fallback);
        <T> BoundValue<T> value(@Nullable Object raw, @Nullable T fallback, Function<String, @Nullable T> parser);

        CompiledCondition condition(String raw);
        CompiledCondition[] conditions(List<String> raw);
        CompiledTargeter targeter(@Nullable TargeterSpec spec);
        CompiledDelivery delivery(DeliverySpec spec);
        CompiledEffect[] effects(List<EffectNode> nodes);
        CompiledCueBatch cues(List<CueSpec> specs);

        int statSlot(String statId);
        int resourceSlot(String resourceId);
        int tagSlot(String rawTag);
        CompiledTag tag(String rawTag);
        int damageTypeSlot(@Nullable String rawElement);
        int defaultDamageTypeSlot();
        BoundValue<Integer> damageType(@Nullable Object raw, int defaultSlot);
        int preferenceBit(String prefKey);
        boolean hasPreferenceBit(int bit);
        default String preferenceChoice(String prefKey, String fallback) { return fallback; }
        default double preferenceNumber(String prefKey, double fallback) { return fallback; }
        default boolean ignorePlacedBlocks() { return false; }
        /** Active world name when compiling a player's per-world profile, or {@code null} if world-agnostic. */
        default @Nullable String worldName() { return null; }
        default String fullStateKey(String localKey) {
            WeaveKey sid = skillId();
            return sid != null ? sid.asString() + ":" + localKey : localKey;
        }

        Predicate<Material> blockMatcher(String spec);
        Predicate<ItemStack> itemMatcher(String spec);
        String resolveStatusAlias(String rawName);
        Map<Material, Material> blockCycle(String cycleId);
        Set<String> allowedStations();
        int hardMaxBlocks();
        int hardMaxEntities();
        default long chalkMaxVolume() { return 4096L; }
        default double blinkMaxDistance() { return 48.0; }
        default double raycastMaxDistance() { return 48.0; }
        default int locateStructureMaxRadius() { return 48; }

        /** Resolves a host sandbox capability once at compile time so execution performs zero map lookups. */
        default @Nullable <T> T capability(Class<T> type) { return null; }
    }

    /** Lean zero-parse runtime services; specialized sandbox facilities bind at compile time via {@link CompileContext#capability}. */
    public interface WeaveServices {
        WeaveServices NOOP = new WeaveServices() {};

        default boolean canBreakBlock(Player actor, Block block) { return true; }
        default boolean canPlaceBlock(Player actor, Location loc) { return true; }
        default boolean canInteractBlock(Player actor, Location loc) { return true; }
        default boolean canDamageEntity(Player actor, LivingEntity target) { return true; }
        default boolean canKnockbackEntity(Player actor, LivingEntity target) { return true; }
        default boolean isPassiveEntity(LivingEntity entity) { return false; }
        default List<LivingEntity> queryEntitiesInSphere(Player actor, Location center, double radius, TeamFilter team, boolean excludePassive, int max, TargetSort sort) { return List.of(); }
        default @Nullable LivingEntity findNearestEnemy(Player actor, Location from, double radius, Set<UUID> excluded) { return null; }
        default boolean isWorldPvpEnabled(World world) { return true; }
        default void dealSkillDamage(InvocationContext invocation, Player actor, LivingEntity target, double amount,
                                     int primary, int secondary, double ratio, String skillId, @Nullable String tag) {
            dealSkillDamage(actor, target, amount, primary, secondary, ratio, skillId, tag);
        }
        default void dealSkillDamage(Player actor, LivingEntity target, double amount, int primaryElementSlot, int secondaryElementSlot, double convertRatio, String skillId, @Nullable String sourceTag) {}
        default boolean isInCombat(UUID playerId) { return false; }
        default boolean isAllyEntity(Player actor, LivingEntity target) { return actor.getUniqueId().equals(target.getUniqueId()); }
        default void grantFallImmunity(UUID playerId, long durationMs) {}
        default void grantKnockbackImmunity(UUID playerId, long durationMs) {}
        default double consumeResource(UUID playerId, int resourceSlot, double maxAmount, long pauseRegenMs) { return 0.0; }
        default double resourceBalance(UUID playerId, int resourceSlot) { return 0.0; }
        default void pauseResourceRegen(UUID playerId, int resourceSlot, long durationMs) {}
        default int stopSkillToggles(Player actor, WeaveKey skillId, @Nullable String behaviorFilter) { return 0; }
        default void applyTimedStat(Player actor, String sourceId, int statSlot, StatOperation operation, double amount, long durationTicks) {}
        default void applyEntityTag(LivingEntity target, CompiledTag tag, long durationTicks, String source) {}
        default boolean removeEntityTag(LivingEntity target, CompiledTag tag) { return false; }
        default boolean hasEntityTag(LivingEntity target, CompiledTag tag) { return false; }
        default boolean hasActorTag(UUID playerId, CompiledTag tag) { return false; }
        default boolean hasSourceTag(String prefix) { return false; }
        default StateMutation mutateState(UUID playerId, String fullStateKey, @Nullable UUID targetId, boolean persist, @Nullable Double setVal, double add, double max, long durationTicks, double triggerAt, boolean clearOnTrigger, boolean consumeTriggerValue) {
            return new StateMutation(0.0, 0, 0.0, false);
        }
        default void clearState(UUID playerId, String fullStateKey, @Nullable UUID targetId) {}
        default void incrementCounter(UUID playerId, WeaveKey skillId, String counter, double delta) {}
        default void grantMilestone(UUID playerId, WeaveKey skillId, String milestoneId) {}
        default void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount) {}
        default void grantAllDisciplinesXp(UUID playerId, double totalXp) {}
        default int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, Location loc, boolean directInventory) { return 0; }
        default int triggerSkill(Player actor, WeaveKey skillId, InvocationContext parentCtx) { return 0; }
        default void playCues(CompiledCueBatch cues, Location origin, @Nullable Player actor, @Nullable Location endPoint, InvocationContext ctx) {}
        default void executeAction(Player actor, com.aether.action.Action action) {}
        default void executeActionLine(Player actor, String actionLine) {}
        default void sendActionBarComponent(Player player, String channel, Component content, long durationMs) {}
        default void sendActionBar(Player player, String channel, String miniMessage, long durationMs) {}
        default void sendLocalizedActionBar(Player player, String channel, String messageKey, long durationMs, Object... args) {}
        default void clearActionBar(Player player, String channel) {}
        default void scheduleEntity(Entity entity, Runnable task) {}
        default void scheduleEntityLater(Entity entity, long delayTicks, Runnable task) {}
        default void scheduleEntityLater(Entity entity, long delayTicks, Runnable task, @Nullable Runnable retired) {
            scheduleEntityLater(entity, delayTicks, task);
        }
        default void scheduleLocation(Location loc, Runnable task) {}
        default void scheduleLocationLater(Location loc, long delayTicks, Runnable task) {}
        default void runHereOrAtLocation(Location loc, Runnable task) {}
        default void runAsync(Runnable task) {}
        default int forEachEntity(TargetSet targets, Predicate<LivingEntity> action) { return 0; }
        default @Nullable <T> T capabilityOrNull(Class<T> type) { return null; }
        default <T> Optional<T> capability(Class<T> type) { return Optional.ofNullable(capabilityOrNull(type)); }
    }

    @FunctionalInterface
    public interface CompiledCondition {
        CompiledCondition ALWAYS_TRUE = (_, _) -> true;
        CompiledCondition ALWAYS_FALSE = (_, _) -> false;
        boolean test(InvocationContext ctx, @Nullable LivingEntity target);
    }

    @FunctionalInterface
    public interface ConditionCompiler {
        CompiledCondition compile(String argument, CompileContext ctx);
    }

    @FunctionalInterface
    public interface CompiledEffect {
        CompiledEffect NOOP = (_, _) -> 0;
        int execute(InvocationContext ctx, TargetSet targets);
    }

    @FunctionalInterface
    public interface EffectCompiler {
        CompiledEffect compile(EffectNode node, CompileContext ctx);
    }

    @FunctionalInterface
    public interface CompiledTargeter {
        TargetSet resolve(InvocationContext ctx, @Nullable Location originOverride);
    }

    @FunctionalInterface
    public interface TargeterCompiler {
        CompiledTargeter compile(TargeterSpec spec, CompileContext ctx);
    }

    @FunctionalInterface
    public interface CompiledDelivery {
        int deliver(InvocationContext ctx, CompiledTargeter targeter, CompiledEffect[] effects, CompiledEffect[] afterEffects);
    }

    @FunctionalInterface
    public interface DeliveryCompiler {
        CompiledDelivery compile(DeliverySpec spec, CompileContext ctx);
    }

    @FunctionalInterface
    public interface ModifierHandler {
        void apply(InvocationContext ctx, ModifierOp op, double value);
    }

    /**
     * Reusable trigger event payload with lazy {@link #origin} initialization
     * (never clones {@code actor.getLocation()} unless a behavior actually reads {@code origin}).
     */
    public static final class TriggerPayload {
        public Player actor;
        public String triggerKey;
        public @Nullable LivingEntity primaryEntity;
        public @Nullable Block eventBlock;
        public @Nullable Location origin;
        public @Nullable Event rawEvent;
        public @Nullable Player allyPlayer;
        public double eventDamage;
        public double fallDistance;
        public double playerSpeed;
        public double expAmount;
        public double countDelta = 1.0;
        public double chargePct = 1.0;
        public boolean fromSpawner;
        public boolean placedBlock;
        public boolean internalBreak;
        public boolean cancelled;
        public boolean preventDeath;
        public boolean preserveExp;
        public boolean autoSmelt;
        public boolean dropToInventory;
        public double itemDamageMod = -1.0;
        public double expMod = -1.0;
        public double foodMod = -1.0;
        public double anvilCostMod = -1.0;
        public double anvilMaxCost = -1.0;
        public double anvilMaterialRepair;
        public double lapisRefundChance;
        public double potionDurationMult = 1.0;

        public TriggerPayload(Player actor, String triggerKey) {
            this(actor, triggerKey, null);
        }

        public TriggerPayload(Player actor, String triggerKey, @Nullable Location origin) {
            this.actor = actor;
            this.triggerKey = triggerKey;
            this.origin = origin;
        }

        public void reset(Player actor, String triggerKey, @Nullable Location origin) {
            this.actor = actor;
            this.triggerKey = triggerKey;
            this.origin = origin;
            this.primaryEntity = null;
            this.eventBlock = null;
            this.rawEvent = null;
            this.allyPlayer = null;
            this.eventDamage = 0.0;
            this.fallDistance = 0.0;
            this.playerSpeed = 0.0;
            this.expAmount = 0.0;
            this.countDelta = 1.0;
            this.chargePct = 1.0;
            this.fromSpawner = false;
            this.placedBlock = false;
            this.internalBreak = false;
            this.cancelled = false;
            this.preventDeath = false;
            this.preserveExp = false;
            this.autoSmelt = false;
            this.dropToInventory = false;
            this.itemDamageMod = -1.0;
            this.expMod = -1.0;
            this.foodMod = -1.0;
            this.anvilCostMod = -1.0;
            this.anvilMaxCost = -1.0;
            this.anvilMaterialRepair = 0.0;
            this.lapisRefundChance = 0.0;
            this.potionDurationMult = 1.0;
        }

        public void releaseRefs() {
            this.actor = null;
            this.triggerKey = null;
            this.primaryEntity = null;
            this.eventBlock = null;
            this.origin = null;
            this.rawEvent = null;
            this.allyPlayer = null;
        }
    }

    @FunctionalInterface
    public interface TriggerSink {
        void dispatch(Player actor, String triggerKey, TriggerPayload payload);
        default void dispatchSlot(Player actor, int triggerSlot, TriggerPayload payload) {
            dispatch(actor, payload.triggerKey, payload);
        }
    }

    /**
     * Extension hook for third-party trigger adapters bound once per snapshot when matched.
     */
    public interface TriggerAdapter {
        String id();
        Collection<String> handledTriggers();
        default boolean matchesActiveTriggers(Set<String> activeTriggers) {
            for (String key : handledTriggers()) {
                if (activeTriggers.contains(key) || activeTriggers.contains("charge:" + key)) {
                    return true;
                }
            }
            return false;
        }
        AutoCloseable bind(Plugin plugin, TriggerSink sink);
    }
}

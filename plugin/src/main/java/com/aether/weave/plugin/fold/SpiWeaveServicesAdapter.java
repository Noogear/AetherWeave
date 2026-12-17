package com.aether.weave.plugin.fold;

import com.aether.action.Action;
import com.aether.action.ActionRegistry;
import com.aether.action.EvalContext;
import com.aether.config.paper.MessageBundle;
import com.aether.protection.combat.CombatAction;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.TeamRelation;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.runtime.stat.StatOperation;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.StateMutation;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.api.spi.WeaveCapabilities.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.combat.*;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.PlayerStatsAndPulseService;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.sandbox.SandboxServices;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Thin SPI adapter implementing {@link WeaveServices} for Tier-3 {@code MechanicModule}s and
 * atomic SPI effects by delegating strictly to focused domain services (replaces {@code HostWeaveServices}).
 */
public final class SpiWeaveServicesAdapter implements WeaveServices {

    @FunctionalInterface
    public interface SkillTriggerHandler {
        int trigger(Player actor, WeaveKey skillId, @Nullable InvocationContext parentCtx);
    }

    @FunctionalInterface
    public interface ToggleStopHandler {
        int stop(Player actor, WeaveKey skillId, @Nullable String behaviorFilter);
    }

    private final @Nullable Plugin plugin;
    private final @Nullable AetherScheduler scheduler;
    private final @Nullable PlayerSessionStore sessions;
    private final @Nullable PlayerStatsAndPulseService statsService;
    private final @Nullable ProgressionService progression;
    private final @Nullable SandboxServices sandbox;
    private final @Nullable CombatStateTracker combatState;
    private final @Nullable CombatDamageService damageService;
    private final @Nullable EntityTagService entityTags;
    private final @Nullable SpatialQueryService spatialQueries;
    private final @Nullable LootRollerService lootRoller;
    private final @Nullable HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final ActionRegistry actionRegistry;
    private final LoadingCache<String, Action> actionCache;
    private final Map<Class<?>, Object> capabilities = new ConcurrentHashMap<>();
    private volatile @Nullable SkillTriggerHandler skillTriggerHandler;
    private volatile @Nullable ToggleStopHandler toggleStopHandler;

    public SpiWeaveServicesAdapter(
            @Nullable Plugin plugin,
            @Nullable AetherScheduler scheduler,
            @Nullable PlayerSessionStore sessions,
            @Nullable PlayerStatsAndPulseService statsService,
            @Nullable ProgressionService progression,
            @Nullable SandboxServices sandbox,
            @Nullable CombatStateTracker combatState,
            @Nullable CombatDamageService damageService,
            @Nullable EntityTagService entityTags,
            @Nullable SpatialQueryService spatialQueries,
            @Nullable LootRollerService lootRoller,
            @Nullable HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.sessions = sessions;
        this.statsService = statsService;
        this.progression = progression;
        this.sandbox = sandbox;
        this.combatState = combatState;
        this.damageService = damageService;
        this.entityTags = entityTags;
        this.spatialQueries = spatialQueries;
        this.lootRoller = lootRoller;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        this.actionRegistry = plugin != null ? ActionRegistry.sharedOrLocal(plugin) : ActionRegistry.createDefault();
        WeaveRegistrySnapshot initial = snapshotSupplier != null ? snapshotSupplier.get() : null;
        int cacheCap = initial != null ? initial.runtimeRules().actionCacheSize() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.actionCacheSize();
        this.actionCache = Caffeine.newBuilder().maximumSize(cacheCap).build(actionRegistry::compile);
        if (sandbox != null) bindSandboxCapabilities(sandbox);
    }

    public ActionRegistry actionRegistry() { return actionRegistry; }
    public <T> void registerCapability(Class<T> type, T impl) { capabilities.put(type, impl); }
    public void bindSkillTriggerHandler(@Nullable SkillTriggerHandler handler) { this.skillTriggerHandler = handler; }
    public void bindToggleStopHandler(@Nullable ToggleStopHandler handler) { this.toggleStopHandler = handler; }

    private void bindSandboxCapabilities(SandboxServices sb) {
        registerCapability(DecoyCapability.class, new DecoyCapability() {
            @Override public @Nullable Object spawn(Player o, Location l, long d, double r) { return sb.decoyService().spawn(o, l, d, r); }
            @Override public void remove(UUID id) { sb.decoyService().remove(id); }
            @Override public @Nullable Location locationOf(UUID id) { return sb.decoyService().locationOf(id); }
        });
        registerCapability(TempBlockCapability.class, sb.tempBlocks()::place);
        registerCapability(ManagedBlockCapability.class, new ManagedBlockCapability() {
            @Override public boolean matches(Block b, String spec) { return sb.managedBlocks().matches(b, spec); }
            @Override public boolean mark(Block b, String id) { return sb.managedBlocks().mark(b, id); }
            @Override public boolean unmark(Block b) { return sb.managedBlocks().unmark(b); }
        });
        registerCapability(PlacedBlockCapability.class, new PlacedBlockCapability() {
            @Override public void markPlaced(Block b) { sb.placedBlocks().markPlaced(b); }
            @Override public void runAsInternalBreak(Runnable task) { PlacedBlockTracker.runAsInternalBreak(task); }
            @Override public boolean isPlaced(Block b) { return sb.placedBlocks().isPlaced(b) || sb.placedBlocks().wasPlacedRecently(b); }
        });
        registerCapability(HistoryRewindCapability.class, (pid, ms) -> {
            var h = sb.rewindBuffer().findAgo(pid, ms);
            return h != null ? new RewindSnapshot(h.location(), h.health(), h.foodLevel()) : null;
        });
        registerCapability(PrivateVisualCapability.class, new PrivateVisualCapability() {
            @Override public void highlightBlock(Player v, Location l, long d) { sb.privateVisuals().highlightBlock(v, l, d); }
            @Override public int highlightBlocks(Player v, List<Location> ls, long d) { return sb.privateVisuals().highlightBlocks(v, ls, d); }
            @Override public void highlightEntity(Player v, Entity t, long d) { sb.privateVisuals().highlightEntity(v, t, d); }
            @Override public void spawnPrivateParticle(Player v, Particle p, Location l, int c) { sb.privateVisuals().spawnPrivateParticle(v, p, l, c); }
        });
        registerCapability(BlockLinkCapability.class, new BlockLinkCapability() {
            @Override public void link(Block s, Block t) { sb.worldSandbox().linkBlocks(s, t); }
            @Override public List<Location> linked(Block s) { return sb.worldSandbox().linkedBlocks(s); }
            @Override public void unlink(Block b) { sb.worldSandbox().unlinkBlock(b); }
        });
        registerCapability(CorpsePoolCapability.class, new CorpsePoolCapability() {
            @Override public void record(Location l, double m, long ttl) { sb.worldSandbox().recordCorpse(l, m, ttl); }
            @Override public List<Location> consumeNear(Location c, double r, int max) { return sb.worldSandbox().consumeCorpsesNear(c, r, max); }
        });
        registerCapability(BloodGlobeCapability.class, new BloodGlobeCapability() {
            @Override public void spawn(Location l, double h, long d) { sb.worldSandbox().spawnBloodGlobe(l, h, d); }
            @Override public void spawn(@Nullable UUID o, Location l, double h, long d) { sb.worldSandbox().spawnBloodGlobe(o, l, h, d); }
        });
        registerCapability(SnareTrapCapability.class, sb.worldSandbox()::placeSnareTrap);
        registerCapability(ItemEscrowCapability.class, new ItemEscrowCapability() {
            @Override public boolean escrow(UUID o, String t, ItemStack i) { return sb.worldSandbox().escrowItem(o, t, i); }
            @Override public void returnItem(UUID o, String t) { sb.worldSandbox().returnEscrow(o, t); }
        });
        registerCapability(FxPointBudget.class, (prio, req, _) -> sb.cuePlayer().budget().allocatePoints(prio, req));
    }

    @Override public boolean canBreakBlock(Player actor, Block block) { return sandbox == null || sandbox.blockProtection().canBreak(actor, block); }
    @Override public boolean canPlaceBlock(Player actor, Location loc) { return sandbox == null || sandbox.blockProtection().canPlace(actor, loc.getBlock(), loc); }
    @Override public boolean canInteractBlock(Player actor, Location loc) { return sandbox == null || sandbox.blockProtection().canInteractAt(actor, loc); }
    @Override public boolean canDamageEntity(Player actor, LivingEntity target) {
        return sandbox == null || sandbox.combatProtection().canAffect(actor, target, CombatProtectionProbe.classifyDamageAction(target));
    }
    @Override public boolean canKnockbackEntity(Player actor, LivingEntity target) {
        return sandbox == null || sandbox.combatProtection().canAffect(actor, target, CombatAction.KNOCKBACK);
    }
    @Override public boolean isPassiveEntity(LivingEntity entity) { return sandbox != null && sandbox.combatProtection().isPassiveEntity(entity); }
    @Override public boolean isWorldPvpEnabled(World world) { return CombatProtectionProbe.isWorldPvpEnabled(world); }
    @Override public boolean isAllyEntity(Player actor, LivingEntity target) {
        return sandbox != null && sandbox.combatProtection().relation(actor, target) == TeamRelation.ALLY;
    }

    @Override
    public List<LivingEntity> queryEntitiesInSphere(Player actor, Location center, double radius, TeamFilter team, boolean excludePassive, int max, TargetSort sort) {
        return spatialQueries != null ? spatialQueries.queryEntitiesInSphere(actor, center, radius, team, excludePassive, max, sort) : List.of();
    }

    @Override
    public @Nullable LivingEntity findNearestEnemy(Player actor, Location from, double radius, Set<UUID> excluded) {
        return spatialQueries != null ? spatialQueries.findNearestEnemy(actor, from, radius, excluded) : null;
    }

    @Override
    public void dealSkillDamage(Player actor, LivingEntity target, double amount, int pElem, int sElem, double ratio, String skillId, @Nullable String sourceTag) {
        if (damageService != null) damageService.dealSkillDamage(null, actor, target, amount, pElem, sElem, ratio, skillId, sourceTag);
    }

    @Override
    public void dealSkillDamage(@Nullable InvocationContext inv, Player actor, LivingEntity target, double amount, int pElem, int sElem, double ratio, String skillId, @Nullable String sourceTag) {
        if (damageService != null) damageService.dealSkillDamage(inv, actor, target, amount, pElem, sElem, ratio, skillId, sourceTag);
    }

    @Override public boolean isInCombat(UUID playerId) { return combatState != null && combatState.isInCombat(playerId); }
    @Override public void grantFallImmunity(UUID playerId, long durationMs) { if (combatState != null) combatState.grantFallImmunity(playerId, durationMs); }
    @Override public void grantKnockbackImmunity(UUID playerId, long durationMs) { if (combatState != null) combatState.grantKnockbackImmunity(playerId, durationMs); }

    @Override
    public double consumeResource(UUID playerId, int resourceSlot, double maxAmount, long pauseRegenMs) {
        if (sessions == null || resourceSlot < 0 || maxAmount <= 0.0) return 0.0;
        PlayerSession session = sessions.session(playerId);
        if (session == null) return 0.0;
        double[] vals = session.resourceValues();
        if (resourceSlot >= vals.length) return 0.0;
        double have = vals[resourceSlot];
        double spent = Math.min(have, maxAmount);
        if (spent > 0.0) {
            vals[resourceSlot] = Math.max(0.0, have - spent);
            session.refreshResourceSnapshot();
        }
        if (pauseRegenMs > 0L) session.pauseResourceRegen(resourceSlot, pauseRegenMs);
        return spent;
    }

    @Override
    public double resourceBalance(UUID playerId, int resourceSlot) {
        if (sessions == null || resourceSlot < 0) return 0.0;
        PlayerSession session = sessions.session(playerId);
        if (session == null) return 0.0;
        double[] vals = session.resourceValues();
        return resourceSlot < vals.length ? vals[resourceSlot] : 0.0;
    }

    @Override
    public void pauseResourceRegen(UUID playerId, int resourceSlot, long durationMs) {
        if (sessions == null || resourceSlot < 0 || durationMs <= 0L) return;
        PlayerSession session = sessions.session(playerId);
        if (session != null) session.pauseResourceRegen(resourceSlot, durationMs);
    }

    @Override
    public int stopSkillToggles(Player actor, WeaveKey skillId, @Nullable String behaviorFilter) {
        ToggleStopHandler handler = this.toggleStopHandler;
        return handler != null ? handler.stop(actor, skillId, behaviorFilter) : 0;
    }

    @Override
    public void applyTimedStat(Player actor, String sourceId, int statSlot, StatOperation operation, double amount, long durationTicks) {
        if (sessions == null || statsService == null || actor == null || statSlot < 0 || durationTicks <= 0L) return;
        PlayerSession s = sessions.session(actor.getUniqueId());
        if (s != null) statsService.applyTimedStat(actor, s, sourceId, statSlot, operation, amount, durationTicks);
    }

    @Override public void applyEntityTag(LivingEntity target, CompiledTag compiled, long durationTicks, String source) { if (entityTags != null) entityTags.applyEntityTag(target, compiled, durationTicks, source); }
    @Override public boolean removeEntityTag(LivingEntity target, CompiledTag compiled) { return entityTags != null && entityTags.removeEntityTag(target, compiled); }
    @Override public boolean hasEntityTag(LivingEntity target, CompiledTag compiled) { return entityTags != null && entityTags.hasEntityTag(target, compiled); }
    @Override public boolean hasActorTag(UUID playerId, CompiledTag compiled) { return entityTags != null && entityTags.hasActorTag(playerId, compiled); }
    @Override public boolean hasSourceTag(String prefix) { return DamagePipeline.currentHasSourceTag(prefix); }

    @Override
    public StateMutation mutateState(
            UUID playerId, String key, @Nullable UUID targetId, boolean persist,
            @Nullable Double setVal, double add, double max, long durationTicks,
            double triggerAt, boolean clearOnTrigger, boolean consumeTriggerValue
    ) {
        PlayerSession s = sessions != null ? sessions.session(playerId) : null;
        if (s == null) return new StateMutation(0.0, 0, 0.0, false);
        var out = s.state().stateStore().mutate(key, targetId, persist, setVal, add, max, durationTicks, triggerAt, clearOnTrigger, consumeTriggerValue, s.currentTick());
        if (persist) sessions.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        return new StateMutation(out.current(), out.triggerCount(), out.remainder(), out.triggered());
    }

    @Override
    public void clearState(UUID playerId, String key, @Nullable UUID targetId) {
        PlayerSession s = sessions != null ? sessions.session(playerId) : null;
        if (s != null) s.state().stateStore().clear(key, targetId);
    }

    @Override
    public void incrementCounter(UUID playerId, WeaveKey skillId, String counter, double delta) {
        PlayerSession s = sessions != null ? sessions.session(playerId) : null;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        FoldModule def = snap.skill(skillId);
        if (def == null) return;
        var unlocked = LearningTransactionEngine.incrementCounter(def, s.state(), counter, delta, System.currentTimeMillis());
        sessions.markDirty(playerId, ProfileState.DIRTY_SKILLS | (unlocked.isEmpty() ? 0 : ProfileState.DIRTY_MILESTONES));
        Player p = Bukkit.getPlayer(playerId);
        if (p != null) {
            for (MilestoneSpec ms : unlocked) rewardMilestone(p, def, ms);
        }
    }

    @Override
    public void grantMilestone(UUID playerId, WeaveKey skillId, String milestoneId) {
        PlayerSession s = sessions != null ? sessions.session(playerId) : null;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        FoldModule def = snap.skill(skillId);
        if (def == null) return;
        MilestoneSpec ms = LearningTransactionEngine.grantMilestone(def, s.state(), milestoneId, System.currentTimeMillis());
        if (ms != null) {
            sessions.markDirty(playerId, ProfileState.DIRTY_MILESTONES);
            Player p = Bukkit.getPlayer(playerId);
            if (p != null) rewardMilestone(p, def, ms);
        }
    }

    private void rewardMilestone(Player player, FoldModule skill, MilestoneSpec ms) {
        var sk = skill.asSkill();
        if (ms.rewardXp() > 0.0 && sk != null && progression != null) {
            progression.grantDisciplineXp(player.getUniqueId(), sk.disciplineId(), ms.rewardXp());
        }
        for (String line : ms.rewardActions()) {
            Action compiled = actionCache.get(line);
            if (compiled != null && plugin != null) compiled.execute(EvalContext.of(plugin, player));
        }
        if (sessions != null) sessions.syncAdvancements(player, false);
    }

    @Override public void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount) { if (progression != null) progression.grantDisciplineXp(playerId, disciplineId, amount); }
    @Override public void grantAllDisciplinesXp(UUID playerId, double totalXp) { if (progression != null) progression.grantAllDisciplinesXp(playerId, totalXp); }

    @Override
    public int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, Location loc, boolean directInventory) {
        return lootRoller != null ? lootRoller.rollLootPool(poolId, skillLevel, actor, loc, directInventory) : 0;
    }

    @Override
    public int triggerSkill(Player actor, WeaveKey skillId, InvocationContext parentCtx) {
        SkillTriggerHandler handler = this.skillTriggerHandler;
        return handler != null ? handler.trigger(actor, skillId, parentCtx) : 0;
    }

    @Override
    public void playCues(CompiledCueBatch cues, Location origin, @Nullable Player actor, @Nullable Location endPoint, InvocationContext ctx) {
        if (sandbox != null && cues != null && !cues.isEmpty()) sandbox.cuePlayer().playBatch(cues, origin, actor, endPoint, ctx);
    }

    @Override public void executeAction(Player actor, Action action) { if (plugin != null) action.execute(EvalContext.of(plugin, actor)); }
    @Override public void executeActionLine(Player actor, String resolved) {
        Action compiled = actionCache.get(resolved);
        if (compiled != null) executeAction(actor, compiled);
    }

    @Override
    public void sendActionBarComponent(Player player, String channel, Component content, long durationMs) {
        if (hud != null) hud.pushActionBar(player, channel, HudCompositor.Priority.HINT, content, durationMs);
    }

    @Override
    public void sendActionBar(Player player, String channel, String miniMessage, long durationMs) {
        if (hud == null) return;
        MessageBundle msgs = messagesSupplier.get();
        hud.pushActionBar(player, channel, HudCompositor.Priority.HINT,
                WeaveTextHelper.render(msgs, msgs.resolveLocale(player), miniMessage), durationMs);
    }

    @Override
    public void sendLocalizedActionBar(Player player, String channel, String messageKey, long durationMs, Object... args) {
        if (hud == null) return;
        MessageBundle msgs = messagesSupplier.get();
        Locale locale = msgs.resolveLocale(player);
        String raw = msgs.raw(locale, messageKey);
        if (raw == null) raw = messageKey;
        for (int i = 0; i + 1 < args.length; i += 2) {
            raw = raw.replace("{" + args[i] + "}", String.valueOf(args[i + 1]));
        }
        hud.pushActionBar(player, channel, HudCompositor.Priority.TIMER,
                WeaveTextHelper.render(msgs, locale, raw), durationMs);
    }

    @Override public void clearActionBar(Player player, String channel) { if (hud != null) hud.clearChannel(player, channel); }
    @Override public void scheduleEntity(Entity entity, Runnable task) { if (scheduler != null) scheduler.runForEntity(entity, task, null); else task.run(); }
    @Override public void scheduleEntityLater(Entity entity, long delayTicks, Runnable task) { if (scheduler != null) scheduler.runForEntityLater(entity, task, null, Math.max(1L, delayTicks)); }
    @Override public void scheduleEntityLater(Entity entity, long delayTicks, Runnable task, @Nullable Runnable retired) { if (scheduler != null) scheduler.runForEntityLater(entity, task, retired, Math.max(1L, delayTicks)); }
    @Override public void scheduleLocation(Location loc, Runnable task) { if (scheduler != null) scheduler.runAtLocation(loc, task); else task.run(); }
    @Override public void scheduleLocationLater(Location loc, long delayTicks, Runnable task) { if (scheduler != null) scheduler.runAtLocationLater(loc, task, Math.max(1L, delayTicks)); }
    @Override public void runHereOrAtLocation(Location loc, Runnable task) { if (scheduler != null) scheduler.runHereOrAtLocation(loc, task); else task.run(); }
    @Override public void runAsync(Runnable task) { if (scheduler != null) scheduler.runAsync(task); else task.run(); }

    @Override
    public int forEachEntity(TargetSet targets, Predicate<LivingEntity> action) {
        int hits = 0;
        if (targets.singleEntity != null) {
            LivingEntity target = targets.singleEntity;
            if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
                if (action.test(target)) hits++;
            } else if (plugin != null) {
                target.getScheduler().execute(plugin, () -> action.test(target), null, 1L);
                hits++;
            }
        } else if (targets.entities != null) {
            for (LivingEntity target : targets.entities) {
                if (!FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
                    if (action.test(target)) hits++;
                } else if (plugin != null) {
                    target.getScheduler().execute(plugin, () -> action.test(target), null, 1L);
                    hits++;
                }
            }
        }
        return hits;
    }

    @Override
    @SuppressWarnings("unchecked")
    public @Nullable <T> T capabilityOrNull(Class<T> type) {
        if (type == ActionRegistry.class) return type.cast(actionRegistry);
        return (T) capabilities.get(type);
    }
}

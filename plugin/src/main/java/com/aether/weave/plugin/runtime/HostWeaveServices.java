package com.aether.weave.plugin.runtime;

import com.aether.action.Action;
import com.aether.action.EvalContext;
import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.protection.ProtectionService;
import com.aether.protection.combat.CombatAction;
import com.aether.protection.combat.CombatProtectionProbe;
import com.aether.protection.combat.TeamRelation;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.LootEntry;
import com.aether.weave.api.model.DomainDefinitions.LootPoolDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.protection.combat.DamagePipeline;
import com.aether.protection.combat.DamagePipeline.CompiledDamageType;
import com.aether.runtime.stat.StatOperation;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.BoundValues.CompiledTag;
import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.StateMutation;
import com.aether.weave.api.spi.StrandRuntime.TargetSet;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import com.aether.weave.api.spi.WeaveCapabilities.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CoreEffect;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.sandbox.CuePlayer;
import com.aether.weave.plugin.sandbox.HistoryRewindBuffer;
import com.aether.protection.sandbox.ManagedBlockService;
import com.aether.trigger.filter.PlacedBlockTracker;
import com.aether.packet.visual.PrivateVisualService;
import com.aether.protection.sandbox.TempBlockService;
import com.aether.weave.plugin.sandbox.VirtualDecoyService;
import com.aether.weave.plugin.sandbox.WorldSandboxService;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Host implementation of the lean {@link WeaveServices} contract plus typed sandbox capability bindings.
 */
public final class HostWeaveServices implements WeaveServices {

    @FunctionalInterface
    public interface SkillTriggerHandler {
        int trigger(Player actor, WeaveKey skillId, InvocationContext parentCtx);
    }

    @FunctionalInterface
    public interface ToggleStopHandler {
        int stop(Player actor, WeaveKey skillId, @Nullable String behaviorFilter);
    }

    private final Plugin plugin;
    private final AetherScheduler scheduler;
    private final WeavePlayerManager players;
    private final ProtectionService blockProtection;
    private final CombatProtectionProbe combatProtection;
    private final HistoryRewindBuffer rewindBuffer;
    private final CuePlayer cuePlayer;
    private final HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final com.aether.action.ActionRegistry actionRegistry;
    private final LoadingCache<String, Action> actionCache;
    private final Map<Class<?>, Object> capabilities = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> fallImmunityUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> knockbackImmunityUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastCombatMs = new ConcurrentHashMap<>();
    private volatile long lootCacheGeneration = -1L;
    private volatile Map<WeaveKey, CompiledLootPool> compiledLootPools = Map.of();
    private volatile @Nullable TriggerSink eventSink;
    private volatile @Nullable SkillTriggerHandler skillTriggerHandler;
    private volatile @Nullable ToggleStopHandler toggleStopHandler;

    private record CompiledLootEntry(String itemKey, boolean isCustom, @Nullable Material material, int minAmount, int maxAmount, double chance) {}

    private record CompiledLootPool(int rolls, double bonusChancePerLevel, double totalWeight, double[] cdf, CompiledLootEntry[] entries) {}

    public HostWeaveServices(
            Plugin plugin,
            AetherScheduler scheduler,
            WeavePlayerManager players,
            ProtectionService blockProtection,
            CombatProtectionProbe combatProtection,
            ManagedBlockService managedBlocks,
            PlacedBlockTracker placedBlocks,
            HistoryRewindBuffer rewindBuffer,
            VirtualDecoyService decoyService,
            TempBlockService tempBlocks,
            PrivateVisualService privateVisuals,
            WorldSandboxService worldSandbox,
            CuePlayer cuePlayer,
            HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.plugin = plugin;
        this.actionRegistry = com.aether.action.ActionRegistry.sharedOrLocal(plugin);
        this.scheduler = scheduler;
        this.players = players;
        this.blockProtection = blockProtection;
        this.combatProtection = combatProtection;
        this.rewindBuffer = rewindBuffer;
        this.cuePlayer = cuePlayer;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        WeaveRegistrySnapshot initial = snapshotSupplier != null ? snapshotSupplier.get() : null;
        int cacheCap = initial != null ? initial.runtimeRules().actionCacheSize() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.actionCacheSize();
        this.actionCache = Caffeine.newBuilder().maximumSize(cacheCap).build(actionRegistry::compile);

        registerCapability(DecoyCapability.class, new DecoyCapability() {
            @Override public @Nullable Object spawn(Player owner, Location loc, long durationTicks, double tauntRadius) {
                return decoyService.spawn(owner, loc, durationTicks, tauntRadius);
            }
            @Override public void remove(UUID ownerId) { decoyService.remove(ownerId); }
            @Override public @Nullable Location locationOf(UUID ownerId) { return decoyService.locationOf(ownerId); }
        });
        if (tempBlocks != null) {
            registerCapability(TempBlockCapability.class, tempBlocks::place);
        }
        registerCapability(ManagedBlockCapability.class, new ManagedBlockCapability() {
            @Override public boolean matches(Block block, String spec) { return managedBlocks.matches(block, spec); }
            @Override public boolean mark(Block block, String id) { return managedBlocks.mark(block, id); }
            @Override public boolean unmark(Block block) { return managedBlocks.unmark(block); }
        });
        registerCapability(PlacedBlockCapability.class, new PlacedBlockCapability() {
            @Override public void markPlaced(Block block) { placedBlocks.markPlaced(block); }
            @Override public void runAsInternalBreak(Runnable task) { PlacedBlockTracker.runAsInternalBreak(task); }
            @Override public boolean isPlaced(Block block) {
                return placedBlocks != null && (placedBlocks.isPlaced(block) || placedBlocks.wasPlacedRecently(block));
            }
        });
        registerCapability(HistoryRewindCapability.class, (pid, ms) -> {
            var h = rewindBuffer.findAgo(pid, ms);
            return h != null ? new RewindSnapshot(h.location(), h.health(), h.foodLevel()) : null;
        });
        registerCapability(PrivateVisualCapability.class, new PrivateVisualCapability() {
            @Override public void highlightBlock(Player viewer, Location blockLoc, long durationTicks) {
                privateVisuals.highlightBlock(viewer, blockLoc, durationTicks);
            }
            @Override public int highlightBlocks(Player viewer, List<Location> blockLocs, long durationTicks) {
                return privateVisuals.highlightBlocks(viewer, blockLocs, durationTicks);
            }
            @Override public void highlightEntity(Player viewer, Entity target, long durationTicks) {
                privateVisuals.highlightEntity(viewer, target, durationTicks);
            }
            @Override public void spawnPrivateParticle(Player viewer, Particle particle, Location loc, int count) {
                privateVisuals.spawnPrivateParticle(viewer, particle, loc, count);
            }
        });
        registerCapability(BlockLinkCapability.class, new BlockLinkCapability() {
            @Override public void link(Block source, Block target) { worldSandbox.linkBlocks(source, target); }
            @Override public List<Location> linked(Block source) { return worldSandbox.linkedBlocks(source); }
            @Override public void unlink(Block block) { worldSandbox.unlinkBlock(block); }
        });
        registerCapability(CorpsePoolCapability.class, new CorpsePoolCapability() {
            @Override public void record(Location loc, double maxHealth, long ttlMs) { worldSandbox.recordCorpse(loc, maxHealth, ttlMs); }
            @Override public List<Location> consumeNear(Location center, double radius, int maxCount) { return worldSandbox.consumeCorpsesNear(center, radius, maxCount); }
        });
        if (worldSandbox != null) {
            registerCapability(BloodGlobeCapability.class, new BloodGlobeCapability() {
                @Override public void spawn(Location loc, double healAmount, long durationTicks) {
                    worldSandbox.spawnBloodGlobe(loc, healAmount, durationTicks);
                }
                @Override public void spawn(@Nullable UUID ownerId, Location loc, double healAmount, long durationTicks) {
                    worldSandbox.spawnBloodGlobe(ownerId, loc, healAmount, durationTicks);
                }
            });
            registerCapability(SnareTrapCapability.class, worldSandbox::placeSnareTrap);
        }
        registerCapability(ItemEscrowCapability.class, new ItemEscrowCapability() {
            @Override public boolean escrow(UUID ownerId, String token, ItemStack item) { return worldSandbox.escrowItem(ownerId, token, item); }
            @Override public void returnItem(UUID ownerId, String token) { worldSandbox.returnEscrow(ownerId, token); }
        });
        registerCapability(FxPointBudget.class, (prio, req, _) ->
                cuePlayer.budget().allocatePoints(prio, req));
    }

    public <T> void registerCapability(Class<T> type, T implementation) {
        capabilities.put(type, implementation);
    }

    public void setEventSink(@Nullable TriggerSink sink) {
        this.eventSink = sink;
    }

    public void setSkillTriggerHandler(@Nullable SkillTriggerHandler handler) {
        this.skillTriggerHandler = handler;
    }

    public void setToggleStopHandler(@Nullable ToggleStopHandler handler) {
        this.toggleStopHandler = handler;
    }

    public void markInCombat(UUID playerId) {
        lastCombatMs.put(playerId, System.currentTimeMillis());
    }

    public void clearRewind(UUID playerId) {
        if (rewindBuffer != null) rewindBuffer.clear(playerId);
    }

    public boolean isFallImmune(UUID playerId) {
        Long until = fallImmunityUntilMs.get(playerId);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            fallImmunityUntilMs.remove(playerId, until);
            return false;
        }
        return true;
    }

    public boolean isKnockbackImmune(UUID playerId) {
        Long until = knockbackImmunityUntilMs.get(playerId);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            knockbackImmunityUntilMs.remove(playerId, until);
            return false;
        }
        return true;
    }

    public void forgetPlayer(UUID playerId) {
        fallImmunityUntilMs.remove(playerId);
        knockbackImmunityUntilMs.remove(playerId);
        lastCombatMs.remove(playerId);
    }

    @Override public boolean canBreakBlock(Player actor, Block block) { return blockProtection.canBreak(actor, block); }
    @Override public boolean canPlaceBlock(Player actor, Location loc) { return blockProtection.canPlace(actor, loc.getBlock(), loc); }
    @Override public boolean canInteractBlock(Player actor, Location loc) { return blockProtection.canInteractAt(actor, loc); }
    @Override public boolean canDamageEntity(Player actor, LivingEntity target) {
        return combatProtection.canAffect(actor, target, CombatProtectionProbe.classifyDamageAction(target));
    }
    @Override public boolean canKnockbackEntity(Player actor, LivingEntity target) {
        return combatProtection.canAffect(actor, target, CombatAction.KNOCKBACK);
    }
    @Override public boolean isPassiveEntity(LivingEntity entity) { return combatProtection.isPassiveEntity(entity); }
    @Override public boolean isWorldPvpEnabled(World world) { return CombatProtectionProbe.isWorldPvpEnabled(world); }

    public boolean isAlly(Player actor, LivingEntity target) {
        return combatProtection.relation(actor, target) == TeamRelation.ALLY;
    }

    @Override
    public boolean isAllyEntity(Player actor, LivingEntity target) {
        return isAlly(actor, target);
    }

    private record DistEntity(LivingEntity entity, double distSq) {}

    private static final class QueryScratch {
        final Location tmpLoc = new Location(null, 0, 0, 0);
        final double[] nearest = new double[32];
        final DamagePipeline.CompiledEvalOut evalOut = new DamagePipeline.CompiledEvalOut();
    }

    private static final ThreadLocal<QueryScratch> SCRATCH = ThreadLocal.withInitial(QueryScratch::new);

    @Override
    public List<LivingEntity> queryEntitiesInSphere(Player actor, Location center, double radius, TeamFilter team, boolean excludePassive, int max, TargetSort sort) {
        if (center.getWorld() == null || max <= 0) return List.of();
        double rSq = radius * radius;
        boolean sortByDist = sort == TargetSort.NEAREST;
        QueryScratch scratch = SCRATCH.get();
        double[] nearest = sortByDist && max <= 32 ? scratch.nearest : null;
        List<DistEntity> ranked = sortByDist && nearest == null ? new ArrayList<>() : null;
        List<LivingEntity> out = ranked == null ? new ArrayList<>() : null;
        Location tmp = scratch.tmpLoc;
        try {
            for (Entity e : center.getWorld().getNearbyEntities(center, radius, radius, radius)) {
                if (!(e instanceof LivingEntity le) || le.isDead()) continue;
                Location loc = le.getLocation(tmp);
                if (loc == null) loc = le.getLocation();
                double dSq = loc.distanceSquared(center);
                if (dSq > rSq) continue;
                TeamRelation rel = combatProtection.relation(actor, le);
                boolean keep = switch (team) {
                    case ALLY -> rel == TeamRelation.ALLY || rel == TeamRelation.SELF;
                    case ANY -> rel != TeamRelation.SELF;
                    case SELF -> rel == TeamRelation.SELF;
                    case ENEMY -> rel == TeamRelation.ENEMY || (rel == TeamRelation.NEUTRAL && !excludePassive);
                };
                if (!keep) continue;
                if (excludePassive && combatProtection.isPassiveEntity(le)) continue;
                if (nearest != null) {
                    int size = out.size();
                    if (size == max && dSq >= nearest[max - 1]) continue;
                    int i = Math.min(size, max - 1);
                    if (size < max) out.add(le);
                    while (i > 0 && nearest[i - 1] > dSq) {
                        nearest[i] = nearest[i - 1];
                        out.set(i, out.get(i - 1));
                        i--;
                    }
                    nearest[i] = dSq;
                    out.set(i, le);
                } else if (ranked != null) ranked.add(new DistEntity(le, dSq));
                else out.add(le);
            }
        } finally {
            tmp.setWorld(null);
        }
        if (ranked != null) {
            ranked.sort(Comparator.comparingDouble(DistEntity::distSq));
            int limit = Math.min(max, ranked.size());
            List<LivingEntity> result = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) result.add(ranked.get(i).entity());
            return result;
        }
        switch (sort) {
            case LOWEST_HP -> out.sort(Comparator.comparingDouble(LivingEntity::getHealth));
            case HIGHEST_HP -> out.sort(Comparator.comparingDouble(LivingEntity::getHealth).reversed());
            case RANDOM -> java.util.Collections.shuffle(out);
            case NEAREST -> {}
        }
        return out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
    }

    @Override
    public @Nullable LivingEntity findNearestEnemy(Player actor, Location from, double radius, Set<UUID> excluded) {
        if (from.getWorld() == null) return null;
        LivingEntity best = null;
        double bestDist = radius * radius;
        Location tmp = SCRATCH.get().tmpLoc;
        try {
            for (Entity e : from.getWorld().getNearbyEntities(from, radius, radius, radius)) {
                if (!(e instanceof LivingEntity le) || le.isDead() || le.getUniqueId().equals(actor.getUniqueId())) continue;
                if (excluded.contains(le.getUniqueId())) continue;
                if (combatProtection.relation(actor, le) != TeamRelation.ENEMY) continue;
                Location loc = le.getLocation(tmp);
                if (loc == null) loc = le.getLocation();
                double d = loc.distanceSquared(from);
                if (d < bestDist) {
                    bestDist = d;
                    best = le;
                }
            }
        } finally {
            tmp.setWorld(null);
        }
        return best;
    }

    @Override
    public void dealSkillDamage(Player actor, LivingEntity target, double amount, int primaryElementSlot, int secondaryElementSlot, double convertRatio, String skillId, @Nullable String sourceTag) {
        dealSkillDamage(null, actor, target, amount, primaryElementSlot, secondaryElementSlot, convertRatio, skillId, sourceTag);
    }

    @Override
    public void dealSkillDamage(@Nullable com.aether.weave.api.spi.StrandRuntime.InvocationContext invocation,
                                Player actor, LivingEntity target, double amount, int primaryElementSlot,
                                int secondaryElementSlot, double convertRatio, String skillId, @Nullable String sourceTag) {
        RuntimeInvocation frame = invocation instanceof RuntimeInvocation ri ? ri : null;
        WeavePlayerManager.Session session = frame != null ? frame.session() : players.session(actor.getUniqueId());
        WeaveRegistrySnapshot snap = frame != null ? frame.snapshot() : snapshotSupplier.get();
        if (session == null || snap == null || amount <= 0.0) return;

        CompiledDamageType primaryDt = snap.damageTypeAt(primaryElementSlot);
        CompiledDamageType secondaryDt = secondaryElementSlot >= 0 ? snap.damageTypeAt(secondaryElementSlot) : null;
        var rules = snap.runtimeRules();
        double[] stats = session.statValues();
        int ccSlot = snap.critChanceStatSlot();
        int cdSlot = snap.critDamageStatSlot();
        double cc = (ccSlot >= 0 && ccSlot < stats.length) ? stats[ccSlot] : rules.defaultCritChance();
        double cd = (cdSlot >= 0 && cdSlot < stats.length) ? stats[cdSlot] : rules.defaultCritDamage();
        int lsSlot = snap.lifestealStatSlot();
        double lifestealRatio = (lsSlot >= 0 && lsSlot < stats.length) ? Math.max(0.0, Math.min(0.50, stats[lsSlot])) : 0.0;
        int penSlot = snap.armorPenStatSlot();
        double armorPen = (penSlot >= 0 && penSlot < stats.length) ? Math.max(0.0, Math.min(0.85, stats[penSlot])) : 0.0;
        double critRoll = ThreadLocalRandom.current().nextDouble();
        int nextDepth = DamagePipeline.currentChainDepth() + 1;

        if (!CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
            applySkillDamage(snap, session, actor, target, amount, primaryDt, secondaryDt, convertRatio,
                    cc, cd, critRoll, lifestealRatio, armorPen, nextDepth, skillId, sourceTag);
        } else {
            target.getScheduler().execute(plugin, () -> applySkillDamage(
                    snap, session, actor, target, amount, primaryDt, secondaryDt, convertRatio,
                    cc, cd, critRoll, lifestealRatio, armorPen, nextDepth, skillId, sourceTag), null, 1L);
        }
    }

    private void applySkillDamage(
            WeaveRegistrySnapshot snap,
            WeavePlayerManager.Session session,
            Player actor,
            LivingEntity target,
            double amount,
            CompiledDamageType primaryDt,
            @Nullable CompiledDamageType secondaryDt,
            double convertRatio,
            double cc,
            double cd,
            double critRoll,
            double lifestealRatio,
            double armorPen,
            int nextDepth,
            String skillId,
            @Nullable String sourceTag
    ) {
        if (!target.isValid() || target.isDead()) return;
        double primaryRes = readTargetResistance(target, primaryDt.resistanceStatSlot());
        double secondaryRes = secondaryDt != null ? readTargetResistance(target, secondaryDt.resistanceStatSlot()) : 0.0;

        double eveDamageMult = 0.0;
        if (hasEntityTag(target, snap.sunderTag())) eveDamageMult += 0.15;
        if (hasEntityTag(target, snap.arcaneEchoTag())) eveDamageMult += 0.15;
        CompiledTag galeTag = snap.galeCritTag();
        boolean hasGale = galeTag.actorSlot() >= 0
                ? session.tags().hasTagSlot(galeTag.actorSlot())
                : session.tags().hasTag(galeTag.tag());
        double eveCrit = hasGale ? 0.25 : 0.0;

        DamagePipeline.CompiledEvalOut out = SCRATCH.get().evalOut;
        DamagePipeline.evaluateCompiled(
                amount, 0.0, primaryDt, secondaryDt, convertRatio,
                cc, cd, critRoll,
                0.0, 1.0, 0.0, primaryRes, secondaryRes, target.getAbsorptionAmount(),
                lifestealRatio, 0.0,
                0.0, eveCrit, eveDamageMult, out
        );
        // Copy out all primitives before calling target.damage(...) so nested re-entrant damage calls are safe.
        double totalToApply = out.finalDamage + out.absorbedByShield;
        if (totalToApply <= 0.0) return;
        double primaryDmg = out.primaryDamage;
        double secondaryDmg = out.secondaryDamage;
        boolean pBypass = primaryDt.bypassArmor() || out.primaryBypassArmor;
        boolean hasSec = secondaryDt != null && secondaryDmg > 0.0;
        boolean sBypass = hasSec && (secondaryDt.bypassArmor() || out.secondaryBypassArmor);
        boolean critical = out.critical;
        double lifestealHeal = out.lifestealHeal;

        UUID actorId = actor.getUniqueId();
        DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
            if (pBypass && (!hasSec || sBypass)) {
                DamageSource src = DamageSource.builder(DamageType.GENERIC)
                        .withCausingEntity(actor).withDirectEntity(actor).build();
                target.damage(totalToApply, src);
            } else {
                double bypassAmt = (pBypass ? primaryDmg : 0.0) + (sBypass ? secondaryDmg : 0.0);
                double normalAmt = Math.max(0.0, totalToApply - bypassAmt);
                if (armorPen > 0.0 && normalAmt > 0.0) {
                    double penetrated = normalAmt * armorPen;
                    bypassAmt += penetrated;
                    normalAmt -= penetrated;
                }
                if (normalAmt > 0.0) {
                    target.damage(normalAmt, actor);
                }
                if (bypassAmt > 0.0 && target.isValid() && !target.isDead()) {
                    int prevNoDmg = target.getNoDamageTicks();
                    target.setNoDamageTicks(0);
                    DamageSource src = DamageSource.builder(DamageType.GENERIC)
                            .withCausingEntity(actor).withDirectEntity(actor).build();
                    target.damage(bypassAmt, src);
                    target.setNoDamageTicks(prevNoDmg);
                }
            }
        });
        if (lifestealHeal > 0.05) {
            if (!CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(actor)) {
                if (actor.isOnline() && !actor.isDead()) {
                    actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + lifestealHeal));
                }
            } else {
                scheduler.runForEntity(actor, () -> {
                    if (!actor.isOnline() || actor.isDead()) return;
                    actor.setHealth(Math.min(RuntimeInvocation.maxHp(actor), actor.getHealth() + lifestealHeal));
                }, null);
            }
        }

        int critSlot = snap.critTriggerSlot();
        TriggerSink sink = this.eventSink;
        if (critical && critSlot >= 0 && sink != null) {
            if (!CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(actor)) {
                if (actor.isOnline()) {
                    DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
                        TriggerPayload critPayload = EventSubscriptionHub.borrowPayload(actor, "crit", target.getLocation());
                        try {
                            critPayload.primaryEntity = target;
                            critPayload.eventDamage = totalToApply;
                            sink.dispatchSlot(actor, critSlot, critPayload);
                        } finally {
                            EventSubscriptionHub.releasePayload(critPayload);
                        }
                    });
                }
            } else {
                Location targetLoc = target.getLocation();
                scheduler.runForEntity(actor, () -> {
                    if (!actor.isOnline()) return;
                    DamagePipeline.runWithOriginAtDepth(actorId, skillId, sourceTag, nextDepth, () -> {
                        TriggerPayload critPayload = new TriggerPayload(actor, "crit", targetLoc);
                        critPayload.primaryEntity = target;
                        critPayload.eventDamage = totalToApply;
                        sink.dispatchSlot(actor, critSlot, critPayload);
                    });
                }, null);
            }
        }
    }

    private double readTargetResistance(LivingEntity target, int resistanceStatSlot) {
        if (resistanceStatSlot < 0 || !(target instanceof Player tp)) return 0.0;
        WeavePlayerManager.Session ts = players.session(tp.getUniqueId());
        if (ts == null) return 0.0;
        double[] tStats = ts.statValues();
        return resistanceStatSlot < tStats.length ? tStats[resistanceStatSlot] : 0.0;
    }

    @Override
    public boolean isInCombat(UUID playerId) {
        Long last = lastCombatMs.get(playerId);
        if (last == null) return false;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        long timeout = snap != null ? snap.runtimeRules().combatTimeoutMs() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.combatTimeoutMs();
        return (System.currentTimeMillis() - last) <= timeout;
    }

    @Override
    public void grantFallImmunity(UUID playerId, long durationMs) {
        long until = System.currentTimeMillis() + Math.max(0L, durationMs);
        fallImmunityUntilMs.merge(playerId, until, Math::max);
    }

    @Override
    public void grantKnockbackImmunity(UUID playerId, long durationMs) {
        long until = System.currentTimeMillis() + Math.max(0L, durationMs);
        knockbackImmunityUntilMs.merge(playerId, until, Math::max);
    }

    @Override
    public double consumeResource(UUID playerId, int resourceSlot, double maxAmount, long pauseRegenMs) {
        if (players == null || resourceSlot < 0 || maxAmount <= 0.0) return 0.0;
        var session = players.session(playerId);
        if (session == null) return 0.0;
        double[] vals = session.resourceValues();
        if (resourceSlot >= vals.length) return 0.0;
        double have = vals[resourceSlot];
        double spent = Math.min(have, maxAmount);
        if (spent > 0.0) {
            vals[resourceSlot] = Math.max(0.0, have - spent);
            session.refreshResourceSnapshot();
        }
        if (pauseRegenMs > 0L) {
            session.pauseResourceRegen(resourceSlot, pauseRegenMs);
        }
        return spent;
    }

    @Override
    public double resourceBalance(UUID playerId, int resourceSlot) {
        if (players == null || resourceSlot < 0) return 0.0;
        var session = players.session(playerId);
        if (session == null) return 0.0;
        double[] vals = session.resourceValues();
        return resourceSlot < vals.length ? vals[resourceSlot] : 0.0;
    }

    @Override
    public void pauseResourceRegen(UUID playerId, int resourceSlot, long durationMs) {
        if (players == null || resourceSlot < 0 || durationMs <= 0L) return;
        var session = players.session(playerId);
        if (session != null) session.pauseResourceRegen(resourceSlot, durationMs);
    }

    @Override
    public int stopSkillToggles(Player actor, WeaveKey skillId, @Nullable String behaviorFilter) {
        ToggleStopHandler handler = this.toggleStopHandler;
        return handler != null ? handler.stop(actor, skillId, behaviorFilter) : 0;
    }

    @Override
    public void applyTimedStat(Player actor, String sourceId, int statSlot, StatOperation operation, double amount, long durationTicks) {
        if (players != null && actor != null && statSlot >= 0 && durationTicks > 0L) {
            players.applyTimedStat(actor, sourceId, statSlot, operation, amount, durationTicks);
        }
    }

    @Override
    public void applyEntityTag(LivingEntity target, CompiledTag compiled, long durationTicks, String source) {
        if (target instanceof Player tp) {
            var s = players.session(tp.getUniqueId());
            if (s != null) {
                WeaveRegistrySnapshot snap = snapshotSupplier.get();
                int maxStacks = snap != null ? snap.runtimeRules().maxEntityTagStacks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.maxEntityTagStacks();
                long pulsePeriod = snap != null ? snap.runtimeRules().pulsePeriodTicks() : WeaveRegistrySnapshot.RuntimeRules.DEFAULTS.pulsePeriodTicks();
                boolean subPulse = scheduler != null && durationTicks > 0L && durationTicks < pulsePeriod;
                long storedDuration = subPulse ? durationTicks + pulsePeriod : Math.max(0L, durationTicks);
                var inst = s.tags().add(compiled.tag(), 1, maxStacks, storedDuration, s.currentTick(), source);
                if (subPulse) {
                    scheduler.runForEntityLater(tp, () -> s.tags().removeIfUnchanged(compiled.tag(), inst), null, durationTicks);
                }
            }
            return;
        }
        String key = compiled.scoreboardKey();
        scheduler.runHereOrForEntity(target, () -> {
            if (!target.isValid()) return;
            target.addScoreboardTag(key);
            if (durationTicks > 0L) {
                scheduler.runForEntityLater(target, () -> {
                    if (target.isValid()) target.removeScoreboardTag(key);
                }, null, durationTicks);
            }
        }, null);
    }

    @Override
    public boolean removeEntityTag(LivingEntity target, CompiledTag compiled) {
        if (target instanceof Player tp) {
            var s = players.session(tp.getUniqueId());
            return s != null && s.tags().remove(compiled.tag());
        }
        String key = compiled.scoreboardKey();
        if (!com.aether.weave.engine.runtime.CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
            return target.removeScoreboardTag(key);
        }
        scheduler.runForEntity(target, () -> {
            if (target.isValid()) target.removeScoreboardTag(key);
        }, null);
        return true;
    }

    @Override
    public boolean hasEntityTag(LivingEntity target, CompiledTag compiled) {
        if (target instanceof Player tp) {
            var s = players.session(tp.getUniqueId());
            if (s == null) return false;
            return compiled.actorSlot() >= 0 ? s.tags().hasTagSlot(compiled.actorSlot()) : s.tags().hasTag(compiled.tag());
        }
        Set<String> tags = target.getScoreboardTags();
        if (tags.isEmpty()) return false;
        String exactKey = compiled.scoreboardKey();
        if (tags.contains(exactKey)) return true;
        int exactLen = exactKey.length();
        for (String st : tags) {
            int stLen = st.length();
            if (stLen >= exactLen && (stLen == exactLen || st.charAt(exactLen) == '.')
                    && st.regionMatches(true, 0, exactKey, 0, exactLen)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean hasActorTag(UUID playerId, CompiledTag compiled) {
        var s = players.session(playerId);
        if (s == null) return false;
        return compiled.actorSlot() >= 0 ? s.tags().hasTagSlot(compiled.actorSlot()) : s.tags().hasTag(compiled.tag());
    }

    @Override
    public boolean hasSourceTag(String prefix) {
        return DamagePipeline.currentHasSourceTag(prefix);
    }

    @Override
    public StateMutation mutateState(
            UUID playerId, String key, @Nullable UUID targetId, boolean persist,
            @Nullable Double setVal, double add, double max, long durationTicks,
            double triggerAt, boolean clearOnTrigger, boolean consumeTriggerValue
    ) {
        var s = players.session(playerId);
        if (s == null) return new StateMutation(0.0, 0, 0.0, false);
        var out = s.state().stateStore().mutate(key, targetId, persist, setVal, add, max, durationTicks, triggerAt, clearOnTrigger, consumeTriggerValue, s.currentTick());
        if (persist) players.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        return new StateMutation(out.current(), out.triggerCount(), out.remainder(), out.triggered());
    }

    @Override
    public void clearState(UUID playerId, String key, @Nullable UUID targetId) {
        var s = players.session(playerId);
        if (s != null) s.state().stateStore().clear(key, targetId);
    }

    @Override
    public void incrementCounter(UUID playerId, WeaveKey skillId, String counter, double delta) {
        var s = players.session(playerId);
        var snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        SkillDefinition def = snap.skill(skillId);
        if (def == null) return;
        var unlocked = LearningTransactionEngine.incrementCounter(def, s.state(), counter, delta, System.currentTimeMillis());
        players.markDirty(playerId, ProfileState.DIRTY_SKILLS | (unlocked.isEmpty() ? 0 : ProfileState.DIRTY_MILESTONES));
        Player p = Bukkit.getPlayer(playerId);
        if (p != null) {
            for (MilestoneSpec ms : unlocked) rewardMilestone(p, def, ms);
        }
    }

    @Override
    public void grantMilestone(UUID playerId, WeaveKey skillId, String milestoneId) {
        var s = players.session(playerId);
        var snap = snapshotSupplier.get();
        if (s == null || snap == null) return;
        SkillDefinition def = snap.skill(skillId);
        if (def == null) return;
        MilestoneSpec ms = LearningTransactionEngine.grantMilestone(def, s.state(), milestoneId, System.currentTimeMillis());
        if (ms != null) {
            players.markDirty(playerId, ProfileState.DIRTY_MILESTONES);
            Player p = Bukkit.getPlayer(playerId);
            if (p != null) rewardMilestone(p, def, ms);
        }
    }

    private void rewardMilestone(Player player, SkillDefinition skill, MilestoneSpec ms) {
        if (ms.rewardXp() > 0.0) {
            players.grantDisciplineXp(player.getUniqueId(), skill.disciplineId(), ms.rewardXp());
        }
        for (String line : ms.rewardActions()) {
            Action compiled = actionCache.get(line);
            if (compiled != null) compiled.execute(EvalContext.of(plugin, player));
        }
        players.syncAdvancements(player, false);
    }

    @Override
    public void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount) {
        players.grantDisciplineXp(playerId, disciplineId, amount);
    }

    @Override
    public void grantAllDisciplinesXp(UUID playerId, double totalXp) {
        players.grantAllDisciplinesXp(playerId, totalXp);
    }

    @Override
    public int rollLootPool(WeaveKey poolId, int skillLevel, Player actor, Location loc, boolean directInventory) {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || loc.getWorld() == null) return 0;
        CompiledLootPool pool = compiledLootPoolsFor(snap).get(poolId);
        if (pool == null || pool.entries.length == 0 || pool.totalWeight <= 0.0) return 0;
        int dropped = 0;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int r = 0; r < pool.rolls; r++) {
            double pick = rng.nextDouble() * pool.totalWeight;
            int idx = Arrays.binarySearch(pool.cdf, pick);
            if (idx < 0) idx = -idx - 1;
            if (idx >= pool.entries.length) idx = pool.entries.length - 1;
            CompiledLootEntry chosen = pool.entries[idx];
            double effChance = Math.min(1.0, chosen.chance + pool.bonusChancePerLevel * skillLevel);
            if (rng.nextDouble() > effChance) continue;
            ItemStack stack = chosen.isCustom
                    ? CustomItemRegistry.build(chosen.itemKey)
                    : (chosen.material != null ? new ItemStack(chosen.material) : null);
            if (stack == null || stack.getType().isAir()) continue;
            int amt = chosen.minAmount == chosen.maxAmount
                    ? chosen.minAmount
                    : rng.nextInt(chosen.minAmount, chosen.maxAmount + 1);
            stack.setAmount(amt);
            if (directInventory) {
                var left = actor.getInventory().addItem(stack);
                left.values().forEach(rem -> loc.getWorld().dropItemNaturally(loc, rem));
            } else {
                loc.getWorld().dropItemNaturally(loc, stack);
            }
            dropped++;
        }
        return dropped;
    }

    private Map<WeaveKey, CompiledLootPool> compiledLootPoolsFor(WeaveRegistrySnapshot snap) {
        long gen = snap.generation();
        if (this.lootCacheGeneration == gen) return this.compiledLootPools;
        Map<WeaveKey, LootPoolDefinition> raw = snap.lootPools();
        if (raw.isEmpty()) {
            this.compiledLootPools = Map.of();
            this.lootCacheGeneration = gen;
            return Map.of();
        }
        Map<WeaveKey, CompiledLootPool> built = new HashMap<>(raw.size() * 2);
        for (var e : raw.entrySet()) {
            LootPoolDefinition def = e.getValue();
            List<LootEntry> list = def.entries();
            CompiledLootEntry[] entries = new CompiledLootEntry[list.size()];
            double[] cdf = new double[list.size()];
            double sum = 0.0;
            for (int i = 0; i < list.size(); i++) {
                LootEntry le = list.get(i);
                boolean custom = CustomItemRegistry.hasPrefix(le.item());
                Material mat = custom ? null : Material.matchMaterial(le.item());
                entries[i] = new CompiledLootEntry(le.item(), custom, mat, le.minAmount(), le.maxAmount(), le.chance());
                sum += le.weight();
                cdf[i] = sum;
            }
            built.put(e.getKey(), new CompiledLootPool(def.rolls(), def.bonusChancePerLevel(), sum, cdf, entries));
        }
        this.compiledLootPools = built;
        this.lootCacheGeneration = gen;
        return built;
    }

    @Override
    public int triggerSkill(Player actor, WeaveKey skillId, InvocationContext parentCtx) {
        SkillTriggerHandler handler = this.skillTriggerHandler;
        return handler != null ? handler.trigger(actor, skillId, parentCtx) : 0;
    }

    @Override
    public void playCues(CompiledCueBatch cues, Location origin, @Nullable Player actor, @Nullable Location endPoint, InvocationContext ctx) {
        if (cues != null && !cues.isEmpty()) {
            cuePlayer.playBatch(cues, origin, actor, endPoint, ctx);
        }
    }

    public com.aether.action.ActionRegistry actionRegistry() { return actionRegistry; }

    @Override
    public void executeAction(Player actor, Action action) {
        action.execute(EvalContext.of(plugin, actor));
    }

    @Override
    public void executeActionLine(Player actor, String resolved) {
        Action compiled = actionCache.get(resolved);
        if (compiled != null) executeAction(actor, compiled);
    }

    @Override
    public void sendActionBarComponent(Player player, String channel, Component content, long durationMs) {
        hud.pushActionBar(player, channel, HudCompositor.Priority.HINT, content, durationMs);
    }

    @Override
    public void sendActionBar(Player player, String channel, String miniMessage, long durationMs) {
        MessageBundle msgs = messagesSupplier.get();
        hud.pushActionBar(player, channel, HudCompositor.Priority.HINT,
                WeaveTextHelper.render(msgs, msgs.resolveLocale(player), miniMessage), durationMs);
    }

    @Override
    public void sendLocalizedActionBar(Player player, String channel, String messageKey, long durationMs, Object... args) {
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

    @Override
    public void clearActionBar(Player player, String channel) {
        hud.clearChannel(player, channel);
    }

    @Override public void scheduleEntity(Entity entity, Runnable task) { scheduler.runForEntity(entity, task, null); }
    @Override public void scheduleEntityLater(Entity entity, long delayTicks, Runnable task) {
        scheduler.runForEntityLater(entity, task, null, Math.max(1L, delayTicks));
    }
    @Override public void scheduleEntityLater(Entity entity, long delayTicks, Runnable task, @Nullable Runnable retired) {
        scheduler.runForEntityLater(entity, task, retired, Math.max(1L, delayTicks));
    }
    @Override public void scheduleLocation(Location loc, Runnable task) { scheduler.runAtLocation(loc, task); }
    @Override public void scheduleLocationLater(Location loc, long delayTicks, Runnable task) {
        scheduler.runAtLocationLater(loc, task, Math.max(1L, delayTicks));
    }
    @Override public void runHereOrAtLocation(Location loc, Runnable task) { scheduler.runHereOrAtLocation(loc, task); }
    @Override public void runAsync(Runnable task) { scheduler.runAsync(task); }

    @Override
    public int forEachEntity(TargetSet targets, Predicate<LivingEntity> action) {
        int hits = 0;
        if (targets.singleEntity != null) {
            LivingEntity target = targets.singleEntity;
            if (!com.aether.weave.engine.runtime.CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
                if (action.test(target)) hits++;
            } else {
                target.getScheduler().execute(plugin, () -> action.test(target), null, 1L);
                hits++;
            }
        } else if (targets.entities != null) {
            for (LivingEntity target : targets.entities) {
                if (!com.aether.weave.engine.runtime.CoreEffect.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(target)) {
                    if (action.test(target)) hits++;
                } else {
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
        if (type == com.aether.action.ActionRegistry.class) return type.cast(actionRegistry);
        return (T) capabilities.get(type);
    }
}

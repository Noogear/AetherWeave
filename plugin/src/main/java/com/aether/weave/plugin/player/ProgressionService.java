package com.aether.weave.plugin.player;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.AbsorbOutcome;
import com.aether.weave.api.model.LoomModels.LoomBoardSpec;
import com.aether.weave.api.model.LoomModels.RuneProgress;
import com.aether.weave.api.model.LoomModels.RuneRarity;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.TriggerSink;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.combat.CombatStateTracker;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.trigger.EventSubscriptionHub;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Handles discipline XP grants, points, augment socketing, aspect discovery, and 2D Loom Board mutations. */
public final class ProgressionService {

    private static final ThreadLocal<Boolean> IN_XP_GAIN_DISPATCH = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final PlayerSessionStore sessions;
    private final PlayerLifecycleBus lifecycleBus;
    private final SkillTransactionService skillTx;
    private final CombatStateTracker combatState;
    private final WeaveStorage storage;
    private final AetherScheduler scheduler;
    private final HudCompositor hud;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final Supplier<@Nullable AdvancementSignalService> signalsSupplier;
    private final ConcurrentHashMap<UUID, WeaveKey> recentAspects = new ConcurrentHashMap<>();

    public ProgressionService(
            PlayerSessionStore sessions,
            PlayerLifecycleBus lifecycleBus,
            SkillTransactionService skillTx,
            CombatStateTracker combatState,
            WeaveStorage storage,
            AetherScheduler scheduler,
            HudCompositor hud,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier,
            Supplier<@Nullable AdvancementSignalService> signalsSupplier
    ) {
        this.sessions = sessions;
        this.lifecycleBus = lifecycleBus;
        this.skillTx = skillTx;
        this.combatState = combatState;
        this.storage = storage;
        this.scheduler = scheduler;
        this.hud = hud;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
        this.signalsSupplier = signalsSupplier;
    }

    public @Nullable LearningTransactionEngine.XpGainOutcome grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount) {
        PlayerSession session = sessions.session(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return null;
        DisciplineDefinition disc = snap.discipline(disciplineId);
        if (disc == null) return null;
        var out = LearningTransactionEngine.grantDisciplineXp(snap, session.state(), disc, amount, System.currentTimeMillis());
        storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES | ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            hud.showXpBossBar(player, messagesSupplier.get(), disc, amount, out);
            if (out.leveledUp()) {
                Bukkit.getPluginManager().callEvent(new WeaveEvents.DisciplineLevelUpEvent(
                        playerId, disciplineId, out.oldLevel(), out.newLevel(), out.pointsGranted()));
                advTracker.sendDisciplineLevelUpToast(player, disc, out.newLevel(), out.pointsGranted());
            }
            if (out.anyLevelUp()) {
                List<FoldModule> unlockedAugs = LearningTransactionEngine.syncAutoUnlockedRunes(snap, session.state());
                List<FoldModule> unlockedConduits = LearningTransactionEngine.syncAutoUnlockedConduits(snap, session.state());
                if (!unlockedAugs.isEmpty() || !unlockedConduits.isEmpty()) {
                    storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS);
                    var msgs = messagesSupplier.get();
                    var loc = msgs.resolveLocale(player);
                    for (FoldModule ad : unlockedAugs) {
                        msgs.sendArgs(player, "augment.auto-unlocked", "augment", WeaveTextHelper.resolveMarkup(msgs, loc, ad.baseDisplay().name()));
                    }
                    for (FoldModule cd : unlockedConduits) {
                        msgs.sendArgs(player, "augment.auto-unlocked", "augment", WeaveTextHelper.resolveMarkup(msgs, loc, cd.baseDisplay().name()));
                    }
                    AdvancementSignalService sig = signalsSupplier.get();
                    if (sig != null) sig.runes(player, session.state().runes().size());
                }
                sessions.rebuildPlayer(player, session, snap, false);
            } else {
                session.refreshViewSnapshot(snap);
                session.setAdvSyncPending(true);
            }
            dispatchSkillXpGain(player, snap, amount);
        } else {
            session.refreshViewSnapshot(snap);
        }
        lifecycleBus.fireUiRefresh(playerId);
        return out;
    }

    private void dispatchSkillXpGain(Player player, WeaveRegistrySnapshot snap, double gain) {
        TriggerSink sink = lifecycleBus.skillXpGainSink();
        int slot = snap.skillXpGainTriggerSlot();
        if (sink == null || gain <= 0.0 || slot < 0) return;
        if (Bukkit.getServer() == null || !FoldRuntime.IS_FOLIA || Bukkit.isOwnedByCurrentRegion(player)) {
            dispatchSkillXpGainGuarded(player, slot, sink, gain);
        } else {
            scheduler.runForEntity(player, () -> {
                if (player.isOnline()) dispatchSkillXpGainGuarded(player, slot, sink, gain);
            }, null);
        }
    }

    public static boolean dispatchSkillXpGainGuarded(Player player, int slot, TriggerSink sink, double gain) {
        if (gain <= 0.0 || Boolean.TRUE.equals(IN_XP_GAIN_DISPATCH.get())) return false;
        IN_XP_GAIN_DISPATCH.set(Boolean.TRUE);
        TriggerPayload ctx = EventSubscriptionHub.borrowPayload(player, "skill_xp_gain", null);
        try {
            ctx.expAmount = gain;
            ctx.countDelta = gain;
            sink.dispatchSlot(player, slot, ctx);
            return true;
        } finally {
            EventSubscriptionHub.releasePayload(ctx);
            IN_XP_GAIN_DISPATCH.set(Boolean.FALSE);
        }
    }

    public void grantAllDisciplinesXp(UUID playerId, double totalXp) {
        if (totalXp <= 0.01) return;
        PlayerSession session = sessions.session(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return;
        var excluded = snap.runtimeRules().excludedShareXpDisciplines();
        List<DisciplineDefinition> gameplay = new ArrayList<>();
        for (DisciplineDefinition d : snap.disciplines().values()) {
            if (d.enabled() && !excluded.contains(d.id().key())) gameplay.add(d);
        }
        if (gameplay.isEmpty()) return;
        double share = totalXp / gameplay.size();
        long now = System.currentTimeMillis();
        boolean anyLevelUp = false;
        for (DisciplineDefinition disc : gameplay) {
            if (LearningTransactionEngine.grantDisciplineXp(snap, session.state(), disc, share, now).anyLevelUp()) {
                anyLevelUp = true;
            }
        }
        storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES | ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (anyLevelUp && player != null && player.isOnline()) {
            sessions.rebuildPlayer(player, session, snap, false);
        } else {
            session.refreshViewSnapshot(snap);
            session.setAdvSyncPending(true);
        }
        lifecycleBus.fireUiRefresh(playerId);
    }

    public boolean grantPoints(UUID playerId, int amount, @Nullable WeaveKey disciplineId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null || amount <= 0) return false;
        if (disciplineId == null) {
            session.state().setGlobalPoints(session.state().globalPoints() + amount);
            storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        } else {
            DisciplineProgress cur = session.state().disciplines().computeIfAbsent(
                    disciplineId, id -> new DisciplineProgress(id, 0.0, 1, 0, System.currentTimeMillis()));
            session.state().disciplines().put(disciplineId, new DisciplineProgress(
                    disciplineId, cur.xp(), cur.level(), cur.spendablePoints() + amount, cur.unlockedAtMs()));
            storage.markDirty(playerId, ProfileState.DIRTY_DISCIPLINES);
        }
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            advTracker.syncPlayer(player, false);
            session.setAdvSyncPending(false);
            session.setLastAdvSyncTick(session.currentTick());
        }
        lifecycleBus.fireUiRefresh(playerId);
        return true;
    }

    public TransactionResult socketAugment(UUID playerId, WeaveKey skillId, WeaveKey augmentId, boolean requireCatalogUnlock) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        return skillTx.withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var outcome = LearningTransactionEngine.socketAugment(snap, session.state(), skillId, augmentId, requireCatalogUnlock);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) sessions.rebuildPlayer(player, session, snap, false);
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public TransactionResult unsocketAugment(UUID playerId, WeaveKey skillId, WeaveKey augmentId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        return skillTx.withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var outcome = LearningTransactionEngine.unsocketAugment(session.state(), skillId, augmentId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) sessions.rebuildPlayer(player, session, snap, false);
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public boolean unlockAugment(UUID playerId, WeaveKey augmentId, int tier) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return false;
        var existing = session.state().runes().get(augmentId);
        int nextRank = Math.max(existing != null ? existing.rank() : 0, Math.max(1, tier));
        session.state().runes().put(augmentId, new RuneProgress(
                augmentId, nextRank, existing != null ? existing.copies() : 0,
                existing != null ? existing.unlockedAtMs() : System.currentTimeMillis()));
        storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        Player online = Bukkit.getPlayer(playerId);
        AdvancementSignalService sig = signalsSupplier.get();
        if (sig != null && online != null && online.isOnline()) sig.runes(online, session.state().runes().size());
        lifecycleBus.fireUiRefresh(playerId);
        return true;
    }

    public @Nullable WeaveKey recentAspect(UUID playerId) { return recentAspects.get(playerId); }

    public void forgetPlayer(UUID playerId) { recentAspects.remove(playerId); }

    public void recordAspectActivity(Player player, WeaveKey aspectId) {
        UUID pid = player.getUniqueId();
        recentAspects.put(pid, aspectId);
        PlayerSession session = sessions.session(pid);
        if (session == null) return;
        if (session.state().discoveredAspects().add(aspectId)) {
            storage.markDirty(pid, ProfileState.DIRTY_PLAYER);
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var disc = snap != null ? snap.discipline(aspectId) : null;
            if (disc != null && player.isOnline()) {
                player.playSound(player.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.7f, 1.3f);
                MessageBundle msgs = messagesSupplier.get();
                Locale loc = msgs.resolveLocale(player);
                String titleRaw = msgs.raw(loc, "hud.aspect-discovered-title");
                if (titleRaw == null || titleRaw.isBlank()) titleRaw = "<#c084fc>✦ New Aether Aspect Sensed</#c084fc>";
                hud.showTitle(player,
                        WeaveTextHelper.renderForPlayer(msgs, player, titleRaw),
                        WeaveTextHelper.renderForPlayer(msgs, player, disc.display().name()),
                        8, 36, 12);
            }
        }
    }

    public TransactionResult applyLoomBoard(Player player, LoomBoardSpec nextBoard, boolean bypassOwnership) {
        UUID playerId = player.getUniqueId();
        if (combatState.isInCombat(playerId)) return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        return skillTx.withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            var previousResonance = session.state().activeLoomBoard().activeResonance();
            var outcome = LearningTransactionEngine.applyLoomBoard(snap, session.state(), nextBoard, bypassOwnership);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                CompiledPlayerBrain prevCompiled = session.compiled();
                sessions.rebuildPlayer(player, session, snap, false);
                var resonance = session.state().activeLoomBoard().activeResonance();
                AdvancementSignalService sig = signalsSupplier.get();
                if (sig != null && resonance != null && !resonance.equals(previousResonance)) sig.resonance(player, resonance);
                lifecycleBus.fireToggleCleanup(player, session, prevCompiled, session.compiled());
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public @Nullable AbsorbOutcome absorbRune(UUID playerId, WeaveKey tileId, int copies) {
        PlayerSession session = sessions.session(playerId);
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return null;
        FoldModule aug = snap.rune(tileId);
        FoldModule con = aug == null ? snap.conduit(tileId) : null;
        if (aug == null && con == null) return null;
        RuneRarity rarity = aug != null && aug.asRune() != null ? aug.asRune().rarity()
                : (con != null && con.asConduit() != null ? con.asConduit().rarity() : RuneRarity.COMMON);
        var out = LearningTransactionEngine.absorbRuneCopies(session.state(), tileId, rarity, copies, System.currentTimeMillis());
        storage.markDirty(playerId, ProfileState.DIRTY_AUGMENTS | (out.gainedDust() > 0 ? ProfileState.DIRTY_PLAYER : 0));
        Player player = Bukkit.getPlayer(playerId);
        if (out.rankUps() > 0 && player != null && player.isOnline()) {
            sessions.rebuildPlayer(player, session, snap, false);
        } else {
            session.refreshViewSnapshot(snap);
        }
        AdvancementSignalService sig = signalsSupplier.get();
        if (sig != null && player != null && player.isOnline()) sig.runes(player, session.state().runes().size());
        lifecycleBus.fireUiRefresh(playerId);
        return out;
    }
}

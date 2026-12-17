package com.aether.weave.plugin.player;

import com.aether.runtime.tx.TransactionGate;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.event.WeaveEvents;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.api.profile.ProfileModels.TempSkillGrant;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.combat.CombatStateTracker;
import com.aether.weave.plugin.storage.WeaveStorage;
import com.aether.weave.plugin.ui.WeaveProjectionProvider;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Transactional skill learning, unlearning, equipping, loadouts, preferences, and temporary grants. */
public final class SkillTransactionService implements AutoCloseable {

    private final PlayerSessionStore sessions;
    private final PlayerLifecycleBus lifecycleBus;
    private final CombatStateTracker combatState;
    private final WeaveStorage storage;
    private final WeaveProjectionProvider advTracker;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<@Nullable AdvancementSignalService> signalsSupplier;
    private final TransactionGate txGate = new TransactionGate();

    public SkillTransactionService(
            PlayerSessionStore sessions,
            PlayerLifecycleBus lifecycleBus,
            CombatStateTracker combatState,
            WeaveStorage storage,
            WeaveProjectionProvider advTracker,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<@Nullable AdvancementSignalService> signalsSupplier
    ) {
        this.sessions = sessions;
        this.lifecycleBus = lifecycleBus;
        this.combatState = combatState;
        this.storage = storage;
        this.advTracker = advTracker;
        this.snapshotSupplier = snapshotSupplier;
        this.signalsSupplier = signalsSupplier;
    }

    public TransactionResult withTxGate(UUID playerId, Supplier<TransactionResult> action) {
        var permitOpt = txGate.tryAcquire("weave_tx", playerId.toString(), Duration.ofSeconds(3));
        if (permitOpt.isEmpty()) return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.busy", Map.of());
        try (var _ = permitOpt.get()) {
            return action.get();
        }
    }

    public boolean hasAugmentDiscount(WeaveRegistrySnapshot snap, ProfileState state) {
        return LearningTransactionEngine.hasSynergyTag(snap, state, snap.augmentDiscountTag());
    }

    public TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            Player player = Bukkit.getPlayer(playerId);
            SkillProgress before = session.state().skills().get(skillId);
            int oldLv = before != null ? before.learnedLevel() : 0;
            var outcome = LearningTransactionEngine.learnOrUpgrade(
                    snap, session.state(), skillId, gateChecksFor(player), System.currentTimeMillis());
            if (!outcome.result().success()) return outcome.result();
            Bukkit.getPluginManager().callEvent(new WeaveEvents.SkillLearnEvent(playerId, skillId, oldLv, outcome.result().newLevel()));
            storage.markDirty(playerId, outcome.dirtyMask());
            if (player != null && player.isOnline()) {
                sessions.rebuildPlayer(player, session, snap, false);
                FoldModule def = snap.skill(skillId);
                if (def != null) {
                    advTracker.sendSkillToast(player, def, outcome.result().newLevel());
                    AdvancementSignalService sig = signalsSupplier.get();
                    if (sig != null) sig.level(player, def, outcome.result().newLevel());
                }
                lifecycleBus.fireLifecycle(player, oldLv == 0 ? "learn" : "upgrade");
            }
            lifecycleBus.fireUiRefresh(playerId);
            return outcome.result();
        });
    }

    public TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        if (combatState.isInCombat(playerId)) return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            Player player = Bukkit.getPlayer(playerId);
            CompiledPlayerBrain prevCompiled = session.compiled();
            SkillProgress before = session.state().skills().get(skillId);
            int oldLv = before != null ? before.learnedLevel() : 0;
            var outcome = LearningTransactionEngine.unlearn(
                    snap, session.state(), skillId, cascade, gateChecksFor(player), System.currentTimeMillis());
            if (!outcome.result().success()) return outcome.result();
            Bukkit.getPluginManager().callEvent(new WeaveEvents.SkillUnlearnEvent(
                    playerId, skillId, oldLv, 0, outcome.result().pointsDelta()));
            storage.markDirty(playerId, outcome.dirtyMask());
            if (player != null && player.isOnline()) {
                lifecycleBus.fireLifecycle(player, "unlearn");
                sessions.rebuildPlayer(player, session, snap, false);
                lifecycleBus.fireToggleCleanup(player, session, prevCompiled, session.compiled());
            }
            lifecycleBus.fireUiRefresh(playerId);
            return outcome.result();
        });
    }

    public TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        if (combatState.isInCombat(playerId)) return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            CompiledPlayerBrain prevCompiled = session.compiled();
            var outcome = LearningTransactionEngine.setEquipped(snap, session.state(), skillId, equipped);
            if (outcome.result().success() && outcome.dirtyMask() != 0) {
                storage.markDirty(playerId, outcome.dirtyMask());
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    if (!equipped) lifecycleBus.fireLifecycle(player, "unequip");
                    sessions.rebuildPlayer(player, session, snap, false);
                    if (!equipped) lifecycleBus.fireToggleCleanup(player, session, prevCompiled, session.compiled());
                    if (equipped) lifecycleBus.fireLifecycle(player, "equip");
                }
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public void saveLoadout(UUID playerId, String loadoutId, String displayName) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return;
        storage.markDirty(playerId, LearningTransactionEngine.saveLoadout(session.state(), loadoutId, displayName));
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        lifecycleBus.fireUiRefresh(playerId);
    }

    public TransactionResult deleteLoadout(UUID playerId, String loadoutId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        return withTxGate(playerId, () -> {
            var outcome = LearningTransactionEngine.deleteLoadout(session.state(), loadoutId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                WeaveRegistrySnapshot snap = snapshotSupplier.get();
                if (snap != null) session.refreshViewSnapshot(snap);
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public TransactionResult switchLoadout(UUID playerId, String loadoutId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return TransactionResult.fail(TransactionResult.Code.BUSY, "cmd.player-not-loaded", Map.of());
        if (combatState.isInCombat(playerId)) return TransactionResult.fail(TransactionResult.Code.BUSY, "tx.in-combat", Map.of());
        return withTxGate(playerId, () -> {
            WeaveRegistrySnapshot snap = snapshotSupplier.get();
            CompiledPlayerBrain prevCompiled = session.compiled();
            Player player = Bukkit.getPlayer(playerId);
            var outcome = LearningTransactionEngine.switchLoadout(snap, session.state(), loadoutId);
            if (outcome.result().success()) {
                storage.markDirty(playerId, outcome.dirtyMask());
                if (player != null && player.isOnline()) {
                    lifecycleBus.fireLifecycle(player, "unequip");
                    sessions.rebuildPlayer(player, session, snap, false);
                    lifecycleBus.fireToggleCleanup(player, session, prevCompiled, session.compiled());
                    lifecycleBus.fireLifecycle(player, "equip");
                }
                lifecycleBus.fireUiRefresh(playerId);
            }
            return outcome.result();
        });
    }

    public void bindSlot(UUID playerId, String slotName, @Nullable WeaveKey skillId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return;
        storage.markDirty(playerId, LearningTransactionEngine.bindSlot(session.state(), slotName, skillId));
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null) session.refreshViewSnapshot(snap);
        lifecycleBus.fireUiRefresh(playerId);
    }

    public void updatePreferences(UUID playerId, WeaveKey skillId, Map<String, Object> updates) {
        PlayerSession session = sessions.session(playerId);
        if (session == null || updates.isEmpty()) return;
        int dirty = LearningTransactionEngine.updatePreferences(session.state(), skillId, updates);
        if (dirty != 0) {
            storage.markDirty(playerId, dirty);
            Player player = Bukkit.getPlayer(playerId);
            if (player != null && player.isOnline()) sessions.rebuildPlayer(player, session, snapshotSupplier.get(), false);
            lifecycleBus.fireUiRefresh(playerId);
        }
    }

    public void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return;
        long expires = (duration != null && !duration.isZero() && !duration.isNegative())
                ? System.currentTimeMillis() + duration.toMillis() : 0L;
        session.state().tempSkills().put(skillId, new TempSkillGrant(skillId, Math.max(1, level), remember, expires, source));
        if (remember) storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) sessions.rebuildPlayer(player, session, snapshotSupplier.get(), false);
        lifecycleBus.fireUiRefresh(playerId);
    }

    public boolean revokeTempSkill(UUID playerId, WeaveKey skillId) {
        PlayerSession session = sessions.session(playerId);
        if (session == null) return false;
        TempSkillGrant removed = session.state().tempSkills().remove(skillId);
        if (removed == null) return false;
        if (removed.remember()) storage.markDirty(playerId, ProfileState.DIRTY_PLAYER);
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) sessions.rebuildPlayer(player, session, snapshotSupplier.get(), false);
        lifecycleBus.fireUiRefresh(playerId);
        return true;
    }

    private static LearningTransactionEngine.GateChecks gateChecksFor(@Nullable Player player) {
        if (player == null) return LearningTransactionEngine.GateChecks.ALLOW_ALL;
        return new LearningTransactionEngine.GateChecks() {
            @Override public boolean hasPermission(String permission) { return player.hasPermission(permission); }
            @Override public boolean hasAdvancement(String advancementKey) {
                NamespacedKey key = NamespacedKey.fromString(advancementKey);
                if (key == null) return true;
                var adv = Bukkit.getAdvancement(key);
                return adv != null && player.getAdvancementProgress(adv).isDone();
            }
        };
    }

    @Override
    public void close() {
        txGate.close();
    }
}

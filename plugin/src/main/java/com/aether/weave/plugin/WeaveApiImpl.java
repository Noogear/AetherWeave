package com.aether.weave.plugin;

import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.AbsorbOutcome;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated {@link AetherWeaveApi} service implementation registered in Bukkit {@code ServicesManager},
 * keeping {@link AetherWeavePlugin} cleanly separated from public API surface.
 */
final class WeaveApiImpl implements AetherWeaveApi {

    private final WeaveRuntimeBootstrap rt;

    WeaveApiImpl(WeaveRuntimeBootstrap rt) {
        this.rt = rt;
    }

    @Override public PrimitiveMetadata.StrandRegistry strandRegistry() { return rt.strandRegistry; }
    @Override public Collection<DisciplineDefinition> disciplines() { return rt.snapshotRef.get().disciplines().values(); }
    @Override public Optional<DisciplineDefinition> discipline(WeaveKey id) { return Optional.ofNullable(rt.snapshotRef.get().discipline(id)); }
    @Override public Collection<SkillDefinition> skills() { return rt.snapshotRef.get().skills().values(); }
    @Override public Optional<SkillDefinition> skill(WeaveKey id) { return Optional.ofNullable(rt.snapshotRef.get().skill(id)); }
    @Override public Optional<PlayerWeaveView> profile(UUID playerId) { return rt.playerManager.profileView(playerId); }
    @Override public TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId) { return rt.playerManager.learnOrUpgrade(playerId, skillId); }
    @Override public TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade) { return rt.playerManager.unlearn(playerId, skillId, cascade); }
    @Override public TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped) { return rt.playerManager.setEquipped(playerId, skillId, equipped); }
    @Override public void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source) {
        rt.playerManager.grantTempSkill(playerId, skillId, level, remember, duration, source);
    }
    @Override public boolean revokeTempSkill(UUID playerId, WeaveKey skillId) { return rt.playerManager.revokeTempSkill(playerId, skillId); }
    @Override public void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount, String reason) {
        rt.playerManager.grantDisciplineXp(playerId, disciplineId, amount);
    }
    @Override public boolean unlockAugment(UUID playerId, WeaveKey augmentId, int tier) {
        return rt.playerManager.unlockAugment(playerId, augmentId, tier);
    }
    @Override public boolean castSkill(Player player, WeaveKey skillId) {
        WeavePlayerManager.Session session = rt.playerManager.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return false;
        CompiledPlayerWeave.BoundBehavior bound = session.compiled().primaryActiveBehavior(skillId);
        if (bound == null) return false;
        rt.triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return true;
    }
    @Override public boolean castBoundSlot(Player player, int slot) {
        return rt.castingStance != null && rt.castingStance.castSlot(player, slot);
    }
    @Override public @Nullable ItemStack createRuneItem(WeaveKey runeOrConduitId, int amount) {
        WeaveRegistrySnapshot snap = rt.snapshotRef.get();
        return (rt.runeItems != null && snap != null) ? rt.runeItems.createTileItem(snap, runeOrConduitId, amount) : null;
    }
    @Override public @Nullable AbsorbOutcome absorbRune(UUID playerId, WeaveKey runeOrConduitId, int copies) {
        return rt.playerManager.absorbRune(playerId, runeOrConduitId, copies);
    }
}

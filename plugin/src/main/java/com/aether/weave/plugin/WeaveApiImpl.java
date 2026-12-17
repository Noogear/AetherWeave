package com.aether.weave.plugin;

import com.aether.weave.api.AetherWeaveApi;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.AbsorbOutcome;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.plugin.content.ContentRegistryService;
import com.aether.weave.plugin.loom.CastingStanceManager;
import com.aether.weave.plugin.loom.RuneItemService;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.player.ProgressionService;
import com.aether.weave.plugin.player.SkillTransactionService;
import com.aether.weave.plugin.trigger.TriggerDispatcher;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated {@link AetherWeaveApi} service implementation registered in the component container
 * and Bukkit {@code ServicesManager}, delegating strictly to domain services.
 */
public final class WeaveApiImpl implements AetherWeaveApi {

    private final ContentRegistryService content;
    private final PlayerSessionStore sessions;
    private final SkillTransactionService skillTx;
    private final ProgressionService progression;
    private final TriggerDispatcher triggerDispatcher;
    private final CastingStanceManager castingStance;
    private final RuneItemService runeItems;

    public WeaveApiImpl(
            ContentRegistryService content,
            PlayerSessionStore sessions,
            SkillTransactionService skillTx,
            ProgressionService progression,
            TriggerDispatcher triggerDispatcher,
            CastingStanceManager castingStance,
            RuneItemService runeItems
    ) {
        this.content = content;
        this.sessions = sessions;
        this.skillTx = skillTx;
        this.progression = progression;
        this.triggerDispatcher = triggerDispatcher;
        this.castingStance = castingStance;
        this.runeItems = runeItems;
    }

    @Override public PrimitiveMetadata.StrandRegistry strandRegistry() { return content.strandRegistry(); }
    @Override public Collection<DisciplineDefinition> disciplines() { return content.snapshot().disciplines().values(); }
    @Override public Optional<DisciplineDefinition> discipline(WeaveKey id) { return Optional.ofNullable(content.snapshot().discipline(id)); }
    @Override public Collection<FoldModule> modules() { return content.snapshot().modules().values(); }
    @Override public Optional<FoldModule> module(WeaveKey id) { return Optional.ofNullable(content.snapshot().module(id)); }
    @Override public Collection<FoldModule> skills() { return content.snapshot().skills().values(); }
    @Override public Optional<FoldModule> skill(WeaveKey id) { return Optional.ofNullable(content.snapshot().skill(id)); }
    @Override public Optional<PlayerWeaveView> profile(UUID playerId) { return sessions.profileView(playerId); }
    @Override public TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId) { return skillTx.learnOrUpgrade(playerId, skillId); }
    @Override public TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade) { return skillTx.unlearn(playerId, skillId, cascade); }
    @Override public TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped) { return skillTx.setEquipped(playerId, skillId, equipped); }

    @Override
    public void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source) {
        skillTx.grantTempSkill(playerId, skillId, level, remember, duration, source);
    }

    @Override public boolean revokeTempSkill(UUID playerId, WeaveKey skillId) { return skillTx.revokeTempSkill(playerId, skillId); }

    @Override
    public void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount, String reason) {
        progression.grantDisciplineXp(playerId, disciplineId, amount);
    }

    @Override public boolean unlockRune(UUID playerId, WeaveKey runeId, int rank) { return progression.unlockAugment(playerId, runeId, rank); }

    @Override
    public boolean castSkill(Player player, WeaveKey skillId) {
        PlayerSession session = sessions.session(player.getUniqueId());
        if (session == null || session.compiled() == null) return false;
        SkillCastBinding bound = session.compiled().directSkillCast(skillId);
        if (bound == null) return false;
        triggerDispatcher.dispatchBoundSlot(player, session, bound);
        return true;
    }

    @Override
    public boolean castBoundSlot(Player player, int slot) {
        return castingStance.castSlot(player, slot);
    }

    @Override
    public @Nullable ItemStack createRuneItem(WeaveKey runeOrConduitId, int amount) {
        WeaveRegistrySnapshot snap = content.snapshot();
        return snap != null ? runeItems.createTileItem(snap, runeOrConduitId, amount) : null;
    }

    @Override
    public @Nullable AbsorbOutcome absorbRune(UUID playerId, WeaveKey runeOrConduitId, int copies) {
        return progression.absorbRune(playerId, runeOrConduitId, copies);
    }
}

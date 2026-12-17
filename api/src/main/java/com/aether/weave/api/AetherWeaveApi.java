package com.aether.weave.api;

import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.LoomModels.AbsorbOutcome;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.TransactionResult;
import com.aether.weave.api.spi.PrimitiveMetadata;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Primary public API registered via Bukkit {@code ServicesManager} for external plugin and addon integration.
 */
public interface AetherWeaveApi {

    PrimitiveMetadata.StrandRegistry strandRegistry();

    Collection<DisciplineDefinition> disciplines();

    Optional<DisciplineDefinition> discipline(WeaveKey id);

    /** All compiled {@link FoldModule}s across all carriers (SKILL, RUNE, CONDUIT, ITEM, SET, STATUS, ENTITY, GLOBAL). */
    Collection<FoldModule> modules();

    Optional<FoldModule> module(WeaveKey id);

    /** Convenience view of modules whose attachment is {@code SKILL}. */
    Collection<FoldModule> skills();

    Optional<FoldModule> skill(WeaveKey id);

    Optional<PlayerWeaveView> profile(UUID playerId);

    TransactionResult learnOrUpgrade(UUID playerId, WeaveKey skillId);

    TransactionResult unlearn(UUID playerId, WeaveKey skillId, boolean cascade);

    TransactionResult setEquipped(UUID playerId, WeaveKey skillId, boolean equipped);

    void grantTempSkill(UUID playerId, WeaveKey skillId, int level, boolean remember, @Nullable Duration duration, String source);

    boolean revokeTempSkill(UUID playerId, WeaveKey skillId);

    void grantDisciplineXp(UUID playerId, WeaveKey disciplineId, double amount, String reason);

    default boolean unlockRune(UUID playerId, WeaveKey runeId, int rank) { return false; }

    /** Directly casts a learned/woven skill for {@code player} (for CraftEngine weapons / external commands). */
    default boolean castSkill(Player player, WeaveKey skillId) { return false; }

    /** Directly casts a bound Stance slot (1..6) for {@code player}. */
    default boolean castBoundSlot(Player player, int slot) { return false; }

    /** Creates a physical tradable Rune or Conduit ItemStack (CraftEngine-aware via AetherLib). */
    default @Nullable ItemStack createRuneItem(WeaveKey runeOrConduitId, int amount) { return null; }

    /** Absorbs duplicate copies of a Rune or Conduit into virtual catalog progression (Lv.1 -> Lv.5 + overflow dust). */
    default @Nullable AbsorbOutcome absorbRune(UUID playerId, WeaveKey runeOrConduitId, int copies) { return null; }
}

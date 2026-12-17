package com.aether.weave.plugin.storage;

import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.database.DirtyMaskBatcher;
import com.aether.database.SqlReadSession;
import com.aether.database.SqlWriteSession;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.LoomModels.RuneProgress;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.storage.WeaveTables.*;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Persistent dual-state repository built on {@link AetherDatabase} and {@link DirtyMaskBatcher}.
 * Only flushes tables flagged by the player's dirty bitmask.
 */
public final class WeaveStorage implements AutoCloseable {

    public record FlushSnapshot(
            UUID playerId,
            int mask,
            PlayerRow playerRow,
            List<DisciplineRow> disciplines,
            List<SkillRow> skills,
            List<SkillRowTable.Key> deletedSkills,
            List<WeaveKey> deletedSkillKeys,
            List<LoadoutRow> loadouts,
            List<LoadoutRowTable.Key> deletedLoadouts,
            List<String> deletedLoadoutIds,
            List<MilestoneRow> milestones,
            List<AugmentUnlockedRow> augments
    ) {}

    private final AetherDatabase db;
    private final Logger logger;
    private final DirtyMaskBatcher<UUID> dirtyBatcher = new DirtyMaskBatcher<>();

    public WeaveStorage(Path dataDir, DatabaseConfig config, Logger logger) {
        this.logger = logger;
        this.db = AetherDatabase.builder(dataDir, config)
                .poolName("AetherWeave-DB")
                .build();
    }

    public void initialize() throws SQLException {
        db.initialize();
        db.writeVoid(session -> {
            session.ensureTables(
                    PlayerRowTable.INSTANCE,
                    DisciplineRowTable.INSTANCE,
                    SkillRowTable.INSTANCE,
                    LoadoutRowTable.INSTANCE,
                    MilestoneRowTable.INSTANCE,
                    AugmentUnlockedRowTable.INSTANCE
            );
            session.ensureIndexes(DisciplineRowTable.INSTANCE);
            session.ensureIndexes(SkillRowTable.INSTANCE);
            session.ensureIndexes(LoadoutRowTable.INSTANCE);
            session.ensureIndexes(MilestoneRowTable.INSTANCE);
            session.ensureIndexes(AugmentUnlockedRowTable.INSTANCE);
        });
    }

    public void markDirty(UUID playerId, int mask) {
        if (mask != 0) dirtyBatcher.markDirty(playerId, mask);
    }

    public int pendingDirtyCount() { return dirtyBatcher.pendingCount(); }

    public CompletableFuture<ProfileState> loadAsync(UUID playerId, long epoch) {
        return db.readAsync(session -> loadSync(session, playerId, epoch));
    }

    public ProfileState loadSync(UUID playerId, long epoch) throws SQLException {
        return db.read(session -> loadSync(session, playerId, epoch));
    }

    private ProfileState loadSync(SqlReadSession session, UUID playerId, long epoch) throws SQLException {
        ProfileState state = new ProfileState(playerId, epoch);
        long now = System.currentTimeMillis();

        session.repo(PlayerRowTable.INSTANCE).findById(playerId)
                .ifPresent(pr -> ProfileSnapshotMapper.hydratePlayerRow(state, pr, now));

        for (DisciplineRow dr : session.select(DisciplineRowTable.INSTANCE)
                .where(DisciplineRowTable.PLAYER_UUID.eq(playerId)).list()) {
            WeaveKey dk = WeaveKey.tryParse(dr.disciplineId(), WeaveKey.DEFAULT_NAMESPACE);
            if (dk != null) {
                state.disciplines().put(dk, new DisciplineProgress(dk, dr.xp(), dr.level(), dr.spendablePoints(), dr.unlockedAt()));
            }
        }

        for (SkillRow sr : session.select(SkillRowTable.INSTANCE)
                .where(SkillRowTable.PLAYER_UUID.eq(playerId)).list()) {
            ProfileSnapshotMapper.hydrateSkillRow(state, sr);
        }

        List<LoadoutRow> lRows = session.select(LoadoutRowTable.INSTANCE)
                .where(LoadoutRowTable.PLAYER_UUID.eq(playerId)).list();
        if (!lRows.isEmpty()) {
            state.loadouts().clear();
            for (LoadoutRow lr : lRows) ProfileSnapshotMapper.hydrateLoadoutRow(state, lr);
        }

        for (MilestoneRow mr : session.select(MilestoneRowTable.INSTANCE)
                .where(MilestoneRowTable.PLAYER_UUID.eq(playerId)).list()) {
            state.milestones().put(mr.milestoneId(), new MilestoneProgress(mr.milestoneId(), mr.progressValue(), mr.completedAt()));
        }

        for (AugmentUnlockedRow ar : session.select(AugmentUnlockedRowTable.INSTANCE)
                .where(AugmentUnlockedRowTable.PLAYER_UUID.eq(playerId)).list()) {
            WeaveKey ak = WeaveKey.tryParse(ar.augmentId(), "augment");
            if (ak != null) state.runes().put(ak, new RuneProgress(ak, ar.tier(), ar.copies(), ar.unlockedAt()));
        }
        return state;
    }

    public Map<UUID, Integer> drainDirty(int maxBatch) { return dirtyBatcher.drain(maxBatch); }
    public void requeueDirty(Map<UUID, Integer> masks) { masks.forEach(dirtyBatcher::markDirty); }
    public int removeDirtyMask(UUID playerId) { return dirtyBatcher.remove(playerId); }

    public CompletableFuture<Boolean> writeSnapshotsAsync(List<FlushSnapshot> snaps) {
        if (snaps.isEmpty()) return CompletableFuture.completedFuture(true);
        return db.<Boolean>transactionAsync(session -> {
            for (FlushSnapshot snap : snaps) writeSnapshot(session, snap);
            return true;
        }).handle((ok, err) -> {
            if (err != null || !Boolean.TRUE.equals(ok)) {
                logger.error("Batched dirty flush failed; re-queuing {} profile(s)", snaps.size(), err);
                for (FlushSnapshot snap : snaps) dirtyBatcher.markDirty(snap.playerId(), snap.mask());
                return false;
            }
            return true;
        });
    }

    public void acknowledgeCommitted(ProfileState state, FlushSnapshot snap) {
        if (!snap.deletedSkillKeys().isEmpty()) state.deletedSkills().removeAll(snap.deletedSkillKeys());
        if (!snap.deletedLoadoutIds().isEmpty()) state.deletedLoadouts().removeAll(snap.deletedLoadoutIds());
    }

    public void flushPlayerSync(ProfileState state, int extraMask, long currentTick) throws SQLException {
        int mask = dirtyBatcher.remove(state.playerId()) | extraMask;
        if (mask == 0) return;
        FlushSnapshot snap = captureSnapshot(state, mask, currentTick);
        db.transaction(session -> {
            writeSnapshot(session, snap);
            return null;
        });
        acknowledgeCommitted(state, snap);
    }

    public int flushDirtyBatch(int maxBatch, Function<UUID, ProfileState> stateLookup, long currentTick) {
        Map<UUID, Integer> drained = dirtyBatcher.drain(maxBatch);
        if (drained.isEmpty()) return 0;
        List<FlushSnapshot> snaps = new ArrayList<>(drained.size());
        Map<UUID, ProfileState> states = new LinkedHashMap<>(drained.size() * 2);
        for (var e : drained.entrySet()) {
            ProfileState st = stateLookup.apply(e.getKey());
            if (st != null) {
                snaps.add(captureSnapshot(st, e.getValue(), currentTick));
                states.put(e.getKey(), st);
            }
        }
        if (snaps.isEmpty()) return 0;
        try {
            db.transaction(session -> {
                for (FlushSnapshot snap : snaps) writeSnapshot(session, snap);
                return null;
            });
            for (FlushSnapshot snap : snaps) {
                ProfileState st = states.get(snap.playerId());
                if (st != null) acknowledgeCommitted(st, snap);
            }
            return snaps.size();
        } catch (SQLException ex) {
            logger.error("Batched dirty flush failed; re-queuing {} profile(s)", drained.size(), ex);
            drained.forEach(dirtyBatcher::markDirty);
            return 0;
        }
    }

    public FlushSnapshot captureSnapshot(ProfileState state, int mask, long currentTick) {
        return ProfileSnapshotMapper.captureSnapshot(state, mask, currentTick);
    }

    private void writeSnapshot(SqlWriteSession session, FlushSnapshot snap) throws SQLException {
        if (snap.playerRow() != null) session.repo(PlayerRowTable.INSTANCE).upsert(snap.playerRow());
        if (!snap.disciplines().isEmpty()) session.repo(DisciplineRowTable.INSTANCE).upsertBatch(snap.disciplines());
        if (!snap.skills().isEmpty()) session.repo(SkillRowTable.INSTANCE).upsertBatch(snap.skills());
        if (!snap.deletedSkills().isEmpty()) session.repo(SkillRowTable.INSTANCE).deleteBatchByIds(snap.deletedSkills());
        if (!snap.loadouts().isEmpty()) session.repo(LoadoutRowTable.INSTANCE).upsertBatch(snap.loadouts());
        if (!snap.deletedLoadouts().isEmpty()) session.repo(LoadoutRowTable.INSTANCE).deleteBatchByIds(snap.deletedLoadouts());
        if (!snap.milestones().isEmpty()) session.repo(MilestoneRowTable.INSTANCE).upsertBatch(snap.milestones());
        if (!snap.augments().isEmpty()) session.repo(AugmentUnlockedRowTable.INSTANCE).upsertBatch(snap.augments());
    }

    @Override
    public void close() {
        db.close();
    }
}

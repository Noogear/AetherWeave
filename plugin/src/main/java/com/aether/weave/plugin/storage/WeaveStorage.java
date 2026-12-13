package com.aether.weave.plugin.storage;

import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.database.DirtyMaskBatcher;
import com.aether.database.TableRepo;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.storage.WeaveTables.*;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.lang.reflect.Type;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Persistent dual-state repository built on {@link AetherDatabase} and {@link DirtyMaskBatcher}.
 * Only flushes tables flagged by the player's dirty bitmask.
 */
public final class WeaveStorage implements AutoCloseable {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type LIST_STR = new TypeToken<List<String>>() {}.getType();
    private static final Type MAP_STR_OBJ = new TypeToken<Map<String, Object>>() {}.getType();
    private static final Type MAP_STR_DBL = new TypeToken<Map<String, Double>>() {}.getType();
    private static final Type MAP_STR_STR = new TypeToken<Map<String, String>>() {}.getType();
    private static final Type LIST_TEMP = new TypeToken<List<SerializedTempGrant>>() {}.getType();

    private record SerializedTempGrant(String skillId, int level, long expiresAtMs, String source) {}
    private record SerializedPlacement(String kind, String tileId, String direction) {}
    private record SerializedBoard(Map<String, SerializedPlacement> placements, String activeResonance) {}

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

    private final TableRepo<PlayerRow, UUID> players;
    private final TableRepo<DisciplineRow, DisciplineRowTable.Key> disciplines;
    private final TableRepo<SkillRow, SkillRowTable.Key> skills;
    private final TableRepo<LoadoutRow, LoadoutRowTable.Key> loadouts;
    private final TableRepo<MilestoneRow, MilestoneRowTable.Key> milestones;
    private final TableRepo<AugmentUnlockedRow, AugmentUnlockedRowTable.Key> augments;

    public WeaveStorage(Path dataDir, DatabaseConfig config, Logger logger) {
        this.logger = logger;
        this.db = AetherDatabase.builder(dataDir, config)
                .poolName("AetherWeave-DB")
                .build();
        this.players = db.repo(PlayerRowTable.INSTANCE);
        this.disciplines = db.repo(DisciplineRowTable.INSTANCE);
        this.skills = db.repo(SkillRowTable.INSTANCE);
        this.loadouts = db.repo(LoadoutRowTable.INSTANCE);
        this.milestones = db.repo(MilestoneRowTable.INSTANCE);
        this.augments = db.repo(AugmentUnlockedRowTable.INSTANCE);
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
        if (mask != 0) {
            dirtyBatcher.markDirty(playerId, mask);
        }
    }

    public int pendingDirtyCount() {
        return dirtyBatcher.pendingCount();
    }

    public CompletableFuture<ProfileState> loadAsync(UUID playerId, long epoch) {
        return db.readAsync(session -> loadSync(session, playerId, epoch));
    }

    public ProfileState loadSync(UUID playerId, long epoch) throws SQLException {
        return db.read(session -> loadSync(session, playerId, epoch));
    }

    private ProfileState loadSync(com.aether.database.SqlReadSession session, UUID playerId, long epoch) throws SQLException {
        ProfileState state = new ProfileState(playerId, epoch);
        long now = System.currentTimeMillis();

        var pOpt = session.repo(PlayerRowTable.INSTANCE).findById(playerId);
        if (pOpt.isPresent()) {
            PlayerRow pr = pOpt.get();
            state.setMasterXp(pr.masterXp());
            state.setMasterLevel(pr.masterLevel());
            state.setGlobalPoints(pr.globalPoints());
            state.setActiveLoadout(pr.activeLoadout() != null && !pr.activeLoadout().isBlank() ? pr.activeLoadout() : "default");
            state.setPrestigeCount(pr.prestigeCount());
            state.setVersion(pr.version());
            Map<String, Object> parsedSettings = fromJson(pr.settingsJson(), MAP_STR_OBJ);
            if (parsedSettings != null) {
                Object savedTemp = parsedSettings.remove("_temp_skills");
                if (savedTemp != null) {
                    List<SerializedTempGrant> list = fromJson(GSON.toJson(savedTemp), LIST_TEMP);
                    if (list != null) {
                        for (SerializedTempGrant tg : list) {
                            WeaveKey key = WeaveKey.tryParse(tg.skillId(), WeaveKey.DEFAULT_NAMESPACE);
                            if (key != null && (tg.expiresAtMs() <= 0L || tg.expiresAtMs() > now)) {
                                state.tempSkills().put(key, new TempSkillGrant(key, tg.level(), true, tg.expiresAtMs(), tg.source()));
                            }
                        }
                    }
                }
                Object savedStates = parsedSettings.remove("_persistent_state");
                if (savedStates != null) {
                    Map<String, Double> st = fromJson(GSON.toJson(savedStates), MAP_STR_DBL);
                    if (st != null) state.stateStore().loadPersistent(st);
                }
                Object savedDust = parsedSettings.remove("_loom_dust");
                if (savedDust instanceof Number n) {
                    state.setLoomDust(n.intValue());
                }
                Object savedDiscovered = parsedSettings.remove("_discovered_aspects");
                if (savedDiscovered != null) {
                    List<String> discList = fromJson(GSON.toJson(savedDiscovered), LIST_STR);
                    if (discList != null) {
                        for (String raw : discList) {
                            WeaveKey k = WeaveKey.tryParse(raw, WeaveKey.DEFAULT_NAMESPACE);
                            if (k != null) state.discoveredAspects().add(k);
                        }
                    }
                }
                Object savedStance = parsedSettings.remove("_stance_prefs");
                if (savedStance != null) {
                    StancePreferences sp = fromJson(GSON.toJson(savedStance), StancePreferences.class);
                    if (sp != null) state.setStancePrefs(sp);
                }
                state.settings().putAll(parsedSettings);
            }
        }

        List<DisciplineRow> dRows = session.select(DisciplineRowTable.INSTANCE)
                .where(DisciplineRowTable.PLAYER_UUID.eq(playerId)).list();
        for (DisciplineRow dr : dRows) {
            WeaveKey dk = WeaveKey.tryParse(dr.disciplineId(), WeaveKey.DEFAULT_NAMESPACE);
            if (dk != null) {
                state.disciplines().put(dk, new DisciplineProgress(dk, dr.xp(), dr.level(), dr.spendablePoints(), dr.unlockedAt()));
            }
        }

        List<SkillRow> sRows = session.select(SkillRowTable.INSTANCE)
                .where(SkillRowTable.PLAYER_UUID.eq(playerId)).list();
        for (SkillRow sr : sRows) {
            WeaveKey sk = WeaveKey.tryParse(sr.skillId(), WeaveKey.DEFAULT_NAMESPACE);
            if (sk == null) continue;
            List<String> sockets = nonNull(fromJson(sr.socketsJson(), LIST_STR), List.of());
            Map<String, Object> prefs = nonNull(fromJson(sr.preferencesJson(), MAP_STR_OBJ), Map.of());
            Map<String, Double> counters = nonNull(fromJson(sr.countersJson(), MAP_STR_DBL), Map.of());
            RefundReceipt receipt = nonNull(fromJson(sr.refundReceiptJson(), RefundReceipt.class), RefundReceipt.EMPTY);
            state.skills().put(sk, new SkillProgress(
                    sk, sr.learnedLevel(), sr.masteryXp(), sr.masteryLevel(), sr.equipped(),
                    sockets, prefs, counters, receipt, sr.unlockedAt()));
        }

        List<LoadoutRow> lRows = session.select(LoadoutRowTable.INSTANCE)
                .where(LoadoutRowTable.PLAYER_UUID.eq(playerId)).list();
        if (!lRows.isEmpty()) {
            state.loadouts().clear();
            for (LoadoutRow lr : lRows) {
                List<String> eqRaw = nonNull(fromJson(lr.equippedSkillsJson(), LIST_STR), List.of());
                Set<WeaveKey> eq = new LinkedHashSet<>();
                for (String s : eqRaw) {
                    WeaveKey k = WeaveKey.tryParse(s, WeaveKey.DEFAULT_NAMESPACE);
                    if (k != null) eq.add(k);
                }
                Map<String, String> bRaw = nonNull(fromJson(lr.bindingsJson(), MAP_STR_STR), Map.of());
                Map<String, WeaveKey> bindings = new LinkedHashMap<>();
                for (var be : bRaw.entrySet()) {
                    WeaveKey k = WeaveKey.tryParse(be.getValue(), WeaveKey.DEFAULT_NAMESPACE);
                    if (k != null) bindings.put(be.getKey(), k);
                }
                LoomBoardSpec board = decodeBoard(lr.loomBoardJson());
                state.loadouts().put(lr.loadoutId(), new LoadoutSpec(lr.loadoutId(), lr.name(), eq, bindings, board));
            }
        }

        List<MilestoneRow> mRows = session.select(MilestoneRowTable.INSTANCE)
                .where(MilestoneRowTable.PLAYER_UUID.eq(playerId)).list();
        for (MilestoneRow mr : mRows) {
            state.milestones().put(mr.milestoneId(), new MilestoneProgress(mr.milestoneId(), mr.progressValue(), mr.completedAt()));
        }

        List<AugmentUnlockedRow> aRows = session.select(AugmentUnlockedRowTable.INSTANCE)
                .where(AugmentUnlockedRowTable.PLAYER_UUID.eq(playerId)).list();
        for (AugmentUnlockedRow ar : aRows) {
            WeaveKey ak = WeaveKey.tryParse(ar.augmentId(), "augment");
            if (ak != null) {
                state.runes().put(ak, new RuneProgress(ak, ar.tier(), ar.copies(), ar.unlockedAt()));
            }
        }

        return state;
    }

    public Map<UUID, Integer> drainDirty(int maxBatch) {
        return dirtyBatcher.drain(maxBatch);
    }

    public void requeueDirty(Map<UUID, Integer> masks) {
        masks.forEach(dirtyBatcher::markDirty);
    }

    public int removeDirtyMask(UUID playerId) {
        return dirtyBatcher.remove(playerId);
    }

    /** Persists pre-captured immutable entity-thread snapshots in one async transaction. */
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

    /** Clears deleted-skill tombstones strictly AFTER the corresponding transaction has committed. */
    public void acknowledgeCommitted(ProfileState state, FlushSnapshot snap) {
        if (!snap.deletedSkillKeys().isEmpty()) {
            state.deletedSkills().removeAll(snap.deletedSkillKeys());
        }
        if (!snap.deletedLoadoutIds().isEmpty()) {
            state.deletedLoadouts().removeAll(snap.deletedLoadoutIds());
        }
    }

    /** Immediately saves a player snapshot asynchronously (must be called on the owning Folia entity thread). */
    public CompletableFuture<Void> flushPlayerAsync(ProfileState state, int extraMask, long currentTick) {
        int mask = dirtyBatcher.remove(state.playerId()) | extraMask;
        if (mask == 0) {
            return CompletableFuture.completedFuture(null);
        }
        FlushSnapshot snap = captureSnapshot(state, mask, currentTick);
        return db.<Void>transactionAsync(session -> {
            writeSnapshot(session, snap);
            return null;
        }).whenComplete((_, err) -> {
            if (err != null) {
                logger.error("Failed to save AetherWeave profile for {}", state.playerId(), err);
                dirtyBatcher.markDirty(state.playerId(), mask);
            }
        });
    }

    /** Synchronous single-player flush (used in shutdown / unit tests). */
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

    /** Synchronous batch helper primarily for headless tests where caller owns all state objects. */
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
                for (FlushSnapshot snap : snaps) {
                    writeSnapshot(session, snap);
                }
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

    /** Captures an immutable row snapshot without stripping tombstones prematurely (call strictly on entity thread). */
    public FlushSnapshot captureSnapshot(ProfileState state, int mask, long currentTick) {
        UUID pid = state.playerId();
        long now = System.currentTimeMillis();
        long nextVersion = state.version() + 1L;
        state.setVersion(nextVersion);

        PlayerRow pRow = null;
        if ((mask & ProfileState.DIRTY_PLAYER) != 0) {
            Map<String, Object> settingsCopy = new LinkedHashMap<>(state.settings());
            List<SerializedTempGrant> remembered = new ArrayList<>();
            for (TempSkillGrant g : state.tempSkills().values()) {
                if (g.remember() && !g.isExpired(now)) {
                    remembered.add(new SerializedTempGrant(g.skillId().asString(), g.level(), g.expiresAtMs(), g.source()));
                }
            }
            if (!remembered.isEmpty()) settingsCopy.put("_temp_skills", remembered);
            Map<String, Double> persistStates = state.stateStore().exportPersistent(currentTick);
            if (!persistStates.isEmpty()) settingsCopy.put("_persistent_state", persistStates);
            if (state.loomDust() > 0) settingsCopy.put("_loom_dust", state.loomDust());
            if (!state.discoveredAspects().isEmpty()) {
                settingsCopy.put("_discovered_aspects", state.discoveredAspects().stream().map(WeaveKey::asString).toList());
            }
            settingsCopy.put("_stance_prefs", state.stancePrefs());
            pRow = new PlayerRow(
                    pid, state.masterXp(), state.masterLevel(), state.globalPoints(),
                    state.activeLoadout(), state.prestigeCount(), GSON.toJson(settingsCopy),
                    nextVersion, now
            );
        }

        List<DisciplineRow> dRows = List.of();
        if ((mask & ProfileState.DIRTY_DISCIPLINES) != 0) {
            dRows = new ArrayList<>(state.disciplines().size());
            for (DisciplineProgress dp : state.disciplines().values()) {
                dRows.add(new DisciplineRow(pid, dp.disciplineId().asString(), dp.xp(), dp.level(), dp.spendablePoints(), dp.unlockedAtMs()));
            }
        }

        List<SkillRow> sRows = List.of();
        List<SkillRowTable.Key> delSkills = List.of();
        List<WeaveKey> delKeys = List.of();
        if ((mask & ProfileState.DIRTY_SKILLS) != 0) {
            sRows = new ArrayList<>(state.skills().size());
            for (SkillProgress sp : state.skills().values()) {
                sRows.add(new SkillRow(
                        pid, sp.skillId().asString(), sp.learnedLevel(), sp.masteryXp(), sp.masteryLevel(),
                        sp.equipped(), GSON.toJson(sp.socketedAugments()), GSON.toJson(sp.preferences()),
                        GSON.toJson(sp.counters()),
                        sp.refundReceipt() != null ? GSON.toJson(sp.refundReceipt()) : null,
                        sp.unlockedAtMs()
                ));
            }
            if (!state.deletedSkills().isEmpty()) {
                delKeys = List.copyOf(state.deletedSkills());
                delSkills = new ArrayList<>(delKeys.size());
                for (WeaveKey k : delKeys) {
                    delSkills.add(new SkillRowTable.Key(pid, k.asString()));
                }
            }
        }

        List<LoadoutRow> lRows = List.of();
        List<LoadoutRowTable.Key> delLoadouts = List.of();
        List<String> delLoadoutIds = List.of();
        if ((mask & ProfileState.DIRTY_LOADOUTS) != 0) {
            lRows = new ArrayList<>(state.loadouts().size());
            for (LoadoutSpec ls : state.loadouts().values()) {
                List<String> eq = ls.equippedSkills().stream().map(WeaveKey::asString).toList();
                Map<String, String> bMap = new LinkedHashMap<>();
                ls.slotBindings().forEach((slot, sk) -> bMap.put(slot, sk.asString()));
                lRows.add(new LoadoutRow(pid, ls.loadoutId(), ls.name(), GSON.toJson(eq), GSON.toJson(bMap), encodeBoard(ls.loomBoard())));
            }
            if (!state.deletedLoadouts().isEmpty()) {
                delLoadoutIds = List.copyOf(state.deletedLoadouts());
                delLoadouts = new ArrayList<>(delLoadoutIds.size());
                for (String lid : delLoadoutIds) {
                    delLoadouts.add(new LoadoutRowTable.Key(pid, lid));
                }
            }
        }

        List<MilestoneRow> mRows = List.of();
        if ((mask & ProfileState.DIRTY_MILESTONES) != 0) {
            mRows = new ArrayList<>(state.milestones().size());
            for (MilestoneProgress mp : state.milestones().values()) {
                mRows.add(new MilestoneRow(pid, mp.milestoneId(), mp.value(), mp.completedAtMs()));
            }
        }

        List<AugmentUnlockedRow> aRows = List.of();
        if ((mask & ProfileState.DIRTY_AUGMENTS) != 0) {
            aRows = new ArrayList<>(state.runes().size());
            for (RuneProgress rp : state.runes().values()) {
                aRows.add(new AugmentUnlockedRow(pid, rp.runeId().asString(), rp.rank(), rp.copies(), rp.unlockedAtMs() > 0 ? rp.unlockedAtMs() : now));
            }
        }

        return new FlushSnapshot(pid, mask, pRow, dRows, sRows, delSkills, delKeys, lRows, delLoadouts, delLoadoutIds, mRows, aRows);
    }

    private void writeSnapshot(com.aether.database.SqlWriteSession session, FlushSnapshot snap) throws SQLException {
        if (snap.playerRow() != null) {
            session.repo(PlayerRowTable.INSTANCE).upsert(snap.playerRow());
        }
        if (!snap.disciplines().isEmpty()) {
            session.repo(DisciplineRowTable.INSTANCE).upsertBatch(snap.disciplines());
        }
        if (!snap.skills().isEmpty()) {
            session.repo(SkillRowTable.INSTANCE).upsertBatch(snap.skills());
        }
        if (!snap.deletedSkills().isEmpty()) {
            session.repo(SkillRowTable.INSTANCE).deleteBatchByIds(snap.deletedSkills());
        }
        if (!snap.loadouts().isEmpty()) {
            session.repo(LoadoutRowTable.INSTANCE).upsertBatch(snap.loadouts());
        }
        if (!snap.deletedLoadouts().isEmpty()) {
            session.repo(LoadoutRowTable.INSTANCE).deleteBatchByIds(snap.deletedLoadouts());
        }
        if (!snap.milestones().isEmpty()) {
            session.repo(MilestoneRowTable.INSTANCE).upsertBatch(snap.milestones());
        }
        if (!snap.augments().isEmpty()) {
            session.repo(AugmentUnlockedRowTable.INSTANCE).upsertBatch(snap.augments());
        }
    }

    public TableRepo<PlayerRow, UUID> playerRepo() { return players; }
    public TableRepo<DisciplineRow, DisciplineRowTable.Key> disciplineRepo() { return disciplines; }
    public TableRepo<SkillRow, SkillRowTable.Key> skillRepo() { return skills; }
    public TableRepo<LoadoutRow, LoadoutRowTable.Key> loadoutRepo() { return loadouts; }
    public TableRepo<MilestoneRow, MilestoneRowTable.Key> milestoneRepo() { return milestones; }
    public TableRepo<AugmentUnlockedRow, AugmentUnlockedRowTable.Key> augmentRepo() { return augments; }

    private static String encodeBoard(LoomBoardSpec board) {
        if (board == null || (board.isEmpty() && board.activeResonance() == null)) return "{}";
        Map<String, SerializedPlacement> map = new LinkedHashMap<>();
        board.placements().forEach((pos, pl) ->
                map.put(pos.toKey(), new SerializedPlacement(pl.kind().name(), pl.tileId().asString(), pl.direction().name())));
        return GSON.toJson(new SerializedBoard(map, board.activeResonance() != null ? board.activeResonance().asString() : null));
    }

    private static LoomBoardSpec decodeBoard(@Nullable String json) {
        if (json == null || json.isBlank() || "{}".equals(json.trim())) return LoomBoardSpec.EMPTY;
        SerializedBoard sb = fromJson(json, SerializedBoard.class);
        if (sb == null) return LoomBoardSpec.EMPTY;
        Map<GridPos, LoomPlacement> placements = new LinkedHashMap<>();
        if (sb.placements() != null) {
            for (var e : sb.placements().entrySet()) {
                GridPos pos = GridPos.fromKey(e.getKey());
                SerializedPlacement sp = e.getValue();
                if (pos == null || sp == null || sp.tileId() == null) continue;
                TileKind kind = TileKind.parse(sp.kind());
                String defaultNs = switch (kind) {
                    case RUNE -> "augment";
                    case CONDUIT -> "conduit";
                    default -> WeaveKey.DEFAULT_NAMESPACE;
                };
                WeaveKey id = WeaveKey.tryParse(sp.tileId(), defaultNs);
                if (id != null) {
                    placements.put(pos, new LoomPlacement(kind, id, Direction.parse(sp.direction())));
                }
            }
        }
        WeaveKey res = sb.activeResonance() != null ? WeaveKey.tryParse(sb.activeResonance(), "codex") : null;
        return new LoomBoardSpec(placements, res);
    }

    private static <T> T fromJson(String json, Type type) {
        if (json == null || json.isBlank()) return null;
        try {
            return GSON.fromJson(json, type);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static <T> T nonNull(T value, T fallback) {
        return value != null ? value : fallback;
    }

    @Override
    public void close() {
        db.close();
    }
}

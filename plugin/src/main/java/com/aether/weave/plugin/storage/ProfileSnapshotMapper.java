package com.aether.weave.plugin.storage;

import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.storage.WeaveTables.*;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Pure JSON and SQL row mapper between {@link ProfileState} and {@link WeaveTables}. */
final class ProfileSnapshotMapper {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type LIST_STR = new TypeToken<List<String>>() {}.getType();
    private static final Type MAP_STR_OBJ = new TypeToken<Map<String, Object>>() {}.getType();
    private static final Type MAP_STR_DBL = new TypeToken<Map<String, Double>>() {}.getType();
    private static final Type MAP_STR_STR = new TypeToken<Map<String, String>>() {}.getType();
    private static final Type LIST_TEMP = new TypeToken<List<SerializedTempGrant>>() {}.getType();

    private record SerializedTempGrant(String skillId, int level, long expiresAtMs, String source) {}
    private record SerializedPlacement(String kind, String tileId, String direction) {}
    private record SerializedBoard(Map<String, SerializedPlacement> placements, String activeResonance) {}

    private ProfileSnapshotMapper() {}

    static void hydratePlayerRow(ProfileState state, PlayerRow pr, long now) {
        state.setMasterXp(pr.masterXp());
        state.setMasterLevel(pr.masterLevel());
        state.setGlobalPoints(pr.globalPoints());
        state.setActiveLoadout(pr.activeLoadout() != null && !pr.activeLoadout().isBlank() ? pr.activeLoadout() : "default");
        state.setPrestigeCount(pr.prestigeCount());
        state.setVersion(pr.version());
        Map<String, Object> parsedSettings = fromJson(pr.settingsJson(), MAP_STR_OBJ);
        if (parsedSettings == null) return;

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

    static void hydrateSkillRow(ProfileState state, SkillRow sr) {
        WeaveKey sk = WeaveKey.tryParse(sr.skillId(), WeaveKey.DEFAULT_NAMESPACE);
        if (sk == null) return;
        List<String> sockets = nonNull(fromJson(sr.socketsJson(), LIST_STR), List.of());
        Map<String, Object> prefs = nonNull(fromJson(sr.preferencesJson(), MAP_STR_OBJ), Map.of());
        Map<String, Double> counters = nonNull(fromJson(sr.countersJson(), MAP_STR_DBL), Map.of());
        RefundReceipt receipt = nonNull(fromJson(sr.refundReceiptJson(), RefundReceipt.class), RefundReceipt.EMPTY);
        state.skills().put(sk, new SkillProgress(
                sk, sr.learnedLevel(), sr.masteryXp(), sr.masteryLevel(), sr.equipped(),
                sockets, prefs, counters, receipt, sr.unlockedAt()));
    }

    static void hydrateLoadoutRow(ProfileState state, LoadoutRow lr) {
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
        state.loadouts().put(lr.loadoutId(), new LoadoutSpec(lr.loadoutId(), lr.name(), eq, bindings, decodeBoard(lr.loomBoardJson())));
    }

    static WeaveStorage.FlushSnapshot captureSnapshot(ProfileState state, int mask, long currentTick) {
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
                for (WeaveKey k : delKeys) delSkills.add(new SkillRowTable.Key(pid, k.asString()));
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
                for (String lid : delLoadoutIds) delLoadouts.add(new LoadoutRowTable.Key(pid, lid));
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

        return new WeaveStorage.FlushSnapshot(pid, mask, pRow, dRows, sRows, delSkills, delKeys, lRows, delLoadouts, delLoadoutIds, mRows, aRows);
    }

    static String encodeBoard(LoomBoardSpec board) {
        if (board == null || (board.isEmpty() && board.activeResonance() == null)) return "{}";
        Map<String, SerializedPlacement> map = new LinkedHashMap<>();
        board.placements().forEach((pos, pl) ->
                map.put(pos.toKey(), new SerializedPlacement(pl.kind().name(), pl.tileId().asString(), pl.direction().name())));
        return GSON.toJson(new SerializedBoard(map, board.activeResonance() != null ? board.activeResonance().asString() : null));
    }

    static LoomBoardSpec decodeBoard(@Nullable String json) {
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
                if (id != null) placements.put(pos, new LoomPlacement(kind, id, Direction.parse(sp.direction())));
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
}

package com.aether.weave.engine.runtime;

import com.aether.common.cooldown.ChargeCooldownStore;
import com.aether.runtime.stat.StatAggregator;
import com.aether.trigger.filter.BatchCounterTracker;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.api.profile.ProfileModels.*;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Mutable per-player session backing state (mutated strictly on the player's owning Folia entity thread).
 * Tracks fine-grained dirty flags so {@code DirtyMaskBatcher} only flushes modified tables.
 */
public final class ProfileState {

    public static final int DIRTY_PLAYER      = 1 << 0;
    public static final int DIRTY_DISCIPLINES = 1 << 1;
    public static final int DIRTY_SKILLS      = 1 << 2;
    public static final int DIRTY_LOADOUTS    = 1 << 3;
    public static final int DIRTY_MILESTONES  = 1 << 4;
    public static final int DIRTY_AUGMENTS    = 1 << 5;
    public static final int DIRTY_ALL         = 0x3F;

    private final UUID playerId;
    private final long sessionEpoch;
    private double masterXp;
    private int masterLevel = 1;
    private int globalPoints;
    private String activeLoadout = "default";
    private int prestigeCount;
    private long version;
    private final Map<String, Object> settings = new LinkedHashMap<>();

    private final Map<WeaveKey, DisciplineProgress> disciplines = new LinkedHashMap<>();
    private final Map<WeaveKey, SkillProgress> skills = new LinkedHashMap<>();
    private final Set<WeaveKey> deletedSkills = new LinkedHashSet<>();
    private final Map<String, LoadoutSpec> loadouts = new LinkedHashMap<>();
    private final Set<String> deletedLoadouts = new LinkedHashSet<>();
    private final Map<String, MilestoneProgress> milestones = new LinkedHashMap<>();
    private final Map<WeaveKey, RuneProgress> runes = new LinkedHashMap<>();
    private final Map<WeaveKey, TempSkillGrant> tempSkills = new LinkedHashMap<>();
    private final Map<String, Double> resources = new LinkedHashMap<>();
    private int loomDust;
    private final Set<WeaveKey> discoveredAspects = new LinkedHashSet<>();
    private StancePreferences stancePrefs = StancePreferences.DEFAULT;

    private final ChargeCooldownStore cooldowns = new ChargeCooldownStore();
    private final BatchCounterTracker batchCounters = new BatchCounterTracker();
    private final StateMachineStore stateStore = new StateMachineStore();
    private final StatAggregator statAggregator = new StatAggregator();

    public ProfileState(UUID playerId, long sessionEpoch) {
        this.playerId = playerId;
        this.sessionEpoch = sessionEpoch;
        this.loadouts.put("default", new LoadoutSpec("default", "Default", Set.of(), Map.of()));
    }

    public UUID playerId() { return playerId; }
    public long sessionEpoch() { return sessionEpoch; }
    public double masterXp() { return masterXp; }
    public void setMasterXp(double masterXp) { this.masterXp = Math.max(0.0, masterXp); }
    public int masterLevel() { return masterLevel; }
    public void setMasterLevel(int masterLevel) { this.masterLevel = Math.max(1, masterLevel); }
    public int globalPoints() { return globalPoints; }
    public void setGlobalPoints(int globalPoints) { this.globalPoints = Math.max(0, globalPoints); }
    public String activeLoadout() { return activeLoadout; }
    public void setActiveLoadout(String activeLoadout) { this.activeLoadout = activeLoadout; }
    public int prestigeCount() { return prestigeCount; }
    public void setPrestigeCount(int prestigeCount) { this.prestigeCount = Math.max(0, prestigeCount); }
    public long version() { return version; }
    public void setVersion(long version) { this.version = version; }
    public Map<String, Object> settings() { return settings; }

    public Map<WeaveKey, DisciplineProgress> disciplines() { return disciplines; }
    public Map<WeaveKey, SkillProgress> skills() { return skills; }
    public Set<WeaveKey> deletedSkills() { return deletedSkills; }
    public Map<String, LoadoutSpec> loadouts() { return loadouts; }
    public Set<String> deletedLoadouts() { return deletedLoadouts; }
    public Map<String, MilestoneProgress> milestones() { return milestones; }
    public Map<WeaveKey, RuneProgress> runes() { return runes; }
    public boolean hasRune(WeaveKey id) { return runes.containsKey(id); }
    public int runeRank(WeaveKey id) {
        RuneProgress rp = runes.get(id);
        return rp != null ? rp.rank() : 0;
    }
    public int loomDust() { return loomDust; }
    public void setLoomDust(int loomDust) { this.loomDust = Math.max(0, loomDust); }
    public void addLoomDust(int delta) { this.loomDust = Math.max(0, this.loomDust + delta); }
    public Set<WeaveKey> discoveredAspects() { return discoveredAspects; }
    public StancePreferences stancePrefs() { return stancePrefs; }
    public void setStancePrefs(StancePreferences prefs) { this.stancePrefs = prefs != null ? prefs : StancePreferences.DEFAULT; }
    public LoomBoardSpec activeLoomBoard() {
        LoadoutSpec ls = loadouts.get(activeLoadout);
        return ls != null ? ls.loomBoard() : LoomBoardSpec.EMPTY;
    }
    public void setActiveLoomBoard(LoomBoardSpec board) {
        LoadoutSpec cur = loadouts.computeIfAbsent(activeLoadout, id -> new LoadoutSpec(id, id, Set.of(), Map.of(), LoomBoardSpec.EMPTY));
        loadouts.put(activeLoadout, new LoadoutSpec(cur.loadoutId(), cur.name(), cur.equippedSkills(), cur.slotBindings(),
                board != null ? board : LoomBoardSpec.EMPTY));
    }
    public Map<WeaveKey, TempSkillGrant> tempSkills() { return tempSkills; }
    public Map<String, Double> resources() { return resources; }

    public ChargeCooldownStore cooldowns() { return cooldowns; }
    public BatchCounterTracker batchCounters() { return batchCounters; }
    public StateMachineStore stateStore() { return stateStore; }
    public StatAggregator statAggregator() { return statAggregator; }

    /** Removes ephemeral ({@code remember = false}) temporary skills when player disconnects. */
    public boolean purgeSessionTempSkills() {
        return tempSkills.values().removeIf(g -> !g.remember());
    }

    public boolean purgeExpiredTempSkills(long nowMs) {
        return tempSkills.values().removeIf(g -> g.isExpired(nowMs));
    }

    public PlayerWeaveView toView() {
        return new PlayerWeaveView(
                playerId,
                masterXp,
                masterLevel,
                globalPoints,
                activeLoadout,
                prestigeCount,
                version,
                Map.copyOf(disciplines),
                Map.copyOf(skills),
                Map.copyOf(loadouts),
                Map.copyOf(milestones),
                Map.copyOf(tempSkills),
                Map.copyOf(resources),
                Map.copyOf(runes),
                loomDust,
                Set.copyOf(discoveredAspects)
        );
    }
}

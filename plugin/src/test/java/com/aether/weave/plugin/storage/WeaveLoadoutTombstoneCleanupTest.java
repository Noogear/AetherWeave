package com.aether.weave.plugin.storage;

import com.aether.database.DatabaseConfig;
import com.aether.item.IconPrototypeCache;
import com.aether.runtime.stat.AttributeSyncService;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.combat.ShieldTokenTracker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-22 regression test: deleted loadout tombstones must survive snapshot capture,
 * persist deletion to SQLite so deleted loadouts cannot resurrect on reload, and only
 * clear in-memory after SQL commit acknowledgement. Also guards against static leaks.
 */
class WeaveLoadoutTombstoneCleanupTest {

    @Test
    void deletedLoadoutTombstonePersistsDeletionAndClearsOnlyAfterCommit(@TempDir Path dir) throws Exception {
        DatabaseConfig dbCfg = DatabaseConfig.sqlite("data/loadout-tombstone.db", "weave_");
        UUID playerId = UUID.randomUUID();
        try (WeaveStorage storage = new WeaveStorage(dir, dbCfg, LoggerFactory.getLogger("test"))) {
            storage.initialize();

            ProfileState state = new ProfileState(playerId, 10L);
            LearningTransactionEngine.saveLoadout(state, "raid", "Raid Build");
            LearningTransactionEngine.saveLoadout(state, "pvp", "PvP Build");
            storage.flushPlayerSync(state, ProfileState.DIRTY_ALL, 10L);

            ProfileState loadedBefore = storage.loadSync(playerId, 1L);
            assertTrue(loadedBefore.loadouts().containsKey("raid"));
            assertTrue(loadedBefore.loadouts().containsKey("pvp"));

            // Delete "raid" -> tombstone recorded
            var outcome = LearningTransactionEngine.deleteLoadout(loadedBefore, "raid");
            assertTrue(outcome.result().success());
            assertTrue(loadedBefore.deletedLoadouts().contains("raid"));
            assertFalse(loadedBefore.loadouts().containsKey("raid"));

            // Capture snapshot must NOT clear tombstone prematurely (in case async SQL fails)
            WeaveStorage.FlushSnapshot snap = storage.captureSnapshot(loadedBefore, ProfileState.DIRTY_LOADOUTS, 20L);
            assertEquals(List.of("raid"), snap.deletedLoadoutIds());
            assertTrue(loadedBefore.deletedLoadouts().contains("raid"),
                    "Loadout tombstone must remain in memory until SQL commit succeeds");

            // Commit async batch -> row deleted in DB, then acknowledgeCommitted clears tombstone
            assertTrue(storage.writeSnapshotsAsync(List.of(snap)).join());
            assertTrue(loadedBefore.deletedLoadouts().contains("raid"),
                    "writeSnapshotsAsync must not mutate player state off-thread before acknowledgeCommitted");

            storage.acknowledgeCommitted(loadedBefore, snap);
            assertTrue(loadedBefore.deletedLoadouts().isEmpty(),
                    "acknowledgeCommitted must purge committed loadout tombstones");

            // Reload from DB: deleted loadout must NOT resurrect, surviving loadouts remain intact
            ProfileState loadedAfter = storage.loadSync(playerId, 2L);
            assertFalse(loadedAfter.loadouts().containsKey("raid"), "Deleted loadout must never resurrect from DB");
            assertTrue(loadedAfter.loadouts().containsKey("pvp"));
            assertTrue(loadedAfter.loadouts().containsKey("default"));
        }
    }

    @Test
    void reSavingDeletedLoadoutBeforeFlushClearsPendingTombstone(@TempDir Path dir) throws Exception {
        DatabaseConfig dbCfg = DatabaseConfig.sqlite("data/loadout-resave.db", "weave_");
        UUID playerId = UUID.randomUUID();
        try (WeaveStorage storage = new WeaveStorage(dir, dbCfg, LoggerFactory.getLogger("test"))) {
            storage.initialize();

            ProfileState state = new ProfileState(playerId, 1L);
            LearningTransactionEngine.saveLoadout(state, "boss", "Boss v1");
            storage.flushPlayerSync(state, ProfileState.DIRTY_ALL, 1L);

            assertTrue(LearningTransactionEngine.deleteLoadout(state, "boss").result().success());
            assertTrue(state.deletedLoadouts().contains("boss"));

            // Re-saving same ID before flush cancels deletion tombstone
            LearningTransactionEngine.saveLoadout(state, "boss", "Boss v2");
            assertFalse(state.deletedLoadouts().contains("boss"));

            storage.flushPlayerSync(state, ProfileState.DIRTY_LOADOUTS, 2L);
            ProfileState reloaded = storage.loadSync(playerId, 2L);
            assertTrue(reloaded.loadouts().containsKey("boss"));
            assertEquals("Boss v2", reloaded.loadouts().get("boss").name());
        }
    }

    @Test
    void noStaticMutableRuntimeCachesRemain() {
        for (var field : ShieldTokenTracker.class.getDeclaredFields()) {
            assertFalse(Modifier.isStatic(field.getModifiers()) && !Modifier.isFinal(field.getModifiers()),
                    "ShieldTokenTracker must not hold mutable static state: " + field.getName());
        }
        try (ShieldTokenTracker tracker = new ShieldTokenTracker()) {
            assertDoesNotThrow(tracker::clear);
        }
        for (var field : AttributeSyncService.class.getDeclaredFields()) {
            assertFalse("ATTR_CACHE".equals(field.getName()) && Modifier.isStatic(field.getModifiers()),
                    "ATTR_CACHE must be instance-scoped, never static");
        }
        try (AttributeSyncService svc = new AttributeSyncService("aetherweave")) {
            assertDoesNotThrow(svc::clearAttributeCache);
        }
        try (IconPrototypeCache cache = new IconPrototypeCache()) {
            assertDoesNotThrow(cache::clear);
        }
        assertEquals(WeaveKey.of("weave", "test"), WeaveKey.parse("weave:test", "weave"));
    }
}

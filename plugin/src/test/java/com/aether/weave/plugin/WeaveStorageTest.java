package com.aether.weave.plugin;

import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.database.DatabaseConfig;
import com.aether.dialog.DialogRegistry;
import com.aether.gui.menu.MenuDirectoryLoader;
import com.aether.gui.menu.MenuRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.profile.ProfileModels.*;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.content.BuiltinContentPack;
import com.aether.weave.engine.antiexploit.AntiExploitEngine;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.engine.trace.WeaveTraceRecorder;
import com.aether.weave.plugin.runtime.HostWeaveServices;
import com.aether.weave.plugin.runtime.PipelineRunner;
import com.aether.weave.plugin.runtime.PluginCompileSupport;
import com.aether.weave.plugin.runtime.primitives.BuiltinPrimitives;
import com.aether.weave.plugin.sandbox.TempBlockService;
import com.aether.weave.plugin.storage.PlayerClaimFence;
import com.aether.weave.plugin.storage.WeaveStorage;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class WeaveStorageTest {

    @Test
    void builtinDefaultContentPackAndDialogsCompileWithZeroErrorsOrWarnings(@TempDir Path dir) throws Exception {
        BuiltinContentPack pack = new BuiltinContentPack();
        ClassLoader cl = pack.getClass().getClassLoader();
        for (String rel : pack.defaultYamlResources()) {
            try (InputStream in = cl.getResourceAsStream("defaults/" + rel)) {
                assertNotNull(in, "Missing bundled resource: defaults/" + rel);
                Path target = dir.resolve(rel);
                Files.createDirectories(target.getParent());
                Files.copy(in, target);
            }
        }

        DefaultStrandRegistry registry = new DefaultStrandRegistry();
        pack.registerPrimitives(registry);
        var result = new WeaveCompiler(registry).compile(dir);
        assertTrue(result.isSuccess(), () -> result.diagnostics().formatAll());
        assertFalse(result.diagnostics().hasWarnings(), () -> "Unexpected warnings:\n" + result.diagnostics().formatAll());

        var snap = result.snapshot();
        assertEquals(8, snap.disciplines().size(), "Expected codex + 7 Aether Loom Aspects");
        assertEquals(64, snap.skills().size(), "Expected 49 core Forms (7 per Aspect) + 15 Cross-Aspect Resonances");
        assertEquals(36, snap.augments().size(), "Expected 24 core + 12 high-tier spatial Loom Runes");
        assertEquals(5, snap.conduits().size(), "Expected 5 directed Conduit Relays");
        assertEquals(15, snap.recipes().size(), "Expected 15 Loom Forge recipes");
        assertEquals(6, snap.lootPools().size(), "Expected 6 loot pools");
        assertEquals(8, snap.damageTypes().size(), "Expected 8 damage types in stats.yml");
        assertEquals("wither", snap.runtimeRules().statusAliases().get("bleed"));
        assertTrue(snap.runtimeRules().blockCycles().containsKey("copper_oxidation"));
        assertTrue(snap.runtimeRules().blockCycles().containsKey("cut_copper_oxidation"));

        PluginCompileSupport support = new PluginCompileSupport(snap.runtimeRules());
        assertEquals(Material.EXPOSED_COPPER, support.blockCycle("copper_oxidation").get(Material.COPPER_BLOCK));
        assertEquals(Material.COPPER_BLOCK, support.blockCycle("copper_oxidation").get(Material.OXIDIZED_COPPER));
        assertTrue(support.blockMatcher("#ores").test(Material.DIAMOND_ORE));
        assertTrue(support.blockMatcher("#ores").test(Material.ANCIENT_DEBRIS));
        assertFalse(support.blockMatcher("#ores").test(Material.STONE));
        assertTrue(support.blockMatcher("#quarry_stone").test(Material.COBBLESTONE));
        assertTrue(support.blockMatcher("#nether").test(Material.NETHERRACK));

        // Verify every single non-passive effect referenced across all 64 bundled skills has a registered compiler
        BuiltinPrimitives.registerAll(registry);
        for (var skill : snap.skills().values()) {
            for (BehaviorSpec b : skill.behaviors()) {
                if (b.trigger() instanceof TriggerSpec.PassiveState) continue;
                assertEffectsRegistered(registry, skill.id() + "#" + b.id(), b.effects());
                assertEffectsRegistered(registry, skill.id() + "#" + b.id() + ".on-start", b.onStart());
                assertEffectsRegistered(registry, skill.id() + "#" + b.id() + ".on-tick", b.onTick());
                assertEffectsRegistered(registry, skill.id() + "#" + b.id() + ".on-stop", b.onStop());
                assertEffectsRegistered(registry, skill.id() + "#" + b.id() + ".on-cancel", b.onCancel());
            }
        }

        // Verify exact skill counts across all 8 disciplines (codex + 7 Aspects)
        Map<String, Integer> expectedCounts = Map.ofEntries(
                Map.entry("codex", 15),
                Map.entry("kinetic", 7), Map.entry("conduit", 7), Map.entry("chronos", 7), Map.entry("sanguine", 7),
                Map.entry("verdant", 7), Map.entry("architect", 7), Map.entry("arcanum", 7)
        );
        for (var disc : snap.disciplines().values()) {
            int expected = expectedCounts.getOrDefault(disc.id().key(), -1);
            int actual = snap.skillsInDiscipline(disc.id()).size();
            assertEquals(expected, actual, "Unexpected skill count in discipline " + disc.id());
        }

        // Verify all 7 gameplay Aspects define XP sources
        Set<WeaveKey> sourceDiscs = snap.xpSources().stream()
                .map(com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition::disciplineId)
                .collect(java.util.stream.Collectors.toSet());
        assertEquals(7, sourceDiscs.size(), "All 7 gameplay Aspects must define XP sources");

        // Verify v2 clean trigger hygiene: ZERO high-frequency redstone hooks and ZERO Q-key hijacks
        assertFalse(snap.usesTrigger("redstone_change"), "High-frequency redstone triggers must not exist in v2 pack");
        assertFalse(snap.usesTrigger("drop_key"), "Drop-key (Q) hijacks must not exist in v2 pack");
        assertTrue(snap.usesTrigger("slot_cast"), "Expected Stance on-slot-cast active forms");
        assertTrue(snap.usesTrigger("midair_jump"), "Expected kinetic:wind_step midair_jump trigger");
        assertTrue(snap.usesTrigger("exp_change"), "Expected arcanum:omni_mending exp_change trigger");
        assertTrue(snap.usesNegateFall(), "Expected kinetic/architect negate_fall snapshot gate");
        assertTrue(snap.hasManagedBlocks(), "Expected architect:elevator managed-block snapshot gate");

        // Verify key v2 mechanics compiled cleanly
        var lastRites = snap.skill(WeaveKey.of("sanguine", "last_rites"));
        assertNotNull(lastRites);
        assertTrue(lastRites.behaviors().getFirst().modifiers().stream()
                        .anyMatch(m -> "prevent_death".equals(m.field().replace('-', '_')) && registry.modifierHandler(m.field()) != null),
                "Expected sanguine:last_rites prevent-death modifier");
        var bloodPact = snap.skill(WeaveKey.of("sanguine", "blood_pact"));
        assertNotNull(bloodPact);
        assertEquals("3", bloodPact.behaviors().getFirst().cost().healthFormula());
        for (var skill : snap.skills().values()) {
            for (BehaviorSpec b : skill.behaviors()) {
                assertNoBrokenInlineTargetActions(skill.id() + "#" + b.id(), b.effects());
            }
        }

        // Verify every bundled discipline, skill, augment, conduit, and recipe ingredient resolves cleanly
        for (var disc : snap.disciplines().values()) {
            assertValidMaterial(disc.id().asString(), disc.display().icon());
        }
        for (var skill : snap.skills().values()) {
            assertValidMaterial(skill.id().asString(), skill.display().icon());
        }
        for (var aug : snap.augments().values()) {
            assertValidMaterial(aug.id().asString(), aug.display().icon());
        }
        for (var con : snap.conduits().values()) {
            assertValidMaterial(con.id().asString(), con.display().icon());
        }
        Set<WeaveKey> forgeResults = new java.util.HashSet<>();
        for (var rec : snap.recipes().values()) {
            forgeResults.add(rec.resultId());
            assertTrue(snap.augment(rec.resultId()) != null || snap.conduit(rec.resultId()) != null,
                    "Forge recipe " + rec.id() + " points to missing tile " + rec.resultId());
            for (String ing : rec.ingredients().keySet()) {
                assertValidMaterial("recipe:" + rec.id() + ":" + ing, ing);
            }
        }

        // Verify unique discipline display order, attainable Runes/Conduits (auto-unlock OR Forge recipe), and non-dead sockets
        Set<Integer> discOrders = new java.util.HashSet<>();
        for (var disc : snap.disciplines().values()) {
            assertTrue(discOrders.add(disc.order()), "Duplicate discipline order " + disc.order() + " on " + disc.id());
        }
        for (var aug : snap.augments().values()) {
            var u = aug.unlockRule();
            assertNotNull(u, "Null unlock rule on augment " + aug.id());
            assertTrue(u.isAutoUnlockable() || forgeResults.contains(aug.id()),
                    "Rune " + aug.id() + " has neither an auto-unlock nor a Loom Forge recipe");
        }
        for (var con : snap.conduits().values()) {
            var u = con.unlockRule();
            assertNotNull(u, "Null unlock rule on conduit " + con.id());
            assertTrue(u.isAutoUnlockable() || forgeResults.contains(con.id()),
                    "Conduit " + con.id() + " has neither an auto-unlock nor a Loom Forge recipe");
        }
        for (var skill : snap.skills().values()) {
            String sf = skill.progression().socketsFormula();
            boolean hasSocket = sf != null && !sf.isBlank() && !"0".equals(sf.trim());
            if (hasSocket) {
                boolean anyMatch = snap.augments().values().stream().anyMatch(aug ->
                        AugmentCompiler.checkCompatible(skill, aug, List.of()).compatible());
                assertTrue(anyMatch, "Dead socket on skill " + skill.id() + " (tags=" + skill.tags() + ")");
            }
        }

        // Verify all 16 Tier 3 MechanicModules are registered (7 core + 9 advanced, wireless_redstone replaced by surface_swap/block_rotator/void_cloud)
        assertEquals(16, registry.allModules().size(), "Expected 16 built-in Tier 3 MechanicModules");
        Set<WeaveKey> moduleIds = registry.allModules().stream()
                .map(PrimitiveMetadata.MechanicModule::id)
                .collect(java.util.stream.Collectors.toSet());
        assertFalse(moduleIds.contains(WeaveKey.of("weave", "wireless_redstone")), "wireless_redstone must be removed");
        assertTrue(moduleIds.contains(WeaveKey.of("weave", "surface_swap")));
        assertTrue(moduleIds.contains(WeaveKey.of("weave", "block_rotator")));
        assertTrue(moduleIds.contains(WeaveKey.of("weave", "void_cloud")));

        var trees = GraphCompiler.compileAll(snap);
        assertEquals(8, trees.size());
        // Verify Tier 2 elevator milestone attached under elevator skill node
        var archTree = trees.get(WeaveKey.of("weave", "architect"));
        assertTrue(archTree.nodes().stream().anyMatch(n -> n.kind() == GraphCompiler.CompiledNode.NodeKind.MILESTONE));

        // Verify end-to-end LoomGridCompiler auto-weave + Resonance activation on the real v2 snapshot!
        ProfileState demo = new ProfileState(UUID.randomUUID(), 1L);
        demo.setMasterLevel(25);
        demo.disciplines().put(WeaveKey.of("weave", "conduit"), new DisciplineProgress(WeaveKey.of("weave", "conduit"), 0, 12, 0, 0));
        demo.disciplines().put(WeaveKey.of("weave", "arcanum"), new DisciplineProgress(WeaveKey.of("weave", "arcanum"), 0, 12, 0, 0));
        demo.skills().put(WeaveKey.of("conduit", "frost_bolt"), new SkillProgress(
                WeaveKey.of("conduit", "frost_bolt"), 3, 0, 0, true, List.of(), Map.of(), Map.of(), RefundReceipt.EMPTY, 0L));
        demo.skills().put(WeaveKey.of("arcanum", "shadow_decoy"), new SkillProgress(
                WeaveKey.of("arcanum", "shadow_decoy"), 2, 0, 0, true, List.of(), Map.of(), Map.of(), RefundReceipt.EMPTY, 0L));
        com.aether.weave.engine.runtime.LearningTransactionEngine.syncAutoUnlockedAugments(snap, demo);
        var recBoard = com.aether.weave.engine.loom.LoomGridCompiler.recommendBoard(snap, demo);
        assertFalse(recBoard.isEmpty());
        var compiledBoard = com.aether.weave.engine.loom.LoomGridCompiler.compile(snap, demo.toView(), recBoard, false);
        assertTrue(compiledBoard.withinCapacity());
        assertNotNull(compiledBoard.activeResonance(), "Expected adjacent conduit+arcanum forms to awaken aether_architect Resonance");
        assertEquals(WeaveKey.of("codex", "aether_architect"), compiledBoard.activeResonance().id());

        // Verify config, bilingual language packs, and /weave new skill templates parse with zero YAML diagnostics
        YamlFormat yamlFmt = YamlFormat.create();
        for (String yamlRel : List.of(
                "config.yml",
                "lang/zh_CN.yml",
                "lang/en_US.yml",
                "templates/passive.yml",
                "templates/active.yml",
                "templates/toggle.yml",
                "templates/keystone.yml"
        )) {
            Path yamlPath = dir.resolve(yamlRel);
            assertTrue(Files.exists(yamlPath), "Missing default YAML: " + yamlRel);
            var diag = new com.aether.config.diagnostic.ConfigDiagnostics();
            try (var reader = Files.newBufferedReader(yamlPath, java.nio.charset.StandardCharsets.UTF_8)) {
                var parsed = yamlFmt.parse(yamlRel, reader, diag);
                assertFalse(diag.hasErrors(), () -> "YAML errors in " + yamlRel + ":\n" + diag.formatAll());
                assertFalse(parsed.isEmpty(), () -> "Expected non-empty YAML map in " + yamlRel);
            }
        }

        // Verify declarative Paper 26.3 Dialog YAMLs parse & validate cleanly with MessageBundle
        ConfigManager cm = ConfigManager.builder().format(YamlFormat.create()).build();
        MessageBundle bundle = MessageBundle.builder(cm, dir.resolve("lang"))
                .defaultLocale(java.util.Locale.SIMPLIFIED_CHINESE)
                .load();
        DialogRegistry dReg = new DialogRegistry(bundle);
        dReg.registerValidationStubs(
                Set.of("weave:open-hub", "weave:open-loom", "weave:open-forge", "weave:open-loadouts",
                        "weave:open-bindings", "weave:sync-adv", "weave:detail-action",
                        "weave:loom-pick-tile", "weave:loom-pick-resonance", "weave:loom-save-stance",
                        "weave:loadout-save", "weave:bind-slot-pick", "weave:confirm-respec",
                        "weave:confirm-delete-loadout", "weave:socket-bench-pick", "weave:socket-bench-back",
                        "weave:preview-cast"),
                Set.of("weave:loom-picker-tiles", "weave:loom-resonances", "weave:bindable-skills", "weave:socket-bench-entries"),
                Set.of()
        );
        var dDiag = dReg.reload(dir.resolve("dialogs"));
        assertFalse(dDiag.hasErrors(), () -> dDiag.formatAll());
        assertFalse(dDiag.hasWarnings(), () -> "Unexpected dialog warnings:\n" + dDiag.formatAll());
        for (String dlg : List.of(
                "codex_quick", "skill_detail", "loom_tile_picker", "loom_resonance",
                "loom_stance_prefs", "loadout_create", "bind_slot",
                "confirm_respec", "confirm_delete_loadout", "socket_bench", "skill_preview"
        )) {
            assertNotNull(dReg.compiled(dlg), "Missing compiled declarative dialog: " + dlg);
        }

        // Verify declarative SparrowUI Menu YAMLs load & validate cleanly
        MenuRegistry mReg = new MenuRegistry();
        mReg.bindMessages(bundle, bundle::resolveLocale);
        mReg.registerValidationStubs(
                Set.of("weave:disciplines", "weave:tree-skills", "weave:loadouts", "weave:bindings",
                        "weave:loom-grid", "weave:forge-recipes"),
                Set.of("weave:open-hub", "weave:open-loom", "weave:open-forge", "weave:open-tree",
                        "weave:open-loadouts", "weave:open-bindings", "weave:sync-advancements",
                        "weave:skill-click", "weave:loadout-click", "weave:loadout-delete",
                        "weave:loadout-create", "weave:binding-click", "weave:loom-cell",
                        "weave:loom-auto", "weave:loom-clear", "weave:loom-resonance",
                        "weave:loom-stance-prefs", "weave:forge-craft", "weave:forge-withdraw-dust")
        );
        var mReport = new MenuDirectoryLoader(dir.resolve("menus"), cm, mReg, _ -> null, List.of()).loadAll();
        assertFalse(mReport.hasErrors(), () -> String.join("\n", mReport.errors()));
        assertEquals(6, mReport.loadedCount());
    }

    @Test
    void sqliteRoundTripsAllSixTablesDirtyMasksAndTempGrants(@TempDir Path dir) throws Exception {
        DatabaseConfig cfg = DatabaseConfig.sqlite("data/test.db", "weave_");
        try (WeaveStorage storage = new WeaveStorage(dir, cfg, LoggerFactory.getLogger("test"))) {
            storage.initialize();
            UUID pid = UUID.randomUUID();
            ProfileState st = new ProfileState(pid, 1L);
            st.setMasterXp(125.5);
            st.setMasterLevel(4);
            st.setGlobalPoints(3);
            st.setActiveLoadout("boss");
            st.setPrestigeCount(1);
            st.disciplines().put(WeaveKey.of("weave", "arcane"), new DisciplineProgress(WeaveKey.of("weave", "arcane"), 42.0, 5, 2, 1000L));
            st.skills().put(WeaveKey.of("arcane", "frost_bolt"), new SkillProgress(
                    WeaveKey.of("arcane", "frost_bolt"), 3, 18.0, 1, true,
                    List.of("augment:cherry_trail"), Map.of("enabled", true), Map.of("casts", 12.0),
                    new RefundReceipt(3, 0.0, List.of()), 1000L));
            var loomBoard = com.aether.weave.api.model.LoomModels.LoomBoardSpec.EMPTY
                    .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 2),
                            com.aether.weave.api.model.LoomModels.LoomPlacement.form(WeaveKey.of("arcane", "frost_bolt")))
                    .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(2, 3),
                            com.aether.weave.api.model.LoomModels.LoomPlacement.conduit(
                                    WeaveKey.of("conduit", "hit_relay"), com.aether.weave.api.model.LoomModels.Direction.DOWN))
                    .withPlacement(new com.aether.weave.api.model.LoomModels.GridPos(1, 2),
                            com.aether.weave.api.model.LoomModels.LoomPlacement.rune(WeaveKey.of("augment", "cherry_trail")))
                    .withActiveResonance(WeaveKey.of("codex", "spellblade"));
            st.loadouts().put("boss", new LoadoutSpec("boss", "Boss Fight",
                    Set.of(WeaveKey.of("arcane", "frost_bolt")), Map.of("1", WeaveKey.of("arcane", "frost_bolt")), loomBoard));
            st.milestones().put("architect:elevator:elevator_100", new MilestoneProgress("architect:elevator:elevator_100", 55.0, 0L));
            st.runes().put(WeaveKey.of("augment", "cherry_trail"),
                    new com.aether.weave.api.model.LoomModels.RuneProgress(WeaveKey.of("augment", "cherry_trail"), 3, 2, 1000L));
            st.setLoomDust(42);
            st.discoveredAspects().add(WeaveKey.of("weave", "arcane"));
            st.setStancePrefs(new com.aether.weave.api.model.LoomModels.StancePreferences(true, true));
            st.tempSkills().put(WeaveKey.of("agility", "sky_stepper"),
                    new TempSkillGrant(WeaveKey.of("agility", "sky_stepper"), 1, true, 0L, "quest"));
            st.tempSkills().put(WeaveKey.of("blade", "blade_mastery"),
                    new TempSkillGrant(WeaveKey.of("blade", "blade_mastery"), 5, false, 0L, "event"));
            st.stateStore().mutate("persistent_hits", null, true, 9.0, 0, 100, 0, 0, false, false, 1L);

            storage.markDirty(pid, ProfileState.DIRTY_ALL);
            assertEquals(1, storage.flushDirtyBatch(16, id -> id.equals(pid) ? st : null, 1L));
            assertEquals(0, storage.pendingDirtyCount());

            ProfileState loaded = storage.loadSync(pid, 2L);
            assertEquals(4, loaded.masterLevel());
            assertEquals(125.5, loaded.masterXp(), 1e-9);
            assertEquals("boss", loaded.activeLoadout());
            assertEquals(5, loaded.disciplines().get(WeaveKey.of("weave", "arcane")).level());
            assertEquals(3, loaded.skills().get(WeaveKey.of("arcane", "frost_bolt")).learnedLevel());
            assertEquals(List.of("augment:cherry_trail"), loaded.skills().get(WeaveKey.of("arcane", "frost_bolt")).socketedAugments());
            assertEquals(WeaveKey.of("arcane", "frost_bolt"), loaded.loadouts().get("boss").slotBindings().get("1"));
            assertEquals(55.0, loaded.milestones().get("architect:elevator:elevator_100").value(), 1e-9);
            var loadedRune = loaded.runes().get(WeaveKey.of("augment", "cherry_trail"));
            assertNotNull(loadedRune);
            assertEquals(3, loadedRune.rank());
            assertEquals(2, loadedRune.copies());
            assertEquals(42, loaded.loomDust());
            assertTrue(loaded.discoveredAspects().contains(WeaveKey.of("weave", "arcane")));
            assertTrue(loaded.stancePrefs().autoExitAfterCast());
            var loadedBoard = loaded.loadouts().get("boss").loomBoard();
            assertEquals(3, loadedBoard.placements().size());
            assertEquals(com.aether.weave.api.model.LoomModels.Direction.DOWN,
                    loadedBoard.placements().get(new com.aether.weave.api.model.LoomModels.GridPos(2, 3)).direction());
            assertEquals(WeaveKey.of("codex", "spellblade"), loadedBoard.activeResonance());
            // Only remember=true temp skill persisted!
            assertTrue(loaded.tempSkills().containsKey(WeaveKey.of("agility", "sky_stepper")));
            assertFalse(loaded.tempSkills().containsKey(WeaveKey.of("blade", "blade_mastery")));
            assertEquals(9.0, loaded.stateStore().get("persistent_hits", null, 2L), 1e-9);

            // Deleting a skill after unlearn removes row from DB
            loaded.skills().remove(WeaveKey.of("arcane", "frost_bolt"));
            loaded.deletedSkills().add(WeaveKey.of("arcane", "frost_bolt"));
            storage.flushPlayerSync(loaded, ProfileState.DIRTY_SKILLS, 3L);
            ProfileState reloaded = storage.loadSync(pid, 3L);
            assertFalse(reloaded.skills().containsKey(WeaveKey.of("arcane", "frost_bolt")));

            // Deleting a loadout removes row from DB via deletedLoadouts tombstone
            reloaded.loadouts().remove("boss");
            reloaded.deletedLoadouts().add("boss");
            storage.flushPlayerSync(reloaded, ProfileState.DIRTY_LOADOUTS, 4L);
            ProfileState afterDeleteLoadout = storage.loadSync(pid, 4L);
            assertFalse(afterDeleteLoadout.loadouts().containsKey("boss"));
        }
    }

    @Test
    void claimFenceInvalidatesStaleEpochAndGatesRelogin() {
        PlayerClaimFence fence = new PlayerClaimFence();
        UUID pid = UUID.randomUUID();
        var c1 = fence.claim(pid);
        assertTrue(fence.isCurrent(pid, c1.epoch()));
        CompletableFuture<Void> quitSave = new CompletableFuture<>();
        fence.release(pid, c1.epoch(), quitSave);
        assertFalse(fence.isCurrent(pid, c1.epoch()));

        var c2 = fence.claim(pid);
        assertFalse(c2.waitBeforeLoad().isDone());
        quitSave.complete(null);
        assertTrue(c2.waitBeforeLoad().isDone());
        assertTrue(fence.isCurrent(pid, c2.epoch()));
    }

    @Test
    void tempBlockJournalRoundTripsAndQueuesHeadlessRecovery(@TempDir Path dir) {
        Path journal = dir.resolve("data/temp-blocks-journal.json");
        UUID worldId = UUID.randomUUID();
        var entries = List.of(
                new TempBlockService.JournalEntry(worldId.toString(), 10, 64, -20, "OBSIDIAN", "minecraft:lava[level=0]"),
                new TempBlockService.JournalEntry(worldId.toString(), 12, 65, -18, "COBWEB", "minecraft:air")
        );
        TempBlockService.writeJournalFile(journal, entries);
        assertEquals(entries, TempBlockService.readJournalFile(journal));

        TempBlockService svc = new TempBlockService(null, null, journal);
        assertEquals(2, svc.loadJournal());
        assertEquals(2, svc.pendingRecoveryCount());
        svc.close();
        // Unrestored entries remain safely persisted for the next boot
        assertEquals(2, TempBlockService.readJournalFile(journal).size());

        TempBlockService.writeJournalFile(journal, List.of());
        assertFalse(Files.exists(journal));
    }

    @Test
    void forgetPlayerInvokesOnDisableForAllRegisteredMechanicModules() {
        DefaultStrandRegistry registry = new DefaultStrandRegistry();
        List<UUID> disabled = new java.util.ArrayList<>();
        registry.registerModule(new PrimitiveMetadata.MechanicModule() {
            @Override public WeaveKey id() { return WeaveKey.of("test", "stateful"); }
            @Override public PrimitiveMetadata metadata() {
                return PrimitiveMetadata.simple(PrimitiveMetadata.Category.MODULE, "test:stateful", "test", false);
            }
            @Override public com.aether.weave.api.spi.StrandRuntime.CompiledEffect compile(
                    Map<String, Object> params, com.aether.weave.api.spi.StrandRuntime.CompileContext ctx) {
                return (_, _) -> 1;
            }
            @Override public void onDisable(UUID playerId) { disabled.add(playerId); }
        });
        List<UUID> cleaned = new java.util.ArrayList<>();
        HostWeaveServices services = new HostWeaveServices(
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, () -> null, () -> null
        );
        PipelineRunner runner = new PipelineRunner(
                registry, null, services, new AntiExploitEngine.PressureDecayTracker(),
                new WeaveTraceRecorder(8), () -> null, cleaned::add
        );
        UUID pid = UUID.randomUUID();
        runner.forgetPlayer(pid);
        assertEquals(List.of(pid), disabled);
        assertEquals(List.of(pid), cleaned);
    }

    @Test
    void captureSnapshotRetainsDeletedTombstonesUntilCommitted(@TempDir Path dir) throws Exception {
        var dbCfg = com.aether.database.DatabaseConfig.sqlite("data/tombstone-test.db", "weave_");
        try (WeaveStorage storage = new WeaveStorage(dir, dbCfg, org.slf4j.LoggerFactory.getLogger("test"))) {
            storage.initialize();
            ProfileState st = new ProfileState(UUID.randomUUID(), 1L);
            WeaveKey removed = WeaveKey.of("war", "old_skill");
            st.deletedSkills().add(removed);

            WeaveStorage.FlushSnapshot snap = storage.captureSnapshot(st, ProfileState.DIRTY_SKILLS, 42L);
            assertTrue(st.deletedSkills().contains(removed), "Tombstone must remain until SQL commit succeeds");
            assertEquals(List.of(removed), snap.deletedSkillKeys());

            storage.acknowledgeCommitted(st, snap);
            assertTrue(st.deletedSkills().isEmpty());
        }
    }

    @Test
    void playerClaimFenceRecoversFromFailedSaveAndInvalidatesEpoch() {
        var fence = new com.aether.weave.plugin.storage.PlayerClaimFence();
        UUID pid = UUID.randomUUID();
        var first = fence.claim(pid);
        fence.release(pid, first.epoch(), java.util.concurrent.CompletableFuture.failedFuture(new RuntimeException("io error")));

        var second = fence.claim(pid);
        assertTrue(second.epoch() > first.epoch());
        assertDoesNotThrow(() -> second.waitBeforeLoad().join());
        assertTrue(fence.isCurrent(pid, second.epoch()));

        fence.invalidate(pid, second.epoch());
        assertFalse(fence.isCurrent(pid, second.epoch()));
    }

    private static void assertNoBrokenInlineTargetActions(String owner, List<EffectNode> nodes) {
        for (EffectNode n : nodes) {
            if ("action".equals(n.type())) {
                assertFalse(n.params().containsKey("target"),
                        "Inline target override misparsed as action in " + owner);
            }
            assertNoBrokenInlineTargetActions(owner + "." + n.type(), n.children());
            assertNoBrokenInlineTargetActions(owner + "." + n.type() + ".else", n.elseChildren());
            if (n.targetOverride() != null) {
                assertNoBrokenInlineTargetActions(owner + "." + n.type() + ".after", n.targetOverride().after());
            }
        }
    }

    private static void assertEffectsRegistered(DefaultStrandRegistry reg, String owner, List<EffectNode> nodes) {
        for (EffectNode n : nodes) {
            assertNotNull(reg.effectCompiler(n.type()),
                    "Missing executable EffectCompiler for '" + n.type() + "' in " + owner);
            assertEffectsRegistered(reg, owner + "." + n.type(), n.children());
            assertEffectsRegistered(reg, owner + "." + n.type() + ".else", n.elseChildren());
            if (n.targetOverride() != null) {
                assertEffectsRegistered(reg, owner + "." + n.type() + ".after", n.targetOverride().after());
            }
        }
    }

    private static void assertValidMaterial(String owner, String rawIcon) {
        if (rawIcon == null || rawIcon.isBlank()) return;
        String lower = rawIcon.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains(":")) return; // external custom item ID (e.g. ce:/ia:/nexo:)
        assertNotNull(org.bukkit.Material.matchMaterial(rawIcon),
                "Invalid vanilla Material icon '" + rawIcon + "' on " + owner);
    }
}

package com.aether.weave.api;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.model.VarSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class WeaveTagAndKeyTest {

    @Test
    void hierarchicalTagPrefixMatching() {
        HierarchicalTag frost = HierarchicalTag.of("State.Marked.Frostbite");
        assertEquals("state.marked.frostbite", frost.value());
        assertEquals(List.of("state", "state.marked", "state.marked.frostbite"), frost.hierarchy());
        assertTrue(frost.matches(HierarchicalTag.of("state")));
        assertTrue(frost.matches(HierarchicalTag.of("state.marked")));
        assertTrue(frost.matches(HierarchicalTag.of("state.marked.frostbite")));
        assertFalse(frost.matches(HierarchicalTag.of("state.mark")));
        assertFalse(HierarchicalTag.of("state.marked").matches(frost));
    }

    @Test
    void weaveKeyParsingAndNormalization() {
        WeaveKey implicit = WeaveKey.parse("frost-bolt", "arcane");
        assertEquals("arcane:frost_bolt", implicit.asString());

        WeaveKey explicit = WeaveKey.parse("Blade:Crimson-Combo", "arcane");
        assertEquals("blade:crimson_combo", explicit.asString());
        assertThrows(IllegalArgumentException.class, () -> WeaveKey.parse(":bad"));
    }

    @Test
    void varSpecTableLookupAndUnitFormatting() {
        TreeMap<Integer, String> table = new TreeMap<>();
        table.put(1, "16");
        table.put(2, "48");
        table.put(5, "128");
        VarSpec vs = new VarSpec("range", null, table, "格", false, false, null);
        assertEquals("16", vs.expressionForLevel(1));
        assertEquals("48", vs.expressionForLevel(3));
        assertEquals("128", vs.expressionForLevel(7));
        assertEquals("48格", vs.format(48.0));

        VarSpec pct = new VarSpec("chance", "0.25", null, null, true, false, null);
        assertEquals("25%", pct.format(0.25));

        VarSpec time = new VarSpec("cd", "60", null, null, false, true, null);
        assertEquals("3s", time.format(60.0));
    }

    @Test
    void loomModelsTopologiesAnchorsAndRuneRankAbsorption() {
        var centerHub = new com.aether.weave.api.model.LoomModels.GridPos(2, 2);
        assertEquals(com.aether.weave.api.model.LoomModels.CellKind.HUB, centerHub.cellKind());
        assertTrue(centerHub.isUnlocked(1));
        assertFalse(new com.aether.weave.api.model.LoomModels.GridPos(0, 1).isUnlocked(1));
        assertTrue(new com.aether.weave.api.model.LoomModels.GridPos(0, 1).isUnlocked(10));
        assertEquals(com.aether.weave.api.model.LoomModels.CellKind.OVERLOAD,
                new com.aether.weave.api.model.LoomModels.GridPos(0, 1).cellKind());
        assertFalse(new com.aether.weave.api.model.LoomModels.GridPos(0, 0).isUnlocked(10));
        assertTrue(new com.aether.weave.api.model.LoomModels.GridPos(0, 0).isUnlocked(25));

        // CROSS reach=1 -> 4 cells; on HUB (+1 reach) -> 8 cells (clamped within 5x7)
        assertEquals(4, com.aether.weave.api.model.LoomModels.RuneTopology.CROSS.coveredPositions(centerHub, 0).size());
        assertEquals(8, com.aether.weave.api.model.LoomModels.RuneTopology.CROSS.coveredPositions(centerHub, 1).size());
        assertEquals(8, com.aether.weave.api.model.LoomModels.RuneTopology.RADIAL.coveredPositions(centerHub, 0).size());
        assertEquals(6, com.aether.weave.api.model.LoomModels.RuneTopology.ROW.coveredPositions(centerHub, 0).size());
        assertEquals(4, com.aether.weave.api.model.LoomModels.RuneTopology.COLUMN.coveredPositions(centerHub, 0).size());

        // Duplicate absorption: RARE needs [1->2: 1, 2->3: 2, 3->4: 3, 4->5: 5] => total 12 copies to max + 2 overflow
        WeaveKey runeId = WeaveKey.of("augment", "chain_conduit");
        var out1 = com.aether.weave.api.model.LoomModels.RuneProgress.absorb(
                null, runeId, com.aether.weave.api.model.LoomModels.RuneRarity.RARE, 1, 100L);
        assertTrue(out1.newlyUnlocked());
        assertEquals(1, out1.updated().rank());
        assertEquals(0, out1.gainedDust());

        var out2 = com.aether.weave.api.model.LoomModels.RuneProgress.absorb(
                out1.updated(), runeId, com.aether.weave.api.model.LoomModels.RuneRarity.RARE, 13, 200L);
        assertFalse(out2.newlyUnlocked());
        assertEquals(5, out2.updated().rank());
        assertEquals(4, out2.rankUps());
        assertEquals(2, out2.overflowCopies());
        assertEquals(8, out2.gainedDust());
    }
}

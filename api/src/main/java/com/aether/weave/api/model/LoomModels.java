package com.aether.weave.api.model;

import com.aether.weave.api.WeaveKey;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Core value models for AetherWeave 2.0's 2D spatial Loom Grid ({@code 以太织机矩阵}),
 * Rune topologies/rarities/ranks, Conduit relays, Forge recipes, and Stance preferences.
 */
public final class LoomModels {

    public static final int GRID_ROWS = 5;
    public static final int GRID_COLS = 7;
    public static final int GRID_CELL_COUNT = GRID_ROWS * GRID_COLS;

    private LoomModels() {}

    /** Special spatial cell modifiers built into the 5x7 Loom Grid. */
    public enum CellKind {
        NORMAL,
        /** Extends the reach of any Rune placed on this cell by +1 step. */
        HUB,
        /** Boosts the effect/power of any Form or Rune placed here by +20%, at +1 load cost. */
        OVERLOAD
    }

    /** Zero-based coordinate on the 5x7 Loom Grid. */
    public record GridPos(int row, int col) implements Comparable<GridPos> {
        public GridPos {
            if (row < 0 || row >= GRID_ROWS || col < 0 || col >= GRID_COLS) {
                throw new IllegalArgumentException("GridPos out of bounds (5x7): " + row + "," + col);
            }
        }

        public static @Nullable GridPos ofNullable(int row, int col) {
            if (row < 0 || row >= GRID_ROWS || col < 0 || col >= GRID_COLS) return null;
            return new GridPos(row, col);
        }

        public static @Nullable GridPos fromKey(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return null;
            int comma = raw.indexOf(',');
            if (comma <= 0 || comma >= raw.length() - 1) return null;
            try {
                int r = Integer.parseInt(raw.substring(0, comma).trim());
                int c = Integer.parseInt(raw.substring(comma + 1).trim());
                return ofNullable(r, c);
            } catch (NumberFormatException ex) {
                return null;
            }
        }

        public String toKey() {
            return row + "," + col;
        }

        public int slotIndex() {
            return row * GRID_COLS + col;
        }

        /** Progressive unlock tier: center 3x3 at Lv.1, 5x5 at Lv.10, full 7x5 at Lv.25. */
        public int unlockMasterLevel() {
            if (row >= 1 && row <= 3 && col >= 2 && col <= 4) return 1;
            if (col >= 1 && col <= 5) return 10;
            return 25;
        }

        public boolean isUnlocked(int masterLevel) {
            return masterLevel >= unlockMasterLevel();
        }

        /** Deterministic anchor cell layout: two center-row HUBs inside 3x3, OVERLOAD corners in 5x5 & 7x5. */
        public CellKind cellKind() {
            if (row == 2 && (col == 2 || col == 4)) return CellKind.HUB;
            if ((row == 0 || row == 4) && (col == 0 || col == 1 || col == 5 || col == 6)) return CellKind.OVERLOAD;
            return CellKind.NORMAL;
        }

        public boolean isOrthogonallyAdjacent(GridPos other) {
            return Math.abs(this.row - other.row) + Math.abs(this.col - other.col) == 1;
        }

        @Override
        public int compareTo(GridPos o) {
            int cmp = Integer.compare(this.row, o.row);
            return cmp != 0 ? cmp : Integer.compare(this.col, o.col);
        }
    }

    /** Cardinal orientation used by directed Conduit Relay tiles. */
    public enum Direction {
        UP(-1, 0, "↑"),
        RIGHT(0, 1, "→"),
        DOWN(1, 0, "↓"),
        LEFT(0, -1, "←");

        private final int dRow;
        private final int dCol;
        private final String arrow;

        Direction(int dRow, int dCol, String arrow) {
            this.dRow = dRow;
            this.dCol = dCol;
            this.arrow = arrow;
        }

        public int dRow() { return dRow; }
        public int dCol() { return dCol; }
        public String arrow() { return arrow; }

        public @Nullable GridPos step(GridPos origin) {
            return GridPos.ofNullable(origin.row() + dRow, origin.col() + dCol);
        }

        public Direction opposite() {
            return switch (this) {
                case UP -> DOWN;
                case RIGHT -> LEFT;
                case DOWN -> UP;
                case LEFT -> RIGHT;
            };
        }

        public Direction rotateClockwise() {
            return switch (this) {
                case UP -> RIGHT;
                case RIGHT -> DOWN;
                case DOWN -> LEFT;
                case LEFT -> UP;
            };
        }

        public static Direction parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return RIGHT;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "UP", "NORTH", "N" -> UP;
                case "DOWN", "SOUTH", "S" -> DOWN;
                case "LEFT", "WEST", "W" -> LEFT;
                default -> RIGHT;
            };
        }
    }

    /** Category of tile placed on the 2D Loom Grid. */
    public enum TileKind {
        FORM,
        RUNE,
        CONDUIT;

        public static TileKind parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return FORM;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "RUNE", "AUGMENT" -> RUNE;
                case "CONDUIT", "RELAY", "BRIDGE" -> CONDUIT;
                default -> FORM;
            };
        }
    }

    /** Spatial coverage pattern defining which grid cells a Rune tile empowers. */
    public enum RuneTopology {
        /** Up/Down/Left/Right adjacent cells (default). */
        CROSS,
        /** Four diagonal neighbor cells. */
        DIAGONAL,
        /** Entire horizontal row (weft thread). */
        ROW,
        /** Entire vertical column (warp thread). */
        COLUMN,
        /** Surrounding 3x3 aura (Chebyshev distance 1; expands on HUB). */
        RADIAL,
        /** Extended cardinal line of reach 2 in all 4 directions. */
        LINE_2;

        public List<GridPos> coveredPositions(GridPos origin, int extraReach) {
            int bonus = Math.max(0, extraReach);
            List<GridPos> out = new ArrayList<>();
            switch (this) {
                case CROSS -> {
                    int reach = 1 + bonus;
                    for (Direction d : Direction.values()) {
                        for (int step = 1; step <= reach; step++) {
                            GridPos p = GridPos.ofNullable(origin.row() + d.dRow() * step, origin.col() + d.dCol() * step);
                            if (p != null) out.add(p);
                        }
                    }
                }
                case LINE_2 -> {
                    int reach = 2 + bonus;
                    for (Direction d : Direction.values()) {
                        for (int step = 1; step <= reach; step++) {
                            GridPos p = GridPos.ofNullable(origin.row() + d.dRow() * step, origin.col() + d.dCol() * step);
                            if (p != null) out.add(p);
                        }
                    }
                }
                case DIAGONAL -> {
                    int reach = 1 + bonus;
                    int[][] dirs = {{-1, -1}, {-1, 1}, {1, -1}, {1, 1}};
                    for (int[] dir : dirs) {
                        for (int step = 1; step <= reach; step++) {
                            GridPos p = GridPos.ofNullable(origin.row() + dir[0] * step, origin.col() + dir[1] * step);
                            if (p != null) out.add(p);
                        }
                    }
                }
                case ROW -> {
                    for (int c = 0; c < GRID_COLS; c++) {
                        if (c != origin.col()) out.add(new GridPos(origin.row(), c));
                    }
                    if (bonus > 0) {
                        // HUB bonus on ROW also empowers immediate vertical neighbors
                        GridPos up = GridPos.ofNullable(origin.row() - 1, origin.col());
                        GridPos down = GridPos.ofNullable(origin.row() + 1, origin.col());
                        if (up != null) out.add(up);
                        if (down != null) out.add(down);
                    }
                }
                case COLUMN -> {
                    for (int r = 0; r < GRID_ROWS; r++) {
                        if (r != origin.row()) out.add(new GridPos(r, origin.col()));
                    }
                    if (bonus > 0) {
                        GridPos left = GridPos.ofNullable(origin.row(), origin.col() - 1);
                        GridPos right = GridPos.ofNullable(origin.row(), origin.col() + 1);
                        if (left != null) out.add(left);
                        if (right != null) out.add(right);
                    }
                }
                case RADIAL -> {
                    int reach = 1 + bonus;
                    for (int r = Math.max(0, origin.row() - reach); r <= Math.min(GRID_ROWS - 1, origin.row() + reach); r++) {
                        for (int c = Math.max(0, origin.col() - reach); c <= Math.min(GRID_COLS - 1, origin.col() + reach); c++) {
                            if (r != origin.row() || c != origin.col()) {
                                out.add(new GridPos(r, c));
                            }
                        }
                    }
                }
            }
            return out;
        }

        public static RuneTopology parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return CROSS;
            return switch (raw.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
                case "DIAGONAL", "X" -> DIAGONAL;
                case "ROW", "WEFT", "HORIZONTAL" -> ROW;
                case "COLUMN", "COL", "WARP", "VERTICAL" -> COLUMN;
                case "RADIAL", "AURA", "3X3", "SQUARE" -> RADIAL;
                case "LINE_2", "LINE2", "LONG_CROSS" -> LINE_2;
                default -> CROSS;
            };
        }
    }

    /** 5-tier rarity governing acquisition difficulty, duplicate rank-up curve, and salvage dust value. */
    public enum RuneRarity {
        COMMON("<white>", "AMETHYST_SHARD", new int[]{1, 2, 3, 5, 8}, 1),
        UNCOMMON("<green>", "PRISMARINE_CRYSTALS", new int[]{1, 2, 3, 5, 8}, 2),
        RARE("<aqua>", "ECHO_SHARD", new int[]{1, 1, 2, 3, 5}, 4),
        EPIC("<light_purple>", "ENCHANTED_BOOK", new int[]{1, 1, 2, 3, 4}, 8),
        MASTERWORK("<gradient:#f59e0b:#e879f9>", "NETHER_STAR", new int[]{1, 1, 1, 2, 3}, 16);

        public static final int MAX_RANK = 5;

        private final String colorTag;
        private final String defaultMaterial;
        private final int[] copiesPerStep;
        private final int salvageDust;

        RuneRarity(String colorTag, String defaultMaterial, int[] copiesPerStep, int salvageDust) {
            this.colorTag = colorTag;
            this.defaultMaterial = defaultMaterial;
            this.copiesPerStep = copiesPerStep;
            this.salvageDust = salvageDust;
        }

        public String colorTag() { return colorTag; }
        public String defaultMaterial() { return defaultMaterial; }
        public int salvageDust() { return salvageDust; }

        /** Copies needed to advance from {@code currentRank} (1..4) to {@code currentRank + 1}. */
        public int copiesForNextRank(int currentRank) {
            if (currentRank < 1 || currentRank >= MAX_RANK) return 0;
            return copiesPerStep[currentRank];
        }

        public static RuneRarity parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return COMMON;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "UNCOMMON", "FINE" -> UNCOMMON;
                case "RARE" -> RARE;
                case "EPIC" -> EPIC;
                case "MASTERWORK", "LEGENDARY", "MYTHIC" -> MASTERWORK;
                default -> COMMON;
            };
        }
    }

    /** Event hook that fires a directed Conduit Relay link from upstream Form A to downstream Form B. */
    public enum ConduitTrigger {
        ON_HIT,
        ON_CRIT,
        ON_KILL,
        ON_BLOCK_BREAK,
        ON_HARVEST,
        ON_CAST;

        public static ConduitTrigger parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return ON_HIT;
            return switch (raw.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
                case "ON_CRIT", "CRIT" -> ON_CRIT;
                case "ON_KILL", "KILL" -> ON_KILL;
                case "ON_BLOCK_BREAK", "BLOCK_BREAK", "MINE" -> ON_BLOCK_BREAK;
                case "ON_HARVEST", "HARVEST" -> ON_HARVEST;
                case "ON_CAST", "CAST" -> ON_CAST;
                default -> ON_HIT;
            };
        }
    }

    /** Data-driven Conduit Relay tile definition (connects upstream Form -> downstream Form). */
    public record ConduitDefinition(
            WeaveKey id,
            DisplayMeta display,
            ConduitTrigger trigger,
            RuneRarity rarity,
            int loadCost,
            double powerScale,
            double cooldownSeconds,
            double procChance,
            @Nullable String itemId,
            DomainDefinitions.AugmentUnlockRule unlockRule,
            @Nullable String sourcePath
    ) {
        public ConduitDefinition {
            trigger = trigger != null ? trigger : ConduitTrigger.ON_HIT;
            rarity = rarity != null ? rarity : RuneRarity.EPIC;
            loadCost = Math.max(0, loadCost);
            powerScale = Math.max(0.1, Math.min(2.0, powerScale <= 0.0 ? 0.65 : powerScale));
            cooldownSeconds = Math.max(0.25, cooldownSeconds <= 0.0 ? 2.5 : cooldownSeconds);
            procChance = Math.max(0.05, Math.min(1.0, procChance <= 0.0 ? 1.0 : procChance));
            unlockRule = unlockRule != null ? unlockRule : DomainDefinitions.AugmentUnlockRule.MANUAL;
        }
    }

    public enum RecipeKind { RUNE, CONDUIT, ITEM }

    /** Craftable loom recipe. Item specs retain the provider's exact identifier. */
    public record RuneRecipeSpec(
            WeaveKey id,
            DisplayMeta display,
            WeaveKey resultId,
            RecipeKind resultKind,
            @Nullable String itemSpec,
            int resultAmount,
            int expLevelCost,
            int dustCost,
            Map<String, Integer> ingredients,
            @Nullable WeaveKey requiredAspect,
            int requiredAspectLevel,
            @Nullable String sourcePath
    ) {
        public RuneRecipeSpec {
            resultKind = resultKind != null ? resultKind : RecipeKind.RUNE;
            resultAmount = Math.max(1, resultAmount);
            expLevelCost = Math.max(0, expLevelCost);
            dustCost = Math.max(0, dustCost);
            ingredients = ingredients != null ? Collections.unmodifiableMap(new LinkedHashMap<>(ingredients)) : Map.of();
            requiredAspectLevel = Math.max(0, requiredAspectLevel);
        }
    }

    /** Single tile placed at a {@link GridPos} on a player's Loom Board. */
    public record LoomPlacement(
            TileKind kind,
            WeaveKey tileId,
            Direction direction
    ) {
        public LoomPlacement {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(tileId, "tileId");
            direction = direction != null ? direction : Direction.RIGHT;
        }

        public static LoomPlacement form(WeaveKey skillId) {
            return new LoomPlacement(TileKind.FORM, skillId, Direction.RIGHT);
        }

        public static LoomPlacement rune(WeaveKey runeId) {
            return new LoomPlacement(TileKind.RUNE, runeId, Direction.RIGHT);
        }

        public static LoomPlacement conduit(WeaveKey conduitId, Direction direction) {
            return new LoomPlacement(TileKind.CONDUIT, conduitId, direction);
        }

        public LoomPlacement rotatedClockwise() {
            return new LoomPlacement(kind, tileId, direction.rotateClockwise());
        }
    }

    /** Immutable 2D Loom Board configuration persisted per Loadout. */
    public record LoomBoardSpec(
            Map<GridPos, LoomPlacement> placements,
            @Nullable WeaveKey activeResonance
    ) {
        public static final LoomBoardSpec EMPTY = new LoomBoardSpec(Map.of(), null);

        public LoomBoardSpec {
            placements = placements != null ? Collections.unmodifiableMap(new LinkedHashMap<>(placements)) : Map.of();
        }

        public boolean isEmpty() {
            return placements.isEmpty();
        }

        public LoomBoardSpec withPlacement(GridPos pos, LoomPlacement placement) {
            Map<GridPos, LoomPlacement> next = new LinkedHashMap<>(placements);
            next.put(pos, placement);
            return new LoomBoardSpec(next, activeResonance);
        }

        public LoomBoardSpec withoutPlacement(GridPos pos) {
            if (!placements.containsKey(pos)) return this;
            Map<GridPos, LoomPlacement> next = new LinkedHashMap<>(placements);
            next.remove(pos);
            return new LoomBoardSpec(next, activeResonance);
        }

        public LoomBoardSpec withActiveResonance(@Nullable WeaveKey resonanceId) {
            return new LoomBoardSpec(placements, resonanceId);
        }
    }

    /** Result of absorbing duplicate physical Rune/Conduit copies into virtual catalog progression. */
    public record AbsorbOutcome(
            RuneProgress updated,
            boolean newlyUnlocked,
            int rankUps,
            int overflowCopies,
            int gainedDust
    ) {}

    /** Persistent virtual Rune/Conduit rank & duplicate copy progress (Lv.1 -> Lv.5). */
    public record RuneProgress(
            WeaveKey runeId,
            int rank,
            int copies,
            long unlockedAtMs
    ) {
        public static final int MAX_RANK = RuneRarity.MAX_RANK;

        public RuneProgress {
            rank = Math.max(1, Math.min(MAX_RANK, rank));
            copies = Math.max(0, copies);
        }

        /** Pure deterministic progression math when absorbing {@code addedCopies} physical items. */
        public static AbsorbOutcome absorb(@Nullable RuneProgress existing, WeaveKey runeId, RuneRarity rarity, int addedCopies, long nowMs) {
            int count = Math.max(1, addedCopies);
            RuneRarity r = rarity != null ? rarity : RuneRarity.COMMON;
            boolean newlyUnlocked = existing == null;
            int rank = existing != null ? existing.rank() : 1;
            int copies = existing != null ? existing.copies() : 0;
            long unlockedAt = existing != null ? existing.unlockedAtMs() : nowMs;
            int remaining = newlyUnlocked ? (count - 1) : count;
            int rankUps = 0;

            while (remaining > 0 && rank < MAX_RANK) {
                int needed = r.copiesForNextRank(rank);
                if (needed <= 0) break;
                int gap = needed - copies;
                if (remaining >= gap) {
                    remaining -= gap;
                    rank++;
                    copies = 0;
                    rankUps++;
                } else {
                    copies += remaining;
                    remaining = 0;
                }
            }
            int overflow = remaining;
            int dust = overflow * r.salvageDust();
            return new AbsorbOutcome(new RuneProgress(runeId, rank, copies, unlockedAt), newlyUnlocked, rankUps, overflow, dust);
        }
    }

    /** Per-player Spellbar Stance preferences (simple Shift+F -> 1-6 casting model). */
    public record StancePreferences(
            boolean autoExitAfterCast,
            boolean toggleOnShiftSwap
    ) {
        public static final StancePreferences DEFAULT = new StancePreferences(false, true);
    }
}

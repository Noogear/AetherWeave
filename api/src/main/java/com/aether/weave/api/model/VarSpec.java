package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Single source of truth for a skill variable ({@code vars:}), supporting bytecode formulas,
 * random ranges ({@code a~b}), segmented level tables ({@code 1: / 2..4: / 5+:}), and display units.
 */
public record VarSpec(
        String name,
        @Nullable String formula,
        NavigableMap<Integer, String> levelTable,
        @Nullable String unit,
        boolean percentage,
        boolean timeTicks,
        @Nullable String rawDisplay
) {
    private static final ThreadLocal<DecimalFormat> NUMBER_FMT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setGroupingUsed(false);
        return df;
    });

    public VarSpec {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("VarSpec name must not be blank");
        }
        levelTable = levelTable == null || levelTable.isEmpty()
                ? Collections.emptyNavigableMap()
                : Collections.unmodifiableNavigableMap(new TreeMap<>(levelTable));
    }

    public boolean isTable() {
        return !levelTable.isEmpty();
    }

    /** Resolves the normalized math expression for {@code level} (1-based). */
    public String expressionForLevel(int level) {
        if (!levelTable.isEmpty()) {
            Map.Entry<Integer, String> floor = levelTable.floorEntry(Math.max(1, level));
            if (floor != null) {
                return floor.getValue();
            }
            return levelTable.firstEntry().getValue();
        }
        return formula != null ? formula : "0";
    }

    /** Formats a computed runtime value with its configured display unit / percentage / time representation. */
    public String format(double value) {
        DecimalFormat df = NUMBER_FMT.get();
        if (percentage) {
            return df.format(value * 100.0) + "%";
        }
        if (timeTicks && (unit == null || unit.isBlank())) {
            double seconds = value / 20.0;
            return df.format(seconds) + "s";
        }
        String formatted = df.format(value);
        return (unit != null && !unit.isEmpty()) ? formatted + unit : formatted;
    }
}

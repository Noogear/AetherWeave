package com.aether.weave.api.model;

/**
 * Axis 2 upgradability mode inferred automatically from YAML definitions (or declared explicitly).
 */
public enum ProgressionMode {
    /** Single-rank keystone skill (0/1). */
    FIXED,
    /** Multi-rank skill scaling formulas across {@code 1..maxLevel}. */
    LEVELED,
    /** Multi-rank skill where individual behaviors unlock/transform at {@code min-level} tiers. */
    TIERED,
    /** Usage-driven mastery skill advancing automatically via trigger/cast experience. */
    MASTERY
}

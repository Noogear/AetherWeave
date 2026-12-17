package com.aether.weave.api.fold;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Strongly-typed, volatility-annotated predicate AST enabling:
 * <ul>
 *   <li>Pass 1 boolean algebra simplification &amp; canonicalization;</li>
 *   <li>Pass 3 T0/T1 partial evaluation &amp; dead rule pruning;</li>
 *   <li>Pass 5 T2 bitmask compression;</li>
 *   <li>Pass 6 cost-ordered Decision DAG &amp; path-sensitive Value Range Propagation (VRP).</li>
 * </ul>
 */
public sealed interface PredicateNode permits
        PredicateNode.ConstBool,
        PredicateNode.ProfileCompare,
        PredicateNode.ProfileFlag,
        PredicateNode.BitmaskFact,
        PredicateNode.StateCompare,
        PredicateNode.AnchorExists,
        PredicateNode.MetricCompare,
        PredicateNode.EntityCheck,
        PredicateNode.Chance,
        PredicateNode.PapiCheck,
        PredicateNode.CustomCond,
        PredicateNode.Not,
        PredicateNode.And,
        PredicateNode.Or {

    Volatility volatility();

    /** Relative runtime cost used by Pass 6 Decision DAG splitting (lower = tested earlier). */
    int staticCost();

    /** Deterministic canonical key for CSE / deduplication / Decision DAG hashing. */
    String canonicalKey();

    enum CompareOp {
        EQ("=="), NEQ("!="), GT(">"), GTE(">="), LT("<"), LTE("<=");

        private final String symbol;
        CompareOp(String symbol) { this.symbol = symbol; }
        public String symbol() { return symbol; }

        public CompareOp negate() {
            return switch (this) {
                case EQ -> NEQ;
                case NEQ -> EQ;
                case GT -> LTE;
                case GTE -> LT;
                case LT -> GTE;
                case LTE -> GT;
            };
        }

        public CompareOp flip() {
            return switch (this) {
                case EQ -> EQ;
                case NEQ -> NEQ;
                case GT -> LT;
                case GTE -> LTE;
                case LT -> GT;
                case LTE -> GTE;
            };
        }

        public boolean evaluate(double lhs, double rhs) {
            return switch (this) {
                case EQ -> Double.compare(lhs, rhs) == 0;
                case NEQ -> Double.compare(lhs, rhs) != 0;
                case GT -> lhs > rhs;
                case GTE -> lhs >= rhs;
                case LT -> lhs < rhs;
                case LTE -> lhs <= rhs;
            };
        }

        private static final Map<String, CompareOp> BY_SYMBOL = Map.of(
                "=", EQ, "==", EQ, "!=", NEQ, "<>", NEQ,
                ">", GT, ">=", GTE, "<", LT, "<=", LTE
        );

        public static @Nullable CompareOp tryParse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return null;
            return BY_SYMBOL.get(raw.trim());
        }
    }

    /** T0 compile-time boolean constant. */
    record ConstBool(boolean value) implements PredicateNode {
        public static final ConstBool TRUE = new ConstBool(true);
        public static final ConstBool FALSE = new ConstBool(false);

        @Override public Volatility volatility() { return Volatility.T0_COMPILE; }
        @Override public int staticCost() { return 0; }
        @Override public String canonicalKey() { return value ? "const:true" : "const:false"; }
    }

    /**
     * T1 profile numeric predicate evaluated once during player brain compilation (0 hot-path cost).
     * Supported metrics: {@code level}, {@code master_level}, {@code discipline_level}, {@code prestige}, {@code max_level}.
     */
    record ProfileCompare(String metric, CompareOp op, double value) implements PredicateNode {
        public ProfileCompare {
            metric = metric.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            Objects.requireNonNull(op, "op");
        }

        @Override public Volatility volatility() { return Volatility.T1_PROFILE; }
        @Override public int staticCost() { return 0; }
        @Override public String canonicalKey() { return "t1:" + metric + op.symbol() + value; }
    }

    /**
     * T1 profile boolean predicate evaluated once during player brain compilation (0 hot-path cost).
     * Kinds: {@code has_skill}, {@code has_permission}, {@code has_tag}, {@code has_rune}, {@code pref_flag}.
     */
    record ProfileFlag(String kind, String arg) implements PredicateNode {
        public ProfileFlag {
            kind = kind.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            arg = arg != null ? arg.trim() : "";
        }

        @Override public Volatility volatility() { return Volatility.T1_PROFILE; }
        @Override public int staticCost() { return 0; }
        @Override public String canonicalKey() { return "t1f:" + kind + ":" + arg; }
    }

    /**
     * T2 bitmask-backed fact updated incrementally on equipment/world/pose/weather changes (1-2 CPU insns on hot path).
     * Kinds: {@code holding}, {@code offhand}, {@code wearing}, {@code in_world}, {@code sneaking}, {@code sprinting},
     * {@code in_water}, {@code on_ground}, {@code flying}, {@code empty_hand}, {@code holding_cursed}, {@code day}, {@code night}, {@code raining}.
     */
    record BitmaskFact(String kind, String arg) implements PredicateNode {
        public BitmaskFact {
            kind = kind.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            arg = arg != null ? arg.trim().toLowerCase(Locale.ROOT) : "";
        }

        @Override public Volatility volatility() { return Volatility.T2_BITMASK; }
        @Override public int staticCost() { return 1; }
        @Override public String canonicalKey() { return arg.isEmpty() ? "t2:" + kind : "t2:" + kind + ":" + arg; }
    }

    /** T3 dense-slot state comparison (eligible for O(1) {@code tableswitch} when comparing PLAYER/FRAME int equality). */
    record StateCompare(StateDecl.Scope scope, String stateKey, CompareOp op, String rhsExpr) implements PredicateNode {
        public StateCompare {
            scope = scope != null ? scope : StateDecl.Scope.PLAYER;
            stateKey = stateKey.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            Objects.requireNonNull(op, "op");
            rhsExpr = rhsExpr != null ? rhsExpr.trim() : "0";
        }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return scope == StateDecl.Scope.ENTITY ? 8 : 2; }
        @Override public String canonicalKey() { return "st:" + scope + ":" + stateKey + op.symbol() + rhsExpr; }
    }

    /** T3 named anchor liveness check (O(1) active anchor count check). */
    record AnchorExists(String anchorKey) implements PredicateNode {
        public AnchorExists { anchorKey = anchorKey.trim().toLowerCase(Locale.ROOT).replace('-', '_'); }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return 2; }
        @Override public String canonicalKey() { return "anc:" + anchorKey; }
    }

    /**
     * T3 live numeric metric comparison participating in path-sensitive VRP!
     * Examples: {@code hp_pct <= 0.35}, {@code food >= 14}, {@code target.hp_pct < 0.25}, {@code dist(anchor.shadow, self) <= 12}.
     */
    record MetricCompare(String metricKey, CompareOp op, String rhsExpr) implements PredicateNode {
        public MetricCompare {
            metricKey = metricKey.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            Objects.requireNonNull(op, "op");
            rhsExpr = rhsExpr != null ? rhsExpr.trim() : "0";
        }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() {
            return metricKey.startsWith("dist(") ? 6 : 4;
        }
        @Override public String canonicalKey() { return "m:" + metricKey + op.symbol() + rhsExpr; }
    }

    /**
     * T3 target / actor entity attribute check.
     * Kinds: {@code target_is_player}, {@code target_is_mob}, {@code target_burning}, {@code target_tag},
     * {@code target_type}, {@code target_undead}, {@code block_is}, {@code is_crit}, {@code in_combat}, {@code biome}.
     */
    record EntityCheck(String kind, String arg) implements PredicateNode {
        public EntityCheck {
            kind = kind.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            arg = arg != null ? arg.trim().toLowerCase(Locale.ROOT) : "";
        }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return 8; }
        @Override public String canonicalKey() { return arg.isEmpty() ? "ec:" + kind : "ec:" + kind + ":" + arg; }
    }

    /** T3 probabilistic check; never deduplicated unless exact same rule branch, placed after cheap deterministic checks. */
    record Chance(String probExpr) implements PredicateNode {
        public Chance { probExpr = probExpr != null ? probExpr.trim() : "1"; }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return 15; }
        @Override public String canonicalKey() { return "chance:" + probExpr; }
    }

    /** T3 PlaceholderAPI comparison — always pushed to highest-cost leaves with per-tick slot memoization. */
    record PapiCheck(String placeholder, CompareOp op, String expected) implements PredicateNode {
        public PapiCheck {
            placeholder = placeholder.trim();
            Objects.requireNonNull(op, "op");
            expected = expected != null ? expected.trim() : "";
        }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return 100; }
        @Override public String canonicalKey() { return "papi:" + placeholder + op.symbol() + expected; }
    }

    /** Escape hatch for custom SPI conditions registered in StrandRegistry. */
    record CustomCond(String conditionId, String argument) implements PredicateNode {
        public CustomCond {
            conditionId = conditionId.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            argument = argument != null ? argument.trim() : "";
        }

        @Override public Volatility volatility() { return Volatility.T3_DYNAMIC; }
        @Override public int staticCost() { return 25; }
        @Override public String canonicalKey() { return "spi:" + conditionId + ":" + argument; }
    }

    record Not(PredicateNode inner) implements PredicateNode {
        public Not { Objects.requireNonNull(inner, "inner"); }

        @Override public Volatility volatility() { return inner.volatility(); }
        @Override public int staticCost() { return inner.staticCost(); }
        @Override public String canonicalKey() { return "!(" + inner.canonicalKey() + ")"; }
    }

    record And(List<PredicateNode> children) implements PredicateNode {
        public And { children = List.copyOf(children); }

        @Override
        public Volatility volatility() {
            Volatility v = Volatility.T0_COMPILE;
            for (PredicateNode c : children) v = Volatility.max(v, c.volatility());
            return v;
        }

        @Override
        public int staticCost() {
            int sum = 0;
            for (PredicateNode c : children) sum += c.staticCost();
            return sum;
        }

        @Override
        public String canonicalKey() {
            StringBuilder sb = new StringBuilder("and(");
            for (int i = 0; i < children.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(children.get(i).canonicalKey());
            }
            return sb.append(')').toString();
        }
    }

    record Or(List<PredicateNode> children) implements PredicateNode {
        public Or { children = List.copyOf(children); }

        @Override
        public Volatility volatility() {
            Volatility v = Volatility.T0_COMPILE;
            for (PredicateNode c : children) v = Volatility.max(v, c.volatility());
            return v;
        }

        @Override
        public int staticCost() {
            int sum = 0;
            for (PredicateNode c : children) sum += c.staticCost();
            return sum;
        }

        @Override
        public String canonicalKey() {
            StringBuilder sb = new StringBuilder("or(");
            for (int i = 0; i < children.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(children.get(i).canonicalKey());
            }
            return sb.append(')').toString();
        }
    }
}

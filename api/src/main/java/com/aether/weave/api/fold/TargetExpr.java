package com.aether.weave.api.fold;

import com.aether.weave.api.spi.BoundValues.TargetSort;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Declarative target selector with deterministic canonical query keys enabling Spatial Query CSE across rules.
 */
public sealed interface TargetExpr permits
        TargetExpr.Self,
        TargetExpr.Victim,
        TargetExpr.EventBlock,
        TargetExpr.AnchorPoint,
        TargetExpr.Sphere,
        TargetExpr.Line,
        TargetExpr.Cone,
        TargetExpr.Chain,
        TargetExpr.Raycast,
        TargetExpr.Custom {

    /** Canonical structural key used by Pass 7 Spatial Query CSE to deduplicate identical scans. */
    String queryKey();

    /** Whether this selector resolves a multi-entity spatial query (candidate for CSE & LICM). */
    default boolean isSpatialQuery() {
        return false;
    }

    /** Origin anchor for spatial queries. */
    sealed interface Origin permits Origin.Self, Origin.Victim, Origin.EventLoc, Origin.NamedAnchor {
        String key();

        record Self() implements Origin {
            public static final Self INSTANCE = new Self();
            @Override public String key() { return "self"; }
        }
        record Victim() implements Origin {
            public static final Victim INSTANCE = new Victim();
            @Override public String key() { return "victim"; }
        }
        record EventLoc() implements Origin {
            public static final EventLoc INSTANCE = new EventLoc();
            @Override public String key() { return "event"; }
        }
        record NamedAnchor(String anchorKey) implements Origin {
            public NamedAnchor { anchorKey = anchorKey.trim().toLowerCase(Locale.ROOT).replace('-', '_'); }
            @Override public String key() { return "anchor:" + anchorKey; }
        }

        static Origin parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return Self.INSTANCE;
            String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (s.equals("self") || s.equals("caster") || s.equals("actor")) return Self.INSTANCE;
            if (s.equals("victim") || s.equals("target") || s.equals("primary")) return Victim.INSTANCE;
            if (s.equals("event") || s.equals("origin") || s.equals("block")) return EventLoc.INSTANCE;
            if (s.startsWith("anchor.")) return new NamedAnchor(s.substring(7));
            if (s.startsWith("anchor:")) return new NamedAnchor(s.substring(7));
            return Self.INSTANCE;
        }
    }

    record Self() implements TargetExpr {
        public static final Self INSTANCE = new Self();
        @Override public String queryKey() { return "self"; }
    }

    record Victim() implements TargetExpr {
        public static final Victim INSTANCE = new Victim();
        @Override public String queryKey() { return "victim"; }
    }

    record EventBlock() implements TargetExpr {
        public static final EventBlock INSTANCE = new EventBlock();
        @Override public String queryKey() { return "event_block"; }
    }

    record AnchorPoint(String anchorKey) implements TargetExpr {
        public AnchorPoint { anchorKey = anchorKey.trim().toLowerCase(Locale.ROOT).replace('-', '_'); }
        @Override public String queryKey() { return "anchor_loc:" + anchorKey; }
    }

    record Sphere(
            Origin origin,
            String radiusExpr,
            TeamFilter team,
            boolean excludePassive,
            String maxExpr,
            TargetSort sort
    ) implements TargetExpr {
        public Sphere {
            origin = origin != null ? origin : Origin.Self.INSTANCE;
            radiusExpr = (radiusExpr == null || radiusExpr.isBlank()) ? "5" : radiusExpr.trim();
            team = team != null ? team : TeamFilter.ENEMY;
            maxExpr = (maxExpr == null || maxExpr.isBlank()) ? "16" : maxExpr.trim();
            sort = sort != null ? sort : TargetSort.NEAREST;
        }

        @Override public boolean isSpatialQuery() { return true; }

        @Override
        public String queryKey() {
            return "sphere|" + origin.key() + "|" + radiusExpr + "|" + team + "|" + excludePassive + "|" + maxExpr + "|" + sort;
        }
    }

    record Line(
            Origin from,
            Origin to,
            String lengthExpr,
            String widthExpr,
            TeamFilter team,
            boolean excludePassive,
            String maxExpr
    ) implements TargetExpr {
        public Line {
            from = from != null ? from : Origin.Self.INSTANCE;
            lengthExpr = (lengthExpr == null || lengthExpr.isBlank()) ? "12" : lengthExpr.trim();
            widthExpr = (widthExpr == null || widthExpr.isBlank()) ? "2.0" : widthExpr.trim();
            team = team != null ? team : TeamFilter.ENEMY;
            maxExpr = (maxExpr == null || maxExpr.isBlank()) ? "16" : maxExpr.trim();
        }

        @Override public boolean isSpatialQuery() { return true; }

        @Override
        public String queryKey() {
            return "line|" + from.key() + "|" + (to != null ? to.key() : "look") + "|" + lengthExpr + "|" + widthExpr + "|" + team + "|" + excludePassive + "|" + maxExpr;
        }
    }

    record Cone(
            Origin origin,
            String rangeExpr,
            String angleExpr,
            TeamFilter team,
            boolean excludePassive,
            String maxExpr
    ) implements TargetExpr {
        public Cone {
            origin = origin != null ? origin : Origin.Self.INSTANCE;
            rangeExpr = (rangeExpr == null || rangeExpr.isBlank()) ? "6" : rangeExpr.trim();
            angleExpr = (angleExpr == null || angleExpr.isBlank()) ? "60" : angleExpr.trim();
            team = team != null ? team : TeamFilter.ENEMY;
            maxExpr = (maxExpr == null || maxExpr.isBlank()) ? "16" : maxExpr.trim();
        }

        @Override public boolean isSpatialQuery() { return true; }

        @Override
        public String queryKey() {
            return "cone|" + origin.key() + "|" + rangeExpr + "|" + angleExpr + "|" + team + "|" + excludePassive + "|" + maxExpr;
        }
    }

    record Chain(
            Origin start,
            String bouncesExpr,
            String rangeExpr,
            TeamFilter team,
            boolean excludePassive
    ) implements TargetExpr {
        public Chain {
            start = start != null ? start : Origin.Victim.INSTANCE;
            bouncesExpr = (bouncesExpr == null || bouncesExpr.isBlank()) ? "3" : bouncesExpr.trim();
            rangeExpr = (rangeExpr == null || rangeExpr.isBlank()) ? "6" : rangeExpr.trim();
            team = team != null ? team : TeamFilter.ENEMY;
        }

        @Override public boolean isSpatialQuery() { return true; }

        @Override
        public String queryKey() {
            return "chain|" + start.key() + "|" + bouncesExpr + "|" + rangeExpr + "|" + team + "|" + excludePassive;
        }
    }

    record Raycast(
            String rangeExpr,
            boolean stopOnBlock,
            TeamFilter team,
            boolean excludePassive
    ) implements TargetExpr {
        public Raycast {
            rangeExpr = (rangeExpr == null || rangeExpr.isBlank()) ? "16" : rangeExpr.trim();
            team = team != null ? team : TeamFilter.ENEMY;
        }

        @Override public boolean isSpatialQuery() { return true; }

        @Override
        public String queryKey() {
            return "raycast|" + rangeExpr + "|" + stopOnBlock + "|" + team + "|" + excludePassive;
        }
    }

    /** Open / third-party target selector registered in {@link com.aether.weave.api.fold.registry.FoldRegistry}. */
    record Custom(String type, Map<String, Object> params, boolean spatialQuery) implements TargetExpr {
        public Custom {
            type = (type == null || type.isBlank()) ? "self" : type.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            params = params != null ? Collections.unmodifiableMap(new LinkedHashMap<>(params)) : Map.of();
        }

        public Custom(String type, Map<String, Object> params) {
            this(type, params, false);
        }

        @Override public boolean isSpatialQuery() { return spatialQuery; }

        @Override
        public String queryKey() {
            return "custom:" + type + ":" + params;
        }
    }
}

package com.aether.weave.engine.compile;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified human-unit and expression normalizer converting DSL v2 shorthand
 * ({@code 500ms}, {@code 80t}, {@code 4s}, {@code 2m}, {@code 15%}, {@code 6~9},
 * {@code stat(foo)}, {@code resource(mana)}) into pure {@code aether-math} expressions.
 */
public final class UnitParser {

    private static final Pattern DURATION_SCALAR = Pattern.compile("^\\s*([+-]?\\d+(?:\\.\\d+)?)\\s*(ms|t|ticks?|s|sec|m|min|h)?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_RANGE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*~\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern INLINE_PERCENT = Pattern.compile("(?<![\\w.])(\\d+(?:\\.\\d+)?)%");
    private static final Pattern INLINE_TIME = Pattern.compile("(?<![\\w.])(\\d+(?:\\.\\d+)?)(ms|t|s|m|h)(?![\\w.])");
    private static final Pattern CALL_STAT = Pattern.compile("\\bstat\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_TARGET_STAT = Pattern.compile("\\btarget[_-]stat\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_RESOURCE = Pattern.compile("\\bresource\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_MAX_RESOURCE = Pattern.compile("\\bmax[_-]resource\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_STATE = Pattern.compile("\\bstate\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern CALL_PREF = Pattern.compile("\\bpref\\(\\s*([a-zA-Z0-9_.-]+)\\s*\\)");
    private static final Pattern KEBAB_IDENT = Pattern.compile("(?<![\\w.])([a-zA-Z_][a-zA-Z0-9_]*(?:-[a-zA-Z_][a-zA-Z0-9_]*)+)(?![\\w.])");

    public static final Set<String> BUILTIN_RUNTIME_VARS = Set.of(
            "level", "max_level", "level_pct", "mastery_level", "discipline_level",
            "master_level", "total_level", "prestige", "charge_pct", "event_damage",
            "distance", "target_count", "bounce_index", "stacks", "count_amount",
            "state_current", "state_trigger_count", "state_remainder",
            "hp", "max_hp", "hp_pct", "target_hp", "target_max_hp", "target_hp_pct",
            "food", "y", "next_level", "points_spent",
            "fall_distance", "player_speed", "vel_speed", "exp_amount",
            "held_enchant_count", "active_effect_count", "bow_force"
    );

    private UnitParser() {}

    /**
     * Parses a duration scalar into server ticks (20 ticks/s).
     * Plain numbers without suffix are interpreted as ticks unless {@code defaultSeconds} is true.
     */
    public static long parseTicks(Object raw, long fallback, boolean defaultSeconds) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Math.max(0L, Math.round(defaultSeconds ? v * 20.0 : v));
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) return fallback;
        Matcher m = DURATION_SCALAR.matcher(text);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid duration: '" + raw + "' (expected e.g. 500ms, 80t, 4s, 2m)");
        }
        double num = Double.parseDouble(m.group(1));
        String unit = m.group(2);
        if (unit == null) {
            return Math.max(0L, Math.round(defaultSeconds ? num * 20.0 : num));
        }
        return Math.max(0L, Math.round(toTicksDouble(num, unit)));
    }

    public static long parseMillis(Object raw, long fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) {
            return Math.max(0L, Math.round(n.doubleValue()));
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) return fallback;
        Matcher m = DURATION_SCALAR.matcher(text);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid duration: '" + raw + "'");
        }
        double num = Double.parseDouble(m.group(1));
        String unit = m.group(2);
        if (unit == null) return Math.max(0L, Math.round(num));
        return Math.max(0L, Math.round(switch (unit.toLowerCase(Locale.ROOT)) {
            case "ms" -> num;
            case "t", "tick", "ticks" -> num * 50.0;
            case "s", "sec" -> num * 1000.0;
            case "m", "min" -> num * 60_000.0;
            case "h" -> num * 3_600_000.0;
            default -> num;
        }));
    }

    public static double toTicksDouble(double num, String unit) {
        return switch (unit.toLowerCase(Locale.ROOT)) {
            case "ms" -> num / 50.0;
            case "t", "tick", "ticks" -> num;
            case "s", "sec" -> num * 20.0;
            case "m", "min" -> num * 1200.0;
            case "h" -> num * 72_000.0;
            default -> num;
        };
    }

    public static boolean looksLikePercentage(String raw) {
        return raw != null && INLINE_PERCENT.matcher(raw).find();
    }

    public static boolean looksLikeTime(String raw) {
        return raw != null && INLINE_TIME.matcher(raw).find();
    }

    public static String normalizeVarName(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /**
     * Rewrites DSL v2 sugar into a clean {@code aether-math} expression string.
     * Note: {@code convertTimeToTicks} converts inline {@code 4s}/{@code 500ms}/{@code 2m} to numeric ticks.
     */
    public static String normalizeFormula(String raw, boolean convertTimeToTicks) {
        if (raw == null || raw.isBlank()) {
            return "0";
        }
        String out = raw.trim();
        out = rewriteCall(out, CALL_TARGET_STAT, "__tstat_");
        out = rewriteCall(out, CALL_STAT, "__stat_");
        out = rewriteCall(out, CALL_MAX_RESOURCE, "__maxres_");
        out = rewriteCall(out, CALL_RESOURCE, "__res_");
        out = rewriteCall(out, CALL_STATE, "__state_");
        out = rewriteCall(out, CALL_PREF, "__pref_");

        // Replace random ranges a~b -> rand(a, b)
        out = INLINE_RANGE.matcher(out).replaceAll("rand($1, $2)");

        // Replace percentages 15% -> 0.15
        if (out.indexOf('%') >= 0) {
            Matcher pct = INLINE_PERCENT.matcher(out);
            if (pct.find()) {
                StringBuilder pctBuf = new StringBuilder(out.length() + 8);
                do {
                    double v = Double.parseDouble(pct.group(1)) / 100.0;
                    pct.appendReplacement(pctBuf, Double.toString(v));
                } while (pct.find());
                pct.appendTail(pctBuf);
                out = pctBuf.toString();
            }
        }

        // Replace time units when requested
        if (convertTimeToTicks) {
            Matcher tm = INLINE_TIME.matcher(out);
            if (tm.find()) {
                StringBuilder tmBuf = new StringBuilder(out.length() + 8);
                do {
                    double num = Double.parseDouble(tm.group(1));
                    double ticks = toTicksDouble(num, tm.group(2));
                    tm.appendReplacement(tmBuf, Double.toString(ticks));
                } while (tm.find());
                tm.appendTail(tmBuf);
                out = tmBuf.toString();
            }
        }

        // Convert kebab-case identifiers (e.g. kb-res -> kb_res) without touching subtraction `a - b`
        if (out.indexOf('-') >= 0) {
            Matcher kebab = KEBAB_IDENT.matcher(out);
            if (kebab.find()) {
                StringBuilder kbBuf = new StringBuilder(out.length());
                do {
                    kebab.appendReplacement(kbBuf, kebab.group(1).replace('-', '_'));
                } while (kebab.find());
                kebab.appendTail(kbBuf);
                out = kbBuf.toString();
            }
        }
        return out;
    }

    private static String rewriteCall(String input, Pattern pattern, String prefix) {
        Matcher m = pattern.matcher(input);
        if (!m.find()) return input;
        StringBuilder sb = new StringBuilder();
        do {
            String key = m.group(1).toLowerCase(Locale.ROOT).replace('-', '_').replace('.', '_');
            m.appendReplacement(sb, prefix + key);
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    public static boolean isSyntheticDynamicVar(String varName) {
        return varName.startsWith("__stat_")
                || varName.startsWith("__tstat_")
                || varName.startsWith("__res_")
                || varName.startsWith("__maxres_")
                || varName.startsWith("__state_")
                || varName.startsWith("__pref_");
    }
}

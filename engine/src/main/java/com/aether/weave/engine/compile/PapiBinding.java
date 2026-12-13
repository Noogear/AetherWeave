package com.aether.weave.engine.compile;

import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import net.kyori.adventure.text.Component;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compile-once lock-free PlaceholderAPI binder backed strictly by {@code AetherLib:aether-text}'s
 * {@link CompiledPlaceholderTemplate} and {@link AetherText#externalPlaceholderBackend()}
 * (zero regex scanning, pinned expansion handles with generation invalidation).
 *
 * <p>Supports standard actor tokens ({@code %id_params%}, {@code %owner:id_params%}),
 * target tokens ({@code %target:id_params%}), relational tokens ({@code %rel_id_params%}),
 * and inline numeric defaults using {@code :-} (e.g. {@code %vault_eco_balance:-0%}).
 */
public final class PapiBinding {

    public static final byte SUBJECT_ACTOR = 0;
    public static final byte SUBJECT_TARGET = 1;
    public static final byte SUBJECT_RELATIONAL = 2;

    public static final CompiledPapiSlot[] EMPTY_SLOTS = new CompiledPapiSlot[0];

    private static final ThreadLocal<DecimalFormat> COMPACT_NUM = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setGroupingUsed(false);
        return df;
    });

    /** Pre-compiled placeholder entry referenced by integer slot inside an invocation frame. */
    public record CompiledPapiSlot(
            String normalizedToken,
            CompiledPlaceholderTemplate template,
            double defaultValue,
            byte subjectKind
    ) {
        public @Nullable String evaluateString(@Nullable Player actor, @Nullable LivingEntity target) {
            ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
            if (backend == null || !backend.isAvailable()) return null;
            OfflinePlayer owner;
            Player viewer;
            switch (subjectKind) {
                case SUBJECT_TARGET -> {
                    if (!(target instanceof OfflinePlayer op)) return null;
                    owner = op;
                    viewer = actor;
                }
                case SUBJECT_RELATIONAL -> {
                    if (actor == null || !(target instanceof Player tp)) return null;
                    owner = tp;
                    viewer = actor;
                }
                default -> {
                    owner = actor;
                    viewer = actor;
                }
            }
            String out = template.evaluatePlain(backend, owner, viewer);
            return normalizedToken.equals(out) ? null : out;
        }

        public double evaluateDouble(@Nullable Player actor, @Nullable LivingEntity target) {
            String raw = evaluateString(actor, target);
            return BoundNumber.fastParseDouble(raw, defaultValue);
        }
    }

    /** Optional host MiniMessage / locale renderer plugged in by {@code :plugin} during compilation. */
    public interface TextRenderer {
        @Nullable Component renderStatic(String markup);
        @Nullable Component renderForPlayer(Player player, @Nullable LivingEntity target, String markup);
        @Nullable String resolveLang(Player player, String key);
    }

    /** Behavior-scoped collector deduplicating identical PAPI references to a single slot index. */
    public static final class SlotCollector {
        private final Map<String, Integer> dedup = new LinkedHashMap<>(4);
        private final List<CompiledPapiSlot> slots = new ArrayList<>(4);

        public int register(byte subjectKind, String tokenPercentWrapped, double defaultValue) {
            String key = subjectKind + "\0" + tokenPercentWrapped + "\0" + Double.doubleToLongBits(defaultValue);
            Integer existing = dedup.get(key);
            if (existing != null) return existing;
            CompiledPlaceholderTemplate tpl = CompiledPlaceholderTemplate.compileCached(tokenPercentWrapped);
            int idx = slots.size();
            slots.add(new CompiledPapiSlot(tokenPercentWrapped, tpl, defaultValue, subjectKind));
            dedup.put(key, idx);
            return idx;
        }

        public CompiledPapiSlot[] toArray() {
            return slots.isEmpty() ? EMPTY_SLOTS : slots.toArray(CompiledPapiSlot[]::new);
        }

        public int size() {
            return slots.size();
        }
    }

    private PapiBinding() {}

    /**
     * Scans a raw math formula for {@code %...%} placeholder tokens without confusing arithmetic modulo
     * operators ({@code a % b}) or percentage literals ({@code 15%}). Replaces each token with
     * {@code __papi_<slot>} so it passes untouched through {@link UnitParser} and {@code MathSimplifier}.
     */
    public static String extractFormulaTokens(String expr, @Nullable SlotCollector collector) {
        if (collector == null || expr == null || expr.length() < 4 || expr.indexOf('%') < 0) {
            return expr;
        }
        int len = expr.length();
        StringBuilder sb = null;
        int i = 0;
        while (i < len) {
            char c = expr.charAt(i);
            if (c == '%' && i + 3 < len && isTokenStart(expr.charAt(i + 1))) {
                int close = findFormulaTokenEnd(expr, i + 1);
                if (close > i + 2) {
                    String inner = expr.substring(i + 1, close);
                    if (sb == null) {
                        sb = new StringBuilder(len);
                        sb.append(expr, 0, i);
                    }
                    int slot = parseAndRegister(inner, collector);
                    sb.append("__papi_").append(slot);
                    i = close + 1;
                    continue;
                }
            }
            if (sb != null) sb.append(c);
            i++;
        }
        return sb != null ? sb.toString() : expr;
    }

    /** Precise formula-context check recognizing {@code %id_params%} without matching percentage literals (e.g. {@code 12% + x * 6%}). */
    public static boolean hasFormulaTokens(@Nullable String expr) {
        if (expr == null || expr.length() < 4 || expr.indexOf('%') < 0) return false;
        int len = expr.length();
        for (int i = 0; i + 3 < len; i++) {
            if (expr.charAt(i) == '%' && isTokenStart(expr.charAt(i + 1)) && findFormulaTokenEnd(expr, i + 1) > i + 2) {
                return true;
            }
        }
        return false;
    }

    /** Fast inline token check distinguishing plain constants from PAPI/lang templates. */
    public static boolean hasDynamicMarkers(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return false;
        return raw.startsWith("lang:") || CompiledPlaceholderTemplate.hasPotentialToken(raw);
    }

    /** Compiles a parameter text value into a zero-parse {@link BoundText.StaticText} whenever possible. */
    public static BoundText compileText(
            @Nullable String raw,
            Map<String, Double> constantVars,
            @Nullable TextRenderer renderer
    ) {
        if (raw == null || raw.isEmpty()) return BoundText.EMPTY;
        String substituted = applyStaticVars(raw, constantVars);
        boolean isLang = substituted.startsWith("lang:");
        if (!isLang && !CompiledPlaceholderTemplate.hasPotentialToken(substituted)) {
            Component pre = renderer != null ? renderer.renderStatic(substituted) : null;
            return BoundText.literal(substituted, pre);
        }
        if (isLang) {
            String langKey = substituted.substring("lang:".length()).trim();
            return BoundText.dynamic(
                    substituted,
                    ctx -> {
                        String resolved = renderer != null ? renderer.resolveLang(ctx.actor(), langKey) : langKey;
                        if (resolved == null) resolved = langKey;
                        resolved = applyStaticVars(resolved, constantVars);
                        return evaluateTemplateString(CompiledPlaceholderTemplate.compileCached(resolved), ctx);
                    },
                    ctx -> {
                        if (renderer == null) return null;
                        String resolved = renderer.resolveLang(ctx.actor(), langKey);
                        if (resolved == null) resolved = langKey;
                        resolved = applyStaticVars(resolved, constantVars);
                        return renderer.renderForPlayer(ctx.actor(), ctx.primaryEntity(), rewriteTargetTokens(resolved, ctx));
                    }
            );
        }
        boolean hasTargetPrefix = substituted.contains("%target:");
        CompiledPlaceholderTemplate tpl = hasTargetPrefix ? null : CompiledPlaceholderTemplate.compileCached(substituted);
        return BoundText.dynamic(
                substituted,
                ctx -> hasTargetPrefix
                        ? evaluateTemplateString(CompiledPlaceholderTemplate.compileCached(rewriteTargetTokens(substituted, ctx)), ctx)
                        : evaluateTemplateString(tpl, ctx),
                ctx -> {
                    if (renderer == null) return null;
                    String prepared = hasTargetPrefix ? rewriteTargetTokens(substituted, ctx) : substituted;
                    return renderer.renderForPlayer(ctx.actor(), ctx.primaryEntity(), prepared);
                }
        );
    }

    public static String applyStaticVars(String raw, Map<String, Double> constantVars) {
        if (raw.indexOf('{') < 0 || constantVars == null || constantVars.isEmpty()) return raw;
        String out = raw;
        DecimalFormat df = COMPACT_NUM.get();
        for (var e : constantVars.entrySet()) {
            String token = "{" + e.getKey() + "}";
            if (out.contains(token)) {
                out = out.replace(token, df.format(e.getValue()));
            }
            if (e.getKey().indexOf('_') >= 0) {
                String kebab = "{" + e.getKey().replace('_', '-') + "}";
                if (out.contains(kebab)) {
                    out = out.replace(kebab, df.format(e.getValue()));
                }
            }
        }
        return out;
    }

    /** Evaluates {@code %target:id_params%} spans cleanly against {@code ctx.primaryEntity()}. */
    public static String rewriteTargetTokens(String raw, InvocationContext ctx) {
        if (!raw.contains("%target:")) return raw;
        ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
        OfflinePlayer targetOp = ctx.primaryEntity() instanceof OfflinePlayer op ? op : null;
        int len = raw.length();
        StringBuilder sb = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            if (raw.startsWith("%target:", i)) {
                int close = raw.indexOf('%', i + 8);
                if (close > i + 8) {
                    String unwrapped = "%" + raw.substring(i + 8, close) + "%";
                    if (backend != null && backend.isAvailable() && targetOp != null) {
                        String val = CompiledPlaceholderTemplate.compileCached(unwrapped).evaluatePlain(backend, targetOp, ctx.actor());
                        sb.append(val != null ? val : "");
                    }
                    i = close + 1;
                    continue;
                }
            }
            sb.append(raw.charAt(i));
            i++;
        }
        return sb.toString();
    }

    private static String evaluateTemplateString(CompiledPlaceholderTemplate tpl, InvocationContext ctx) {
        ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
        if (backend == null || !backend.isAvailable() || !tpl.hasPercentTokens()) {
            return tpl.evaluatePlain(null, null, null);
        }
        Player actor = ctx.actor();
        OfflinePlayer owner = (tpl.requiresViewer() && ctx.primaryEntity() instanceof OfflinePlayer op) ? op : actor;
        return tpl.evaluatePlain(backend, owner, actor);
    }

    private static int parseAndRegister(String inner, SlotCollector collector) {
        double defVal = 0.0;
        int defIdx = inner.indexOf(":-");
        String body = inner;
        if (defIdx > 0) {
            defVal = BoundNumber.fastParseDouble(inner.substring(defIdx + 2), 0.0);
            body = inner.substring(0, defIdx);
        }
        byte subject = SUBJECT_ACTOR;
        String wrapped;
        if (body.regionMatches(true, 0, "target:", 0, 7)) {
            subject = SUBJECT_TARGET;
            wrapped = "%" + body.substring(7) + "%";
        } else if (body.regionMatches(true, 0, "owner:", 0, 6)) {
            wrapped = "%" + body.substring(6) + "%";
        } else if (body.regionMatches(true, 0, "rel_", 0, 4)) {
            subject = SUBJECT_RELATIONAL;
            wrapped = "%" + body + "%";
        } else {
            wrapped = "%" + body + "%";
        }
        return collector.register(subject, wrapped, defVal);
    }

    private static boolean isTokenStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static int findFormulaTokenEnd(String expr, int start) {
        int len = expr.length();
        int braceDepth = 0;
        boolean seenUnderscore = false;
        for (int i = start; i < len; i++) {
            char c = expr.charAt(i);
            if (c == '{') braceDepth++;
            else if (c == '}' && braceDepth > 0) braceDepth--;
            else if (c == '_' && braceDepth == 0) seenUnderscore = true;
            else if (c == '%' && braceDepth == 0) return seenUnderscore ? i : -1;
            else if (c <= ' ' || c == '(' || c == ')' || c == '+' || c == '*' || c == '/' || c == ',' || c == '?') {
                if (braceDepth == 0) return -1;
            }
        }
        return -1;
    }
}

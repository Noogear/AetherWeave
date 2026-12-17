package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.packet.hud.HudArbitrator;
import com.aether.text.AetherText;
import com.aether.text.TagArgs;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.ui.PlayerHudState.ActionBarFrame;
import com.aether.weave.plugin.ui.PlayerHudState.BarEntry;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Selects priority ActionBar overlays or quantized idle resource segments for {@link HudCompositor}. */
final class ActionBarSelector {

    private static final String DEFAULT_IDLE_SEGMENT = "{color}{symbol} {cur}</color><#475569>/{max}</#475569>";
    private static final TagResolver IDLE_TEMPLATE_KEYS = TagArgs.of("cur", "", "max", "");

    private ActionBarSelector() {}

    static @Nullable ActionBarFrame selectLocked(
            Player player,
            PlayerHudState state,
            long nowMs,
            @Nullable HudArbitrator arbitrator,
            boolean idleActionBarEnabled,
            long idleHideWhenFullAfterMs,
            long actionBarMinIntervalMs,
            long actionBarKeepAliveMs,
            long externalPauseMs,
            @Nullable WeaveRegistrySnapshot snapshot,
            @Nullable PlayerSession session,
            @Nullable MessageBundle messages
    ) {
        Map<String, BarEntry> map = state.actionChannels;
        BarEntry winner = null;
        if (map != null && !map.isEmpty()) {
            for (var it = map.entrySet().iterator(); it.hasNext(); ) {
                BarEntry e = it.next().getValue();
                if (nowMs >= e.expiresAtMs()) {
                    it.remove();
                    continue;
                }
                if (winner == null
                        || e.priority().weight > winner.priority().weight
                        || (e.priority().weight == winner.priority().weight && e.sequence() > winner.sequence())) {
                    winner = e;
                }
            }
            if (map.isEmpty()) state.actionChannels = null;
        }

        boolean externalPaused = externalPauseMs > 0L
                && ((state.externalPausedUntilMs != Long.MIN_VALUE && nowMs < state.externalPausedUntilMs)
                || (arbitrator != null && arbitrator.isExternalActionBarPaused(player.getUniqueId(), externalPauseMs)));

        if (winner != null) {
            if (externalPaused && winner.priority().weight < HudCompositor.Priority.ALERT.weight) {
                state.lastOverlaySentAtMs = Long.MIN_VALUE;
                return null;
            }
            boolean sameSeq = winner.sequence() == state.lastOverlaySeq;
            boolean sameContent = sameSeq || winner.content().equals(state.lastOverlayContent);
            long elapsed = state.lastOverlaySentAtMs == Long.MIN_VALUE ? Long.MAX_VALUE : (nowMs - state.lastOverlaySentAtMs);
            if (sameContent) {
                state.lastOverlaySeq = winner.sequence();
                state.lastOverlayPrio = winner.priority().weight;
                state.overlayPending = false;
                if (elapsed < actionBarKeepAliveMs) return null;
                state.lastOverlaySentAtMs = nowMs;
                Component cached = state.lastOverlayContent != null ? state.lastOverlayContent : winner.content();
                return new ActionBarFrame(cached, winner.priority(), Math.max(250L, winner.expiresAtMs() - nowMs));
            }
            boolean escalated = winner.priority().weight > state.lastOverlayPrio;
            if (!escalated && elapsed < actionBarMinIntervalMs) {
                state.overlayPending = true;
                return null;
            }
            state.lastOverlaySeq = winner.sequence();
            state.lastOverlayPrio = winner.priority().weight;
            state.lastOverlayContent = winner.content();
            state.lastOverlaySentAtMs = nowMs;
            state.overlayPending = false;
            return new ActionBarFrame(winner.content(), winner.priority(), Math.max(250L, winner.expiresAtMs() - nowMs));
        }

        if (state.lastOverlaySeq != 0L) state.resetOverlaySent();
        if (!idleActionBarEnabled || snapshot == null || session == null || messages == null) return null;
        if (externalPaused) {
            state.lastIdleSentAtMs = Long.MIN_VALUE;
            return null;
        }
        ResourceDefinition[] resArr = snapshot.resourcesBySlot();
        int count = resArr.length;
        if (count == 0) return null;

        double[] resVals = session.resourceValues();
        int needed = count * 2;
        long[] prevQ = state.idleQuantized;
        boolean valuesMatch = prevQ != null && prevQ.length == needed;
        boolean allFull = true;
        boolean hasAny = false;
        for (int i = 0; i < count; i++) {
            ResourceDefinition r = resArr[i];
            if (r == null) {
                if (valuesMatch && (prevQ[i * 2] != Long.MIN_VALUE || prevQ[i * 2 + 1] != Long.MIN_VALUE)) valuesMatch = false;
                continue;
            }
            hasAny = true;
            double max = session.resourceMax(i, snapshot);
            double cur = (i < resVals.length) ? resVals[i] : max;
            if (cur + 0.01 < max) allFull = false;
            if (valuesMatch && (prevQ[i * 2] != PlayerHudState.quantize(cur) || prevQ[i * 2 + 1] != PlayerHudState.quantize(max))) {
                valuesMatch = false;
            }
        }
        if (!hasAny) return null;

        if (idleHideWhenFullAfterMs > 0L) {
            if (allFull) {
                if (state.fullSinceMs == Long.MIN_VALUE) {
                    state.fullSinceMs = nowMs;
                } else if ((nowMs - state.fullSinceMs) >= idleHideWhenFullAfterMs) {
                    state.lastIdleSentAtMs = Long.MIN_VALUE;
                    return null;
                }
            } else {
                state.fullSinceMs = Long.MIN_VALUE;
            }
        } else {
            state.fullSinceMs = Long.MIN_VALUE;
        }

        Locale locale = messages.resolveLocale(player);
        String rawTpl = messages.raw(locale, "hud.idle-segment");
        String tpl = rawTpl != null ? rawTpl : DEFAULT_IDLE_SEGMENT;
        long elapsed = state.lastIdleSentAtMs == Long.MIN_VALUE ? Long.MAX_VALUE : (nowMs - state.lastIdleSentAtMs);
        long gen = snapshot.generation();
        long idleTtlMs = Math.max(actionBarKeepAliveMs + 400L, 2500L);

        if (valuesMatch
                && state.lastIdleRendered != null
                && state.lastIdleGeneration == gen
                && Objects.equals(state.lastIdleLocale, locale)
                && Objects.equals(state.lastIdleTpl, tpl)) {
            if (!state.lastIdleHasPapi) {
                if (elapsed < actionBarKeepAliveMs) return null;
                state.lastIdleSentAtMs = nowMs;
                return new ActionBarFrame(state.lastIdleRendered, HudCompositor.Priority.IDLE, idleTtlMs);
            }
            ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
            CompiledPlaceholderTemplate papiTpl = state.lastIdlePapiTpl;
            if (backend != null && backend.isAvailable() && papiTpl != null) {
                if (elapsed < actionBarMinIntervalMs) return null;
                String[] papiValues = papiTpl.evaluateTokenValues(backend, player, player);
                if (Arrays.equals(state.lastIdlePapiValues, papiValues)) {
                    if (elapsed < actionBarKeepAliveMs) return null;
                    state.lastIdleSentAtMs = nowMs;
                    return new ActionBarFrame(state.lastIdleRendered, HudCompositor.Priority.IDLE, idleTtlMs);
                }
                Component comp = renderIdleSegments(snapshot, session, resArr, resVals,
                        state.lastIdleTpl != null ? state.lastIdleTpl : DEFAULT_IDLE_SEGMENT,
                        true, papiValues, backend, locale, player);
                state.lastIdlePapiValues = papiValues;
                state.lastIdleRendered = comp;
                state.lastIdleSentAtMs = nowMs;
                return new ActionBarFrame(comp, HudCompositor.Priority.IDLE, idleTtlMs);
            }
        }

        if (elapsed < actionBarMinIntervalMs) return null;

        if (prevQ == null || prevQ.length != needed) {
            prevQ = new long[needed];
            state.idleQuantized = prevQ;
        }
        for (int i = 0; i < count; i++) {
            ResourceDefinition r = resArr[i];
            if (r == null) {
                prevQ[i * 2] = Long.MIN_VALUE;
                prevQ[i * 2 + 1] = Long.MIN_VALUE;
                continue;
            }
            double max = session.resourceMax(i, snapshot);
            double cur = (i < resVals.length) ? resVals[i] : max;
            prevQ[i * 2] = PlayerHudState.quantize(cur);
            prevQ[i * 2 + 1] = PlayerHudState.quantize(max);
        }

        CompiledPlaceholderTemplate rawCompiled = CompiledPlaceholderTemplate.compileCached(tpl);
        boolean hasPapi = !rawCompiled.isStatic();
        CompiledPlaceholderTemplate papiTpl = hasPapi ? rawCompiled : null;
        String[] papiValues = null;
        ExternalPlaceholderBackend backend = null;
        if (hasPapi) {
            backend = AetherText.externalPlaceholderBackend();
            if (backend != null && backend.isAvailable()) {
                papiValues = papiTpl.evaluateTokenValues(backend, player, player);
            }
        }
        Component comp = renderIdleSegments(snapshot, session, resArr, resVals, tpl,
                hasPapi && papiValues != null, papiValues, backend, locale, player);

        state.lastIdleGeneration = gen;
        state.lastIdleLocale = locale;
        state.lastIdleTpl = tpl;
        state.lastIdleHasPapi = hasPapi;
        state.lastIdlePapiTpl = papiTpl;
        state.lastIdlePapiValues = papiValues;
        state.lastIdleRendered = comp;
        state.lastIdleSentAtMs = nowMs;
        return new ActionBarFrame(comp, HudCompositor.Priority.IDLE, idleTtlMs);
    }

    private static Component renderIdleSegments(
            WeaveRegistrySnapshot snapshot,
            PlayerSession session,
            ResourceDefinition[] resArr,
            double[] resVals,
            String rawTpl,
            boolean hasPapi,
            @Nullable String[] papiValues,
            @Nullable ExternalPlaceholderBackend backend,
            Locale locale,
            Player player
    ) {
        Component combined = Component.empty();
        boolean first = true;
        MiniMessage mm = AetherText.miniMessage(locale);
        for (int i = 0; i < resArr.length; i++) {
            ResourceDefinition r = resArr[i];
            if (r == null) continue;
            double max = session.resourceMax(i, snapshot);
            double cur = (i < resVals.length) ? resVals[i] : max;
            String symbol = r.symbol().isEmpty() ? r.displayName() : r.symbol();
            String segmentRaw = rawTpl.replace("{color}", r.color()).replace("{symbol}", symbol);
            String segmentNormalized = AetherText.normalizePlaceholders(segmentRaw, IDLE_TEMPLATE_KEYS);
            TagResolver resolver = TagResolver.builder()
                    .resolver(Placeholder.unparsed("cur", WeaveTextHelper.fmt(cur)))
                    .resolver(Placeholder.unparsed("max", WeaveTextHelper.fmt(max)))
                    .build();
            Component segment;
            if (hasPapi && backend != null && backend.isAvailable()) {
                CompiledPlaceholderTemplate segmentTpl = CompiledPlaceholderTemplate.compileCached(segmentNormalized);
                if (segmentTpl.isStatic()) {
                    segment = mm.deserialize(segmentNormalized, resolver);
                } else {
                    String[] values = papiValues != null && papiValues.length == segmentTpl.tokenCount()
                            ? papiValues
                            : segmentTpl.evaluateTokenValues(backend, player, player);
                    segment = segmentTpl.renderComponentFromValues(values, backend, player, player, mm, resolver);
                }
            } else {
                segment = mm.deserialize(segmentNormalized, resolver);
            }
            segment = segment.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
            if (!first) combined = combined.append(Component.text("   "));
            combined = combined.append(segment);
            first = false;
        }
        return combined;
    }
}

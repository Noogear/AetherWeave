package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/** Plans and applies coalesced XP BossBar updates with sub-pixel and identical-title elision. */
final class XpBossBarPlanner {

    record Plan(
            @Nullable BossBar existingBar,
            long generation,
            BossBar.Color color,
            BossBar.Overlay overlay,
            float progress,
            boolean needsTitleRender,
            @Nullable String titleRaw,
            @Nullable Component previousTitle
    ) {}

    private XpBossBarPlanner() {}

    static Plan planLocked(
            Player player,
            PlayerHudState state,
            MessageBundle messages,
            DisciplineDefinition disc,
            double gain,
            LearningTransactionEngine.XpGainOutcome outcome,
            BossBar.Overlay overlay,
            long nowMs
    ) {
        Locale locale = messages.resolveLocale(player);
        BossBar.Color color = disc.bossBarColor();
        boolean maxed = outcome.newLevel() >= disc.maxLevel() || outcome.xpForNext() <= 0.0;
        float progress = maxed ? 1.0f : (float) Math.max(0.0, Math.min(1.0, outcome.newXp() / outcome.xpForNext()));
        String key = maxed ? "hud.xp-max" : "hud.xp-gain";
        String tpl = messages.raw(locale, key);
        if (tpl == null || tpl.equals(key)) {
            tpl = maxed
                    ? "{color}{name}</color> <#fbbf24>Lv.{level} MAX</#fbbf24>"
                    : "{color}{name} <#f8fafc>Lv.{level}</#f8fafc> <#334155>·</#334155> <#4ade80>+{gain}</#4ade80> <#94a3b8>({xp}/{req})</#94a3b8>";
        }
        long qGain = PlayerHudState.quantize(gain);
        long qXp = PlayerHudState.quantize(outcome.newXp());
        long qReq = PlayerHudState.quantize(outcome.xpForNext());
        boolean hasPapi = CompiledPlaceholderTemplate.hasPotentialToken(tpl);
        boolean titleInputsMatch = !hasPapi
                && state.bossBarTitle != null
                && disc.id().equals(state.bossBarDiscId)
                && state.bossBarLevel == outcome.newLevel()
                && state.bossBarMaxed == maxed
                && state.bossBarQGain == qGain
                && state.bossBarQXp == qXp
                && state.bossBarQReq == qReq
                && color == state.bossBarColor
                && Objects.equals(state.bossBarLocale, locale)
                && Objects.equals(state.bossBarTpl, tpl);

        String titleRaw = null;
        if (!titleInputsMatch) {
            titleRaw = tpl
                    .replace("{color}", colorTag(color))
                    .replace("{name}", WeaveTextHelper.resolveMarkup(messages, locale, disc.display().name()))
                    .replace("{level}", String.valueOf(outcome.newLevel()))
                    .replace("{gain}", WeaveTextHelper.fmt(gain))
                    .replace("{xp}", WeaveTextHelper.fmt(outcome.newXp()))
                    .replace("{req}", WeaveTextHelper.fmt(outcome.xpForNext()));
        }
        Component previousTitle = state.bossBarTitle;

        state.bossBarDiscId = disc.id();
        state.bossBarColor = color;
        state.bossBarLevel = outcome.newLevel();
        state.bossBarMaxed = maxed;
        state.bossBarQGain = qGain;
        state.bossBarQXp = qXp;
        state.bossBarQReq = qReq;
        state.bossBarLocale = locale;
        state.bossBarTpl = tpl;
        state.bossBarLastSentAtMs = nowMs;

        return new Plan(
                state.bossBarTrack.bar(), state.bossBarGeneration, color, overlay, progress,
                !titleInputsMatch, titleRaw, previousTitle);
    }

    static @Nullable BossBar applyPlan(Player player, PlayerHudState state, MessageBundle messages, Plan plan) {
        Component rendered = plan.needsTitleRender() && plan.titleRaw() != null
                ? WeaveTextHelper.renderForPlayer(messages, player, plan.titleRaw())
                : null;
        synchronized (state) {
            if (state.bossBarGeneration != plan.generation()) return null;
            if (state.bossBarTrack.bar() != plan.existingBar()) return null;
            Component title = rendered != null ? rendered : plan.previousTitle();
            if (title == null) title = Component.empty();
            state.bossBarTitle = title;
            return state.bossBarTrack.apply(title, plan.progress(), plan.color(), plan.overlay());
        }
    }

    private static String colorTag(BossBar.Color c) {
        return switch (c) {
            case RED -> "<#f87171>";
            case YELLOW -> "<#fbbf24>";
            case GREEN -> "<#4ade80>";
            case PURPLE -> "<#c084fc>";
            case PINK -> "<#f472b6>";
            case WHITE -> "<#f8fafc>";
            default -> "<#38bdf8>";
        };
    }
}

package com.aether.weave.plugin.trigger;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.AetherText;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.plugin.fold.FoldRuntime;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 3-phase {@code on-charge} state machine (start → ActionBar meter ticks → release with {@code charge_pct})
 * executing straight into Java 25 Hidden Classes via {@link FoldRuntime}.
 */
public final class ChargeStateMachine {

    private static final class ChargeState {
        final SkillCastBinding cast;
        final String displayName;
        final long startedAtMs;
        volatile @Nullable ScheduledTask meterTask;
        int lastFilled = -1;
        int lastPct = -1;

        ChargeState(SkillCastBinding cast, String displayName, long startedAtMs) {
            this.cast = cast;
            this.displayName = displayName;
            this.startedAtMs = startedAtMs;
        }
    }

    private final AetherScheduler scheduler;
    private final PlayerSessionStore sessions;
    private final FoldRuntime foldRuntime;
    private final HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final ConcurrentHashMap<UUID, ChargeState> activeCharges = new ConcurrentHashMap<>();
    private volatile Component[] barSegments = buildBarSegments(10, "█", "░", "<#fbbf24>", "<#334155>");

    public ChargeStateMachine(
            AetherScheduler scheduler,
            PlayerSessionStore sessions,
            FoldRuntime foldRuntime,
            HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.scheduler = scheduler;
        this.sessions = sessions;
        this.foldRuntime = foldRuntime;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    public void configureBar(int length, String filledChar, String emptyChar, String filledColor, String emptyColor) {
        int nextLen = Math.max(4, Math.min(30, length));
        String f = (filledChar != null && !filledChar.isEmpty()) ? filledChar : "█";
        String e = (emptyChar != null && !emptyChar.isEmpty()) ? emptyChar : "░";
        String fc = (filledColor != null && !filledColor.isEmpty()) ? filledColor : "<#fbbf24>";
        String ec = (emptyColor != null && !emptyColor.isEmpty()) ? emptyColor : "<#334155>";
        this.barSegments = buildBarSegments(nextLen, f, e, fc, ec);
    }

    public boolean handleInput(Player player, PlayerSession session, WeaveRegistrySnapshot snap, SkillCastBinding cast, TriggerPayload payload) {
        UUID pid = player.getUniqueId();
        ChargeState active = activeCharges.get(pid);
        if (active != null && active.cast.skillId().equals(cast.skillId())) {
            release(player, session, snap, active);
            return true;
        }
        if (active != null) cancel(player);

        long startedAt = System.currentTimeMillis();
        long maxMs = Math.max(200L, cast.maxChargeTicks() * 50L);
        FoldModule mod = snap.skill(cast.skillId());
        String rawName = mod != null ? mod.baseDisplay().name() : cast.skillId().key();
        ChargeState created = new ChargeState(cast, rawName, startedAt);
        activeCharges.put(pid, created);
        created.meterTask = scheduler.runForEntityTimer(player, task -> {
            ChargeState cur = activeCharges.get(pid);
            if (cur == null || cur != created || !player.isOnline()) {
                task.cancel();
                return;
            }
            double pct = Math.min(1.0, (System.currentTimeMillis() - startedAt) / (double) maxMs);
            renderBar(player, cur, pct);
            if (pct >= 1.0) {
                task.cancel();
                WeaveRegistrySnapshot s2 = snapshotSupplier.get();
                if (s2 != null) release(player, session, s2, cur);
            }
        }, () -> activeCharges.remove(pid, created), 2L, 2L);
        renderBar(player, created, 0.05);
        return true;
    }

    public void releaseIfInputMatches(Player player, String inputId) {
        ChargeState state = activeCharges.get(player.getUniqueId());
        if (state == null || !inputId.equals(state.cast.inputId())) return;
        var session = sessions.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session != null && snap != null) release(player, session, snap, state);
    }

    public void cancel(Player player) {
        cancel(player, false);
    }

    public void cancel(Player player, boolean runOnCancel) {
        ChargeState prev = activeCharges.remove(player.getUniqueId());
        if (prev == null) return;
        if (prev.meterTask != null) prev.meterTask.cancel();
        hud.clearChannel(player, "charge:" + prev.cast.skillId().asString());
    }

    public void clearAll() {
        for (ChargeState state : activeCharges.values()) {
            if (state.meterTask != null) state.meterTask.cancel();
        }
        activeCharges.clear();
    }

    private void release(Player player, PlayerSession session, WeaveRegistrySnapshot snap, ChargeState state) {
        if (!activeCharges.remove(player.getUniqueId(), state)) return;
        if (state.meterTask != null) state.meterTask.cancel();
        hud.clearChannel(player, "charge:" + state.cast.skillId().asString());
        long maxMs = Math.max(200L, state.cast.maxChargeTicks() * 50L);
        double pct = Math.max(0.1, Math.min(1.0, (System.currentTimeMillis() - state.startedAtMs) / (double) maxMs));
        TriggerPayload releasePayload = EventSubscriptionHub.borrowPayload(player, "charge:" + state.cast.inputId(), null);
        try {
            releasePayload.chargePct = pct;
            foldRuntime.executeTrigger(player, session, snap, state.cast.trigger(), releasePayload);
        } finally {
            EventSubscriptionHub.releasePayload(releasePayload);
        }
    }

    private void renderBar(Player player, ChargeState state, double pct) {
        Component[] segments = this.barSegments;
        int len = segments.length - 1;
        int filled = Math.max(0, Math.min(len, (int) Math.round(pct * len)));
        int pctInt = (int) Math.max(0L, Math.min(100L, Math.round(pct * 100.0)));
        if (filled == state.lastFilled && pctInt == state.lastPct) return;
        state.lastFilled = filled;
        state.lastPct = pctInt;
        MessageBundle msgs = messagesSupplier.get();
        Locale locale = msgs.resolveLocale(player);
        String name = WeaveTextHelper.resolveMarkup(msgs, locale, state.displayName);
        String template = msgs.raw(locale, "hud.charge");
        if (template == null) template = "<#38bdf8>⚡</#38bdf8> {name} {bar} <#f8fafc>{pct}%</#f8fafc>";
        TagResolver resolvers = TagResolver.resolver(
                Placeholder.component("bar", segments[filled]),
                Placeholder.unparsed("pct", String.valueOf(pctInt))
        );
        hud.pushActionBar(player, "charge:" + state.cast.skillId().asString(), HudCompositor.Priority.TIMER,
                WeaveTextHelper.renderForPlayer(msgs, player, template.replace("{name}", name), resolvers), 500L);
    }

    private static Component[] buildBarSegments(int len, String filledChar, String emptyChar, String filledColor, String emptyColor) {
        Style filledStyle = extractCompactStyle(filledColor);
        Style emptyStyle = extractCompactStyle(emptyColor);
        Component[] out = new Component[len + 1];
        for (int i = 0; i <= len; i++) {
            Component filledPart = i > 0 ? Component.text(filledChar.repeat(i), filledStyle) : null;
            Component emptyPart = i < len ? Component.text(emptyChar.repeat(len - i), emptyStyle) : null;
            if (filledPart != null && emptyPart != null) out[i] = Component.empty().append(filledPart).append(emptyPart);
            else out[i] = filledPart != null ? filledPart : (emptyPart != null ? emptyPart : Component.empty());
        }
        return out;
    }

    private static Style extractCompactStyle(String colorTag) {
        if (colorTag == null || colorTag.isBlank()) return Style.empty();
        Component probe = AetherText.render(null, colorTag + "x");
        Style style = probe.style();
        if (style.isEmpty() && !probe.children().isEmpty()) style = probe.children().getFirst().style();
        return style.decoration(TextDecoration.ITALIC, TextDecoration.State.NOT_SET);
    }
}

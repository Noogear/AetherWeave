package com.aether.weave.plugin.runtime;

import com.aether.config.paper.MessageBundle;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.AetherText;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.BehaviorPlanCompiler;
import com.aether.weave.engine.runtime.CompiledBehaviorPlan;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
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
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 3-phase {@code on-charge} state machine (start → periodic ActionBar meter ticks → release with {@code charge_pct}).
 */
public final class ChargeStateMachine {

    private static final class ChargeState {
        final String behaviorKey;
        final CompiledPlayerWeave.BoundBehavior bound;
        final TriggerSpec.Charge spec;
        final long startedAtMs;
        volatile @Nullable ScheduledTask meterTask;
        int lastFilled = -1;
        int lastPct = -1;

        ChargeState(String behaviorKey, CompiledPlayerWeave.BoundBehavior bound, TriggerSpec.Charge spec, long startedAtMs) {
            this.behaviorKey = behaviorKey;
            this.bound = bound;
            this.spec = spec;
            this.startedAtMs = startedAtMs;
        }
    }

    private final AetherScheduler scheduler;
    private final WeavePlayerManager players;
    private final PipelineRunner runner;
    private final HudCompositor hud;
    private final Supplier<MessageBundle> messagesSupplier;
    private final Function<Player, WeavePlayerManager.@Nullable Session> sessionLookup;
    private final ConcurrentHashMap<UUID, ChargeState> activeCharges = new ConcurrentHashMap<>();
    private volatile int barLength = 10;
    private volatile String barFilledChar = "█";
    private volatile String barEmptyChar = "░";
    private volatile String barFilledColor = "<#fbbf24>";
    private volatile String barEmptyColor = "<#334155>";
    private volatile Component[] barSegments = buildBarSegments(10, "█", "░", "<#fbbf24>", "<#334155>");

    public void configureBar(int length, String filledChar, String emptyChar, String filledColor, String emptyColor) {
        int nextLen = Math.max(4, Math.min(30, length));
        String nextFilled = (filledChar != null && !filledChar.isEmpty()) ? filledChar : this.barFilledChar;
        String nextEmpty = (emptyChar != null && !emptyChar.isEmpty()) ? emptyChar : this.barEmptyChar;
        String nextFilledColor = (filledColor != null && !filledColor.isEmpty()) ? filledColor : this.barFilledColor;
        String nextEmptyColor = (emptyColor != null && !emptyColor.isEmpty()) ? emptyColor : this.barEmptyColor;
        this.barLength = nextLen;
        this.barFilledChar = nextFilled;
        this.barEmptyChar = nextEmpty;
        this.barFilledColor = nextFilledColor;
        this.barEmptyColor = nextEmptyColor;
        this.barSegments = buildBarSegments(nextLen, nextFilled, nextEmpty, nextFilledColor, nextEmptyColor);
    }

    public ChargeStateMachine(
            AetherScheduler scheduler,
            WeavePlayerManager players,
            PipelineRunner runner,
            HudCompositor hud,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.scheduler = scheduler;
        this.players = players;
        this.runner = runner;
        this.hud = hud;
        this.messagesSupplier = messagesSupplier;
        this.sessionLookup = p -> players.session(p.getUniqueId());
    }

    public boolean handleInput(Player player, WeavePlayerManager.Session session, WeaveRegistrySnapshot snap, CompiledPlayerWeave.BoundBehavior bound, TriggerSpec.Charge spec, String behaviorKey, TriggerPayload payload) {
        CompiledBehaviorPlan plan = bound.plan();
        if (plan == null) return false;
        UUID pid = player.getUniqueId();
        ChargeState active = activeCharges.get(pid);
        if (active != null && active.behaviorKey.equals(behaviorKey)) {
            release(player, session, active);
            return true;
        }
        long startedAt = System.currentTimeMillis();
        if (!runner.canStartActive(bound, session, payload, startedAt, true)) {
            return false;
        }
        if (active != null) {
            cancel(player, true);
        }
        long maxMs = Math.max(200L, spec.maxChargeTicks() * 50L);
        long interval = Math.max(2L, Math.min(10L, spec.tickIntervalTicks()));
        if (plan.onStart().length > 0) {
            runner.executePhase(bound, session, payload, plan.onStart());
        }
        ChargeState created = new ChargeState(behaviorKey, bound, spec, startedAt);
        activeCharges.put(pid, created);
        created.meterTask = scheduler.runForEntityTimer(player, task -> {
            ChargeState cur = activeCharges.get(pid);
            if (cur == null || cur != created || !player.isOnline()) {
                task.cancel();
                return;
            }
            double pct = Math.min(1.0, (System.currentTimeMillis() - startedAt) / (double) maxMs);
            renderBar(player, cur, pct);
            if (plan.onTick().length > 0) {
                TriggerPayload tickPayload = new TriggerPayload(player, "charge_tick");
                tickPayload.chargePct = pct;
                runner.executePhase(bound, session, tickPayload, plan.onTick());
            }
            if (pct >= 1.0) {
                task.cancel();
                release(player, session, cur);
            }
        }, () -> activeCharges.remove(pid, created), interval, interval);
        renderBar(player, created, 0.05);
        return true;
    }

    public void releaseIfInputMatches(Player player, String inputId) {
        ChargeState state = activeCharges.get(player.getUniqueId());
        if (state == null || !inputId.equals(state.spec.inputId())) return;
        var session = players.session(player.getUniqueId());
        if (session != null) release(player, session, state);
    }

    public void cancel(Player player, boolean runOnCancel) {
        ChargeState prev = activeCharges.remove(player.getUniqueId());
        if (prev == null) return;
        if (prev.meterTask != null) prev.meterTask.cancel();
        hud.clearChannel(player, "charge:" + prev.behaviorKey);
        CompiledBehaviorPlan plan = prev.bound.plan();
        if (runOnCancel && plan != null && plan.onCancel().length > 0) {
            var session = players.session(player.getUniqueId());
            if (session != null) {
                runner.executePhase(prev.bound, session, new TriggerPayload(player, "charge_cancel"), plan.onCancel());
            }
        }
    }

    public void clearAll() {
        for (ChargeState state : activeCharges.values()) {
            if (state.meterTask != null) state.meterTask.cancel();
        }
        activeCharges.clear();
    }

    private void release(Player player, WeavePlayerManager.Session session, ChargeState state) {
        if (!activeCharges.remove(player.getUniqueId(), state)) return;
        if (state.meterTask != null) state.meterTask.cancel();
        hud.clearChannel(player, "charge:" + state.behaviorKey);
        long maxMs = Math.max(200L, state.spec.maxChargeTicks() * 50L);
        double pct = Math.max(0.1, Math.min(1.0, (System.currentTimeMillis() - state.startedAtMs) / (double) maxMs));
        TriggerPayload releasePayload = new TriggerPayload(player, "charge:" + state.spec.inputId());
        releasePayload.chargePct = pct;
        runner.execute(state.bound, session, releasePayload);
    }

    private void renderBar(Player player, ChargeState state, double pct) {
        Component[] segments = this.barSegments;
        int len = segments.length - 1;
        int filled = Math.max(0, Math.min(len, (int) Math.round(pct * len)));
        int pctInt = (int) Math.max(0L, Math.min(100L, Math.round(pct * 100.0)));
        if (filled == state.lastFilled && pctInt == state.lastPct) {
            return;
        }
        state.lastFilled = filled;
        state.lastPct = pctInt;
        MessageBundle msgs = messagesSupplier.get();
        Locale locale = msgs.resolveLocale(player);
        String name = WeaveTextHelper.resolveMarkup(msgs, locale, state.bound.skill().display().name());
        String template = msgs.raw(locale, "hud.charge");
        if (template == null) template = "<#38bdf8>⚡</#38bdf8> {name} {bar} <#f8fafc>{pct}%</#f8fafc>";
        TagResolver resolvers = TagResolver.resolver(
                Placeholder.component("bar", segments[filled]),
                Placeholder.unparsed("pct", String.valueOf(pctInt))
        );
        hud.pushActionBar(player, "charge:" + state.behaviorKey, HudCompositor.Priority.TIMER,
                WeaveTextHelper.renderForPlayer(msgs, player, template.replace("{name}", name), resolvers), 500L);
    }

    /** Pre-builds compact 1-or-2-node bar components to minimize runtime allocation and NBT payload bytes. */
    private static Component[] buildBarSegments(int len, String filledChar, String emptyChar, String filledColor, String emptyColor) {
        Style filledStyle = extractCompactStyle(filledColor);
        Style emptyStyle = extractCompactStyle(emptyColor);
        Component[] out = new Component[len + 1];
        for (int i = 0; i <= len; i++) {
            Component filledPart = i > 0 ? Component.text(filledChar.repeat(i), filledStyle) : null;
            Component emptyPart = i < len ? Component.text(emptyChar.repeat(len - i), emptyStyle) : null;
            if (filledPart != null && emptyPart != null) {
                out[i] = Component.empty().append(filledPart).append(emptyPart);
            } else {
                out[i] = filledPart != null ? filledPart : (emptyPart != null ? emptyPart : Component.empty());
            }
        }
        return out;
    }

    private static Style extractCompactStyle(String colorTag) {
        if (colorTag == null || colorTag.isBlank()) return Style.empty();
        Component probe = AetherText.render(null, colorTag + "x");
        Style style = probe.style();
        if (style.isEmpty() && !probe.children().isEmpty()) {
            style = probe.children().getFirst().style();
        }
        return style.decoration(TextDecoration.ITALIC, TextDecoration.State.NOT_SET);
    }
}

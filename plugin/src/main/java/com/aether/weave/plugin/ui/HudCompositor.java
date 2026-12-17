package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.hook.hud.ExternalHudDetector;
import com.aether.packet.hud.HudArbitrator;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.ui.PlayerHudState.ActionBarFrame;
import com.aether.weave.plugin.ui.PlayerHudState.BarEntry;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Low-bandwidth priority HUD compositor coordinating ActionBar overlays, idle resource displays,
 * coalesced XP BossBars, and delta-encoded Titles via {@link ActionBarSelector} and {@link XpBossBarPlanner}.
 */
public final class HudCompositor implements AutoCloseable {

    public enum Priority {
        IDLE(0),
        HINT(10),
        XP(20),
        TIMER(30),
        ALERT(40),
        CRITICAL(50);

        final int weight;
        Priority(int weight) { this.weight = weight; }
    }

    /** Pluggable wire transport enabling silent PacketEvents sends, split Title elision, and headless tests. */
    public interface Transport extends AutoCloseable {
        Transport BUKKIT = new Transport() {
            @Override public void sendActionBar(Player player, Component content) { player.sendActionBar(content); }
            @Override public void showBossBar(Player player, BossBar bar) { player.showBossBar(bar); }
            @Override public void hideBossBar(Player player, BossBar bar) { player.hideBossBar(bar); }
            @Override public void sendTitle(
                    Player player, Component main, Component subtitle,
                    int fadeInTicks, int stayTicks, int fadeOutTicks,
                    boolean sendTimes, boolean sendSubtitle
            ) {
                Title.Times times = Title.Times.times(
                        Duration.ofMillis(fadeInTicks * 50L),
                        Duration.ofMillis(stayTicks * 50L),
                        Duration.ofMillis(fadeOutTicks * 50L));
                player.showTitle(Title.title(main, subtitle, times));
            }
        };

        void sendActionBar(Player player, Component content);
        void showBossBar(Player player, BossBar bar);
        void hideBossBar(Player player, BossBar bar);
        void sendTitle(
                Player player, Component main, Component subtitle,
                int fadeInTicks, int stayTicks, int fadeOutTicks,
                boolean sendTimes, boolean sendSubtitle
        );

        @Override default void close() {}
    }

    public static final String ARBITRATOR_CHANNEL = "weave:actionbar";
    public static final long DEFAULT_ACTIONBAR_MIN_INTERVAL_MS = 200L;
    public static final long DEFAULT_ACTIONBAR_KEEP_ALIVE_MS = 1900L;
    public static final long DEFAULT_EXTERNAL_PAUSE_MS = 2500L;
    public static final long DEFAULT_BOSSBAR_MIN_INTERVAL_MS = 250L;
    public static final long DEFAULT_TITLE_DEDUP_WINDOW_MS = 200L;
    private static final long VANILLA_OVERLAY_DURATION_MS = 3000L;

    private final LongSupplier clock;
    private volatile Transport transport;
    private volatile @Nullable HudArbitrator arbitrator;
    private final AtomicLong seqGen = new AtomicLong(0L);
    private final ConcurrentHashMap<UUID, PlayerHudState> states = new ConcurrentHashMap<>();

    private volatile boolean idleActionBarEnabled = true;
    private volatile boolean xpBossBarEnabled = true;
    private volatile long xpBossBarDurationMs = 3000L;
    private volatile long idleHideWhenFullAfterMs = 3000L;
    private volatile BossBar.Overlay bossBarOverlay = BossBar.Overlay.NOTCHED_10;
    private volatile long actionBarMinIntervalMs = DEFAULT_ACTIONBAR_MIN_INTERVAL_MS;
    private volatile long actionBarKeepAliveMs = DEFAULT_ACTIONBAR_KEEP_ALIVE_MS;
    private volatile long externalPauseMs = DEFAULT_EXTERNAL_PAUSE_MS;
    private volatile long bossBarMinIntervalMs = DEFAULT_BOSSBAR_MIN_INTERVAL_MS;
    private volatile long titleDedupWindowMs = DEFAULT_TITLE_DEDUP_WINDOW_MS;

    public HudCompositor() { this(System::currentTimeMillis, Transport.BUKKIT); }

    public HudCompositor(LongSupplier clock, Transport transport) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    public void attachArbitrator(@Nullable HudArbitrator arbitrator) { this.arbitrator = arbitrator; }

    public boolean isExternalHudManaged() {
        HudArbitrator arb = this.arbitrator;
        return arb != null ? arb.isExternalHudManaged() : ExternalHudDetector.isExternalHudPresent();
    }

    public void setExternalHudManaged(boolean enabled) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.setExternalHudManaged(enabled);
    }

    public static HudArbitrator.ChannelPriority mapPriority(Priority priority) {
        return switch (priority) {
            case IDLE -> HudArbitrator.ChannelPriority.AMBIENT;
            case HINT, XP -> HudArbitrator.ChannelPriority.PROGRESS;
            case TIMER -> HudArbitrator.ChannelPriority.STATUS;
            case ALERT -> HudArbitrator.ChannelPriority.TRANSIENT;
            case CRITICAL -> HudArbitrator.ChannelPriority.CRITICAL;
        };
    }

    public void configure(boolean idleEnabled, boolean bossBarEnabled, long bossBarDurationTicks) {
        configure(idleEnabled, bossBarEnabled, bossBarDurationTicks, 3000L, BossBar.Overlay.NOTCHED_10);
    }

    public void configure(boolean idleEnabled, boolean bossBarEnabled, long bossBarDurationTicks, long idleHideWhenFullAfterMs, BossBar.Overlay overlay) {
        configure(idleEnabled, bossBarEnabled, bossBarDurationTicks, idleHideWhenFullAfterMs, overlay,
                DEFAULT_ACTIONBAR_MIN_INTERVAL_MS, DEFAULT_ACTIONBAR_KEEP_ALIVE_MS,
                DEFAULT_EXTERNAL_PAUSE_MS, DEFAULT_BOSSBAR_MIN_INTERVAL_MS, DEFAULT_TITLE_DEDUP_WINDOW_MS);
    }

    public void configure(
            boolean idleEnabled, boolean bossBarEnabled, long bossBarDurationTicks, long idleHideWhenFullAfterMs,
            BossBar.Overlay overlay, long actionBarMinIntervalMs, long actionBarKeepAliveMs,
            long externalPauseMs, long bossBarMinIntervalMs, long titleDedupWindowMs
    ) {
        this.idleActionBarEnabled = idleEnabled;
        this.xpBossBarEnabled = bossBarEnabled;
        this.xpBossBarDurationMs = Math.max(500L, bossBarDurationTicks * 50L);
        this.idleHideWhenFullAfterMs = Math.max(0L, idleHideWhenFullAfterMs);
        this.bossBarOverlay = overlay != null ? overlay : BossBar.Overlay.NOTCHED_10;
        this.actionBarMinIntervalMs = Math.max(0L, actionBarMinIntervalMs);
        this.actionBarKeepAliveMs = Math.max(250L, actionBarKeepAliveMs);
        this.externalPauseMs = Math.max(0L, externalPauseMs);
        this.bossBarMinIntervalMs = Math.max(0L, bossBarMinIntervalMs);
        this.titleDedupWindowMs = Math.max(0L, titleDedupWindowMs);
    }

    public boolean isIdleActionBarEnabled() { return idleActionBarEnabled; }

    public void notifyExternalActionBar(UUID playerId) {
        long pause = this.externalPauseMs;
        if (pause <= 0L || playerId == null) return;
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.notifyExternalActionBar(playerId);
        stateOf(playerId).externalPausedUntilMs = clock.getAsLong() + pause;
    }

    public void pushActionBar(Player player, String channelId, Priority priority, Component content, long durationMs) {
        long now = clock.getAsLong();
        long expires = now + Math.max(250L, durationMs);
        PlayerHudState state = stateOf(player.getUniqueId());
        ActionBarFrame toSend;
        synchronized (state) {
            Map<String, BarEntry> map = state.actionChannels;
            if (map == null) {
                map = new HashMap<>(4);
                state.actionChannels = map;
            }
            map.put(channelId, new BarEntry(priority, seqGen.incrementAndGet(), content, expires));
            state.lastIdleSentAtMs = Long.MIN_VALUE;
            toSend = selectActionBar(player, state, now, null, null, null);
        }
        if (toSend != null) deliverActionBar(player, toSend);
    }

    public void clearChannel(Player player, String channelId) {
        PlayerHudState state = states.get(player.getUniqueId());
        if (state == null) return;
        long now = clock.getAsLong();
        ActionBarFrame toSend = null;
        boolean explicitClear = false;
        synchronized (state) {
            Map<String, BarEntry> map = state.actionChannels;
            if (map == null || map.remove(channelId) == null) return;
            state.lastIdleSentAtMs = Long.MIN_VALUE;
            if (map.isEmpty()) {
                state.actionChannels = null;
                boolean wasVisible = state.lastOverlaySeq != 0L
                        && state.lastOverlaySentAtMs != Long.MIN_VALUE
                        && (now - state.lastOverlaySentAtMs) < VANILLA_OVERLAY_DURATION_MS;
                state.resetOverlaySent();
                state.lastOverlaySentAtMs = Long.MIN_VALUE;
                if (wasVisible && now >= state.externalPausedUntilMs) explicitClear = true;
            } else {
                state.lastOverlayPrio = Integer.MIN_VALUE;
                toSend = selectActionBar(player, state, now, null, null, null);
            }
        }
        if (explicitClear) clearArbitratedActionBar(player);
        else if (toSend != null) deliverActionBar(player, toSend);
    }

    public void showXpBossBar(
            Player player, MessageBundle messages, DisciplineDefinition disc,
            double gain, LearningTransactionEngine.XpGainOutcome outcome
    ) {
        if (!xpBossBarEnabled) return;
        long now = clock.getAsLong();
        PlayerHudState state = stateOf(player.getUniqueId());
        XpBossBarPlanner.Plan plan;
        synchronized (state) {
            state.bossBarExpiresAtMs = now + xpBossBarDurationMs;
            WeaveKey discId = disc.id();
            boolean sameDisc = discId.equals(state.bossBarDiscId)
                    && (!state.bossBarDirty || state.pendingXpDisc == null || discId.equals(state.pendingXpDisc.id()));
            long minInterval = this.bossBarMinIntervalMs;
            if (sameDisc && !outcome.leveledUp() && state.bossBarTrack.bar() != null
                    && minInterval > 0L && state.bossBarLastSentAtMs != Long.MIN_VALUE
                    && (now - state.bossBarLastSentAtMs) < minInterval) {
                state.pendingXpGain += gain;
                state.pendingXpDisc = disc;
                state.pendingXpMessages = messages;
                state.pendingXpOutcome = outcome;
                state.bossBarDirty = true;
                return;
            }
            double totalGain = (state.bossBarDirty && state.pendingXpDisc != null && discId.equals(state.pendingXpDisc.id()))
                    ? state.pendingXpGain + gain : gain;
            state.clearPendingXp();
            plan = XpBossBarPlanner.planLocked(player, state, messages, disc, totalGain, outcome, this.bossBarOverlay, now);
        }
        BossBar newlyShown = XpBossBarPlanner.applyPlan(player, state, messages, plan);
        if (newlyShown != null) transport.showBossBar(player, newlyShown);
    }

    public void showTitle(Player player, @Nullable Component main, @Nullable Component subtitle, int fadeInTicks, int stayTicks, int fadeOutTicks) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) {
            arb.showTitle(player, main, subtitle, fadeInTicks, stayTicks, fadeOutTicks, this.titleDedupWindowMs);
            return;
        }
        Component safeMain = main != null ? main : Component.empty();
        Component safeSub = subtitle != null ? subtitle : Component.empty();
        int fi = Math.max(0, fadeInTicks);
        int st = Math.max(0, stayTicks);
        int fo = Math.max(0, fadeOutTicks);
        long now = clock.getAsLong();
        PlayerHudState state = stateOf(player.getUniqueId());
        boolean sendTimes;
        boolean sendSub;
        synchronized (state) {
            long dedup = this.titleDedupWindowMs;
            if (dedup > 0L && state.lastTitleSentAtMs != Long.MIN_VALUE && (now - state.lastTitleSentAtMs) < dedup
                    && state.lastTitleFadeIn == fi && state.lastTitleStay == st && state.lastTitleFadeOut == fo
                    && safeMain.equals(state.lastTitleMain) && safeSub.equals(state.lastTitleSub)) {
                return;
            }
            sendTimes = !state.hasTitleTimes || state.lastTitleFadeIn != fi || state.lastTitleStay != st || state.lastTitleFadeOut != fo;
            boolean hasSub = !Component.empty().equals(safeSub);
            sendSub = hasSub || state.lastTitleHadSubtitle;
            state.hasTitleTimes = true;
            state.lastTitleFadeIn = fi;
            state.lastTitleStay = st;
            state.lastTitleFadeOut = fo;
            state.lastTitleHadSubtitle = hasSub;
            state.lastTitleMain = safeMain;
            state.lastTitleSub = safeSub;
            state.lastTitleSentAtMs = now;
        }
        transport.sendTitle(player, safeMain, safeSub, fi, st, fo, sendTimes, sendSub);
    }

    public void tickPlayer(Player player, WeaveRegistrySnapshot snapshot, PlayerSession session, MessageBundle messages) {
        UUID pid = player.getUniqueId();
        PlayerHudState state = states.get(pid);
        boolean canShowIdle = idleActionBarEnabled && snapshot.resourcesBySlot().length > 0;
        if (state == null) {
            if (!canShowIdle) return;
            state = stateOf(pid);
        }
        long now = clock.getAsLong();
        BossBar barToShow = null;
        BossBar barToHide = null;
        ActionBarFrame actionBarToSend;
        XpBossBarPlanner.Plan xpPlan = null;
        MessageBundle xpMessages = null;
        synchronized (state) {
            if (state.bossBarTrack.bar() != null && now >= state.bossBarExpiresAtMs) {
                barToHide = state.resetBossBar();
            } else if (state.bossBarDirty && state.pendingXpDisc != null && state.pendingXpMessages != null
                    && state.pendingXpOutcome != null
                    && (state.bossBarLastSentAtMs == Long.MIN_VALUE || (now - state.bossBarLastSentAtMs) >= bossBarMinIntervalMs)) {
                DisciplineDefinition disc = state.pendingXpDisc;
                MessageBundle msgs = state.pendingXpMessages;
                LearningTransactionEngine.XpGainOutcome outcome = state.pendingXpOutcome;
                double totalGain = state.pendingXpGain;
                state.clearPendingXp();
                xpMessages = msgs;
                xpPlan = XpBossBarPlanner.planLocked(player, state, msgs, disc, totalGain, outcome, this.bossBarOverlay, now);
            }
            actionBarToSend = selectActionBar(player, state, now, snapshot, session, messages);
        }
        Transport tx = this.transport;
        if (xpPlan != null) barToShow = XpBossBarPlanner.applyPlan(player, state, xpMessages, xpPlan);
        if (barToShow != null) tx.showBossBar(player, barToShow);
        if (barToHide != null) tx.hideBossBar(player, barToHide);
        if (actionBarToSend != null) deliverActionBar(player, actionBarToSend);
    }

    public boolean hasActiveOverlays(UUID playerId) {
        PlayerHudState state = states.get(playerId);
        if (state == null) return false;
        synchronized (state) {
            return (state.actionChannels != null && !state.actionChannels.isEmpty())
                    || state.bossBarTrack.bar() != null || state.bossBarDirty;
        }
    }

    public void clearPlayer(Player player) {
        UUID pid = player.getUniqueId();
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.clear(pid, ARBITRATOR_CHANNEL);
        PlayerHudState state = states.remove(pid);
        if (state == null) return;
        BossBar bar;
        synchronized (state) { bar = state.resetBossBar(); }
        if (bar != null) transport.hideBossBar(player, bar);
    }

    public void forgetPlayer(UUID playerId) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.clear(playerId, ARBITRATOR_CHANNEL);
        states.remove(playerId);
    }

    private @Nullable ActionBarFrame selectActionBar(
            Player player, PlayerHudState state, long nowMs,
            @Nullable WeaveRegistrySnapshot snapshot, @Nullable PlayerSession session, @Nullable MessageBundle messages
    ) {
        return ActionBarSelector.selectLocked(
                player, state, nowMs, this.arbitrator,
                this.idleActionBarEnabled, this.idleHideWhenFullAfterMs,
                this.actionBarMinIntervalMs, this.actionBarKeepAliveMs, this.externalPauseMs,
                snapshot, session, messages);
    }

    private void deliverActionBar(Player player, ActionBarFrame frame) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) {
            arb.publish(player, ARBITRATOR_CHANNEL, mapPriority(frame.priority()), frame.content(), frame.ttlMs());
            return;
        }
        this.transport.sendActionBar(player, frame.content());
    }

    private void clearArbitratedActionBar(Player player) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) {
            arb.clearAndRefresh(player, ARBITRATOR_CHANNEL);
            return;
        }
        this.transport.sendActionBar(player, Component.empty());
    }

    private PlayerHudState stateOf(UUID playerId) { return states.computeIfAbsent(playerId, _ -> new PlayerHudState()); }

    public static BossBar.Overlay parseOverlay(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return BossBar.Overlay.NOTCHED_10;
        try { return BossBar.Overlay.valueOf(raw.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ex) { return BossBar.Overlay.NOTCHED_10; }
    }

    @Override
    public void close() {
        states.clear();
        this.arbitrator = null;
        Transport tx = this.transport;
        this.transport = Transport.BUKKIT;
        if (tx != Transport.BUKKIT) {
            try { tx.close(); } catch (Exception ignored) {}
        }
    }
}

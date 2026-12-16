package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.packet.hud.HudArbitrator;
import com.aether.text.AetherText;
import com.aether.text.TagArgs;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Low-bandwidth, low-allocation priority HUD compositor consolidating per-player ActionBar overlays,
 * fade-when-full idle resource displays, coalesced XP BossBars, and delta-encoded Titles behind a
 * single per-player state record.
 *
 * <ul>
 *   <li>Overlay &amp; idle ActionBars share leading/trailing coalescing (default 200ms) and keep-alive
 *       resends (default 1900ms, ahead of vanilla's 2000ms solid window before the 1000ms fade).</li>
 *   <li>Idle resource bars check full-resource auto-hide and quantized display slot values directly on
 *       dense {@code double[]} arrays before any string assembly, template lookup, or MiniMessage parse.</li>
 *   <li>External plugin ActionBars pause non-alert output via a single volatile deadline timestamp
 *       (zero scheduled tasks), paired with silent packet delivery when {@link PacketEventsHudBridge}
 *       is attached.</li>
 *   <li>XP BossBars accumulate burst gains inside a configurable window (default 250ms), flush
 *       immediately on first show / discipline switch / level-up, skip sub-pixel progress deltas
 *       (&lt; 0.005f on vanilla's 182px bar), and guard color/overlay/name updates.</li>
 *   <li>Titles suppress short-window exact duplicates and emit animation times / subtitle packets
 *       only when changed or clearing a previously visible subtitle.</li>
 * </ul>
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
            @Override
            public void sendActionBar(Player player, Component content) {
                player.sendActionBar(content);
            }

            @Override
            public void showBossBar(Player player, BossBar bar) {
                player.showBossBar(bar);
            }

            @Override
            public void hideBossBar(Player player, BossBar bar) {
                player.hideBossBar(bar);
            }

            @Override
            public void sendTitle(
                    Player player,
                    Component main,
                    Component subtitle,
                    int fadeInTicks,
                    int stayTicks,
                    int fadeOutTicks,
                    boolean sendTimes,
                    boolean sendSubtitle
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
                Player player,
                Component main,
                Component subtitle,
                int fadeInTicks,
                int stayTicks,
                int fadeOutTicks,
                boolean sendTimes,
                boolean sendSubtitle
        );

        @Override
        default void close() {}
    }

    private record BarEntry(Priority priority, long sequence, Component content, long expiresAtMs) {}

    private record ActionBarFrame(Component content, Priority priority, long ttlMs) {}

    private static final class PlayerHudState {
        @Nullable Map<String, BarEntry> actionChannels;
        long lastOverlaySeq;
        int lastOverlayPrio = Integer.MIN_VALUE;
        @Nullable Component lastOverlayContent;
        long lastOverlaySentAtMs = Long.MIN_VALUE;
        boolean overlayPending;

        long @Nullable [] idleQuantized;
        long lastIdleGeneration = Long.MIN_VALUE;
        @Nullable Locale lastIdleLocale;
        @Nullable String lastIdleTpl;
        boolean lastIdleHasPapi;
        @Nullable CompiledPlaceholderTemplate lastIdlePapiTpl;
        @Nullable String @Nullable [] lastIdlePapiValues;
        @Nullable Component lastIdleRendered;
        long lastIdleSentAtMs = Long.MIN_VALUE;
        long fullSinceMs = Long.MIN_VALUE;

        volatile long externalPausedUntilMs = Long.MIN_VALUE;

        @Nullable BossBar bossBar;
        @Nullable WeaveKey bossBarDiscId;
        @Nullable BossBar.Color bossBarColor;
        @Nullable BossBar.Overlay bossBarOverlay;
        @Nullable Locale bossBarLocale;
        @Nullable String bossBarTpl;
        int bossBarLevel = Integer.MIN_VALUE;
        boolean bossBarMaxed;
        long bossBarQGain = Long.MIN_VALUE;
        long bossBarQXp = Long.MIN_VALUE;
        long bossBarQReq = Long.MIN_VALUE;
        @Nullable Component bossBarTitle;
        float bossBarProgress = Float.NaN;
        long bossBarExpiresAtMs = Long.MIN_VALUE;
        long bossBarLastSentAtMs = Long.MIN_VALUE;
        long bossBarGeneration;

        boolean bossBarDirty;
        @Nullable DisciplineDefinition pendingXpDisc;
        @Nullable MessageBundle pendingXpMessages;
        @Nullable LearningTransactionEngine.XpGainOutcome pendingXpOutcome;
        double pendingXpGain;

        boolean hasTitleTimes;
        int lastTitleFadeIn;
        int lastTitleStay;
        int lastTitleFadeOut;
        boolean lastTitleHadSubtitle;
        @Nullable Component lastTitleMain;
        @Nullable Component lastTitleSub;
        long lastTitleSentAtMs = Long.MIN_VALUE;

        void resetOverlaySent() {
            lastOverlaySeq = 0L;
            lastOverlayPrio = Integer.MIN_VALUE;
            lastOverlayContent = null;
            overlayPending = false;
        }

        void resetBossBar() {
            bossBarGeneration++;
            bossBar = null;
            bossBarDiscId = null;
            bossBarColor = null;
            bossBarOverlay = null;
            bossBarLocale = null;
            bossBarTpl = null;
            bossBarLevel = Integer.MIN_VALUE;
            bossBarMaxed = false;
            bossBarQGain = Long.MIN_VALUE;
            bossBarQXp = Long.MIN_VALUE;
            bossBarQReq = Long.MIN_VALUE;
            bossBarTitle = null;
            bossBarProgress = Float.NaN;
            bossBarExpiresAtMs = Long.MIN_VALUE;
            bossBarLastSentAtMs = Long.MIN_VALUE;
            clearPendingXp();
        }

        void clearPendingXp() {
            bossBarDirty = false;
            pendingXpDisc = null;
            pendingXpMessages = null;
            pendingXpOutcome = null;
            pendingXpGain = 0.0;
        }
    }

    public static final String ARBITRATOR_CHANNEL = "weave:actionbar";
    public static final long DEFAULT_ACTIONBAR_MIN_INTERVAL_MS = 200L;
    public static final long DEFAULT_ACTIONBAR_KEEP_ALIVE_MS = 1900L;
    public static final long DEFAULT_EXTERNAL_PAUSE_MS = 2500L;
    public static final long DEFAULT_BOSSBAR_MIN_INTERVAL_MS = 250L;
    public static final long DEFAULT_TITLE_DEDUP_WINDOW_MS = 200L;
    private static final long VANILLA_OVERLAY_DURATION_MS = 3000L;
    private static final float BOSSBAR_PROGRESS_EPSILON = 0.005f;
    private static final String DEFAULT_IDLE_SEGMENT = "{color}{symbol} {cur}</color><#475569>/{max}</#475569>";
    private static final TagResolver IDLE_TEMPLATE_KEYS = TagArgs.of("cur", "", "max", "");

    private record XpBossBarPlan(
            @Nullable BossBar existingBar,
            long generation,
            BossBar.Color color,
            BossBar.Overlay overlay,
            float progress,
            boolean updateColor,
            boolean updateOverlay,
            boolean updateProgress,
            boolean needsTitleRender,
            @Nullable String titleRaw,
            @Nullable Component previousTitle
    ) {}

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

    public HudCompositor() {
        this(System::currentTimeMillis, Transport.BUKKIT);
    }

    public HudCompositor(LongSupplier clock, Transport transport) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    /** Attaches the shared AetherLib {@link HudArbitrator} for cross-plugin ActionBar arbitration. */
    public void attachArbitrator(@Nullable HudArbitrator arbitrator) {
        this.arbitrator = arbitrator;
    }

    public boolean isExternalHudManaged() {
        HudArbitrator arb = this.arbitrator;
        return arb != null && arb.isExternalHudManaged();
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

    /** Installs a replacement packet transport (closing any previously installed non-default transport). */
    public void setTransport(@Nullable Transport next) {
        Transport target = next != null ? next : Transport.BUKKIT;
        Transport prev = this.transport;
        this.transport = target;
        if (prev != target && prev != Transport.BUKKIT) {
            try {
                prev.close();
            } catch (Exception ignored) {
            }
        }
    }

    public void configure(boolean idleEnabled, boolean bossBarEnabled, long bossBarDurationTicks) {
        configure(idleEnabled, bossBarEnabled, bossBarDurationTicks, 3000L, BossBar.Overlay.NOTCHED_10);
    }

    public void configure(boolean idleEnabled, boolean bossBarEnabled, long bossBarDurationTicks, long idleHideWhenFullAfterMs, BossBar.Overlay overlay) {
        configure(
                idleEnabled,
                bossBarEnabled,
                bossBarDurationTicks,
                idleHideWhenFullAfterMs,
                overlay,
                DEFAULT_ACTIONBAR_MIN_INTERVAL_MS,
                DEFAULT_ACTIONBAR_KEEP_ALIVE_MS,
                DEFAULT_EXTERNAL_PAUSE_MS,
                DEFAULT_BOSSBAR_MIN_INTERVAL_MS,
                DEFAULT_TITLE_DEDUP_WINDOW_MS
        );
    }

    public void configure(
            boolean idleEnabled,
            boolean bossBarEnabled,
            long bossBarDurationTicks,
            long idleHideWhenFullAfterMs,
            BossBar.Overlay overlay,
            long actionBarMinIntervalMs,
            long actionBarKeepAliveMs,
            long externalPauseMs,
            long bossBarMinIntervalMs,
            long titleDedupWindowMs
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

    public boolean isIdleActionBarEnabled() {
        return idleActionBarEnabled;
    }

    /**
     * Records an ActionBar sent by another plugin or vanilla source (safe to invoke directly from Netty
     * I/O threads with zero scheduled-task allocations).
     */
    public void notifyExternalActionBar(UUID playerId) {
        long pause = this.externalPauseMs;
        if (pause <= 0L || playerId == null) return;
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
            toSend = selectActionBarPacketLocked(player, state, now, null, null, null);
        }
        if (toSend != null) {
            deliverActionBar(player, toSend);
        }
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
                if (wasVisible && now >= state.externalPausedUntilMs) {
                    explicitClear = true;
                }
            } else {
                state.lastOverlayPrio = Integer.MIN_VALUE;
                toSend = selectActionBarPacketLocked(player, state, now, null, null, null);
            }
        }
        if (explicitClear) {
            clearArbitratedActionBar(player);
        } else if (toSend != null) {
            deliverActionBar(player, toSend);
        }
    }

    public void showXpBossBar(
            Player player,
            MessageBundle messages,
            DisciplineDefinition disc,
            double gain,
            LearningTransactionEngine.XpGainOutcome outcome
    ) {
        if (!xpBossBarEnabled) return;
        long now = clock.getAsLong();
        PlayerHudState state = stateOf(player.getUniqueId());
        XpBossBarPlan plan;
        synchronized (state) {
            state.bossBarExpiresAtMs = now + xpBossBarDurationMs;
            WeaveKey discId = disc.id();
            boolean sameDisc = discId.equals(state.bossBarDiscId)
                    && (!state.bossBarDirty || state.pendingXpDisc == null || discId.equals(state.pendingXpDisc.id()));
            long minInterval = this.bossBarMinIntervalMs;
            if (sameDisc
                    && !outcome.leveledUp()
                    && state.bossBar != null
                    && minInterval > 0L
                    && state.bossBarLastSentAtMs != Long.MIN_VALUE
                    && (now - state.bossBarLastSentAtMs) < minInterval) {
                state.pendingXpGain += gain;
                state.pendingXpDisc = disc;
                state.pendingXpMessages = messages;
                state.pendingXpOutcome = outcome;
                state.bossBarDirty = true;
                return;
            }
            double totalGain = (state.bossBarDirty && state.pendingXpDisc != null && discId.equals(state.pendingXpDisc.id()))
                    ? state.pendingXpGain + gain
                    : gain;
            state.clearPendingXp();
            plan = planXpBossBarLocked(player, state, messages, disc, totalGain, outcome, now);
        }
        BossBar newlyShown = applyXpBossBarPlan(player, state, messages, plan);
        if (newlyShown != null) {
            transport.showBossBar(player, newlyShown);
        }
    }

    /** Sends a Title with short-window exact-duplicate suppression and split times/subtitle elision. */
    public void showTitle(
            Player player,
            @Nullable Component main,
            @Nullable Component subtitle,
            int fadeInTicks,
            int stayTicks,
            int fadeOutTicks
    ) {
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
            if (dedup > 0L
                    && state.lastTitleSentAtMs != Long.MIN_VALUE
                    && (now - state.lastTitleSentAtMs) < dedup
                    && state.lastTitleFadeIn == fi
                    && state.lastTitleStay == st
                    && state.lastTitleFadeOut == fo
                    && safeMain.equals(state.lastTitleMain)
                    && safeSub.equals(state.lastTitleSub)) {
                return;
            }
            sendTimes = !state.hasTitleTimes
                    || state.lastTitleFadeIn != fi
                    || state.lastTitleStay != st
                    || state.lastTitleFadeOut != fo;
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

    public void tickPlayer(Player player, WeaveRegistrySnapshot snapshot, WeavePlayerManager.Session session, MessageBundle messages) {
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
        XpBossBarPlan xpPlan = null;
        MessageBundle xpMessages = null;
        synchronized (state) {
            if (state.bossBar != null && now >= state.bossBarExpiresAtMs) {
                // Expire first so a pending plan can never be applied onto a reset/cleared bar.
                barToHide = state.bossBar;
                state.resetBossBar();
            } else if (state.bossBarDirty
                    && state.pendingXpDisc != null
                    && state.pendingXpMessages != null
                    && state.pendingXpOutcome != null
                    && (state.bossBarLastSentAtMs == Long.MIN_VALUE || (now - state.bossBarLastSentAtMs) >= bossBarMinIntervalMs)) {
                DisciplineDefinition disc = state.pendingXpDisc;
                MessageBundle msgs = state.pendingXpMessages;
                LearningTransactionEngine.XpGainOutcome outcome = state.pendingXpOutcome;
                double totalGain = state.pendingXpGain;
                state.clearPendingXp();
                xpMessages = msgs;
                xpPlan = planXpBossBarLocked(player, state, msgs, disc, totalGain, outcome, now);
            }
            actionBarToSend = selectActionBarPacketLocked(player, state, now, snapshot, session, messages);
        }
        Transport tx = this.transport;
        if (xpPlan != null) {
            barToShow = applyXpBossBarPlan(player, state, xpMessages, xpPlan);
        }
        if (barToShow != null) tx.showBossBar(player, barToShow);
        if (barToHide != null) tx.hideBossBar(player, barToHide);
        if (actionBarToSend != null) deliverActionBar(player, actionBarToSend);
    }

    public boolean hasActiveOverlays(UUID playerId) {
        PlayerHudState state = states.get(playerId);
        if (state == null) return false;
        synchronized (state) {
            return (state.actionChannels != null && !state.actionChannels.isEmpty())
                    || state.bossBar != null
                    || state.bossBarDirty;
        }
    }

    public void clearPlayer(Player player) {
        UUID pid = player.getUniqueId();
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.clear(pid, ARBITRATOR_CHANNEL);
        PlayerHudState state = states.remove(pid);
        if (state == null) return;
        BossBar bar;
        synchronized (state) {
            bar = state.bossBar;
            state.resetBossBar();
        }
        if (bar != null) {
            transport.hideBossBar(player, bar);
        }
    }

    public void forgetPlayer(UUID playerId) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) arb.clear(playerId, ARBITRATOR_CHANNEL);
        states.remove(playerId);
    }

    private void deliverActionBar(Player player, ActionBarFrame frame) {
        HudArbitrator arb = this.arbitrator;
        if (arb != null) {
            // Always register Weave's channel + priority so other Aether plugins coordinate with us
            // instead of overwriting or triggering external-pause on low-priority frames.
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

    private PlayerHudState stateOf(UUID playerId) {
        return states.computeIfAbsent(playerId, _ -> new PlayerHudState());
    }

    private XpBossBarPlan planXpBossBarLocked(
            Player player,
            PlayerHudState state,
            MessageBundle messages,
            DisciplineDefinition disc,
            double gain,
            LearningTransactionEngine.XpGainOutcome outcome,
            long nowMs
    ) {
        Locale locale = messages.resolveLocale(player);
        BossBar.Color color = disc.bossBarColor();
        BossBar.Overlay overlay = this.bossBarOverlay;
        boolean maxed = outcome.newLevel() >= disc.maxLevel() || outcome.xpForNext() <= 0.0;
        float progress = maxed ? 1.0f : (float) Math.max(0.0, Math.min(1.0, outcome.newXp() / outcome.xpForNext()));
        String key = maxed ? "hud.xp-max" : "hud.xp-gain";
        String tpl = messages.raw(locale, key);
        if (tpl == null || tpl.equals(key)) {
            tpl = maxed
                    ? "{color}{name}</color> <#fbbf24>Lv.{level} MAX</#fbbf24>"
                    : "{color}{name} <#f8fafc>Lv.{level}</#f8fafc> <#334155>·</#334155> <#4ade80>+{gain}</#4ade80> <#94a3b8>({xp}/{req})</#94a3b8>";
        }
        long qGain = quantize(gain);
        long qXp = quantize(outcome.newXp());
        long qReq = quantize(outcome.xpForNext());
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
        state.bossBarLevel = outcome.newLevel();
        state.bossBarMaxed = maxed;
        state.bossBarQGain = qGain;
        state.bossBarQXp = qXp;
        state.bossBarQReq = qReq;
        state.bossBarLocale = locale;
        state.bossBarTpl = tpl;
        state.bossBarLastSentAtMs = nowMs;

        BossBar existing = state.bossBar;
        boolean updateColor = existing != null && color != state.bossBarColor;
        boolean updateOverlay = existing != null && overlay != state.bossBarOverlay;
        boolean updateProgress = false;
        if (existing != null) {
            boolean endpointSnap = (progress == 0.0f || progress == 1.0f) && progress != state.bossBarProgress;
            updateProgress = Float.isNaN(state.bossBarProgress)
                    || endpointSnap
                    || Math.abs(progress - state.bossBarProgress) >= BOSSBAR_PROGRESS_EPSILON;
        }
        return new XpBossBarPlan(
                existing, state.bossBarGeneration, color, overlay, progress,
                updateColor, updateOverlay, updateProgress,
                !titleInputsMatch, titleRaw, previousTitle);
    }

    private @Nullable BossBar applyXpBossBarPlan(
            Player player,
            PlayerHudState state,
            MessageBundle messages,
            XpBossBarPlan plan
    ) {
        Component rendered = plan.needsTitleRender() && plan.titleRaw() != null
                ? WeaveTextHelper.renderForPlayer(messages, player, plan.titleRaw())
                : null;
        synchronized (state) {
            if (state.bossBarGeneration != plan.generation()) {
                return null;
            }
            BossBar existing = state.bossBar;
            if (existing != plan.existingBar()) {
                // Another thread created/cleared the bar concurrently; drop the stale plan.
                return null;
            }
            Component title = plan.previousTitle();
            Component newTitle = null;
            if (rendered != null && !rendered.equals(plan.previousTitle())) {
                title = rendered;
                newTitle = rendered;
            }
            if (title == null) title = Component.empty();

            if (existing != null) {
                if (newTitle != null) {
                    existing.name(newTitle);
                    state.bossBarTitle = newTitle;
                }
                if (plan.updateColor()) {
                    existing.color(plan.color());
                    state.bossBarColor = plan.color();
                }
                if (plan.updateOverlay()) {
                    existing.overlay(plan.overlay());
                    state.bossBarOverlay = plan.overlay();
                }
                if (plan.updateProgress()) {
                    existing.progress(plan.progress());
                    state.bossBarProgress = plan.progress();
                }
                return null;
            }
            BossBar bar = BossBar.bossBar(title, plan.progress(), plan.color(), plan.overlay());
            state.bossBar = bar;
            state.bossBarTitle = title;
            state.bossBarColor = plan.color();
            state.bossBarOverlay = plan.overlay();
            state.bossBarProgress = plan.progress();
            return bar;
        }
    }

    private @Nullable ActionBarFrame selectActionBarPacketLocked(
            Player player,
            PlayerHudState state,
            long nowMs,
            @Nullable WeaveRegistrySnapshot snapshot,
            @Nullable WeavePlayerManager.Session session,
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
            if (map.isEmpty()) {
                state.actionChannels = null;
            }
        }

        boolean externalPaused = externalPauseMs > 0L
                && state.externalPausedUntilMs != Long.MIN_VALUE
                && nowMs < state.externalPausedUntilMs;

        if (winner != null) {
            if (externalPaused && winner.priority().weight < Priority.ALERT.weight) {
                state.lastOverlaySentAtMs = Long.MIN_VALUE;
                return null;
            }
            boolean sameSeq = winner.sequence() == state.lastOverlaySeq;
            boolean sameContent = sameSeq || winner.content().equals(state.lastOverlayContent);
            long elapsed = state.lastOverlaySentAtMs == Long.MIN_VALUE ? Long.MAX_VALUE : (nowMs - state.lastOverlaySentAtMs);
            if (sameContent && !state.overlayPending) {
                state.lastOverlaySeq = winner.sequence();
                state.lastOverlayPrio = winner.priority().weight;
                if (elapsed < actionBarKeepAliveMs) {
                    return null;
                }
                state.lastOverlaySentAtMs = nowMs;
                Component cached = state.lastOverlayContent != null ? state.lastOverlayContent : winner.content();
                return new ActionBarFrame(cached, winner.priority(), Math.max(250L, winner.expiresAtMs() - nowMs));
            }
            if (sameContent) {
                state.lastOverlaySeq = winner.sequence();
                state.lastOverlayPrio = winner.priority().weight;
                state.overlayPending = false;
                if (elapsed < actionBarKeepAliveMs) {
                    return null;
                }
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

        if (state.lastOverlaySeq != 0L) {
            state.resetOverlaySent();
        }

        if (!idleActionBarEnabled || snapshot == null || session == null || messages == null) {
            return null;
        }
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
                if (valuesMatch && (prevQ[i * 2] != Long.MIN_VALUE || prevQ[i * 2 + 1] != Long.MIN_VALUE)) {
                    valuesMatch = false;
                }
                continue;
            }
            hasAny = true;
            double max = session.resourceMax(i, snapshot);
            double cur = (i < resVals.length) ? resVals[i] : max;
            if (cur + 0.01 < max) allFull = false;
            if (valuesMatch && (prevQ[i * 2] != quantize(cur) || prevQ[i * 2 + 1] != quantize(max))) {
                valuesMatch = false;
            }
        }
        if (!hasAny) return null;

        long hideAfter = this.idleHideWhenFullAfterMs;
        if (hideAfter > 0L) {
            if (allFull) {
                if (state.fullSinceMs == Long.MIN_VALUE) {
                    state.fullSinceMs = nowMs;
                } else if ((nowMs - state.fullSinceMs) >= hideAfter) {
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
                return new ActionBarFrame(state.lastIdleRendered, Priority.IDLE, idleTtlMs);
            }
            ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
            CompiledPlaceholderTemplate papiTpl = state.lastIdlePapiTpl;
            if (backend != null && backend.isAvailable() && papiTpl != null) {
                if (elapsed < actionBarMinIntervalMs) return null;
                String[] papiValues = papiTpl.evaluateTokenValues(backend, player, player);
                if (Arrays.equals(state.lastIdlePapiValues, papiValues)) {
                    if (elapsed < actionBarKeepAliveMs) return null;
                    state.lastIdleSentAtMs = nowMs;
                    return new ActionBarFrame(state.lastIdleRendered, Priority.IDLE, idleTtlMs);
                }
                Component comp = renderIdleSegments(snapshot, session, resArr, resVals,
                        state.lastIdleTpl != null ? state.lastIdleTpl : DEFAULT_IDLE_SEGMENT,
                        true, papiValues, backend, locale, player);
                state.lastIdlePapiValues = papiValues;
                state.lastIdleRendered = comp;
                state.lastIdleSentAtMs = nowMs;
                return new ActionBarFrame(comp, Priority.IDLE, idleTtlMs);
            }
        }

        if (elapsed < actionBarMinIntervalMs) {
            return null;
        }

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
            prevQ[i * 2] = quantize(cur);
            prevQ[i * 2 + 1] = quantize(max);
        }

        // Compile the raw template (constant key) instead of per-tick substituted markup so the
        // shared CompiledPlaceholderTemplate cache is never polluted by dynamic cur/max values.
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
        return new ActionBarFrame(comp, Priority.IDLE, idleTtlMs);
    }

    private Component renderIdleSegments(
            WeaveRegistrySnapshot snapshot,
            WeavePlayerManager.Session session,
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
            String segmentRaw = rawTpl
                    .replace("{color}", r.color())
                    .replace("{symbol}", symbol);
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

    private static long quantize(double value) {
        return Double.isFinite(value) ? Math.round(value * 100.0) : Long.MIN_VALUE + 1L;
    }

    public static BossBar.Overlay parseOverlay(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return BossBar.Overlay.NOTCHED_10;
        try { return BossBar.Overlay.valueOf(raw.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ex) { return BossBar.Overlay.NOTCHED_10; }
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

    @Override
    public void close() {
        states.clear();
        this.arbitrator = null;
        Transport tx = this.transport;
        this.transport = Transport.BUKKIT;
        if (tx != Transport.BUKKIT) {
            try {
                tx.close();
            } catch (Exception ignored) {
            }
        }
    }
}

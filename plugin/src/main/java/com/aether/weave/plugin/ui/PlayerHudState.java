package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.packet.hud.CoalescedBossBar;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

/** Per-player mutable HUD state record synchronized by {@link HudCompositor}. */
final class PlayerHudState {

    record BarEntry(HudCompositor.Priority priority, long sequence, Component content, long expiresAtMs) {}

    record ActionBarFrame(Component content, HudCompositor.Priority priority, long ttlMs) {}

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

    final CoalescedBossBar bossBarTrack = new CoalescedBossBar();
    @Nullable WeaveKey bossBarDiscId;
    @Nullable BossBar.Color bossBarColor;
    @Nullable Locale bossBarLocale;
    @Nullable String bossBarTpl;
    int bossBarLevel = Integer.MIN_VALUE;
    boolean bossBarMaxed;
    long bossBarQGain = Long.MIN_VALUE;
    long bossBarQXp = Long.MIN_VALUE;
    long bossBarQReq = Long.MIN_VALUE;
    @Nullable Component bossBarTitle;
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

    @Nullable BossBar resetBossBar() {
        bossBarGeneration++;
        BossBar prev = bossBarTrack.reset();
        bossBarDiscId = null;
        bossBarColor = null;
        bossBarLocale = null;
        bossBarTpl = null;
        bossBarLevel = Integer.MIN_VALUE;
        bossBarMaxed = false;
        bossBarQGain = Long.MIN_VALUE;
        bossBarQXp = Long.MIN_VALUE;
        bossBarQReq = Long.MIN_VALUE;
        bossBarTitle = null;
        bossBarExpiresAtMs = Long.MIN_VALUE;
        bossBarLastSentAtMs = Long.MIN_VALUE;
        clearPendingXp();
        return prev;
    }

    void clearPendingXp() {
        bossBarDirty = false;
        pendingXpDisc = null;
        pendingXpMessages = null;
        pendingXpOutcome = null;
        pendingXpGain = 0.0;
    }

    static long quantize(double value) {
        return Double.isFinite(value) ? Math.round(value * 100.0) : Long.MIN_VALUE + 1L;
    }
}

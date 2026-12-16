package com.aether.weave.plugin.ui;

import com.aether.packet.AetherNettyIngress;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleSubtitle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleText;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleTimes;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSystemChatMessage;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.UUID;

/**
 * Optional PacketEvents {@link HudCompositor.Transport} providing:
 * <ul>
 *   <li>Zero-allocation outbound {@code ACTION_BAR} / overlay {@code SYSTEM_CHAT_MESSAGE} detection writing a single
 *       volatile timestamp on {@link HudCompositor} to yield cleanly to external plugins.</li>
 *   <li>Delta Title packet emission skipping unchanged {@code SetTitleTimes} and already-empty {@code SetTitleSubtitle} packets.</li>
 * </ul>
 * <p>Silent ActionBar packet dispatch is centralized in AetherLib's {@link com.aether.packet.hud.HudArbitrator}.
 */
public final class PacketEventsHudBridge extends PacketListenerAbstract implements HudCompositor.Transport {

    private final HudCompositor hud;
    private final Logger logger;
    private volatile boolean active = true;
    private volatile boolean externalActionBarManager;
    private volatile @Nullable PacketListenerCommon handle;
    private final Object listenerLock = new Object();

    private PacketEventsHudBridge(HudCompositor hud, Logger logger) {
        super(PacketListenerPriority.MONITOR);
        this.hud = hud;
        this.logger = logger;
    }

    /**
     * When {@code true} (e.g. CustomNameplates / BetterHUD ActionBar interception enabled),
     * ActionBar messages use standard Bukkit {@code player.sendActionBar} instead of
     * {@code sendPacketSilently}, and outbound external ActionBar packets do not self-mute AetherWeave.
     */
    public void setExternalActionBarManager(boolean enabled) {
        this.externalActionBarManager = enabled;
        if (enabled) {
            detachListener();
        } else if (active) {
            attachListener();
        }
    }

    private void attachListener() {
        synchronized (listenerLock) {
            if (handle != null) return;
            try {
                var api = PacketEvents.getAPI();
                if (api == null || !api.isLoaded()) return;
                handle = api.getEventManager().registerListener(this);
            } catch (Throwable ignored) {
            }
        }
    }

    private void detachListener() {
        synchronized (listenerLock) {
            PacketListenerCommon registered = this.handle;
            this.handle = null;
            if (registered == null) return;
            try {
                var api = PacketEvents.getAPI();
                if (api != null) api.getEventManager().unregisterListener(registered);
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isExternalActionBarManager() {
        return externalActionBarManager;
    }

    /** Installs the bridge onto {@code hud} when PacketEvents is loaded; leaves {@link HudCompositor.Transport#BUKKIT} otherwise. */
    public static @Nullable PacketEventsHudBridge tryInstall(HudCompositor hud, Logger logger) {
        try {
            var api = PacketEvents.getAPI();
            if (api == null || !api.isLoaded()) return null;
            if (hud.isExternalHudManaged()) return null;
            PacketEventsHudBridge bridge = new PacketEventsHudBridge(hud, logger);
            bridge.handle = api.getEventManager().registerListener(bridge);
            hud.setTransport(bridge);
            return bridge;
        } catch (Throwable ex) {
            logger.debug("PacketEvents HUD bridge unavailable, using Paper Adventure transport: {}", ex.getMessage());
            return null;
        }
    }

    private static boolean isSystemChatOverlayFast(PacketSendEvent event) {
        var lastWrapper = event.getLastUsedWrapper();
        if (lastWrapper instanceof WrapperPlayServerSystemChatMessage existing) {
            return existing.isOverlay();
        }
        Object buf = event.getByteBuf();
        if (buf instanceof io.netty.buffer.ByteBuf nettyBuf) {
            int wi = nettyBuf.writerIndex();
            return wi > nettyBuf.readerIndex() && nettyBuf.getByte(wi - 1) != 0;
        }
        return new WrapperPlayServerSystemChatMessage(event).isOverlay();
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!active || externalActionBarManager || event.isCancelled()) return;
        var type = event.getPacketType();
        if (type == Server.ACTION_BAR) {
            var user = event.getUser();
            UUID uuid = user != null ? user.getUUID() : null;
            if (uuid != null) {
                hud.notifyExternalActionBar(uuid);
            }
        } else if (type == Server.SYSTEM_CHAT_MESSAGE) {
            try {
                if (isSystemChatOverlayFast(event)) {
                    var user = event.getUser();
                    UUID uuid = user != null ? user.getUUID() : null;
                    if (uuid != null) {
                        hud.notifyExternalActionBar(uuid);
                    }
                }
            } catch (Throwable ex) {
                disable("Failed inspecting overlay chat packet", ex);
            }
        }
    }

    @Override
    public void sendActionBar(Player player, Component content) {
        HudCompositor.Transport.BUKKIT.sendActionBar(player, content);
    }

    @Override
    public void showBossBar(Player player, BossBar bar) {
        HudCompositor.Transport.BUKKIT.showBossBar(player, bar);
    }

    @Override
    public void hideBossBar(Player player, BossBar bar) {
        HudCompositor.Transport.BUKKIT.hideBossBar(player, bar);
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
        if (!active || !player.isOnline()) {
            HudCompositor.Transport.BUKKIT.sendTitle(player, main, subtitle, fadeInTicks, stayTicks, fadeOutTicks, sendTimes, sendSubtitle);
            return;
        }
        try {
            var user = AetherNettyIngress.user(player.getUniqueId());
            if (user == null) {
                HudCompositor.Transport.BUKKIT.sendTitle(player, main, subtitle, fadeInTicks, stayTicks, fadeOutTicks, sendTimes, sendSubtitle);
                return;
            }
            if (sendTimes) {
                user.writePacketSilently(new WrapperPlayServerSetTitleTimes(fadeInTicks, stayTicks, fadeOutTicks));
            }
            if (sendSubtitle) {
                user.writePacketSilently(new WrapperPlayServerSetTitleSubtitle(subtitle));
            }
            user.writePacketSilently(new WrapperPlayServerSetTitleText(main));
            user.flushPackets();
        } catch (Throwable ex) {
            disable("Failed sending delta Title packets", ex);
            HudCompositor.Transport.BUKKIT.sendTitle(player, main, subtitle, fadeInTicks, stayTicks, fadeOutTicks, sendTimes, sendSubtitle);
        }
    }

    private void disable(String reason, Throwable ex) {
        if (active) {
            active = false;
            logger.warn("{}; falling back to Paper Adventure HUD transport: {}", reason, ex.getMessage());
        }
    }

    @Override
    public void close() {
        active = false;
        detachListener();
    }
}

package com.aether.weave.plugin.sandbox;

import com.aether.packet.SpatialViewerTracker;
import com.aether.weave.engine.runtime.FxBudget;
import com.aether.weave.plugin.ui.HudCompositor;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.injector.ChannelInjector;
import com.github.retrooper.packetevents.manager.player.PlayerManager;
import com.github.retrooper.packetevents.manager.protocol.ProtocolManager;
import com.github.retrooper.packetevents.manager.server.ServerManager;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.NettyManager;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import org.bukkit.World;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CuePlayerSpatialLookupTest {

    private static boolean installedStub;

    @BeforeAll
    static void initPacketEventsStub() {
        if (PacketEvents.getAPI() != null) return;
        PacketEventsSettings settings = new PacketEventsSettings().checkForUpdates(false);
        ServerManager serverManager = new ServerManager() {
            @Override public ServerVersion getVersion() { return ServerVersion.V_26_3; }
            @Override public Object getRegistryCacheKey(User user, ClientVersion version) { return ServerVersion.V_26_3; }
        };
        NettyManager nettyManager = new io.github.retrooper.packetevents.netty.NettyManagerImpl();
        PacketEvents.setAPI(new PacketEventsAPI<>() {
            @Override public PacketEventsSettings getSettings() { return settings; }
            @Override public void load() {}
            @Override public boolean isLoaded() { return true; }
            @Override public void init() {}
            @Override public boolean isInitialized() { return true; }
            @Override public void terminate() {}
            @Override public boolean isTerminated() { return false; }
            @Override public Object getPlugin() { return null; }
            @Override public ServerManager getServerManager() { return serverManager; }
            @Override public ProtocolManager getProtocolManager() { return null; }
            @Override public PlayerManager getPlayerManager() { return null; }
            @Override public NettyManager getNettyManager() { return nettyManager; }
            @Override public ChannelInjector getInjector() { return null; }
        });
        installedStub = true;
    }

    @AfterAll
    static void restorePacketEventsStub() {
        if (installedStub) {
            PacketEvents.setAPI(null);
            installedStub = false;
        }
    }

    @Test
    void nearbyViewersQueriesWorldUidMatchingAsyncSpatialEngine() {
        UUID worldUid = UUID.randomUUID();
        UUID nearPlayerId = UUID.randomUUID();
        UUID farPlayerId = UUID.randomUUID();

        User nearUser = new User(null, ConnectionState.PLAY, ClientVersion.V_1_21_4, new UserProfile(nearPlayerId, "Near"));
        User farUser = new User(null, ConnectionState.PLAY, ClientVersion.V_1_21_4, new UserProfile(farPlayerId, "Far"));

        SpatialViewerTracker tracker = new SpatialViewerTracker();
        // AsyncSpatialEngine.anchor populates PlayerPose.worldId() with world.getUID()
        tracker.grid().updatePlayer(nearPlayerId, nearUser, worldUid, 10.0, 64.0, 10.0);
        tracker.grid().updatePlayer(farPlayerId, farUser, worldUid, 100.0, 64.0, 100.0);

        World world = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> worldUid;
                    case "getName" -> "world_overworld";
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> worldUid.hashCode();
                    default -> null;
                }
        );

        try (HudCompositor hud = new HudCompositor()) {
            CuePlayer cuePlayer = new CuePlayer(new FxBudget(), hud, null, tracker);
            List<User> viewers = cuePlayer.nearbyViewers(world, 12.0, 64.0, 12.0);
            assertNotNull(viewers);
            assertEquals(1, viewers.size(), "Must match viewer tracked under world.getUID()");
            assertSame(nearUser, viewers.get(0));

            tracker.grid().removePlayer(nearPlayerId);
            List<User> afterRemove = cuePlayer.nearbyViewers(world, 12.0, 64.0, 12.0);
            assertNotNull(afterRemove);
            assertTrue(afterRemove.isEmpty(), "Removed player must no longer appear in nearbyViewers");
        }
    }
}

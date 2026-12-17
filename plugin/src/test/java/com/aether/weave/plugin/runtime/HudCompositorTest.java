package com.aether.weave.plugin.runtime;

import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.runtime.tag.EntityTagContainer;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import com.aether.weave.engine.runtime.LearningTransactionEngine.XpGainOutcome;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.HudCompositor.Priority;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class HudCompositorTest {

    private record SentTitle(Component main, Component sub, int fadeIn, int stay, int fadeOut, boolean sendTimes, boolean sendSub) {}

    private static final class RecordingTransport implements HudCompositor.Transport {
        final List<Component> actionBars = new ArrayList<>();
        final List<BossBar> shownBars = new ArrayList<>();
        final List<BossBar> hiddenBars = new ArrayList<>();
        final List<SentTitle> titles = new ArrayList<>();

        @Override
        public void sendActionBar(Player player, Component content) {
            actionBars.add(content);
        }

        @Override
        public void showBossBar(Player player, BossBar bar) {
            shownBars.add(bar);
        }

        @Override
        public void hideBossBar(Player player, BossBar bar) {
            hiddenBars.add(bar);
        }

        @Override
        public void sendTitle(Player player, Component main, Component subtitle, int fadeInTicks, int stayTicks, int fadeOutTicks, boolean sendTimes, boolean sendSubtitle) {
            titles.add(new SentTitle(main, subtitle, fadeInTicks, stayTicks, fadeOutTicks, sendTimes, sendSubtitle));
        }
    }

    @Test
    void overlayActionBarDedupsThrottlesKeepsAliveEscalatesAndClears(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir, false);
        Component a = Component.text("A");
        Component b = Component.text("B");
        Component c = Component.text("C");
        Component alert = Component.text("ALERT");

        f.hud.pushActionBar(f.player, "hint", Priority.HINT, a, 3000L);
        assertEquals(1, f.tx.actionBars.size());
        assertSame(a, f.tx.actionBars.getLast());

        // Repeated ticks inside keep-alive window emit zero duplicate packets
        f.clock.set(200L);
        f.tick();
        f.clock.set(1000L);
        f.tick();
        f.clock.set(1899L);
        f.tick();
        assertEquals(1, f.tx.actionBars.size());

        // Reaching keep-alive resends cached instance without rebuilding
        f.clock.set(1900L);
        f.tick();
        assertEquals(2, f.tx.actionBars.size());
        assertSame(a, f.tx.actionBars.getLast());

        // Burst same-priority updates within 200ms coalesce to trailing value C
        f.clock.set(1950L);
        f.hud.pushActionBar(f.player, "hint", Priority.HINT, b, 3000L);
        f.clock.set(2000L);
        f.hud.pushActionBar(f.player, "hint", Priority.HINT, c, 3000L);
        assertEquals(2, f.tx.actionBars.size());

        f.clock.set(2100L);
        f.tick();
        assertEquals(3, f.tx.actionBars.size());
        assertSame(c, f.tx.actionBars.getLast());

        // Higher-priority ALERT bypasses min-interval throttle immediately
        f.clock.set(2120L);
        f.hud.pushActionBar(f.player, "warn", Priority.ALERT, alert, 400L);
        assertEquals(4, f.tx.actionBars.size());
        assertSame(alert, f.tx.actionBars.getLast());

        // Explicit clear of remaining channels sends exactly one Component.empty()
        f.hud.clearChannel(f.player, "hint");
        assertEquals(4, f.tx.actionBars.size());
        f.hud.clearChannel(f.player, "warn");
        assertEquals(5, f.tx.actionBars.size());
        assertEquals(Component.empty(), f.tx.actionBars.getLast());

        // Natural expiry lets vanilla fade out with zero extra empty packet
        f.clock.set(3000L);
        f.hud.pushActionBar(f.player, "tmp", Priority.HINT, a, 500L);
        assertEquals(6, f.tx.actionBars.size());
        f.clock.set(3600L);
        f.tick();
        assertEquals(6, f.tx.actionBars.size());
    }

    @Test
    void externalActionBarPausesLowPriorityWithoutBlockingAlerts(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir, false);
        f.hud.notifyExternalActionBar(f.playerId);

        f.clock.set(500L);
        f.hud.pushActionBar(f.player, "hint", Priority.HINT, Component.text("hint"), 3000L);
        assertEquals(0, f.tx.actionBars.size());

        f.clock.set(600L);
        f.hud.pushActionBar(f.player, "alert", Priority.ALERT, Component.text("alert"), 500L);
        assertEquals(1, f.tx.actionBars.size());

        f.clock.set(2500L);
        f.tick();
        assertEquals(2, f.tx.actionBars.size());
        assertEquals(Component.text("hint"), f.tx.actionBars.getLast());
    }

    @Test
    void xpBossBarCoalescesBurstSkipsSubPixelProgressAndFlushesOnLevelUp(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir, false);
        DisciplineDefinition mining = f.snap.discipline(WeaveKey.of("weave", "mining"));
        assertNotNull(mining);

        f.hud.showXpBossBar(f.player, f.messages, mining, 10.0, new XpGainOutcome(1, 1, 0, 500.0, 1000.0, false));
        assertEquals(1, f.tx.shownBars.size());
        BossBar bar = f.tx.shownBars.getFirst();

        AtomicInteger nameChanges = new AtomicInteger();
        AtomicInteger progressChanges = new AtomicInteger();
        AtomicInteger colorChanges = new AtomicInteger();
        AtomicInteger overlayChanges = new AtomicInteger();
        bar.addListener(new BossBar.Listener() {
            @Override public void bossBarNameChanged(@NotNull BossBar b, @NotNull Component oldName, @NotNull Component newName) { nameChanges.incrementAndGet(); }
            @Override public void bossBarProgressChanged(@NotNull BossBar b, float oldProgress, float newProgress) { progressChanges.incrementAndGet(); }
            @Override public void bossBarColorChanged(@NotNull BossBar b, BossBar.@NotNull Color oldColor, BossBar.@NotNull Color newColor) { colorChanges.incrementAndGet(); }
            @Override public void bossBarOverlayChanged(@NotNull BossBar b, BossBar.@NotNull Overlay oldOverlay, BossBar.@NotNull Overlay newOverlay) { overlayChanges.incrementAndGet(); }
        });

        // Two rapid gains within 250ms are buffered and accumulated (+1 + +1 = +2)
        f.clock.set(50L);
        f.hud.showXpBossBar(f.player, f.messages, mining, 1.0, new XpGainOutcome(1, 1, 0, 501.0, 1000.0, false));
        f.clock.set(100L);
        f.hud.showXpBossBar(f.player, f.messages, mining, 1.0, new XpGainOutcome(1, 1, 0, 502.0, 1000.0, false));
        assertEquals(0, nameChanges.get());
        assertEquals(0, progressChanges.get());

        // Trailing flush updates title with accumulated +2, skips sub-pixel 0.002f progress delta
        f.clock.set(250L);
        f.tick();
        assertEquals(1, nameChanges.get());
        assertEquals(0, progressChanges.get(), "Sub-pixel BossBar progress change (< 0.005f) must be skipped");
        assertEquals(0, colorChanges.get());
        assertEquals(0, overlayChanges.get());
        assertTrue(PlainTextComponentSerializer.plainText().serialize(bar.name()).contains("+2"));

        // Level-up bypasses 250ms throttle and flushes immediately
        f.clock.set(300L);
        f.hud.showXpBossBar(f.player, f.messages, mining, 20.0, new XpGainOutcome(1, 2, 1, 100.0, 1200.0, false));
        assertEquals(2, nameChanges.get());
        assertEquals(1, progressChanges.get());

        f.clock.set(3400L);
        f.tick();
        assertEquals(1, f.tx.hiddenBars.size());
    }

    @Test
    void titleSuppressesDuplicatesAndElidesUnchangedTimesAndEmptySubtitle(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir, false);
        f.hud.showTitle(f.player, Component.text("One"), Component.empty(), 4, 30, 6);
        f.clock.set(100L);
        f.hud.showTitle(f.player, Component.text("One"), Component.empty(), 4, 30, 6); // duplicate
        f.clock.set(150L);
        f.hud.showTitle(f.player, Component.text("Two"), Component.text("Sub"), 4, 30, 6);
        f.clock.set(400L);
        f.hud.showTitle(f.player, Component.text("Three"), Component.empty(), 4, 30, 6); // clears prior subtitle
        f.clock.set(700L);
        f.hud.showTitle(f.player, Component.text("Four"), Component.empty(), 4, 30, 6); // text only
        f.clock.set(1000L);
        f.hud.showTitle(f.player, Component.text("Five"), Component.empty(), 10, 40, 10); // times changed

        assertEquals(5, f.tx.titles.size());
        assertTrue(f.tx.titles.get(0).sendTimes() && !f.tx.titles.get(0).sendSub());
        assertTrue(!f.tx.titles.get(1).sendTimes() && f.tx.titles.get(1).sendSub());
        assertTrue(!f.tx.titles.get(2).sendTimes() && f.tx.titles.get(2).sendSub());
        assertTrue(!f.tx.titles.get(3).sendTimes() && !f.tx.titles.get(3).sendSub());
        assertTrue(f.tx.titles.get(4).sendTimes() && !f.tx.titles.get(4).sendSub());
    }

    @Test
    void idleActionBarSkipsUnchangedQuantizedValuesAndHidesWhenFull(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir, true);
        int manaSlot = f.snap.slots().resources().slotOf("mana");
        f.session.resourceValues()[manaSlot] = 50.0;

        f.tick();
        assertEquals(1, f.tx.actionBars.size());
        Component first = f.tx.actionBars.getFirst();

        // Rounding noise below 0.01 precision produces zero rebuild/send
        f.session.resourceValues()[manaSlot] = 50.001;
        f.clock.set(500L);
        f.tick();
        assertEquals(1, f.tx.actionBars.size());

        // Keep-alive reuses the exact cached Component instance
        f.clock.set(1900L);
        f.tick();
        assertEquals(2, f.tx.actionBars.size());
        assertSame(first, f.tx.actionBars.getLast());

        // Full resource renders once and suppresses packets after idleHideWhenFullAfterMs (3000ms)
        f.session.resourceValues()[manaSlot] = 100.0;
        f.clock.set(2200L);
        f.tick();
        assertEquals(3, f.tx.actionBars.size());

        f.clock.set(5200L);
        f.tick();
        f.clock.set(9000L);
        f.tick();
        assertEquals(3, f.tx.actionBars.size());
    }

    private record Fixture(
            AtomicLong clock,
            RecordingTransport tx,
            HudCompositor hud,
            UUID playerId,
            Player player,
            WeaveRegistrySnapshot snap,
            PlayerSession session,
            MessageBundle messages
    ) {
        void tick() {
            hud.tickPlayer(player, snap, session, messages);
        }
    }

    private static Fixture fixture(Path dir, boolean idleEnabled) throws IOException {
        write(dir, "disciplines/mining.yml", "id: mining\nname: Mining\nboss-bar-color: BLUE\n");
        write(dir, "resources.yml", "resources:\n  mana: { name: Mana, symbol: M, color: '<#38bdf8>', max: '100', regen: '0', regen-interval: 1s, start-full: true }\n");
        write(dir, "lang/en_US.yml", "hud:\n  idle-segment: '{color}{symbol} {cur}/{max}'\n  xp-gain: '{name} Lv.{level} +{gain} ({xp}/{req})'\n");
        WeaveRegistrySnapshot snap = new WeaveCompiler(new DefaultStrandRegistry()).compile(dir).snapshot();
        assertNotNull(snap);
        ConfigManager cm = ConfigManager.builder().format(YamlFormat.create()).build();
        MessageBundle messages = MessageBundle.builder(cm, dir.resolve("lang")).defaultLocale(Locale.US).load();
        UUID pid = UUID.randomUUID();
        Player player = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getUniqueId" -> pid;
                    case "locale" -> Locale.US;
                    case "isOnline" -> true;
                    case "equals" -> false;
                    case "hashCode" -> pid.hashCode();
                    default -> null;
                }
        );
        PlayerSession session = new PlayerSession(
                new ProfileState(pid, 1L), new EntityTagContainer(snap.slots().tags()));
        session.loadResourcesFromState(snap);
        AtomicLong clock = new AtomicLong(0L);
        RecordingTransport tx = new RecordingTransport();
        HudCompositor hud = new HudCompositor(clock::get, tx);
        hud.configure(idleEnabled, true, 60L, 3000L, BossBar.Overlay.NOTCHED_10, 200L, 1900L, 2500L, 250L, 200L);
        return new Fixture(clock, tx, hud, pid, player, snap, session, messages);
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }
}

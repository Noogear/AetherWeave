package com.aether.weave.plugin.loom;

import com.aether.config.paper.MessageBundle;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.profile.ProfileModels.LoadoutSpec;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.engine.runtime.CompiledPlayerWeave.BoundBehavior;
import com.aether.weave.engine.runtime.CostTransaction;
import com.aether.weave.plugin.runtime.TriggerDispatcher;
import com.aether.weave.plugin.runtime.WeavePlayerManager;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Simple, zero-conflict Casting Stance controller ({@code Shift+F -> 1..6} instant cast).
 *
 * <p>Intercepts {@link PlayerItemHeldEvent} in-place without ever swapping or mutating the player's
 * real inventory items (zero item loss / dupe risk). Supports 3 HUD display modes for seamless
 * vanilla and CustomNameplates coexistence: {@code ACTIONBAR}, {@code BOSSBAR}, and {@code EXTERNAL}.
 */
public final class CastingStanceManager implements Listener, AutoCloseable {

    public static final int MAX_SLOTS = 6;
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final long STANCE_KEEPALIVE_MS = 1500L;

    public enum StanceDisplayMode {
        ACTIONBAR,
        BOSSBAR,
        EXTERNAL;

        public static StanceDisplayMode parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return ACTIONBAR;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "BOSSBAR", "BOSS_BAR", "BAR" -> BOSSBAR;
                case "EXTERNAL", "PAPI", "CUSTOMNAMEPLATES", "NONE" -> EXTERNAL;
                default -> ACTIONBAR;
            };
        }
    }

    public record SlotView(
            int slot,
            @Nullable WeaveKey skillId,
            String plainName,
            String richName,
            boolean ready,
            double cooldownRemainingSec,
            int cooldownPercent
    ) {
        public static SlotView empty(int slot) {
            return new SlotView(slot, null, "", "", false, 0.0, 0);
        }
    }

    private record SlotState(
            int slot,
            @Nullable WeaveKey skillId,
            String richName,
            boolean ready,
            double cooldownRemainingSec,
            int cooldownPercent
    ) {
        static SlotState empty(int slot) {
            return new SlotState(slot, null, "", false, 0.0, 0);
        }
    }

    private record StanceSnapshot(int readyMask, long[] quantizedCooldowns, int selectedSlot, int layoutHash) {
        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof StanceSnapshot other)) return false;
            return readyMask == other.readyMask
                    && selectedSlot == other.selectedSlot
                    && layoutHash == other.layoutHash
                    && Arrays.equals(quantizedCooldowns, other.quantizedCooldowns);
        }

        @Override
        public int hashCode() {
            int h = Integer.hashCode(readyMask);
            h = 31 * h + Arrays.hashCode(quantizedCooldowns);
            h = 31 * h + selectedSlot;
            h = 31 * h + layoutHash;
            return h;
        }
    }

    private static final class StanceState {
        volatile boolean active;
        @Nullable BossBar bossBar;
        @Nullable StanceSnapshot lastSnapshot;
        long lastRenderAtMs = Long.MIN_VALUE;
    }

    private final WeavePlayerManager players;
    private final TriggerDispatcher dispatcher;
    private final HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private final ConcurrentHashMap<UUID, StanceState> states = new ConcurrentHashMap<>();
    private volatile StanceDisplayMode displayMode = StanceDisplayMode.ACTIONBAR;

    public CastingStanceManager(
            WeavePlayerManager players,
            TriggerDispatcher dispatcher,
            HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.players = players;
        this.dispatcher = dispatcher;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    public void setDisplayMode(StanceDisplayMode mode) {
        this.displayMode = mode != null ? mode : StanceDisplayMode.ACTIONBAR;
    }

    public StanceDisplayMode displayMode() {
        return displayMode;
    }

    public boolean isInStance(UUID playerId) {
        StanceState st = states.get(playerId);
        return st != null && st.active;
    }

    public boolean toggleStance(Player player) {
        if (isInStance(player.getUniqueId())) {
            exitStance(player, true);
            return false;
        }
        return enterStance(player);
    }

    public boolean enterStance(Player player) {
        WeavePlayerManager.Session session = players.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null || session.compiled() == null) return false;
        List<SlotState> slots = resolveSlotStates(session, snap);
        boolean hasAny = slots.stream().anyMatch(sv -> sv.skillId() != null);
        if (!hasAny) {
            MessageBundle msgs = messagesSupplier.get();
            if (msgs != null) {
                hud.pushActionBar(player, "stance_empty", HudCompositor.Priority.HINT,
                        WeaveTextHelper.renderForPlayer(msgs, player, msgs.raw(player.locale(), "stance.empty")), 2000L);
            }
            return false;
        }
        StanceState st = states.computeIfAbsent(player.getUniqueId(), _ -> new StanceState());
        st.active = true;
        player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.35f);
        renderBar(player, st, slots, true);
        return true;
    }

    public void exitStance(Player player, boolean playSound) {
        StanceState st = states.get(player.getUniqueId());
        if (st == null || !st.active) return;
        st.active = false;
        st.lastSnapshot = null;
        st.lastRenderAtMs = Long.MIN_VALUE;
        if (st.bossBar != null) {
            player.hideBossBar(st.bossBar);
            st.bossBar = null;
        }
        hud.clearChannel(player, "stance");
        if (playSound && player.isOnline()) {
            player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_BREAK, 0.5f, 1.15f);
        }
    }

    /** Refreshes active stance bar (invoked on player pulse tick so cooldown timers tick live). */
    public void tickPlayer(Player player, WeavePlayerManager.Session session, WeaveRegistrySnapshot snap) {
        StanceState st = states.get(player.getUniqueId());
        if (st == null || !st.active) return;
        if (displayMode == StanceDisplayMode.EXTERNAL) return;
        renderBar(player, st, resolveSlotStates(session, snap), false);
    }

    /** Casts a 1-based stance slot (1..6) directly for {@code player}. */
    public boolean castSlot(Player player, int slot) {
        if (slot < 1 || slot > MAX_SLOTS) return false;
        WeavePlayerManager.Session session = players.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null || session.compiled() == null) return false;
        List<SlotState> slots = resolveSlotStates(session, snap);
        SlotState sv = slots.get(slot - 1);
        if (sv.skillId() == null) return false;
        BoundBehavior bound = session.compiled().primaryActiveBehavior(sv.skillId());
        if (bound == null) return false;
        dispatcher.dispatchBoundSlot(player, session, bound);
        return true;
    }

    /** Resolves slots 1..6: explicit Loadout bindings first, then auto-populated active Loom Forms. */
    public List<SlotView> resolveSlots(WeavePlayerManager.Session session, WeaveRegistrySnapshot snap) {
        List<SlotState> states = resolveSlotStates(session, snap);
        List<SlotView> views = new ArrayList<>(MAX_SLOTS);
        for (SlotState sv : states) {
            String plain = sv.skillId() == null || sv.ready() ? "" : WeaveTextHelper.stripTags(sv.richName());
            views.add(new SlotView(sv.slot(), sv.skillId(), plain, sv.richName(), sv.ready(),
                    sv.cooldownRemainingSec(), sv.cooldownPercent()));
        }
        return views;
    }

    private List<SlotState> resolveSlotStates(WeavePlayerManager.Session session, WeaveRegistrySnapshot snap) {
        CompiledPlayerWeave compiled = session.compiled();
        if (compiled == null) {
            List<SlotState> empty = new ArrayList<>(MAX_SLOTS);
            for (int i = 1; i <= MAX_SLOTS; i++) empty.add(SlotState.empty(i));
            return empty;
        }
        LoadoutSpec active = session.state().loadouts().get(session.state().activeLoadout());
        WeaveKey[] chosen = new WeaveKey[MAX_SLOTS];
        Set<WeaveKey> used = new LinkedHashSet<>();

        // 1. Honor explicit slot bindings if still active & compiled
        if (active != null && !active.slotBindings().isEmpty()) {
            for (int i = 1; i <= MAX_SLOTS; i++) {
                WeaveKey boundId = active.slotBindings().get(String.valueOf(i));
                if (boundId != null && compiled.primaryActiveBehavior(boundId) != null && used.add(boundId)) {
                    chosen[i - 1] = boundId;
                }
            }
        }
        // 2. Auto-fill remaining empty slots with active skills from the Loom Board / active map
        List<WeaveKey> candidates = new ArrayList<>();
        if (compiled.compiledBoard() != null) {
            for (var rf : compiled.compiledBoard().formsByPos().values()) {
                WeaveKey sid = rf.skill().id();
                if (!used.contains(sid) && compiled.primaryActiveBehavior(sid) != null) {
                    candidates.add(sid);
                }
            }
        } else {
            for (WeaveKey sid : compiled.activeLevels().keySet()) {
                if (!used.contains(sid) && compiled.primaryActiveBehavior(sid) != null) {
                    candidates.add(sid);
                }
            }
        }
        int cIdx = 0;
        for (int i = 0; i < MAX_SLOTS && cIdx < candidates.size(); i++) {
            if (chosen[i] == null) {
                chosen[i] = candidates.get(cIdx++);
            }
        }

        long now = System.currentTimeMillis();
        CostTransaction.ChargeCooldownStore cds = session.state().cooldowns();
        List<SlotState> states = new ArrayList<>(MAX_SLOTS);
        for (int i = 0; i < MAX_SLOTS; i++) {
            WeaveKey sid = chosen[i];
            if (sid == null) {
                states.add(SlotState.empty(i + 1));
                continue;
            }
            SkillDefinition sd = snap.skill(sid);
            BoundBehavior bb = compiled.primaryActiveBehavior(sid);
            if (sd == null || bb == null) {
                states.add(SlotState.empty(i + 1));
                continue;
            }
            long cdMs = bb.cooldownTicks().isConstant() ? Math.round(bb.cooldownTicks().constantValue() * 50.0) : 0L;
            String cdKey = bb.spec().cooldown().group() != null ? "grp:" + bb.spec().cooldown().group()
                    : sid + "#" + bb.spec().id();
            long remMs = cdMs > 0L ? cds.remainingMs(cdKey, bb.charges(), cdMs, now) : 0L;
            boolean ready = remMs <= 0L;
            double remSec = remMs / 1000.0;
            int pct = (cdMs > 0L && remMs > 0L) ? (int) Math.min(100, Math.round((remMs * 100.0) / cdMs)) : 0;
            states.add(new SlotState(i + 1, sid, sd.display().name(), ready, remSec, pct));
        }
        return states;
    }

    private static StanceSnapshot snapshotOf(List<SlotState> states, Player player) {
        int readyMask = 0;
        long[] quantizedCooldowns = new long[MAX_SLOTS];
        int layoutHash = 1;
        for (SlotState sv : states) {
            int idx = sv.slot() - 1;
            if (idx < 0 || idx >= MAX_SLOTS) continue;
            if (sv.skillId() == null) continue;
            if (sv.ready()) {
                readyMask |= 1 << idx;
            } else {
                quantizedCooldowns[idx] = Math.max(1L, Math.round(sv.cooldownRemainingSec() * 10.0));
            }
            layoutHash = 31 * layoutHash + sv.skillId().hashCode();
            layoutHash = 31 * layoutHash + sv.richName().hashCode();
        }
        var inv = player.getInventory();
        int selectedSlot = inv != null ? inv.getHeldItemSlot() : -1;
        return new StanceSnapshot(readyMask, quantizedCooldowns, selectedSlot, layoutHash);
    }

    private void renderBar(Player player, StanceState st, List<SlotState> slots, boolean force) {
        StanceDisplayMode mode = this.displayMode;
        if (mode == StanceDisplayMode.EXTERNAL) return;

        long now = System.currentTimeMillis();
        StanceSnapshot snapshot = snapshotOf(slots, player);
        if (!force
                && snapshot.equals(st.lastSnapshot)
                && st.lastRenderAtMs != Long.MIN_VALUE
                && (now - st.lastRenderAtMs) < STANCE_KEEPALIVE_MS) {
            return;
        }

        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs != null ? msgs.resolveLocale(player) : Locale.SIMPLIFIED_CHINESE;
        String prefix = langOr(msgs, loc, "stance.bar-prefix", "<#c084fc>[✦ Cast]</#c084fc> ");
        String sep = langOr(msgs, loc, "stance.bar-separator", " <#475569>|</#475569> ");
        String readyTpl = langOr(msgs, loc, "stance.slot-ready", "<#fbbf24>[{slot}]</#fbbf24>{name}");
        String cdTpl = langOr(msgs, loc, "stance.slot-cooldown", "<#64748b>[{slot}]{name} {seconds}s</#64748b>");

        StringBuilder sb = new StringBuilder(prefix);
        boolean first = true;
        for (SlotState sv : slots) {
            if (sv.skillId() == null) continue;
            if (!first) sb.append(sep);
            first = false;
            if (sv.ready()) {
                sb.append(readyTpl.replace("{slot}", String.valueOf(sv.slot())).replace("{name}", sv.richName()));
            } else {
                sb.append(cdTpl.replace("{slot}", String.valueOf(sv.slot()))
                        .replace("{name}", WeaveTextHelper.stripTags(sv.richName()))
                        .replace("{seconds}", String.format(Locale.ROOT, "%.1f", sv.cooldownRemainingSec())));
            }
        }
        Component rendered = MM.deserialize(sb.toString());
        st.lastSnapshot = snapshot;
        st.lastRenderAtMs = now;
        if (mode == StanceDisplayMode.BOSSBAR) {
            if (st.bossBar == null) {
                st.bossBar = BossBar.bossBar(rendered, 1.0f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
                player.showBossBar(st.bossBar);
            } else {
                st.bossBar.name(rendered);
            }
        } else {
            if (st.bossBar != null) {
                player.hideBossBar(st.bossBar);
                st.bossBar = null;
            }
            hud.pushActionBar(player, "stance", HudCompositor.Priority.TIMER, rendered, 2400L);
        }
    }

    private static String langOr(@Nullable MessageBundle msgs, Locale loc, String key, String fallback) {
        if (msgs == null) return fallback;
        String raw = msgs.raw(loc, key);
        return (raw != null && !raw.isBlank()) ? raw : fallback;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHand(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        if (!player.isSneaking()) return;
        WeavePlayerManager.Session session = players.session(player.getUniqueId());
        if (session == null || !session.state().stancePrefs().toggleOnShiftSwap()) return;
        if (isInStance(player.getUniqueId())) {
            event.setCancelled(true);
            exitStance(player, true);
            return;
        }
        // Only intercept Shift+F to enter stance when the player has active weave spells ready
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || session.compiled() == null) return;
        boolean hasSpells = resolveSlotStates(session, snap).stream().anyMatch(sv -> sv.skillId() != null);
        if (hasSpells) {
            event.setCancelled(true);
            enterStance(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemHeld(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        StanceState st = states.get(player.getUniqueId());
        if (st == null || !st.active) return;
        int targetSlot = event.getNewSlot();
        if (targetSlot < 0 || targetSlot >= MAX_SLOTS) return;
        event.setCancelled(true);
        boolean castOk = castSlot(player, targetSlot + 1);
        WeavePlayerManager.Session session = players.session(player.getUniqueId());
        if (castOk && session != null && session.state().stancePrefs().autoExitAfterCast()) {
            exitStance(player, false);
            return;
        }
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session != null && snap != null) {
            renderBar(player, st, resolveSlotStates(session, snap), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player p) {
            exitStance(p, false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        exitStance(event.getEntity(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        StanceState removed = states.remove(event.getPlayer().getUniqueId());
        if (removed != null && removed.bossBar != null) {
            event.getPlayer().hideBossBar(removed.bossBar);
        }
    }

    @Override
    public void close() {
        states.clear();
    }
}

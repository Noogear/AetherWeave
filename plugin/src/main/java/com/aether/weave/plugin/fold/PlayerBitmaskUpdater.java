package com.aether.weave.plugin.fold;

import com.aether.weave.api.fold.PredicateNode.BitmaskFact;
import com.aether.weave.api.fold.registry.FoldBitmaskFact;
import com.aether.weave.api.fold.registry.FoldExec.BitmaskEvaluator;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.BitmaskRegistry;
import com.aether.weave.engine.fold.FoldViewModels.ReactiveAuraEntry;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.destroystokyo.paper.event.player.PlayerArmorChangeEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Incremental T2 player bitmask maintainer iterating pre-compiled open {@link BitmaskEvaluator}s
 * with zero switch statements, notifying {@link AuraDirtySink} on bit transitions.
 */
public final class PlayerBitmaskUpdater implements Listener {

    private record CompiledBit(
            int wordIndex,
            long bitMask,
            String factId,
            BitmaskEvaluator evaluator
    ) {}

    private static final CompiledBit[] EMPTY_BITS = new CompiledBit[0];

    private final PlayerSessionStore sessions;
    private final FoldRegistry foldRegistry;
    private final AuraDirtySink auraDirtySink;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<PaperFoldCompileSupport> compileSupportSupplier;

    private volatile long compiledGeneration = -1L;
    private volatile int wordCount = 0;
    private volatile CompiledBit[] handBits = EMPTY_BITS;
    private volatile CompiledBit[] armorBits = EMPTY_BITS;
    private volatile CompiledBit[] worldBits = EMPTY_BITS;
    private volatile CompiledBit[] stanceBits = EMPTY_BITS;
    private volatile CompiledBit[] envBits = EMPTY_BITS;

    public PlayerBitmaskUpdater(
            PlayerSessionStore sessions,
            FoldRegistry foldRegistry,
            AuraDirtySink auraDirtySink,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<PaperFoldCompileSupport> compileSupportSupplier
    ) {
        this.sessions = sessions;
        this.foldRegistry = foldRegistry;
        this.auraDirtySink = auraDirtySink;
        this.snapshotSupplier = snapshotSupplier;
        this.compileSupportSupplier = compileSupportSupplier;
    }

    /** Compiles all {@link BitmaskFact} entries for the current snapshot into grouped evaluators. */
    public void recompile(WeaveRegistrySnapshot snapshot, PaperFoldCompileSupport support) {
        BitmaskRegistry reg = snapshot.slots().bitmasks();
        List<CompiledBit> hand = new ArrayList<>();
        List<CompiledBit> armor = new ArrayList<>();
        List<CompiledBit> world = new ArrayList<>();
        List<CompiledBit> stance = new ArrayList<>();
        List<CompiledBit> env = new ArrayList<>();

        for (int i = 0; i < reg.bitCount(); i++) {
            BitmaskFact f = reg.factAt(i);
            FoldBitmaskFact fact = foldRegistry.bitmaskFact(f.kind());
            if (fact == null) continue;
            BitmaskEvaluator eval = fact.evaluatorCompiler().compile(f.arg(), support);
            CompiledBit cb = new CompiledBit(BitmaskRegistry.wordOf(i), BitmaskRegistry.maskOf(i), fact.id(), eval);
            switch (fact.channel()) {
                case HAND -> hand.add(cb);
                case ARMOR -> armor.add(cb);
                case WORLD -> world.add(cb);
                case STANCE -> stance.add(cb);
                case ENV -> env.add(cb);
            }
        }
        this.wordCount = reg.wordCount();
        this.handBits = hand.toArray(CompiledBit[]::new);
        this.armorBits = armor.toArray(CompiledBit[]::new);
        this.worldBits = world.toArray(CompiledBit[]::new);
        this.stanceBits = stance.toArray(CompiledBit[]::new);
        this.envBits = env.toArray(CompiledBit[]::new);
        this.compiledGeneration = snapshot.generation();
    }

    public void refreshAll(Player player, PlayerSession session) {
        ensureCompiled();
        long[] words = session.ensureBitmaskWords(wordCount);
        if (words.length == 0) return;
        boolean changed = false;
        changed |= evalGroup(player, words, handBits, null, null);
        changed |= evalGroup(player, words, armorBits, null, null);
        changed |= evalGroup(player, words, worldBits, null, null);
        changed |= evalGroup(player, words, stanceBits, null, null);
        changed |= evalGroup(player, words, envBits, null, null);
        if (changed) auraDirtySink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_BITMASK);
    }

    public void syncEnvironmentalBits(Player player, PlayerSession session) {
        if (wordCount == 0 || (envBits.length == 0 && worldBits.length == 0)) return;
        long[] words = session.ensureBitmaskWords(wordCount);
        boolean changed = false;
        if (envBits.length > 0) changed |= evalGroup(player, words, envBits, null, null);
        if (worldBits.length > 0) changed |= evalGroup(player, words, worldBits, null, null);
        if (changed) auraDirtySink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_BITMASK);
    }

    private void ensureCompiled() {
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap != null && snap.generation() != compiledGeneration) {
            PaperFoldCompileSupport sup = compileSupportSupplier.get();
            if (sup != null) recompile(snap, sup);
        }
    }

    private static boolean evalGroup(
            Player player, long[] words, CompiledBit[] group,
            @Nullable ItemStack mainOverride, @Nullable ItemStack offOverride
    ) {
        if (group.length == 0) return false;
        boolean changed = false;
        for (CompiledBit cb : group) {
            if (cb.wordIndex >= words.length) continue;
            boolean val = cb.evaluator.evaluate(player, mainOverride, offOverride);
            long oldWord = words[cb.wordIndex];
            long nextWord = val ? (oldWord | cb.bitMask) : (oldWord & ~cb.bitMask);
            if (nextWord != oldWord) {
                words[cb.wordIndex] = nextWord;
                changed = true;
            }
        }
        return changed;
    }

    private void updateGroup(Player player, CompiledBit[] group, @Nullable ItemStack mainOverride, @Nullable ItemStack offOverride) {
        if (group.length == 0 || wordCount == 0) return;
        PlayerSession session = sessions.session(player.getUniqueId());
        if (session == null) return;
        long[] words = session.ensureBitmaskWords(wordCount);
        if (evalGroup(player, words, group, mainOverride, offOverride)) {
            auraDirtySink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_BITMASK);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemHeld(PlayerItemHeldEvent event) {
        ItemStack nextMain = event.getPlayer().getInventory().getItem(event.getNewSlot());
        updateGroup(event.getPlayer(), handBits, nextMain != null ? nextMain : ItemStack.empty(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwapHand(PlayerSwapHandItemsEvent event) {
        updateGroup(event.getPlayer(), handBits, event.getMainHandItem(), event.getOffHandItem());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onArmorChange(PlayerArmorChangeEvent event) {
        updateGroup(event.getPlayer(), armorBits, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player p && (handBits.length > 0 || armorBits.length > 0)) {
            updateGroup(p, handBits, null, null);
            updateGroup(p, armorBits, null, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player p && handBits.length > 0) {
            updateGroup(p, handBits, null, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemDrop(PlayerDropItemEvent event) {
        updateGroup(event.getPlayer(), handBits, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player p) updateGroup(p, handBits, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        updateGroup(event.getPlayer(), worldBits, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSneak(PlayerToggleSneakEvent event) {
        updateStanceFlag(event.getPlayer(), "sneaking", event.isSneaking());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSprint(PlayerToggleSprintEvent event) {
        updateStanceFlag(event.getPlayer(), "sprinting", event.isSprinting());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFlight(PlayerToggleFlightEvent event) {
        updateStanceFlag(event.getPlayer(), "flying", event.isFlying());
    }

    private void updateStanceFlag(Player player, String factId, boolean value) {
        if (stanceBits.length == 0 || wordCount == 0) return;
        PlayerSession session = sessions.session(player.getUniqueId());
        if (session == null) return;
        long[] words = session.ensureBitmaskWords(wordCount);
        boolean changed = false;
        for (CompiledBit cb : stanceBits) {
            if (!cb.factId.equals(factId) || cb.wordIndex >= words.length) continue;
            long oldWord = words[cb.wordIndex];
            long nextWord = value ? (oldWord | cb.bitMask) : (oldWord & ~cb.bitMask);
            if (nextWord != oldWord) { words[cb.wordIndex] = nextWord; changed = true; }
        }
        if (changed) auraDirtySink.onChannelDirty(player, session, ReactiveAuraEntry.CHANNEL_BITMASK);
    }
}

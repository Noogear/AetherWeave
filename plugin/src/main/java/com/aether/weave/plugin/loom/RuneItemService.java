package com.aether.weave.plugin.loom;

import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.LoomModels;
import com.aether.weave.api.model.LoomModels.*;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.aether.weave.engine.runtime.ProfileState;
import com.aether.weave.plugin.player.PlayerSession;
import com.aether.weave.plugin.player.PlayerSessionStore;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Physical tradable Rune / Conduit / Aether Dust item service with CraftEngine-first item building
 * ({@link CustomItemRegistry}) and right-click absorption into virtual catalog progression (Lv.1..Lv.5).
 */
public final class RuneItemService implements Listener {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final NamespacedKey keyTileKind;
    private final NamespacedKey keyTileId;
    private final NamespacedKey keyDustAmount;
    private final PlayerSessionStore players;
    private final HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private volatile @Nullable String dustCustomItemId;

    public RuneItemService(
            Plugin plugin,
            PlayerSessionStore players,
            HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<MessageBundle> messagesSupplier
    ) {
        this.keyTileKind = new NamespacedKey(plugin, "tile_kind");
        this.keyTileId = new NamespacedKey(plugin, "tile_id");
        this.keyDustAmount = new NamespacedKey(plugin, "dust_amount");
        this.players = players;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.messagesSupplier = messagesSupplier;
    }

    public void setDustCustomItemId(@Nullable String customItemId) {
        this.dustCustomItemId = customItemId;
    }

    /** Builds a physical tradable Rune or Conduit ItemStack (CraftEngine-first via AetherLib). */
    public @Nullable ItemStack createRecipeOutput(WeaveRegistrySnapshot snapshot, RuneRecipeSpec recipe, int amount) {
        if (recipe.resultKind() != RecipeKind.ITEM) return createTileItem(snapshot, recipe.resultId(), amount);
        if (recipe.itemSpec() == null) return null;
        ItemStack output = tryBuildAny(recipe.itemSpec());
        if (output == null || output.getType().isAir() || amount > output.getMaxStackSize()) return null;
        output.setAmount(amount);
        return output;
    }

    public @Nullable ItemStack createTileItem(WeaveRegistrySnapshot snap, WeaveKey tileId, int amount) {
        FoldModule aug = snap.rune(tileId);
        if (aug != null && aug.asRune() != null) return createRuneItem(aug, amount);
        FoldModule con = snap.conduit(tileId);
        if (con != null && con.asConduit() != null) return createConduitItem(con, amount);
        return null;
    }

    public ItemStack createRuneItem(FoldModule aug, int amount) {
        AttachmentSpec.Rune spec = aug.asRune();
        RuneRarity rarity = spec != null ? spec.rarity() : RuneRarity.COMMON;
        RuneTopology topology = spec != null ? spec.topology() : RuneTopology.CROSS;
        int loadCost = spec != null ? spec.loadCost() : 1;
        String itemId = spec != null ? spec.itemId() : null;
        ItemStack stack = resolveBaseItem(itemId, aug.baseDisplay().icon(), rarity.defaultMaterial());
        stack.setAmount(Math.max(1, Math.min(64, amount)));
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs != null ? msgs.defaultLocale() : Locale.SIMPLIFIED_CHINESE;
            String rarityLabel = rarityLabel(msgs, loc, rarity);
            String topoLabel = topologyLabel(msgs, loc, topology);
            meta.displayName(noItalic(MM.deserialize(rarity.colorTag() + "✦ " + aug.baseDisplay().name())));
            List<Component> lore = new ArrayList<>();
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.item-meta",
                    "<#94a3b8>Rarity:</#94a3b8> {rarity} <#475569>|</#475569> <#94a3b8>Pattern:</#94a3b8> <#38bdf8>{topology}</#38bdf8> <#475569>|</#475569> <#94a3b8>Load:</#94a3b8> <#fbbf24>{load}</#fbbf24>")
                    .replace("{rarity}", rarityLabel)
                    .replace("{topology}", topoLabel)
                    .replace("{load}", String.valueOf(loadCost)))));
            for (String line : aug.baseDisplay().effectiveLore(true)) {
                lore.add(noItalic(MM.deserialize("<#e2e8f0>" + line + "</#e2e8f0>")));
            }
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.item-diagram-header", "<#64748b>Coverage (◈Rune ▣Reach):</#64748b>"))));
            for (String rowLine : renderTopologyDiagram(topology, false)) {
                lore.add(noItalic(MM.deserialize("  " + rowLine)));
            }
            lore.add(Component.empty());
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.item-hint-1", "<#4ade80>▶ Right-click to absorb</#4ade80>"))));
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.item-hint-2", "<#64748b>Max rank converts to Loom Dust · Tradable</#64748b>"))));
            meta.lore(lore);
            if (rarity.ordinal() >= RuneRarity.RARE.ordinal()) {
                meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            }
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            pdc.set(keyTileKind, PersistentDataType.STRING, TileKind.RUNE.name());
            pdc.set(keyTileId, PersistentDataType.STRING, aug.id().asString());
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public ItemStack createConduitItem(FoldModule con, int amount) {
        AttachmentSpec.Conduit spec = con.asConduit();
        RuneRarity rarity = spec != null ? spec.rarity() : RuneRarity.RARE;
        int loadCost = spec != null ? spec.loadCost() : 2;
        String itemId = spec != null ? spec.itemId() : null;
        ItemStack stack = resolveBaseItem(itemId, con.baseDisplay().icon(), rarity.defaultMaterial());
        stack.setAmount(Math.max(1, Math.min(64, amount)));
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs != null ? msgs.defaultLocale() : Locale.SIMPLIFIED_CHINESE;
            meta.displayName(noItalic(MM.deserialize(rarity.colorTag() + "⇄ " + con.baseDisplay().name())));
            List<Component> lore = new ArrayList<>();
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.conduit-meta",
                    "<#94a3b8>Type:</#94a3b8> <#f59e0b>Conduit</#f59e0b> <#475569>|</#475569> <#94a3b8>Rarity:</#94a3b8> {rarity} <#475569>|</#475569> <#94a3b8>Load:</#94a3b8> <#fbbf24>{load}</#fbbf24>")
                    .replace("{rarity}", rarityLabel(msgs, loc, rarity))
                    .replace("{load}", String.valueOf(loadCost)))));
            for (String line : con.baseDisplay().effectiveLore(true)) {
                lore.add(noItalic(MM.deserialize("<#e2e8f0>" + line + "</#e2e8f0>")));
            }
            lore.add(Component.empty());
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.conduit-hint-1", "<#4ade80>▶ Right-click to absorb</#4ade80>"))));
            lore.add(noItalic(MM.deserialize(langOr(msgs, loc, "rune.conduit-hint-2", "<#64748b>Duplicate copies boost proc rate · Tradable</#64748b>"))));
            meta.lore(lore);
            meta.addEnchant(Enchantment.UNBREAKING, 1, true);
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            pdc.set(keyTileKind, PersistentDataType.STRING, TileKind.CONDUIT.name());
            pdc.set(keyTileId, PersistentDataType.STRING, con.id().asString());
            stack.setItemMeta(meta);
        }
        return stack;
    }

    /** Creates tradable physical Aether Loom Dust usable in Rune Forge & AetherShop. */
    public ItemStack createDustItem(int amount) {
        ItemStack stack = resolveBaseItem(dustCustomItemId, "GLOWSTONE_DUST", "GLOWSTONE_DUST");
        stack.setAmount(Math.max(1, Math.min(64, amount)));
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs != null ? msgs.defaultLocale() : Locale.SIMPLIFIED_CHINESE;
            meta.displayName(noItalic(MM.deserialize(langOr(msgs, loc, "rune.dust-name", "<gradient:#38bdf8:#c084fc>✦ Aether Loom Dust</gradient>"))));
            meta.lore(List.of(
                    noItalic(MM.deserialize(langOr(msgs, loc, "rune.dust-lore-1", "<#e2e8f0>Condensed aether threads for forging Runes</#e2e8f0>"))),
                    noItalic(MM.deserialize(langOr(msgs, loc, "rune.dust-lore-2", "<#4ade80>▶ Right-click to store in Dust Bank</#4ade80>")))
            ));
            meta.addEnchant(Enchantment.UNBREAKING, 1, true);
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            meta.getPersistentDataContainer().set(keyDustAmount, PersistentDataType.INTEGER, 1);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public boolean isWeaveItem(@Nullable ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) return false;
        PersistentDataContainer pdc = stack.getItemMeta().getPersistentDataContainer();
        return pdc.has(keyTileId, PersistentDataType.STRING) || pdc.has(keyDustAmount, PersistentDataType.INTEGER);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onRightClickItem(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action act = event.getAction();
        if (act != Action.RIGHT_CLICK_AIR && act != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack item = event.getItem();
        if (!isWeaveItem(item)) return;

        Player player = event.getPlayer();
        PlayerSession session = players.session(player.getUniqueId());
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (session == null || snap == null) return;

        event.setCancelled(true);
        PersistentDataContainer pdc = item.getItemMeta().getPersistentDataContainer();

        // 1. Dust absorption
        Integer dustUnit = pdc.get(keyDustAmount, PersistentDataType.INTEGER);
        if (dustUnit != null && dustUnit > 0) {
            int consume = player.isSneaking() ? item.getAmount() : 1;
            int totalDust = consume * dustUnit;
            consumeHand(player, item, consume);
            session.state().addLoomDust(totalDust);
            players.markDirtyAndRefresh(player.getUniqueId(), ProfileState.DIRTY_PLAYER);
            MessageBundle msgs = messagesSupplier.get();
            Locale loc = msgs != null ? msgs.resolveLocale(player) : Locale.SIMPLIFIED_CHINESE;
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
            hud.pushActionBar(player, "rune_absorb", HudCompositor.Priority.ALERT,
                    MM.deserialize(langOr(msgs, loc, "rune.absorb-dust", "<#38bdf8>✦ +{amount} Loom Dust ({total})</#38bdf8>")
                            .replace("{amount}", String.valueOf(totalDust))
                            .replace("{total}", String.valueOf(session.state().loomDust()))), 2200L);
            return;
        }

        // 2. Rune or Conduit absorption (with duplicate Rank-Up Lv.1 -> Lv.5 + overflow dust)
        String rawId = pdc.get(keyTileId, PersistentDataType.STRING);
        String rawKind = pdc.get(keyTileKind, PersistentDataType.STRING);
        if (rawId == null) return;
        TileKind kind = TileKind.parse(rawKind);
        WeaveKey key = WeaveKey.tryParse(rawId, kind == TileKind.CONDUIT ? "conduit" : "augment");
        if (key == null) return;

        RuneRarity rarity;
        String displayName;
        if (kind == TileKind.CONDUIT) {
            FoldModule con = snap.conduit(key);
            if (con == null || con.asConduit() == null) return;
            rarity = con.asConduit().rarity();
            displayName = con.baseDisplay().name();
        } else {
            FoldModule aug = snap.rune(key);
            if (aug == null || aug.asRune() == null) return;
            rarity = aug.asRune().rarity();
            displayName = aug.baseDisplay().name();
        }

        int consume = player.isSneaking() ? item.getAmount() : 1;
        consumeHand(player, item, consume);
        AbsorbOutcome out = LearningTransactionEngine.absorbRuneCopies(
                session.state(), key, rarity, consume, System.currentTimeMillis());
        int dirty = ProfileState.DIRTY_AUGMENTS | (out.gainedDust() > 0 ? ProfileState.DIRTY_PLAYER : 0);
        players.markDirtyAndRefresh(player.getUniqueId(), dirty);
        if (out.rankUps() > 0) {
            players.rebuildPlayer(player, session, snap, false);
        }

        MessageBundle msgs = messagesSupplier.get();
        Locale loc = msgs != null ? msgs.resolveLocale(player) : Locale.SIMPLIFIED_CHINESE;
        if (out.newlyUnlocked()) {
            player.playSound(player.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.7f, 1.25f);
            hud.pushActionBar(player, "rune_absorb", HudCompositor.Priority.ALERT,
                    MM.deserialize(langOr(msgs, loc, "rune.absorb-unlock", "<#4ade80>✦ Unlocked:</#4ade80> {name} <#fbbf24>Lv.{rank}</#fbbf24>")
                            .replace("{name}", displayName)
                            .replace("{rank}", String.valueOf(out.updated().rank()))), 2800L);
        } else if (out.rankUps() > 0) {
            player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.3f);
            String dustNote = out.gainedDust() > 0
                    ? langOr(msgs, loc, "rune.absorb-dust-overflow", " <#38bdf8>(+{dust} Dust)</#38bdf8>")
                            .replace("{dust}", String.valueOf(out.gainedDust()))
                    : "";
            hud.pushActionBar(player, "rune_absorb", HudCompositor.Priority.ALERT,
                    MM.deserialize(langOr(msgs, loc, "rune.absorb-rankup", "<#fbbf24>⬆ Rank Up!</#fbbf24> {name} <#4ade80>→ Lv.{rank}</#4ade80>{dust_note}")
                            .replace("{name}", displayName)
                            .replace("{rank}", String.valueOf(out.updated().rank()))
                            .replace("{dust_note}", dustNote)), 3000L);
        } else if (out.gainedDust() > 0) {
            player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.4f);
            hud.pushActionBar(player, "rune_absorb", HudCompositor.Priority.ALERT,
                    MM.deserialize(langOr(msgs, loc, "rune.absorb-max-dust", "{name} <#94a3b8>max rank → </#94a3b8><#38bdf8>+{dust} Dust</#38bdf8>")
                            .replace("{name}", displayName)
                            .replace("{dust}", String.valueOf(out.gainedDust()))), 2500L);
        } else {
            int nextNeed = rarity.copiesForNextRank(out.updated().rank());
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
            hud.pushActionBar(player, "rune_absorb", HudCompositor.Priority.ALERT,
                    MM.deserialize(langOr(msgs, loc, "rune.absorb-progress", "<#38bdf8>✦ Progress +</#38bdf8><white>{delta}</white> {name} <#94a3b8>({copies}/{need})</#94a3b8>")
                            .replace("{delta}", String.valueOf(consume))
                            .replace("{name}", displayName)
                            .replace("{copies}", String.valueOf(out.updated().copies()))
                            .replace("{need}", String.valueOf(nextNeed))), 2400L);
        }
    }

    private static void consumeHand(Player player, ItemStack hand, int count) {
        int left = hand.getAmount() - count;
        if (left <= 0) {
            player.getInventory().setItemInMainHand(null);
        } else {
            hand.setAmount(left);
        }
    }

    private static ItemStack resolveBaseItem(@Nullable String customItemId, @Nullable String iconSpec, String fallbackMaterial) {
        if (customItemId != null && !customItemId.isBlank()) {
            ItemStack built = tryBuildAny(customItemId);
            if (built != null) return built;
        }
        if (iconSpec != null && !iconSpec.isBlank()) {
            ItemStack built = tryBuildAny(iconSpec);
            if (built != null) return built;
        }
        Material mat = Material.matchMaterial(fallbackMaterial);
        return new ItemStack(mat != null ? mat : Material.AMETHYST_SHARD);
    }

    private static @Nullable ItemStack tryBuildAny(String spec) {
        if (CustomItemRegistry.hasPrefix(spec)) {
            ItemStack custom = CustomItemRegistry.build(spec);
            if (custom != null && !custom.getType().isAir()) return custom;
        }
        Material mat = Material.matchMaterial(spec.trim().toUpperCase(Locale.ROOT));
        return mat != null && mat.isItem() ? new ItemStack(mat) : null;
    }

    private static Component noItalic(Component c) {
        return c.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    public static String rarityLabel(@Nullable MessageBundle msgs, Locale loc, RuneRarity rarity) {
        String key = "rune.rarity." + rarity.name().toLowerCase(Locale.ROOT);
        String fallback = switch (rarity) {
            case COMMON -> "<white>Common</white>";
            case UNCOMMON -> "<green>Uncommon</green>";
            case RARE -> "<aqua>Rare</aqua>";
            case EPIC -> "<light_purple>Epic</light_purple>";
            case MASTERWORK -> "<gradient:#f59e0b:#e879f9>Masterwork</gradient>";
        };
        return langOr(msgs, loc, key, fallback);
    }

    public static String topologyLabel(@Nullable MessageBundle msgs, Locale loc, RuneTopology topology) {
        String key = "rune.topology." + topology.name().toLowerCase(Locale.ROOT);
        String fallback = switch (topology) {
            case CROSS -> "Cross";
            case DIAGONAL -> "Diagonal";
            case ROW -> "Row";
            case COLUMN -> "Column";
            case RADIAL -> "Radial";
            case LINE_2 -> "Line-2";
        };
        return langOr(msgs, loc, key, fallback);
    }

    private static String langOr(@Nullable MessageBundle msgs, Locale loc, String key, String fallback) {
        if (msgs == null) return fallback;
        String raw = msgs.raw(loc, key);
        return (raw != null && !raw.isBlank()) ? raw : fallback;
    }

    /**
     * Renders a compact 5x5 MiniMessage Unicode diagram illustrating a Rune's spatial topology
     * centered at {@code (2, 3)} (the exact center of the 5x7 Loom grid), optionally with HUB {@code +1} reach.
     */
    public static List<String> renderTopologyDiagram(RuneTopology topology, boolean hubExtended) {
        GridPos center = new GridPos(2, 3);
        java.util.Set<GridPos> covered = new java.util.HashSet<>(topology.coveredPositions(center, hubExtended ? 1 : 0));
        List<String> rows = new ArrayList<>(5);
        for (int r = 0; r < 5; r++) {
            StringBuilder sb = new StringBuilder();
            for (int c = 1; c <= 5; c++) {
                if (c > 1) sb.append(' ');
                GridPos p = new GridPos(r, c);
                if (p.equals(center)) {
                    sb.append("<#fbbf24>◈</#fbbf24>");
                } else if (covered.contains(p)) {
                    sb.append(hubExtended ? "<#22d3ee>▣</#22d3ee>" : "<#4ade80>▣</#4ade80>");
                } else {
                    sb.append("<#334155>·</#334155>");
                }
            }
            rows.add(sb.toString());
        }
        return rows;
    }

    /**
     * Renders a live 5x7 minimap of a placed Rune's actual coverage on the player's Loom board
     * ({@code ◈} = this Rune, {@code ★} = empowered Form, {@code ▣} = covered slot, {@code ·} = outside).
     */
    public static List<String> renderBoardCoverageDiagram(
            GridPos origin,
            java.util.Collection<GridPos> coveredCells,
            java.util.Set<GridPos> empoweredFormCells
    ) {
        java.util.Set<GridPos> covered = new java.util.HashSet<>(coveredCells);
        List<String> rows = new ArrayList<>(LoomModels.GRID_ROWS);
        for (int r = 0; r < LoomModels.GRID_ROWS; r++) {
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < LoomModels.GRID_COLS; c++) {
                if (c > 0) sb.append(' ');
                GridPos p = new GridPos(r, c);
                if (p.equals(origin)) {
                    sb.append("<#fbbf24>◈</#fbbf24>");
                } else if (empoweredFormCells.contains(p)) {
                    sb.append("<#22d3ee>★</#22d3ee>");
                } else if (covered.contains(p)) {
                    sb.append("<#4ade80>▣</#4ade80>");
                } else {
                    sb.append("<#334155>·</#334155>");
                }
            }
            rows.add(sb.toString());
        }
        return rows;
    }
}

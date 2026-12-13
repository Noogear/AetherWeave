package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.item.GuiItemSpec;
import com.aether.packet.PacketItemFactory;
import com.aether.text.AetherText;
import com.aether.text.TagArgs;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared text, variable-preview, and custom-item icon resolver used identically by
 * packet advancements, SparrowUI menus, and Paper 26.3 Dialogs.
 */
public final class WeaveTextHelper {

    private static final ThreadLocal<DecimalFormat> NUM = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setGroupingUsed(false);
        return df;
    });

    private record IconKey(String icon, boolean glow, @Nullable Integer customModelData) {}

    private static final Cache<IconKey, ItemStack> ICON_PROTOTYPES = Caffeine.newBuilder().maximumSize(512).build();

    private WeaveTextHelper() {}

    public static void clearIconCache() {
        ICON_PROTOTYPES.invalidateAll();
    }

    public static String fmt(double v) {
        return NUM.get().format(v);
    }

    /** Strips MiniMessage tags (e.g. {@code <aqua>Name</aqua>}) into clean plain text. */
    public static String stripTags(@Nullable String markup) {
        if (markup == null || markup.isEmpty()) return "";
        return MiniMessage.miniMessage().stripTags(markup);
    }

    /** Resolves inline MiniMessage or {@code lang:<key>} references against {@link MessageBundle}. */
    public static String resolveMarkup(MessageBundle messages, @Nullable Locale locale, @Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.startsWith("lang:")) {
            String key = raw.substring("lang:".length()).trim();
            return messages.raw(locale, key);
        }
        return raw;
    }

    public static Component render(MessageBundle messages, @Nullable Locale locale, @Nullable String raw, TagResolver... resolvers) {
        String markup = resolveMarkup(messages, locale, raw);
        String normalized = MessageBundle.normalizePlaceholders(markup);
        return AetherText.renderNoItalic(locale, normalized, TagArgs.combine(resolvers));
    }

    /** Renders markup with safe lock-free PlaceholderAPI resolution when tokens are present. */
    public static Component renderForPlayer(
            MessageBundle messages,
            @Nullable Player viewer,
            @Nullable LivingEntity ownerEntity,
            @Nullable String raw,
            TagResolver... resolvers
    ) {
        Locale locale = viewer != null ? messages.resolveLocale(viewer) : null;
        String markup = resolveMarkup(messages, locale, raw);
        String normalized = MessageBundle.normalizePlaceholders(markup);
        if (viewer != null && CompiledPlaceholderTemplate.hasPotentialToken(normalized)) {
            ExternalPlaceholderBackend backend = AetherText.externalPlaceholderBackend();
            if (backend != null && backend.isAvailable()) {
                OfflinePlayer owner = ownerEntity instanceof OfflinePlayer op ? op : viewer;
                Component comp = CompiledPlaceholderTemplate.compileCached(normalized)
                        .renderComponent(backend, owner, viewer, MiniMessage.miniMessage(), resolvers);
                return comp.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
            }
        }
        return AetherText.renderNoItalic(locale, normalized, TagArgs.combine(resolvers));
    }

    public static Component renderForPlayer(MessageBundle messages, @Nullable Player viewer, @Nullable String raw, TagResolver... resolvers) {
        return renderForPlayer(messages, viewer, viewer, raw, resolvers);
    }

    public static String applyVarTokens(String raw, Map<String, String> formattedVars) {
        if (raw == null || raw.isEmpty() || formattedVars.isEmpty()) return raw != null ? raw : "";
        String out = raw;
        for (var e : formattedVars.entrySet()) {
            String k = e.getKey();
            out = out.replace("{" + k + "}", e.getValue());
            String kebab = k.replace('_', '-');
            if (!kebab.equals(k)) {
                out = out.replace("{" + kebab + "}", e.getValue());
            }
        }
        return out;
    }

    public static List<String> renderSkillLoreLines(
            MessageBundle messages,
            @Nullable Locale locale,
            SkillDefinition skill,
            int currentLevel,
            boolean showNextPreview,
            int discLevel,
            int masterLevel
    ) {
        Integer nextLv = (showNextPreview && currentLevel > 0 && currentLevel < skill.progression().maxLevel())
                ? currentLevel + 1 : null;
        Map<String, String> vars = CompiledPlayerWeave.formatVarPlaceholders(skill, currentLevel, nextLv, discLevel, masterLevel);
        List<String> source = skill.display().effectiveLore(currentLevel > 0);
        List<String> out = new ArrayList<>(source.size());
        for (String line : source) {
            String resolved = resolveMarkup(messages, locale, line);
            out.add(applyVarTokens(resolved, vars));
        }
        return out;
    }

    public static ItemStack buildBukkitIcon(DisplayMeta display, @Nullable Player viewer) {
        String iconSpec = display.icon();
        if (CustomItemRegistry.hasPrefix(iconSpec)) {
            ItemStack custom = CustomItemRegistry.build(iconSpec);
            if (custom != null && !custom.getType().isAir()) {
                return custom;
            }
        }
        if (Bukkit.getServer() == null) {
            Material mat = Material.matchMaterial(iconSpec);
            return new ItemStack(mat != null && !mat.isAir() ? mat : Material.BOOK);
        }
        IconKey key = new IconKey(iconSpec, display.glow(), display.customModelData());
        ItemStack proto = ICON_PROTOTYPES.get(key, k -> {
            Material mat = Material.matchMaterial(k.icon());
            if (mat == null || mat.isAir()) mat = Material.BOOK;
            ItemStack stack = new ItemStack(mat);
            if (k.glow()) {
                stack.editMeta(meta -> meta.setEnchantmentGlintOverride(true));
            }
            if (k.customModelData() != null) {
                int cmd = k.customModelData();
                stack.editMeta(meta -> {
                    var comp = meta.getCustomModelDataComponent();
                    comp.setFloats(List.of((float) cmd));
                    meta.setCustomModelDataComponent(comp);
                });
            }
            return stack;
        });
        return proto.clone();
    }

    public static com.github.retrooper.packetevents.protocol.item.ItemStack buildPacketIcon(
            PacketItemFactory itemFactory,
            DisplayMeta display,
            @Nullable Player viewer
    ) {
        if (CustomItemRegistry.hasPrefix(display.icon())) {
            ItemStack custom = CustomItemRegistry.build(display.icon());
            if (custom != null && !custom.getType().isAir()) {
                return io.github.retrooper.packetevents.util.SpigotConversionUtil.fromBukkitItemStack(custom);
            }
        }
        List<Float> cmdFloats = display.customModelData() != null
                ? List.of(display.customModelData().floatValue()) : List.of();
        GuiItemSpec spec = new GuiItemSpec(
                display.icon(), 1, null, List.of(), display.glow(), false,
                null, display.head(), null, List.of(), null,
                Map.of(), null, null, display.glow() ? Boolean.TRUE : null, null, null,
                false, null, null, null,
                cmdFloats, List.of(), List.of(), List.of(), List.of()
        );
        return itemFactory.toPacket(spec, viewer);
    }
}

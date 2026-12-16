package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.item.GuiItemSpec;
import com.aether.item.IconPrototypeCache;
import com.aether.packet.PacketItemFactory;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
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

    private WeaveTextHelper() {}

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
        return messages.resolveMarkup(locale, raw);
    }

    public static Component render(MessageBundle messages, @Nullable Locale locale, @Nullable String raw, TagResolver... resolvers) {
        String markup = messages.resolveMarkup(locale, raw);
        return AetherText.renderNoItalic(locale, markup, resolvers);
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
        String markup = messages.resolveMarkup(locale, raw);
        if (viewer != null && CompiledPlaceholderTemplate.hasPotentialToken(markup)) {
            OfflinePlayer owner = ownerEntity instanceof OfflinePlayer op ? op : viewer;
            return messages.renderExternal(owner, viewer, markup, resolvers)
                    .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
        }
        return AetherText.renderNoItalic(locale, markup, resolvers);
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
        return buildBukkitIcon(display, viewer, null);
    }

    public static ItemStack buildBukkitIcon(DisplayMeta display, @Nullable Player viewer, @Nullable IconPrototypeCache cache) {
        return cache != null
                ? cache.buildBukkitIcon(display.icon(), display.glow(), display.customModelData())
                : IconPrototypeCache.buildUncached(display.icon(), display.glow(), display.customModelData());
    }

    public static com.github.retrooper.packetevents.protocol.item.ItemStack buildPacketIcon(
            PacketItemFactory itemFactory,
            DisplayMeta display,
            @Nullable Player viewer
    ) {
        return buildPacketIcon(itemFactory, display, viewer, null);
    }

    public static com.github.retrooper.packetevents.protocol.item.ItemStack buildPacketIcon(
            PacketItemFactory itemFactory,
            DisplayMeta display,
            @Nullable Player viewer,
            @Nullable IconPrototypeCache iconCache
    ) {
        if (CustomItemRegistry.hasPrefix(display.icon())) {
            if (iconCache != null) {
                var cached = iconCache.packetCustomIcon(display.icon());
                if (cached != null) return cached;
            } else {
                ItemStack custom = CustomItemRegistry.build(display.icon());
                if (custom != null && !custom.getType().isAir()) {
                    return io.github.retrooper.packetevents.util.SpigotConversionUtil.fromBukkitItemStack(custom);
                }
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

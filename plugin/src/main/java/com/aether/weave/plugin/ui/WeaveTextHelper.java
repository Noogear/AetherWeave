package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.item.CustomItemRegistry;
import com.aether.item.GuiItemSpec;
import com.aether.item.IconPrototypeCache;
import com.aether.packet.PacketItemFactory;
import com.aether.text.AetherText;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.fold.FoldRule;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.fold.AetherFoldCompiler;
import com.aether.weave.engine.fold.FoldCompileSupport;
import com.aether.weave.engine.fold.FoldViewModels.CompiledModuleView;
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

    /** Returns raw localized string or {@code fallback} when key is absent. */
    public static String msg(MessageBundle msgs, @Nullable Locale loc, String key, String fallback) {
        String val = msgs.raw(loc, key);
        return (val != null && !val.equals(key)) ? val : fallback;
    }

    /** Localized player-facing formatter summarizing combined Rune {@link MutationNode.PatchMutation}s. */
    public static String formatAugmentSummary(
            @Nullable WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            List<FoldModule> runes,
            boolean hasDiscount,
            double discountFactor
    ) {
        if (runes == null || runes.isEmpty()) return "";
        double dmgMult = 1.0, costMult = 1.0, cdMult = 1.0, radMult = 1.0, durMult = 1.0;
        String convertElem = null;
        for (FoldModule r : runes) {
            for (FoldRule rule : r.rules()) {
                for (MutationNode m : rule.mutations()) {
                    if (!(m instanceof MutationNode.PatchMutation pm)) continue;
                    double v = pm.value();
                    switch (pm.kind()) {
                        case DAMAGE_MULT -> dmgMult *= v;
                        case COST_MULT -> costMult *= (v > 1.0 && hasDiscount ? 1.0 + (v - 1.0) * discountFactor : v);
                        case COOLDOWN_MULT -> cdMult *= (v > 1.0 && hasDiscount ? 1.0 + (v - 1.0) * discountFactor : v);
                        case RADIUS_MULT -> radMult *= v;
                        case DURATION_MULT -> durMult *= v;
                        case CONVERT_DAMAGE_TYPE -> convertElem = pm.stringArg();
                        default -> {}
                    }
                }
            }
        }
        List<String> parts = new ArrayList<>();
        if (Math.abs(dmgMult - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.damage", "<#f87171>DMG ×{val}</#f87171>").replace("{val}", fmt(dmgMult)));
        }
        if (Math.abs(costMult - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.cost", "<#38bdf8>Cost ×{val}</#38bdf8>").replace("{val}", fmt(costMult)));
        }
        if (Math.abs(cdMult - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.cooldown", "<#fbbf24>CD ×{val}</#fbbf24>").replace("{val}", fmt(cdMult)));
        }
        if (Math.abs(radMult - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.radius", "<#4ade80>Area ×{val}</#4ade80>").replace("{val}", fmt(radMult)));
        }
        if (Math.abs(durMult - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.duration", "<#4ade80>Dur ×{val}</#4ade80>").replace("{val}", fmt(durMult)));
        }
        if (convertElem != null && !convertElem.isBlank()) {
            DamageTypeDefinition dt = snap != null ? snap.damageTypes().get(convertElem.toLowerCase(Locale.ROOT)) : null;
            String elemName = dt != null ? dt.color() + resolveMarkup(msgs, loc, dt.displayName()) : convertElem;
            parts.add(msg(msgs, loc, "augment-summary.convert", "<#c084fc>→ {element}</#c084fc>").replace("{element}", elemName));
        }
        return String.join(" ", parts);
    }

    public static List<String> renderSkillLoreLines(
            MessageBundle messages,
            @Nullable Locale locale,
            FoldModule skill,
            int currentLevel,
            boolean showNextPreview,
            int discLevel,
            int masterLevel
    ) {
        CompiledModuleView view = AetherFoldCompiler.evaluateModuleViewPreview(
                skill, currentLevel, discLevel, masterLevel, List.of(), FoldCompileSupport.HEADLESS);
        List<String> out = new ArrayList<>(view.staticLore().size() + view.lockedPreviewLore().size());
        for (String line : view.staticLore()) {
            out.add(resolveMarkup(messages, locale, line));
        }
        if (showNextPreview && !view.lockedPreviewLore().isEmpty()) {
            for (String locked : view.lockedPreviewLore()) {
                out.add(resolveMarkup(messages, locale, locked));
            }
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

package com.aether.weave.plugin.trigger;

import com.aether.config.paper.MessageBundle;
import com.aether.weave.engine.fold.FoldViewModels.SkillCastBinding;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Tracks 2-stage {@code on-ready(input -> targetEvent, window)} activation windows per player. */
public final class ReadyWindowTracker {

    private record Entry(long expiresAtMs) {}

    private final HudCompositor hud;
    private final Supplier<MessageBundle> messagesSupplier;
    private final ConcurrentHashMap<UUID, Map<String, Entry>> windows = new ConcurrentHashMap<>();

    public ReadyWindowTracker(HudCompositor hud, Supplier<MessageBundle> messagesSupplier) {
        this.hud = hud;
        this.messagesSupplier = messagesSupplier;
    }

    public enum Decision { ARMED, PROCEED, IGNORE }

    public Decision evaluate(Player player, SkillCastBinding cast, String displayName, String triggerKey, long nowMs) {
        String key = cast.skillId().asString();
        if (cast.inputId().equals(triggerKey)) {
            long windowMs = cast.readyWindowTicks() * 50L;
            windows.computeIfAbsent(player.getUniqueId(), _ -> new ConcurrentHashMap<>())
                    .put(key, new Entry(nowMs + windowMs));
            MessageBundle msgs = messagesSupplier.get();
            Locale locale = msgs.resolveLocale(player);
            String name = WeaveTextHelper.resolveMarkup(msgs, locale, displayName);
            String template = msgs.raw(locale, "hud.ready");
            if (template == null) template = "<gold>⚡ Ready:</gold> {name}";
            hud.pushActionBar(player, "ready:" + key, HudCompositor.Priority.TIMER,
                    WeaveTextHelper.render(msgs, locale, template.replace("{name}", name)), windowMs);
            return Decision.ARMED;
        }
        if (cast.readyTargetEvent() != null && cast.readyTargetEvent().equals(triggerKey)) {
            Map<String, Entry> map = windows.get(player.getUniqueId());
            Entry entry = map != null ? map.remove(key) : null;
            if (entry == null || nowMs > entry.expiresAtMs()) return Decision.IGNORE;
            hud.clearChannel(player, "ready:" + key);
            return Decision.PROCEED;
        }
        return Decision.PROCEED;
    }

    public void forgetPlayer(UUID playerId) { windows.remove(playerId); }
    public void clearAll() { windows.clear(); }
}

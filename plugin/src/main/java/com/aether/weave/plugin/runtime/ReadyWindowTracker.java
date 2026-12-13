package com.aether.weave.plugin.runtime;

import com.aether.config.paper.MessageBundle;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.engine.runtime.CompiledPlayerWeave;
import com.aether.weave.plugin.ui.HudCompositor;
import com.aether.weave.plugin.ui.WeaveTextHelper;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Tracks 2-stage {@code on-ready(input -> targetEvent, window)} activation windows per player.
 */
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

    public Decision evaluate(Player player, CompiledPlayerWeave.BoundBehavior bound, TriggerSpec.ActiveInput spec, String behaviorKey, String triggerKey, long nowMs) {
        if (spec.inputId().equals(triggerKey)) {
            long windowMs = spec.readyWindowTicks() * 50L;
            windows.computeIfAbsent(player.getUniqueId(), _ -> new ConcurrentHashMap<>())
                    .put(behaviorKey, new Entry(nowMs + windowMs));
            MessageBundle msgs = messagesSupplier.get();
            Locale locale = msgs.resolveLocale(player);
            String name = WeaveTextHelper.resolveMarkup(msgs, locale, bound.skill().display().name());
            String template = msgs.raw(locale, "hud.ready");
            if (template == null) template = "<gold>⚡ Ready:</gold> {name}";
            hud.pushActionBar(player, "ready:" + behaviorKey, HudCompositor.Priority.TIMER,
                    WeaveTextHelper.render(msgs, locale, template.replace("{name}", name)), windowMs);
            return Decision.ARMED;
        }
        if (spec.readyTargetEvent() != null && spec.readyTargetEvent().equals(triggerKey)) {
            Map<String, Entry> map = windows.get(player.getUniqueId());
            Entry entry = map != null ? map.remove(behaviorKey) : null;
            if (entry == null || nowMs > entry.expiresAtMs()) return Decision.IGNORE;
            hud.clearChannel(player, "ready:" + behaviorKey);
            return Decision.PROCEED;
        }
        return Decision.PROCEED;
    }

    public void forgetPlayer(UUID playerId) {
        windows.remove(playerId);
    }

    public void clearAll() {
        windows.clear();
    }
}

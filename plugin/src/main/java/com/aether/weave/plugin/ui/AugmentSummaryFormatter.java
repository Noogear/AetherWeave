package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.weave.api.model.DomainDefinitions.DamageTypeDefinition;
import com.aether.weave.engine.augment.AugmentCompiler;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Localized player-facing formatter for combined weave augment transformations. */
final class AugmentSummaryFormatter {

    private AugmentSummaryFormatter() {}

    static String format(
            @Nullable WeaveRegistrySnapshot snap,
            MessageBundle msgs,
            Locale loc,
            AugmentCompiler.TransformedSummary s
    ) {
        List<String> parts = new ArrayList<>();
        if (Math.abs(s.damageMultiplier() - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.damage", "<#f87171>DMG ×{val}</#f87171>")
                    .replace("{val}", WeaveTextHelper.fmt(s.damageMultiplier())));
        }
        if (Math.abs(s.costMultiplier() - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.cost", "<#38bdf8>Cost ×{val}</#38bdf8>")
                    .replace("{val}", WeaveTextHelper.fmt(s.costMultiplier())));
        }
        if (Math.abs(s.cooldownMultiplier() - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.cooldown", "<#fbbf24>CD ×{val}</#fbbf24>")
                    .replace("{val}", WeaveTextHelper.fmt(s.cooldownMultiplier())));
        }
        if (Math.abs(s.radiusMultiplier() - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.radius", "<#4ade80>Area ×{val}</#4ade80>")
                    .replace("{val}", WeaveTextHelper.fmt(s.radiusMultiplier())));
        }
        if (Math.abs(s.durationMultiplier() - 1.0) > 0.001) {
            parts.add(msg(msgs, loc, "augment-summary.duration", "<#4ade80>Dur ×{val}</#4ade80>")
                    .replace("{val}", WeaveTextHelper.fmt(s.durationMultiplier())));
        }
        if (s.chargeBonus() != 0) {
            parts.add(msg(msgs, loc, "augment-summary.charges", "<#fbbf24>+{val} Charges</#fbbf24>")
                    .replace("{val}", String.valueOf(s.chargeBonus())));
        }
        if (s.convertedElement() != null) {
            DamageTypeDefinition dt = snap != null ? snap.damageTypes().get(s.convertedElement().toLowerCase(Locale.ROOT)) : null;
            String elemName = dt != null ? dt.color() + WeaveTextHelper.resolveMarkup(msgs, loc, dt.displayName()) : s.convertedElement();
            if (s.convertRatio() < 0.999) {
                parts.add(msg(msgs, loc, "augment-summary.convert-partial", "<#c084fc>→ {element} ({pct}%)</#c084fc>")
                        .replace("{element}", elemName)
                        .replace("{pct}", WeaveTextHelper.fmt(s.convertRatio() * 100.0)));
            } else {
                parts.add(msg(msgs, loc, "augment-summary.convert", "<#c084fc>→ {element}</#c084fc>")
                        .replace("{element}", elemName));
            }
        }
        if (s.chainBounces() > 0) {
            parts.add(msg(msgs, loc, "augment-summary.chain", "<#38bdf8>Chain +{val}</#38bdf8>")
                    .replace("{val}", String.valueOf(s.chainBounces())));
        }
        if (s.splitProjectiles() > 0) {
            parts.add(msg(msgs, loc, "augment-summary.split", "<#38bdf8>Split +{val}</#38bdf8>")
                    .replace("{val}", String.valueOf(s.splitProjectiles())));
        }
        if (s.pierceBonus() > 0) {
            parts.add(msg(msgs, loc, "augment-summary.pierce", "<#38bdf8>Pierce +{val}</#38bdf8>")
                    .replace("{val}", String.valueOf(s.pierceBonus())));
        }
        if (s.homing()) {
            parts.add(msg(msgs, loc, "augment-summary.homing", "<#38bdf8>Homing</#38bdf8>"));
        }
        if (s.expandAoe()) {
            parts.add(msg(msgs, loc, "augment-summary.expand-aoe", "<#4ade80>Expanded AoE</#4ade80>"));
        }
        if (s.echoDelayTicks() > 0L) {
            parts.add(msg(msgs, loc, "augment-summary.echo", "<#c084fc>Echo {pct}%</#c084fc>")
                    .replace("{pct}", WeaveTextHelper.fmt(s.echoPower() * 100.0)));
        }
        return String.join(" ", parts);
    }

    static String msg(MessageBundle msgs, Locale loc, String key, String fallback) {
        String val = msgs.raw(loc, key);
        return (val != null && !val.equals(key)) ? val : fallback;
    }
}

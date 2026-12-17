package com.aether.weave.engine.compile;

import com.aether.config.node.ConfigNode;
import com.aether.math.bound.UnitParser;
import com.aether.weave.api.model.BudgetMode;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/** Parses {@code config.yml} global settings and runtime rules extracted from {@link WeaveCompiler}. */
final class WeaveConfigLoader {

    private WeaveConfigLoader() {}

    static WeaveRegistrySnapshot.GlobalSettings loadSettings(ConfigNode.MapNode root) {
        var def = WeaveRegistrySnapshot.GlobalSettings.DEFAULTS;
        if (root.isEmpty()) return def;
        String locale = str(root, "locale", def.locale());
        BudgetMode mode = BudgetMode.parseOrDefault(str(root, "budget-mode", null), def.defaultBudgetMode());
        String capFormula = UnitParser.normalizeFormula(str(root, "capacity-formula", def.globalCapacityFormula()), false);
        String masterXp = UnitParser.normalizeFormula(str(root, "master-xp-formula", def.masterXpFormula()), false);
        String masterPts = UnitParser.normalizeFormula(str(root, "master-points-per-level", def.masterPointsPerLevelFormula()), false);
        double refund = Math.max(0.0, Math.min(1.0, doubleVal(root, "default-refund-ratio", def.defaultRefundRatio())));
        boolean cascade = boolVal(root, "cascade-unlearn", def.cascadeUnlearnByDefault());

        String advNs = def.advancementNamespace();
        boolean advEnabled = def.advancementsEnabled();
        boolean advHint = def.advancementTabHintEnabled();
        if (root.child("advancements") instanceof ConfigNode.MapNode am) {
            advNs = str(am, "namespace", advNs);
            advEnabled = boolVal(am, "enabled", advEnabled);
            advHint = boolVal(am, "tab-open-hint", advHint);
        }
        Map<String, Double> cdPriv = new LinkedHashMap<>();
        if (root.child("cooldown") instanceof ConfigNode.MapNode cm && cm.child("privilege") instanceof ConfigNode.MapNode pm) {
            for (var e : pm.entries().values()) {
                Double d = nullableDouble(e.value());
                if (d != null && d > 0.0) cdPriv.put(e.key(), d);
            }
        }
        Map<String, Integer> groupLimits = new LinkedHashMap<>(def.conflictGroupLimits());
        if (root.child("conflict-groups") instanceof ConfigNode.MapNode gm) {
            for (var e : gm.entries().values()) {
                Integer v = nullableInt(e.value());
                if (v != null && v >= 1) groupLimits.put(UnitParser.normalizeVarName(e.key()), v);
            }
        }
        long autoSave = Math.max(5L, intVal(root, "auto-save-seconds", (int) def.autoSaveSeconds()));
        long budgetMicros = Math.max(200L, intVal(root, "pulse-tick-budget-micros", (int) def.pulseTickBudgetMicros()));
        return new WeaveRegistrySnapshot.GlobalSettings(
                locale, mode, capFormula, masterXp, masterPts, refund, cascade,
                advNs, advEnabled, advHint, Map.copyOf(cdPriv), Map.copyOf(groupLimits), autoSave, budgetMicros);
    }

    static WeaveRegistrySnapshot.RuntimeRules loadRuntimeRules(ConfigNode.MapNode root) {
        var d = WeaveRegistrySnapshot.RuntimeRules.DEFAULTS;
        if (!(root.child("runtime") instanceof ConfigNode.MapNode rt)) return d;
        long combatTimeout = Math.max(500L, intVal(rt, "combat-timeout-ms", (int) d.combatTimeoutMs()));
        long doubleSneak = Math.max(100L, intVal(rt, "double-sneak-window-ms", (int) d.doubleSneakWindowMs()));
        String defaultElement = UnitParser.normalizeVarName(str(rt, "default-element", d.defaultElement()));
        if (defaultElement.isEmpty()) defaultElement = d.defaultElement();
        String entityTagPrefix = str(rt, "entity-tag-prefix", d.entityTagPrefix());
        int maxEntityTagStacks = Math.max(1, intVal(rt, "max-entity-tag-stacks", d.maxEntityTagStacks()));
        long pulsePeriodTicks = Math.max(1L, intVal(rt, "pulse-period-ticks", (int) d.pulsePeriodTicks()));
        long advSyncDebounceTicks = Math.max(1L, intVal(rt, "adv-sync-debounce-ticks", (int) d.advSyncDebounceTicks()));
        int historyMax = Math.max(2, intVal(rt, "history-rewind-max-entries", d.historyRewindMaxEntries()));
        long historyMinAgo = Math.max(50L, intVal(rt, "history-rewind-min-ago-ms", (int) d.historyRewindMinAgoMs()));
        int maxPrivateHighlights = Math.max(1, intVal(rt, "max-private-highlights-per-viewer", d.maxPrivateHighlightsPerViewer()));
        double moveMinBlocks = Math.max(0.01, doubleVal(rt, "move-min-blocks", d.moveMinBlocks()));
        long moveMinIntervalMs = Math.max(20L, intVal(rt, "move-min-interval-ms", (int) d.moveMinIntervalMs()));
        int actionCacheSize = Math.max(32, intVal(rt, "action-cache-size", d.actionCacheSize()));
        int dynamicValueCacheSize = Math.max(16, intVal(rt, "dynamic-value-cache-size", d.dynamicValueCacheSize()));
        String augmentDiscountTag = str(rt, "augment-discount-tag", d.augmentDiscountTag()).trim();
        String bonusSocketTag = str(rt, "bonus-socket-tag", d.bonusSocketTag()).trim();
        List<String> bindSlots = rt.child("bind-slots") != null ? List.copyOf(stringList(rt.child("bind-slots"))) : d.bindSlots();
        if (bindSlots.isEmpty()) bindSlots = d.bindSlots();

        String critChanceStat = d.critChanceStat(), critDamageStat = d.critDamageStat();
        double defCritChance = d.defaultCritChance(), defCritDamage = d.defaultCritDamage();
        String dodgeStat = d.dodgeStat(), hasteStat = d.cooldownHasteStat();
        double maxDodge = d.maxDodgeChance(), maxHaste = d.maxCooldownHaste();
        if (rt.child("stats") instanceof ConfigNode.MapNode sm) {
            critChanceStat = UnitParser.normalizeVarName(str(sm, "crit-chance", critChanceStat));
            critDamageStat = UnitParser.normalizeVarName(str(sm, "crit-damage", critDamageStat));
            defCritChance = doubleVal(sm, "default-crit-chance", defCritChance);
            defCritDamage = doubleVal(sm, "default-crit-damage", defCritDamage);
            dodgeStat = UnitParser.normalizeVarName(str(sm, "dodge-chance", dodgeStat));
            maxDodge = Math.max(0.0, Math.min(0.95, doubleVal(sm, "max-dodge-chance", maxDodge)));
            hasteStat = UnitParser.normalizeVarName(str(sm, "cooldown-haste", hasteStat));
            maxHaste = Math.max(0.0, Math.min(0.95, doubleVal(sm, "max-cooldown-haste", maxHaste)));
        }

        int maxBlocks = d.hardMaxBlocks(), maxEntities = d.hardMaxEntities(), maxMaster = d.maxMasterLevel();
        double augDiscount = d.augmentPenaltyDiscount();
        double allyR = d.allyDamageRadius(), allyY = d.allyDamageVerticalRadius();
        double deathR = d.deathNearRadius(), deathY = d.deathNearVerticalRadius();
        double snareR = d.snareScanRadius(), snareY = d.snareScanVerticalRadius();
        long chalkMaxVol = d.chalkMaxVolume();
        double blinkMaxDist = d.blinkMaxDistance(), raycastMaxDist = d.raycastMaxDistance();
        int locateMaxRad = d.locateStructureMaxRadius();
        if (rt.child("limits") instanceof ConfigNode.MapNode lm) {
            maxBlocks = Math.max(1, intVal(lm, "hard-max-blocks", maxBlocks));
            maxEntities = Math.max(1, intVal(lm, "hard-max-entities", maxEntities));
            maxMaster = Math.max(1, intVal(lm, "max-master-level", maxMaster));
            augDiscount = Math.max(0.0, Math.min(1.0, doubleVal(lm, "augment-penalty-discount", augDiscount)));
            allyR = Math.max(1.0, doubleVal(lm, "ally-damage-radius", allyR));
            allyY = Math.max(1.0, doubleVal(lm, "ally-damage-vertical-radius", allyY));
            deathR = Math.max(1.0, doubleVal(lm, "death-near-radius", deathR));
            deathY = Math.max(1.0, doubleVal(lm, "death-near-vertical-radius", deathY));
            snareR = Math.max(1.0, doubleVal(lm, "snare-scan-radius", snareR));
            snareY = Math.max(1.0, doubleVal(lm, "snare-scan-vertical-radius", snareY));
            chalkMaxVol = Math.max(64L, intVal(lm, "chalk-max-volume", (int) chalkMaxVol));
            blinkMaxDist = Math.max(4.0, doubleVal(lm, "blink-max-distance", blinkMaxDist));
            raycastMaxDist = Math.max(4.0, doubleVal(lm, "raycast-max-distance", raycastMaxDist));
            locateMaxRad = Math.max(8, intVal(lm, "locate-structure-max-radius", locateMaxRad));
        }

        Set<String> exclShare = rt.child("excluded-share-xp-disciplines") != null
                ? Set.copyOf(stringList(rt.child("excluded-share-xp-disciplines")).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList())
                : d.excludedShareXpDisciplines();
        Set<String> stations = rt.child("allowed-stations") != null
                ? Set.copyOf(stringList(rt.child("allowed-stations")).stream().map(UnitParser::normalizeVarName).toList())
                : d.allowedStations();
        return new WeaveRegistrySnapshot.RuntimeRules(
                combatTimeout, doubleSneak, defaultElement, entityTagPrefix, maxEntityTagStacks,
                pulsePeriodTicks, advSyncDebounceTicks, historyMax, historyMinAgo, maxPrivateHighlights,
                chalkMaxVol, blinkMaxDist, raycastMaxDist, locateMaxRad, moveMinBlocks, moveMinIntervalMs,
                actionCacheSize, dynamicValueCacheSize, augmentDiscountTag, bonusSocketTag, bindSlots,
                critChanceStat, critDamageStat, defCritChance, defCritDamage, dodgeStat, maxDodge,
                hasteStat, maxHaste, maxBlocks, maxEntities, maxMaster, augDiscount,
                allyR, allyY, deathR, deathY, snareR, snareY, exclShare, stations,
                readStringListMap(rt.child("block-cycles")),
                readStringListMap(rt.child("block-groups")),
                readStringListMap(rt.child("item-groups"))
        );
    }

    private static Map<String, List<String>> readStringListMap(@Nullable ConfigNode node) {
        if (!(node instanceof ConfigNode.MapNode map)) return Map.of();
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (var e : map.entries().values()) {
            List<String> items = stringList(e.value());
            if (!items.isEmpty()) out.put(e.key().trim().toLowerCase(Locale.ROOT).replace('-', '_'), List.copyOf(items));
        }
        return Map.copyOf(out);
    }
}

package com.aether.weave.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.hook.skin.SkinService;
import com.aether.item.IconPrototypeCache;
import com.aether.packet.PacketItemFactory;
import com.aether.packet.advancement.AdvancementFrame;
import com.aether.packet.advancement.AdvancementNodeSpec;
import com.aether.packet.advancement.AdvancementTabEvent;
import com.aether.packet.advancement.PacketAdvancementService;
import com.aether.packet.advancement.ProjectedTab;
import com.aether.packet.advancement.ProjectionProvider;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.placeholder.CompiledPlaceholderTemplate;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.api.profile.ProfileModels.DisciplineProgress;
import com.aether.weave.api.profile.ProfileModels.MilestoneProgress;
import com.aether.weave.api.profile.ProfileModels.PlayerWeaveView;
import com.aether.weave.api.profile.ProfileModels.SkillProgress;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.graph.GraphCompiler;
import com.aether.weave.engine.graph.GraphCompiler.CompiledNode;
import com.aether.weave.engine.graph.GraphCompiler.CompiledTree;
import com.aether.weave.engine.runtime.LearningTransactionEngine;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Projects {@link GraphCompiler.CompiledTree} instances into vanilla packet-based advancement tabs,
 * live progress bars, transient toasts, and {@code ServerboundSeenAdvancements} tab hints via
 * {@link PacketAdvancementService} ({@code AetherLib:aether-packet}).
 */
public final class WeaveProjectionProvider implements ProjectionProvider, AutoCloseable {

    private record SkillSpecKey(
            WeaveKey skillId,
            int level,
            boolean equipped,
            Locale locale,
            int discLevel,
            int masterLevel,
            int dependencyHash,
            long snapshotGeneration
    ) {}

    private final PacketAdvancementService packetService;
    private volatile java.util.function.Function<UUID, PlayerWeaveView> profileLookup = _ -> null;
    private final PacketItemFactory itemFactory;
    private final IconPrototypeCache iconCache;
    private final Cache<SkillSpecKey, AdvancementNodeSpec> skillSpecCache = Caffeine.newBuilder()
            .maximumSize(4_096)
            .expireAfterAccess(Duration.ofMinutes(15))
            .build();
    private final AetherScheduler scheduler;
    private final HudCompositor hud;
    private final Supplier<WeaveRegistrySnapshot> snapshotSupplier;
    private final Supplier<Map<WeaveKey, CompiledTree>> treesSupplier;
    private final Supplier<MessageBundle> messagesSupplier;
    private volatile Map<String, WeaveKey> rootIdToDiscipline = Map.of();
    private final AtomicLong toastSeq = new AtomicLong(0L);
    private final boolean packetEventsEnabled;
    private volatile @Nullable AutoCloseable tabListenerHandle;

    public WeaveProjectionProvider(
            Plugin plugin,
            AetherScheduler scheduler,
            HudCompositor hud,
            Supplier<WeaveRegistrySnapshot> snapshotSupplier,
            Supplier<Map<WeaveKey, CompiledTree>> treesSupplier,
            Supplier<MessageBundle> messagesSupplier,
            IconPrototypeCache iconCache
    ) {
        this.packetService = PacketAdvancementService.sharedOrLocal(plugin);
        this.itemFactory = new PacketItemFactory(SkinService.sharedOrLocal(plugin));
        this.iconCache = iconCache;
        this.scheduler = scheduler;
        this.hud = hud;
        this.snapshotSupplier = snapshotSupplier;
        this.treesSupplier = treesSupplier;
        this.messagesSupplier = messagesSupplier;
        this.packetEventsEnabled = Bukkit.getPluginManager().isPluginEnabled("packetevents");
    }

    public void attachTabListener() {
        if (tabListenerHandle != null || !packetEventsEnabled) return;
        tabListenerHandle = packetService.registerTabListener(this::handleTabEvent);
    }

    public void rebuildRootIndex(Map<WeaveKey, CompiledTree> trees) {
        Map<String, WeaveKey> next = new ConcurrentHashMap<>(Math.max(4, trees.size() * 2));
        for (CompiledTree tree : trees.values()) {
            next.put(tree.rootNodeId(), tree.discipline().id());
        }
        this.rootIdToDiscipline = Map.copyOf(next);
        skillSpecCache.invalidateAll();
    }

    public void bindProfiles(java.util.function.Function<UUID, PlayerWeaveView> lookup) {
        profileLookup = lookup;
        skillSpecCache.invalidateAll();
    }

    public void syncPlayer(Player player, boolean showToasts) {
        if (!packetEventsEnabled || player == null) return;
        WeaveRegistrySnapshot snapshot = snapshotSupplier.get();
        if (snapshot == null) return;
        String ns = snapshot.settings().advancementNamespace();
        if (ns == null || ns.isBlank()) ns = "aetherweave";
        packetService.syncNamespace(player, ns, buildDesiredNodes(player, snapshot), showToasts);
    }

    private List<AdvancementNodeSpec> buildDesiredNodes(Player player, WeaveRegistrySnapshot snapshot) {
        if (!snapshot.settings().advancementsEnabled()) return List.of();
        PlayerWeaveView profile = profileLookup.apply(player.getUniqueId());
        if (profile == null) return List.of();
        Map<WeaveKey, CompiledTree> trees = treesSupplier.get();
        MessageBundle messages = messagesSupplier.get();
        Locale locale = messages.resolveLocale(player);
        List<AdvancementNodeSpec> desired = new ArrayList<>();
        for (CompiledTree tree : trees.values()) {
            if (!tree.discipline().enabled() || !tree.discipline().advancementEnabled()) continue;
            for (CompiledNode cn : tree.nodes()) {
                AdvancementNodeSpec spec = projectNode(snapshot, profile, messages, locale, player, cn);
                if (spec != null) desired.add(spec);
            }
        }
        return desired;
    }

    @Override public List<ProjectedTab> project(Player player) {
        if (!packetEventsEnabled) return List.of();
        WeaveRegistrySnapshot snapshot = snapshotSupplier.get();
        if (snapshot == null || !snapshot.settings().advancementsEnabled()) return List.of();
        String ns = snapshot.settings().advancementNamespace();
        if (ns == null || ns.isBlank()) ns = "aetherweave";
        List<AdvancementNodeSpec> desired = buildDesiredNodes(player, snapshot);
        if (desired.isEmpty() && profileLookup.apply(player.getUniqueId()) == null) return List.of();
        return List.of(new ProjectedTab(ns, desired));
    }

    public void clearPlayerOnline(Player player) {
        if (!packetEventsEnabled) return;
        WeaveRegistrySnapshot snapshot = snapshotSupplier.get();
        String ns = snapshot != null ? snapshot.settings().advancementNamespace() : "aetherweave";
        packetService.clearNamespace(player, ns);
    }

    /** Drops server-side snapshot state for a disconnecting player without sending packets. */
    public void forgetPlayer(@Nullable UUID playerId) {
        if (!packetEventsEnabled || playerId == null) return;
        packetService.clearPlayer(playerId);
    }

    /** Drops cached rendered advancement specs after a custom content or config reload. */
    public void invalidateCaches() {
        skillSpecCache.invalidateAll();
    }

    public void sendSkillToast(Player player, SkillDefinition skill, int newLevel) {
        if (!packetEventsEnabled) return;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || !snap.settings().advancementsEnabled() || !skill.graph().advancement().showToast()) return;
        MessageBundle messages = messagesSupplier.get();
        Locale locale = messages.resolveLocale(player);
        String name = WeaveTextHelper.resolveMarkup(messages, locale, skill.display().name());
        Component title = WeaveTextHelper.render(messages, locale,
                rawOr(messages, locale, "advancement.toast-skill-title", "{name}").replace("{name}", name));
        Component desc = WeaveTextHelper.render(messages, locale,
                rawOr(messages, locale, "advancement.toast-skill-desc", "Lv.{level}/{max}")
                        .replace("{level}", String.valueOf(newLevel))
                        .replace("{max}", String.valueOf(skill.progression().maxLevel())));
        AdvancementFrame frame = toPacketFrame(skill.effectiveFrame());
        String tid = snap.settings().advancementNamespace() + ":toast/s_" + toastSeq.incrementAndGet();
        packetService.sendToast(player, tid, title, desc,
                WeaveTextHelper.buildPacketIcon(itemFactory, skill.display(), player, iconCache), frame);
    }

    public void sendDisciplineLevelUpToast(Player player, DisciplineDefinition disc, int newLevel, int pointsGranted) {
        if (!packetEventsEnabled) return;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || !snap.settings().advancementsEnabled()) return;
        MessageBundle messages = messagesSupplier.get();
        Locale locale = messages.resolveLocale(player);
        String name = WeaveTextHelper.resolveMarkup(messages, locale, disc.display().name());
        Component title = WeaveTextHelper.render(messages, locale,
                rawOr(messages, locale, "advancement.toast-levelup-title", "{name}").replace("{name}", name));
        Component desc = WeaveTextHelper.render(messages, locale,
                rawOr(messages, locale, "advancement.toast-levelup-desc", "Lv.{level} (+{points})")
                        .replace("{level}", String.valueOf(newLevel))
                        .replace("{points}", String.valueOf(pointsGranted)));
        String tid = snap.settings().advancementNamespace() + ":toast/d_" + toastSeq.incrementAndGet();
        packetService.sendToast(player, tid, title, desc,
                WeaveTextHelper.buildPacketIcon(itemFactory, disc.display(), player, iconCache), AdvancementFrame.GOAL);
    }

    private @Nullable AdvancementNodeSpec projectNode(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            MessageBundle messages,
            Locale locale,
            Player player,
            CompiledNode cn
    ) {
        return switch (cn.kind()) {
            case ROOT -> projectRoot(profile, messages, locale, player, cn);
            case SKILL -> projectSkill(snapshot, profile, messages, locale, player, cn);
            case MILESTONE -> projectMilestone(profile, messages, locale, player, cn);
        };
    }

    private AdvancementNodeSpec projectRoot(
            PlayerWeaveView profile,
            MessageBundle messages,
            Locale locale,
            Player player,
            CompiledNode cn
    ) {
        DisciplineDefinition disc = cn.discipline();
        DisciplineProgress dp = profile.disciplines().get(disc.id());
        int lv = dp != null ? dp.level() : 1;
        int pts = dp != null ? dp.spendablePoints() : 0;
        double xp = dp != null ? dp.xp() : 0.0;
        double req = LearningTransactionEngine.xpRequiredForLevel(disc.xpFormula(), lv);
        String titleRaw = rawOr(messages, locale, "advancement.root-title", "{name} <gray>Lv.{level}</gray>")
                .replace("{name}", WeaveTextHelper.resolveMarkup(messages, locale, disc.display().name()))
                .replace("{level}", String.valueOf(lv));
        List<String> descLines = new ArrayList<>();
        for (String l : disc.display().effectiveLore(true)) {
            descLines.add(WeaveTextHelper.resolveMarkup(messages, locale, l));
        }
        String rootSummary = rawOr(messages, locale, "advancement.root-summary",
                "<#38bdf8>XP</#38bdf8> <#f8fafc>{xp}/{req}</#f8fafc>  <#334155>·</#334155>  <#fbbf24>Pts</#fbbf24> <#f8fafc>{points}</#f8fafc>")
                .replace("{xp}", WeaveTextHelper.fmt(xp))
                .replace("{req}", WeaveTextHelper.fmt(req))
                .replace("{points}", String.valueOf(pts));
        descLines.add(rootSummary);
        return AdvancementNodeSpec.builder(cn.nodeId())
                .parent(null)
                .title(WeaveTextHelper.renderForPlayer(messages, player, titleRaw))
                .description(WeaveTextHelper.renderForPlayer(messages, player, String.join("\n", descLines)))
                .icon(WeaveTextHelper.buildPacketIcon(itemFactory, disc.display(), player, iconCache))
                .frame(AdvancementFrame.TASK)
                .background(disc.advancementBackground())
                .position(cn.x(), cn.y())
                .showToast(false)
                .hidden(false)
                .progress(1, 1)
                .build();
    }

    private AdvancementNodeSpec projectSkill(
            WeaveRegistrySnapshot snapshot,
            PlayerWeaveView profile,
            MessageBundle messages,
            Locale locale,
            Player player,
            CompiledNode cn
    ) {
        SkillDefinition skill = cn.skill();
        int lv = profile.effectiveLevel(skill.id());
        int max = skill.progression().maxLevel();
        DisciplineProgress dp = profile.disciplines().get(skill.disciplineId());
        int discLv = dp != null ? dp.level() : 1;
        SkillProgress skillProgress = profile.skills().get(skill.id());
        boolean equipped = skillProgress == null || skillProgress.learnedLevel() <= 0 || skillProgress.equipped();
        boolean hasHeadIcon = skill.display().head() != null && !skill.display().head().isBlank();
        SkillSpecKey key = null;
        if (!hasHeadIcon) {
            key = new SkillSpecKey(
                    skill.id(), lv, equipped, locale,
                    discLv, profile.masterLevel(), dependencyHash(profile, cn, skill),
                    snapshot.generation());
            AdvancementNodeSpec cached = skillSpecCache.getIfPresent(key);
            if (cached != null) return cached;
        }

        boolean conflicting = SkillCardFormatter.isConflicting(profile, cn);
        boolean unlockable = lv == 0 && !conflicting && SkillCardFormatter.arePrereqsMet(profile, skill);
        boolean hidden = skill.graph().advancement().hidden() && lv == 0 && !unlockable;
        List<String> lines = SkillCardFormatter.formatAdvancementLines(snapshot, messages, locale, profile, cn);

        String skillName = WeaveTextHelper.resolveMarkup(messages, locale, skill.display().name());
        String titleRaw = max > 1
                ? rawOr(messages, locale, "advancement.skill-title-multi", "{name} <#94a3b8>({level}/{max})</#94a3b8>")
                        .replace("{name}", skillName)
                        .replace("{level}", String.valueOf(lv))
                        .replace("{max}", String.valueOf(max))
                : skillName;
        String descriptionRaw = String.join("\n", lines);
        AdvancementNodeSpec spec = AdvancementNodeSpec.builder(cn.nodeId())
                .parent(cn.primaryParentNodeId())
                .title(WeaveTextHelper.renderForPlayer(messages, player, titleRaw))
                .description(WeaveTextHelper.renderForPlayer(messages, player, descriptionRaw))
                .icon(WeaveTextHelper.buildPacketIcon(itemFactory, skill.display(), player, iconCache))
                .frame(toPacketFrame(skill.effectiveFrame()))
                .position(cn.x(), cn.y())
                .showToast(skill.graph().advancement().showToast())
                .hidden(hidden)
                .progress(Math.min(lv, max), max)
                .build();
        if (key != null
                && !CompiledPlaceholderTemplate.hasPotentialToken(titleRaw)
                && !CompiledPlaceholderTemplate.hasPotentialToken(descriptionRaw)) {
            skillSpecCache.put(key, spec);
        }
        return spec;
    }

    private static int dependencyHash(PlayerWeaveView profile, CompiledNode cn, SkillDefinition skill) {
        int h = 1;
        for (WeaveKey pk : skill.graph().parents()) {
            h = 31 * h + (profile.effectiveLevel(pk) > 0 ? 1 : 0);
        }
        for (WeaveKey ep : cn.extraParents()) {
            h = 31 * h + (profile.effectiveLevel(ep) > 0 ? 1 : 0);
        }
        for (WeaveKey rk : skill.unlockGate().requiredSkills()) {
            h = 31 * h + (profile.effectiveLevel(rk) > 0 ? 1 : 0);
        }
        for (var rd : skill.unlockGate().requiredDisciplines().entrySet()) {
            DisciplineProgress rdp = profile.disciplines().get(rd.getKey());
            h = 31 * h + ((rdp != null ? rdp.level() : 1) >= rd.getValue() ? 1 : 0);
        }
        for (WeaveKey ck : cn.allConflicts()) {
            h = 31 * h + (profile.effectiveLevel(ck) > 0 ? 1 : 0);
        }
        return h;
    }

    private AdvancementNodeSpec projectMilestone(
            PlayerWeaveView profile,
            MessageBundle messages,
            Locale locale,
            Player player,
            CompiledNode cn
    ) {
        SkillDefinition owner = cn.skill();
        MilestoneSpec ms = cn.milestone();
        String key = owner.id().asString() + ":" + ms.id();
        MilestoneProgress mp = profile.milestones().get(key);
        SkillProgress sp = profile.skills().get(owner.id());
        double curVal = mp != null ? mp.value()
                : (ms.counter() != null && sp != null ? sp.counters().getOrDefault(ms.counter(), 0.0) : 0.0);
        double target = Math.max(0.0, ms.target());
        boolean done = (mp != null && mp.isCompleted()) || (target > 0.0 && curVal >= target);
        int targetSteps = ms.type() == MilestoneSpec.Kind.COUNTER ? Math.max(1, Math.min(20, (int) Math.ceil(Math.max(1.0, target)))) : 1;
        int doneSteps = done ? targetSteps : (target > 0.0 ? Math.max(0, Math.min(targetSteps, (int) Math.floor((curVal / target) * targetSteps))) : 0);
        String title = ms.title() != null ? ms.title() : ms.id();
        String progressLine = rawOr(messages, locale, "advancement.milestone-progress", "<gray>{cur} / {target}</gray>")
                .replace("{cur}", WeaveTextHelper.fmt(curVal))
                .replace("{target}", WeaveTextHelper.fmt(ms.target()));
        String desc = (ms.description() != null ? ms.description() + "\n" : "") + progressLine;
        return AdvancementNodeSpec.builder(cn.nodeId())
                .parent(cn.primaryParentNodeId())
                .title(WeaveTextHelper.render(messages, locale, title))
                .description(WeaveTextHelper.render(messages, locale, desc))
                .icon(WeaveTextHelper.buildPacketIcon(itemFactory, owner.display(), player, iconCache))
                .frame(toPacketFrame(ms.frame()))
                .position(cn.x(), cn.y())
                .showToast(true)
                .hidden(profile.effectiveLevel(owner.id()) <= 0 && !done)
                .progress(doneSteps, targetSteps)
                .build();
    }

    private static AdvancementFrame toPacketFrame(WeaveSpecs.AdvancementFrame frame) {
        return switch (frame) {
            case GOAL -> AdvancementFrame.GOAL;
            case CHALLENGE -> AdvancementFrame.CHALLENGE;
            case TASK, AUTO -> AdvancementFrame.TASK;
        };
    }

    private void handleTabEvent(AdvancementTabEvent event) {
        if (event.action() != AdvancementTabEvent.Action.OPENED_TAB || event.tabId() == null) return;
        WeaveRegistrySnapshot snap = snapshotSupplier.get();
        if (snap == null || !snap.settings().advancementTabHintEnabled()) return;
        WeaveKey discId = rootIdToDiscipline.get(event.tabId());
        if (discId == null) return;
        DisciplineDefinition disc = snap.discipline(discId);
        if (disc == null) return;
        Player player = Bukkit.getPlayer(event.playerId());
        if (player == null || !player.isOnline()) return;
        scheduler.runForEntity(player, () -> {
            if (!player.isOnline()) return;
            MessageBundle messages = messagesSupplier.get();
            Locale locale = messages.resolveLocale(player);
            String dName = WeaveTextHelper.resolveMarkup(messages, locale, disc.display().name());
            String raw = rawOr(messages, locale, "advancement.tab-hint", "{name} (/weave open {discipline})")
                    .replace("{discipline}", disc.id().key())
                    .replace("{name}", dName);
            hud.pushActionBar(player, "adv_tab_hint", HudCompositor.Priority.HINT,
                    WeaveTextHelper.render(messages, locale, raw), 4000L);
        }, null);
    }

    private static String rawOr(MessageBundle messages, Locale locale, String key, String fallback) {
        String val = messages.raw(locale, key);
        return val != null ? val : fallback;
    }

    @Override
    public void close() {
        AutoCloseable handle = this.tabListenerHandle;
        this.tabListenerHandle = null;
        if (handle != null) {
            try { handle.close(); } catch (Exception ignored) {}
        }
        skillSpecCache.invalidateAll();
        itemFactory.clearCache();
    }
}

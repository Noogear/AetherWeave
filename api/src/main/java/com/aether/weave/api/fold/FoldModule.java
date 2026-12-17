package com.aether.weave.api.fold;

import com.aether.runtime.tag.HierarchicalTag;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DisplayMeta;
import com.aether.weave.api.model.WeaveSpecs;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Unified top-level module carrier for skills, runes, conduits, items, sets, statuses, entities, and global rules.
 */
public record FoldModule(
        WeaveKey id,
        AttachmentSpec attachment,
        DisplayMeta baseDisplay,
        Set<HierarchicalTag> baseTags,
        int maxLevel,
        int priority,
        Set<String> disableWorlds,
        List<StateDecl> states,
        List<AnchorDecl> anchors,
        List<FoldRule> rules,
        @Nullable String sourcePath
) {
    public FoldModule {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(attachment, "attachment");
        baseDisplay = baseDisplay != null ? baseDisplay : DisplayMeta.minimal(id.key());
        baseTags = baseTags != null ? Set.copyOf(baseTags) : Set.of();
        maxLevel = Math.max(1, maxLevel);
        disableWorlds = disableWorlds != null ? Set.copyOf(disableWorlds) : Set.of();
        states = states != null ? List.copyOf(states) : List.of();
        anchors = anchors != null ? List.copyOf(anchors) : List.of();
        rules = rules != null ? List.copyOf(rules) : List.of();
    }

    public boolean isWorldDisabled(@Nullable String worldName) {
        return worldName != null && disableWorlds.contains(worldName.toLowerCase(Locale.ROOT));
    }

    public boolean isSkill() {
        return attachment instanceof AttachmentSpec.Skill;
    }

    public boolean isRune() {
        return attachment instanceof AttachmentSpec.Rune;
    }

    public boolean isConduit() {
        return attachment instanceof AttachmentSpec.Conduit;
    }

    public @Nullable AttachmentSpec.Skill asSkill() {
        return attachment instanceof AttachmentSpec.Skill s ? s : null;
    }

    public @Nullable AttachmentSpec.Rune asRune() {
        return attachment instanceof AttachmentSpec.Rune r ? r : null;
    }

    public @Nullable AttachmentSpec.Conduit asConduit() {
        return attachment instanceof AttachmentSpec.Conduit c ? c : null;
    }

    /** Infers the effective advancement frame when {@code attachment} is a {@link AttachmentSpec.Skill}. */
    public WeaveSpecs.AdvancementFrame effectiveFrame() {
        AttachmentSpec.Skill sk = asSkill();
        if (sk == null) return WeaveSpecs.AdvancementFrame.TASK;
        WeaveSpecs.AdvancementFrame configured = sk.graph().advancement().frame();
        if (configured != WeaveSpecs.AdvancementFrame.AUTO) return configured;
        if (maxLevel == 1 || sk.graph().conflictGroup() != null) return WeaveSpecs.AdvancementFrame.CHALLENGE;
        for (FoldRule r : rules) {
            if (r.trigger() instanceof FoldTrigger.ActiveInput
                    || r.trigger() instanceof FoldTrigger.Charge
                    || r.trigger() instanceof FoldTrigger.Toggle) {
                return WeaveSpecs.AdvancementFrame.GOAL;
            }
        }
        return WeaveSpecs.AdvancementFrame.TASK;
    }
}

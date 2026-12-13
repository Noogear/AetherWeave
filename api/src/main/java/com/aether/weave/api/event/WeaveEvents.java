package com.aether.weave.api.event;

import com.aether.weave.api.WeaveKey;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

/**
 * Bukkit/Paper lifecycle events published by AetherWeave for third-party plugin integration.
 */
public final class WeaveEvents {
    private WeaveEvents() {}

    public static final class SkillLearnEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private final UUID playerId;
        private final WeaveKey skillId;
        private final int oldLevel;
        private final int newLevel;
        private boolean cancelled;

        public SkillLearnEvent(UUID playerId, WeaveKey skillId, int oldLevel, int newLevel) {
            this.playerId = playerId;
            this.skillId = skillId;
            this.oldLevel = oldLevel;
            this.newLevel = newLevel;
        }

        public UUID playerId() { return playerId; }
        public WeaveKey skillId() { return skillId; }
        public int oldLevel() { return oldLevel; }
        public int newLevel() { return newLevel; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    public static final class SkillUnlearnEvent extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        private final UUID playerId;
        private final WeaveKey skillId;
        private final int oldLevel;
        private final int newLevel;
        private final int refundedPoints;

        public SkillUnlearnEvent(UUID playerId, WeaveKey skillId, int oldLevel, int newLevel, int refundedPoints) {
            this.playerId = playerId;
            this.skillId = skillId;
            this.oldLevel = oldLevel;
            this.newLevel = newLevel;
            this.refundedPoints = refundedPoints;
        }

        public UUID playerId() { return playerId; }
        public WeaveKey skillId() { return skillId; }
        public int oldLevel() { return oldLevel; }
        public int newLevel() { return newLevel; }
        public int refundedPoints() { return refundedPoints; }
        @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    public static final class DisciplineLevelUpEvent extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        private final UUID playerId;
        private final WeaveKey disciplineId;
        private final int oldLevel;
        private final int newLevel;
        private final int pointsGranted;

        public DisciplineLevelUpEvent(UUID playerId, WeaveKey disciplineId, int oldLevel, int newLevel, int pointsGranted) {
            this.playerId = playerId;
            this.disciplineId = disciplineId;
            this.oldLevel = oldLevel;
            this.newLevel = newLevel;
            this.pointsGranted = pointsGranted;
        }

        public UUID playerId() { return playerId; }
        public WeaveKey disciplineId() { return disciplineId; }
        public int oldLevel() { return oldLevel; }
        public int newLevel() { return newLevel; }
        public int pointsGranted() { return pointsGranted; }
        @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    public static final class ReloadEvent extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        private final int disciplineCount;
        private final int skillCount;
        private final int augmentCount;

        public ReloadEvent(int disciplineCount, int skillCount, int augmentCount) {
            this.disciplineCount = disciplineCount;
            this.skillCount = skillCount;
            this.augmentCount = augmentCount;
        }

        public int disciplineCount() { return disciplineCount; }
        public int skillCount() { return skillCount; }
        public int augmentCount() { return augmentCount; }
        @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }
}

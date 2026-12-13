package com.aether.weave.plugin.storage;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Index;
import com.aether.database.annotation.Table;
import com.aether.database.annotation.TextSize;
import com.aether.database.annotation.Version;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Six normalized APT {@link Table} Java 25 records backing persistent player progression
 * ({@code 02-architecture-spec.md §4}). Table prefix defaults to {@code weave_}.
 */
public final class WeaveTables {
    private WeaveTables() {}

    @Table(value = "players", withoutRowId = true)
    public record PlayerRow(
            @Id UUID playerUuid,
            @Column(defaultSql = "0") double masterXp,
            @Column(defaultSql = "1") int masterLevel,
            @Column(defaultSql = "0") int globalPoints,
            @Column(length = 64) String activeLoadout,
            @Column(defaultSql = "0") int prestigeCount,
            @Column(text = TextSize.NORMAL) String settingsJson,
            @Version long version,
            @Column(defaultSql = "0") long updatedAt
    ) {}

    @Table(value = "disciplines", withoutRowId = true)
    @Index(name = "idx_disc_player", columns = {"player_uuid"})
    public record DisciplineRow(
            @Id UUID playerUuid,
            @Id @Column(length = 96) String disciplineId,
            @Column(defaultSql = "0") double xp,
            @Column(defaultSql = "1") int level,
            @Column(defaultSql = "0") int spendablePoints,
            @Column(defaultSql = "0") long unlockedAt
    ) {}

    @Table(value = "skills", withoutRowId = true)
    @Index(name = "idx_skills_player", columns = {"player_uuid"})
    public record SkillRow(
            @Id UUID playerUuid,
            @Id @Column(length = 128) String skillId,
            @Column(defaultSql = "1") int learnedLevel,
            @Column(defaultSql = "0") double masteryXp,
            @Column(defaultSql = "0") int masteryLevel,
            @Column(defaultSql = "1") boolean equipped,
            @Column(text = TextSize.NORMAL) String socketsJson,
            @Column(text = TextSize.NORMAL) String preferencesJson,
            @Column(text = TextSize.NORMAL) String countersJson,
            @Nullable @Column(text = TextSize.NORMAL) String refundReceiptJson,
            @Column(defaultSql = "0") long unlockedAt
    ) {}

    @Table(value = "loadouts", withoutRowId = true)
    @Index(name = "idx_loadouts_player", columns = {"player_uuid"})
    public record LoadoutRow(
            @Id UUID playerUuid,
            @Id @Column(length = 64) String loadoutId,
            @Column(length = 96) String name,
            @Column(text = TextSize.NORMAL) String equippedSkillsJson,
            @Column(text = TextSize.NORMAL) String bindingsJson,
            @Column(text = TextSize.NORMAL) String loomBoardJson
    ) {}

    @Table(value = "milestones", withoutRowId = true)
    @Index(name = "idx_milestones_player", columns = {"player_uuid"})
    public record MilestoneRow(
            @Id UUID playerUuid,
            @Id @Column(length = 160) String milestoneId,
            @Column(defaultSql = "0") double progressValue,
            @Column(defaultSql = "0") long completedAt
    ) {}

    @Table(value = "augments_unlocked", withoutRowId = true)
    @Index(name = "idx_augments_player", columns = {"player_uuid"})
    public record AugmentUnlockedRow(
            @Id UUID playerUuid,
            @Id @Column(length = 128) String augmentId,
            @Column(defaultSql = "1") int tier,
            @Column(defaultSql = "0") int copies,
            @Column(defaultSql = "0") long unlockedAt
    ) {}
}

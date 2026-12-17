package com.aether.weave.plugin.fold;

import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.spi.StrandRuntime.TriggerPayload;
import com.aether.weave.api.spi.StrandRuntime.WeaveServices;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Shared read-only Paper frame view implemented by both {@link PaperFoldRuntimeContext} (hot Hidden Class
 * execution path) and {@link FoldConditionEvaluator} (XP sources &amp; SPI condition bridges), allowing
 * open {@code FoldMetric}/{@code FoldEntityCheck}/{@code FoldEventModifier} implementations to work uniformly.
 */
public interface PaperContextView extends FoldRuntimeContext {
    Player actor();
    @Nullable LivingEntity currentTarget();
    TriggerPayload payload();
    @Nullable WeaveServices services();
    int currentTargetIndex();
    int currentTargetCount();
    double sigArg(int index);
    double distanceToCurrentTarget();
    default void recordAction() {}
}

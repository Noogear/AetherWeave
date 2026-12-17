package com.aether.weave.plugin.mechanic.action;

import com.aether.config.node.ConfigNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AlgebraicLaw;
import com.aether.weave.api.fold.FoldAction;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldExec.ActionExec1O;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;
import com.aether.weave.plugin.fold.PaperFoldRuntimeContext;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Function;

import static com.aether.weave.api.fold.registry.FoldStepSchema.map;
import static com.aether.weave.api.fold.registry.FoldStepSchema.req;
import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.str;

/**
 * First-class open {@link FoldActionType} for {@code trigger_skill} (migrated from deleted
 * {@code ControlFlowEffects}), compiled directly into JDK 25 Hidden Classes via {@code Exec1O}.
 */
public final class TriggerSkillAction implements FoldActionType<TriggerSkillAction.Node> {

    public record Node(String skillIdRaw) implements FoldAction {
        @Override public String actionTypeId() { return "trigger_skill"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    private static final ActionExec1O EXEC = (ctx, _, _, obj) -> {
        if (obj instanceof WeaveKey key && ctx instanceof PaperFoldRuntimeContext p) {
            p.triggerSkill(key);
        }
    };

    private static final StepSpec SCHEMA = new StepSpec(
            "trigger_skill", List.of("trigger-skill"), "signal", "触发联动技能",
            "触发技能 {skill}", false, false, map("skill", ""),
            List.of(req("skill", "目标技能 ID", "text", "", "例: warrior:slash"))
    );

    @Override public String id() { return "trigger_skill"; }
    @Override public List<String> aliases() { return List.of("trigger-skill"); }
    @Override public StepSpec stepSchema() { return SCHEMA; }

    @Override
    public @Nullable Node parse(String invokedKey, ConfigNode value, @Nullable ConfigNode.MapNode map,
                                @Nullable String scalar, Function<@Nullable ConfigNode, TargetExpr> targetParser) {
        String raw = map != null ? str(map, "skill", str(map, "value", "")) : (scalar != null ? scalar : "");
        if (raw.isBlank()) return null;
        return new Node(raw.trim());
    }

    @Override
    public LoweredActionSpec lower(Node action, ActionLowerContext ctx) {
        WeaveKey key = WeaveKey.tryParse(action.skillIdRaw(), WeaveKey.DEFAULT_NAMESPACE);
        return new LoweredActionSpec(
                this, -1, false, false, false,
                EMPTY_MATH, EMPTY_MATH,
                new Object[]{key},
                new String[]{"trigSkill:" + action.skillIdRaw()},
                new ExecBinding.Exec1O(EXEC),
                "trigger_skill:" + action.skillIdRaw(),
                null
        );
    }
}

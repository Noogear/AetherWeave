package com.aether.weave.engine.fold.builtin;

import com.aether.config.node.ConfigNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AlgebraicLaw;
import com.aether.weave.api.fold.FoldAction;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.toRawMap;

/**
 * Adapts any Tier-3 stateful {@link MechanicModule} into a standard open {@link FoldActionType}
 * so built-in {@code :content} kernels and addon modules participate uniformly in {@code FoldRegistry}.
 */
public final class ModuleActionAdapter implements FoldActionType<ModuleActionAdapter.ModuleAction> {

    private static final FoldExec.ActionExec1O EXEC = (ctx, buf, _, compiled) -> ctx.invokeAtomicEffect(buf, compiled);

    public record ModuleAction(String actionTypeId, WeaveKey moduleId, @Nullable TargetExpr target, Map<String, Object> config)
            implements FoldAction {
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.ORDERED_BARRIER; }
    }

    private final MechanicModule module;
    private final String primaryId;
    private final List<String> aliases;

    public ModuleActionAdapter(MechanicModule module) {
        this.module = Objects.requireNonNull(module, "module");
        this.primaryId = module.id().asString();
        this.aliases = List.of(module.id().key());
    }

    public MechanicModule module() { return module; }

    @Override public String id() { return primaryId; }
    @Override public List<String> aliases() { return aliases; }
    @Override public boolean isCombatAction() { return true; }

    @Override
    public ModuleAction parse(String invokedKey, ConfigNode rawValue, @Nullable ConfigNode.MapNode mapNode,
                              @Nullable String scalarValue, Function<@Nullable ConfigNode, TargetExpr> targetParser) {
        TargetExpr target = mapNode != null && mapNode.child("target") != null ? targetParser.apply(mapNode.child("target")) : null;
        Map<String, Object> cfg = mapNode != null ? toRawMap(mapNode) : Map.of();
        return new ModuleAction(primaryId, module.id(), target, cfg);
    }

    @Override
    public LoweredActionSpec lower(ModuleAction action, ActionLowerContext ctx) {
        TargetExpr target = action.target() != null ? action.target() : TargetExpr.Self.INSTANCE;
        int buf = ctx.resolveTargetBuf(target);
        Object handle = ctx.compileContext().compileAtomicModule(action.moduleId(), action.config(), ctx.t1Constants());
        ctx.invalidateActiveQueries();
        return new LoweredActionSpec(this, buf, false, true, false,
                EMPTY_MATH, EMPTY_MATH, new Object[]{handle}, new String[]{"mod:" + action.moduleId()},
                new ExecBinding.Exec1O(EXEC), null, action.moduleId());
    }
}

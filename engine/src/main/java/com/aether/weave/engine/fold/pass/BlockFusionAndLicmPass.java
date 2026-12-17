package com.aether.weave.engine.fold.pass;

import com.aether.math.MathNode;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.StateDecl;
import com.aether.weave.api.fold.registry.FoldActionType.LoweredActionSpec;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.FoldFormulaBinder;
import com.aether.weave.engine.fold.FoldIr.DagNode;
import com.aether.weave.engine.fold.FoldIr.LoweredOp;
import com.aether.weave.engine.fold.FoldOptimizer.Telemetry;
import com.aether.weave.engine.fold.builtin.BuiltinCombatActions.DamageMeta;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinStateWriteAction.StateWriteMeta;

import java.util.*;

/**
 * Pass 7b (generic target-loop grouping + LICM over {@code dArgs}/{@code iArgs}) &amp; Pass 8
 * (generic algebraic fusion via {@link com.aether.weave.api.fold.registry.FoldActionType#tryFuse},
 * backward DSE, and Tier-B multi-branch dynamic damage staging &amp; flush insertion).
 */
public final class BlockFusionAndLicmPass {

    private BlockFusionAndLicmPass() {}

    public static List<LoweredOp> fuseAndOptimizeBlock(List<LoweredOp> rawOps, Telemetry stats) {
        return fuseAndOptimizeBlock(rawOps, BuiltinFoldRegistry.sharedDefaults(), stats);
    }

    public static List<LoweredOp> fuseAndOptimizeBlock(List<LoweredOp> rawOps, FoldRegistry registry, Telemetry stats) {
        if (rawOps.isEmpty()) return List.of();

        List<LoweredOp> fused = new ArrayList<>(rawOps.size());
        Map<String, Integer> fusionIndex = new HashMap<>();
        Map<String, Integer> lastPlayerStateWrite = new HashMap<>();

        for (LoweredOp op : rawOps) {
            if (op.isBarrier()) {
                if (op instanceof LoweredOp.LoweredAction act
                        && act.metadata() instanceof StateWriteMeta sw
                        && sw.scope() == StateDecl.Scope.PLAYER
                        && sw.op() == MutationNode.StateWrite.Op.SET) {
                    String sk = sw.scope().ordinal() + ":" + sw.stateSlot();
                    Integer prevIdx = lastPlayerStateWrite.get(sk);
                    MathNode valNode = sw.isDouble() ? act.dArgs()[0] : act.iArgs()[0];
                    if (prevIdx != null && !readsPlayerState(valNode, sw.stateSlot())) {
                        fused.set(prevIdx, null);
                        stats.deadStoresEliminated++;
                    }
                    lastPlayerStateWrite.put(sk, fused.size());
                } else {
                    lastPlayerStateWrite.clear();
                }
                fusionIndex.clear();
                fused.add(op);
                continue;
            }
            lastPlayerStateWrite.clear();

            if (op instanceof LoweredOp.LoweredAction act && act.fusionKey() != null) {
                Integer prevIdx = fusionIndex.get(act.fusionKey());
                if (prevIdx != null) {
                    LoweredOp.LoweredAction prev = (LoweredOp.LoweredAction) fused.get(prevIdx);
                    LoweredActionSpec merged = act.type().tryFuse(prev.spec(), act.spec());
                    if (merged != null) {
                        fused.set(prevIdx, new LoweredOp.LoweredAction(merged));
                        if (merged.metadata() instanceof DamageMeta) {
                            stats.staticDamagesFused++;
                        }
                        continue;
                    }
                }
                fusionIndex.put(act.fusionKey(), fused.size());
            }
            fused.add(op);
        }

        List<LoweredOp> compacted = new ArrayList<>(fused.size());
        for (LoweredOp op : fused) {
            if (op != null) compacted.add(op);
        }

        List<LoweredOp> looped = groupTargetLoopsWithLicm(compacted, registry);

        Set<Integer> usedBufs = new HashSet<>();
        for (LoweredOp op : looped) collectReadBufs(op, usedBufs);
        List<LoweredOp> live = new ArrayList<>(looped.size());
        for (LoweredOp op : looped) {
            if (op instanceof LoweredOp.QueryOp q && !usedBufs.contains(q.bufSlot())) {
                stats.deadStoresEliminated++;
                continue;
            }
            live.add(op);
        }
        return live;
    }

    public static int countDamageSites(DagNode node) {
        return switch (node) {
            case DagNode.Noop _ -> 0;
            case DagNode.Seq s -> s.children().stream().mapToInt(BlockFusionAndLicmPass::countDamageSites).sum();
            case DagNode.Branch br -> countDamageSites(br.onTrue()) + countDamageSites(br.onFalse());
            case DagNode.SwitchInt sw -> sw.branches().stream().mapToInt(BlockFusionAndLicmPass::countDamageSites).sum()
                    + countDamageSites(sw.defaultBranch());
            case DagNode.Block blk -> countDamageSitesInOps(blk.ops());
        };
    }

    public static DagNode enableStagedDamageAndFlushes(DagNode root) {
        DagNode marked = markStagedInDag(root);
        DagNode flushBlock = new DagNode.Block(List.of(LoweredOp.FlushStagedDamageOp.INSTANCE));
        if (marked instanceof DagNode.Seq(List<DagNode> ch)) {
            List<DagNode> next = new ArrayList<>(ch.size() + 1);
            next.addAll(ch);
            next.add(flushBlock);
            return new DagNode.Seq(next);
        }
        return new DagNode.Seq(List.of(marked, flushBlock));
    }

    public static List<LoweredOp> markStagedAndAppendFlush(List<LoweredOp> ops) {
        List<LoweredOp> marked = markStagedInOps(ops);
        List<LoweredOp> out = new ArrayList<>(marked.size() + 1);
        out.addAll(marked);
        out.add(LoweredOp.FlushStagedDamageOp.INSTANCE);
        return out;
    }

    public static int countDamageSitesInOps(List<LoweredOp> ops) {
        int count = 0;
        for (LoweredOp op : ops) {
            if (op instanceof LoweredOp.LoweredAction a && a.metadata() instanceof DamageMeta) count++;
            else if (op instanceof LoweredOp.ForEachTarget fe) count += countDamageSitesInOps(fe.body());
            else if (op instanceof LoweredOp.GuardGate gg) count += countDamageSitesInOps(gg.body());
        }
        return count;
    }

    private static List<LoweredOp> groupTargetLoopsWithLicm(List<LoweredOp> ops, FoldRegistry registry) {
        List<LoweredOp> out = new ArrayList<>(ops.size());
        int i = 0;
        while (i < ops.size()) {
            LoweredOp cur = ops.get(i);
            int loopBuf = targetLoopBufSlot(cur);
            if (loopBuf < 0) {
                out.add(cur);
                i++;
                continue;
            }
            List<LoweredOp> body = new ArrayList<>();
            while (i < ops.size() && targetLoopBufSlot(ops.get(i)) == loopBuf) {
                body.add(ops.get(i));
                i++;
            }
            List<LoweredOp.ForEachTarget.HoistedExpr> hoisted = new ArrayList<>();
            Map<String, Integer> hoistedByKey = new LinkedHashMap<>();
            List<LoweredOp> rewrittenBody = new ArrayList<>(body.size());
            for (LoweredOp sub : body) {
                rewrittenBody.add(hoistInvariants(sub, registry, hoisted, hoistedByKey));
            }
            out.add(new LoweredOp.ForEachTarget(loopBuf, hoisted, rewrittenBody));
        }
        return out;
    }

    private static int targetLoopBufSlot(LoweredOp op) {
        return (op instanceof LoweredOp.LoweredAction a && a.inTargetLoop()) ? a.bufSlot() : -1;
    }

    private static LoweredOp hoistInvariants(
            LoweredOp op,
            FoldRegistry registry,
            List<LoweredOp.ForEachTarget.HoistedExpr> hoisted,
            Map<String, Integer> byKey
    ) {
        if (!(op instanceof LoweredOp.LoweredAction act)) return op;
        MathNode[] dArgs = act.dArgs();
        MathNode[] iArgs = act.iArgs();
        if (dArgs.length == 0 && iArgs.length == 0) return op;

        MathNode[] nextD = dArgs.length == 0 ? dArgs : new MathNode[dArgs.length];
        for (int i = 0; i < dArgs.length; i++) nextD[i] = maybeHoist(dArgs[i], registry, hoisted, byKey);
        MathNode[] nextI = iArgs.length == 0 ? iArgs : new MathNode[iArgs.length];
        for (int i = 0; i < iArgs.length; i++) nextI[i] = maybeHoist(iArgs[i], registry, hoisted, byKey);
        return new LoweredOp.LoweredAction(act.spec().withArgs(nextD, nextI), act.condyHandleIndices(), act.condyExecIdx());
    }

    private static MathNode maybeHoist(
            MathNode expr,
            FoldRegistry registry,
            List<LoweredOp.ForEachTarget.HoistedExpr> hoisted,
            Map<String, Integer> byKey
    ) {
        if (FoldFormulaBinder.isTargetInvariant(expr, registry) && FoldFormulaBinder.isWorthHoisting(expr)) {
            String key = expr.toString();
            Integer reg = byKey.get(key);
            if (reg == null) {
                reg = hoisted.size();
                hoisted.add(new LoweredOp.ForEachTarget.HoistedExpr(reg, expr));
                byKey.put(key, reg);
            }
            return new MathNode.VariableNode(FoldFormulaBinder.VAR_HOIST, reg, Double.NaN);
        }
        return expr;
    }

    private static DagNode markStagedInDag(DagNode node) {
        return switch (node) {
            case DagNode.Noop n -> n;
            case DagNode.Seq s -> new DagNode.Seq(s.children().stream().map(BlockFusionAndLicmPass::markStagedInDag).toList());
            case DagNode.Branch br -> new DagNode.Branch(br.test(), markStagedInDag(br.onTrue()), markStagedInDag(br.onFalse()));
            case DagNode.SwitchInt sw -> new DagNode.SwitchInt(sw.scope(), sw.stateSlot(), sw.keys(),
                    sw.branches().stream().map(BlockFusionAndLicmPass::markStagedInDag).toList(), markStagedInDag(sw.defaultBranch()));
            case DagNode.Block blk -> new DagNode.Block(markStagedInOps(blk.ops()));
        };
    }

    private static List<LoweredOp> markStagedInOps(List<LoweredOp> ops) {
        List<LoweredOp> out = new ArrayList<>(ops.size() + 2);
        boolean dirtyDamage = false;
        for (LoweredOp op : ops) {
            if (op.isBarrier() && dirtyDamage) {
                out.add(LoweredOp.FlushStagedDamageOp.INSTANCE);
                dirtyDamage = false;
            }
            switch (op) {
                case LoweredOp.LoweredAction a when a.metadata() instanceof DamageMeta dm -> {
                    out.add(new LoweredOp.LoweredAction(a.spec().withMetadata(dm.asStaged()), a.condyHandleIndices(), a.condyExecIdx()));
                    dirtyDamage = true;
                }
                case LoweredOp.ForEachTarget fe -> {
                    List<LoweredOp> sub = markStagedInOps(fe.body());
                    out.add(new LoweredOp.ForEachTarget(fe.bufSlot(), fe.hoisted(), sub));
                    if (countDamageSitesInOps(fe.body()) > 0) dirtyDamage = true;
                }
                case LoweredOp.GuardGate gg -> {
                    List<LoweredOp> sub = markStagedInOps(gg.body());
                    out.add(new LoweredOp.GuardGate(gg.gateId(), gg.cooldownMs(), gg.maxCharges(), gg.gateHandle(), sub));
                    if (countDamageSitesInOps(gg.body()) > 0) dirtyDamage = true;
                }
                default -> out.add(op);
            }
        }
        return out;
    }

    private static void collectReadBufs(LoweredOp op, Set<Integer> out) {
        switch (op) {
            case LoweredOp.QueryOp _, LoweredOp.FlushStagedDamageOp _, LoweredOp.DeliverOp _ -> {}
            case LoweredOp.ForEachTarget fe -> {
                out.add(fe.bufSlot());
                for (LoweredOp s : fe.body()) collectReadBufs(s, out);
            }
            case LoweredOp.GuardGate gg -> { for (LoweredOp s : gg.body()) collectReadBufs(s, out); }
            case LoweredOp.LoweredAction a -> { if (a.bufSlot() >= 0) out.add(a.bufSlot()); }
        }
    }

    private static boolean readsPlayerState(MathNode node, int stateSlot) {
        return switch (node) {
            case MathNode.LiteralNode _ -> false;
            case MathNode.VariableNode v -> (FoldFormulaBinder.VAR_PLAYER_INT.equals(v.name())
                    || FoldFormulaBinder.VAR_PLAYER_DOUBLE.equals(v.name())) && v.index() == stateSlot;
            case MathNode.UnaryNode u -> readsPlayerState(u.operand(), stateSlot);
            case MathNode.BinaryNode b -> readsPlayerState(b.left(), stateSlot) || readsPlayerState(b.right(), stateSlot);
            case MathNode.FunctionNode f -> f.arguments().stream().anyMatch(a -> readsPlayerState(a, stateSlot));
            case MathNode.TernaryNode t -> readsPlayerState(t.condition(), stateSlot)
                    || readsPlayerState(t.trueExpr(), stateSlot)
                    || readsPlayerState(t.falseExpr(), stateSlot);
        };
    }
}

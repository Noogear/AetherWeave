package com.aether.weave.engine.fold;

import com.aether.math.MathNode;
import com.aether.math.Operator;
import com.aether.weave.api.fold.CompiledTriggerHandler;
import com.aether.weave.api.fold.registry.FoldActionType.LoweredActionSpec;
import com.aether.weave.api.fold.registry.FoldMetric;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.engine.fold.FoldIr.*;
import com.aether.weave.engine.fold.builtin.BuiltinCombatActions.DamageMeta;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import com.aether.weave.engine.fold.builtin.BuiltinStateWriteAction.StateWriteMeta;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Pass 9 — Post-Optimization Positional Constant Lifter &amp; Structural Archetype Fingerprinter.
 *
 * <p>Generically lifts numeric literals across {@code dArgs[]}/{@code iArgs[]} into shared
 * {@code double[] dConsts}/{@code int[] iConsts} arrays and interns open registry SAM handles
 * ({@code ActionExec*}, {@code MetricReader}, {@code EntityChecker}, {@code EventModifierApplier},
 * {@code TargetPopulator}, {@code DeliveryExecutor}) into Hidden Class {@code classData} via
 * Java 25 {@code BSM_CLASS_DATA_AT} condy.
 */
public final class ConstantLifter {

    private ConstantLifter() {}

    public static LiftedProgram lift(DagNode root) {
        return lift(root, BuiltinFoldRegistry.sharedDefaults());
    }

    public static LiftedProgram lift(DagNode root, FoldRegistry registry) {
        State st = new State(registry, new ArrayList<>(), new ArrayList<>());
        DagNode lifted = liftDag(root, st);
        double[] dArr = st.dConsts.isEmpty() ? CompiledTriggerHandler.EMPTY_DOUBLES : toDoubleArray(st.dConsts);
        int[] iArr = st.iConsts.isEmpty() ? CompiledTriggerHandler.EMPTY_INTS : toIntArray(st.iConsts);
        return new LiftedProgram(
                lifted,
                st.shape.toString(),
                dArr,
                iArr,
                List.copyOf(st.classData),
                st.maxBufSlots,
                st.maxHoistedRegs
        );
    }

    private static final class State {
        final FoldRegistry registry;
        final StringBuilder shape = new StringBuilder(256);
        final List<Double> dConsts;
        final List<Integer> iConsts;
        final List<Object> classData = new ArrayList<>();
        final IdentityHashMap<Object, Integer> classDataIndex = new IdentityHashMap<>();
        int maxBufSlots = 0;
        int maxHoistedRegs = 0;

        State(FoldRegistry registry, List<Double> dConsts, List<Integer> iConsts) {
            this.registry = registry;
            this.dConsts = dConsts;
            this.iConsts = iConsts;
        }

        int addDouble(double v) {
            int idx = dConsts.size();
            dConsts.add(v);
            shape.append("DC").append(idx).append(';');
            return idx;
        }

        int addInt(int v) {
            int idx = iConsts.size();
            iConsts.add(v);
            shape.append("IC").append(idx).append(';');
            return idx;
        }

        int internClassData(Object obj, String identityTag) {
            if (obj == null) {
                shape.append("CD-;");
                return -1;
            }
            Integer existing = classDataIndex.get(obj);
            if (existing != null) {
                shape.append("CD").append(existing).append(';');
                return existing;
            }
            int idx = classData.size();
            classData.add(obj);
            classDataIndex.put(obj, idx);
            shape.append("CD").append(idx).append('[').append(identityTag).append("];");
            return idx;
        }

        int internSingleton(Object obj, String prefix) {
            if (obj == null) {
                shape.append("CD-;");
                return -1;
            }
            return internClassData(obj, prefix + "@" + Integer.toHexString(System.identityHashCode(obj)));
        }

        void trackBuf(int bufSlot) {
            if (bufSlot + 1 > maxBufSlots) maxBufSlots = bufSlot + 1;
        }

        void trackReg(int regIdx) {
            if (regIdx + 1 > maxHoistedRegs) maxHoistedRegs = regIdx + 1;
        }
    }

    private static DagNode liftDag(DagNode node, State st) {
        return switch (node) {
            case DagNode.Noop n -> {
                st.shape.append("N;");
                yield n;
            }
            case DagNode.Seq seq -> {
                st.shape.append("S[");
                List<DagNode> next = new ArrayList<>(seq.children().size());
                for (DagNode c : seq.children()) next.add(liftDag(c, st));
                st.shape.append("];");
                yield new DagNode.Seq(next);
            }
            case DagNode.Branch br -> {
                st.shape.append("BR(");
                CompiledPred p = liftPred(br.test(), st);
                st.shape.append('?');
                DagNode t = liftDag(br.onTrue(), st);
                st.shape.append(':');
                DagNode f = liftDag(br.onFalse(), st);
                st.shape.append(");");
                yield new DagNode.Branch(p, t, f);
            }
            case DagNode.SwitchInt sw -> {
                st.shape.append("SW(").append(sw.scope().ordinal()).append(',').append(sw.stateSlot()).append(':');
                int[] keys = sw.keys();
                List<DagNode> next = new ArrayList<>(sw.branches().size());
                for (int i = 0; i < keys.length; i++) {
                    st.shape.append(keys[i]).append("->");
                    next.add(liftDag(sw.branches().get(i), st));
                }
                st.shape.append("D->");
                DagNode def = liftDag(sw.defaultBranch(), st);
                st.shape.append(");");
                yield new DagNode.SwitchInt(sw.scope(), sw.stateSlot(), keys, next, def);
            }
            case DagNode.Block blk -> {
                st.shape.append("B[");
                List<LoweredOp> next = new ArrayList<>(blk.ops().size());
                for (LoweredOp op : blk.ops()) next.add(liftOp(op, st));
                st.shape.append("];");
                yield new DagNode.Block(next);
            }
        };
    }

    private static CompiledPred liftPred(CompiledPred pred, State st) {
        return switch (pred) {
            case CompiledPred.BitmaskCheck bm -> {
                st.shape.append("BM").append(bm.wordIndex()).append(':')
                        .append(Long.toHexString(bm.reqMask())).append(':')
                        .append(Long.toHexString(bm.forbMask())).append(';');
                yield bm;
            }
            case CompiledPred.StateCmp sc -> {
                st.shape.append("SC").append(sc.scope().ordinal()).append(',')
                        .append(sc.stateSlot()).append(',').append(sc.isDouble() ? 'D' : 'I')
                        .append(sc.op().ordinal()).append('(');
                MathNode rhs = liftMath(sc.rhs(), st);
                st.shape.append(");");
                yield new CompiledPred.StateCmp(sc.scope(), sc.stateSlot(), sc.isDouble(), sc.op(), rhs);
            }
            case CompiledPred.AnchorCheck ac -> {
                st.shape.append("AC").append(ac.anchorSlot()).append(';');
                yield ac;
            }
            case CompiledPred.MetricCmp mc -> {
                st.shape.append("MC");
                int readerIdx = st.internSingleton(mc.metric().reader(), "m:" + mc.metric().id());
                st.shape.append(',').append(mc.op().ordinal()).append('(');
                MathNode rhs = liftMath(mc.rhs(), st);
                st.shape.append(");");
                yield new CompiledPred.MetricCmp(mc.metric(), mc.op(), rhs, readerIdx);
            }
            case CompiledPred.DistCmp dc -> {
                st.shape.append("DCMP").append(dc.originAKind()).append(',').append(dc.originASlot())
                        .append(',').append(dc.originBKind()).append(',').append(dc.originBSlot())
                        .append(',').append(dc.op().ordinal()).append('(');
                MathNode rhs = liftMath(dc.rhs(), st);
                st.shape.append(");");
                yield new CompiledPred.DistCmp(dc.originAKind(), dc.originASlot(), dc.originBKind(), dc.originBSlot(), dc.op(), rhs);
            }
            case CompiledPred.EntityPred ep -> {
                st.shape.append("EP");
                int chkIdx = st.internSingleton(ep.check().checker(), "ec:" + ep.check().id());
                int argIdx = st.internClassData(ep.compiledArg(), ep.argKey());
                yield new CompiledPred.EntityPred(ep.check(), ep.compiledArg(), ep.argKey(), chkIdx, argIdx);
            }
            case CompiledPred.ChancePred ch -> {
                st.shape.append("CH(");
                MathNode p = liftMath(ch.prob(), st);
                st.shape.append(");");
                yield new CompiledPred.ChancePred(p, ch.uniqueId());
            }
            case CompiledPred.PapiCmp pc -> {
                st.shape.append("PAPI").append(pc.papiSlot()).append(',').append(pc.op().ordinal())
                        .append(':').append(pc.expected()).append(';');
                yield pc;
            }
            case CompiledPred.CustomPred cp -> {
                st.shape.append("SPI:");
                int cdIdx = st.internClassData(cp.compiledCondition(), cp.condKey());
                yield new CompiledPred.CustomPred(Integer.toString(cdIdx), cp.compiledCondition());
            }
        };
    }

    private static LoweredOp liftOp(LoweredOp op, State st) {
        return switch (op) {
            case LoweredOp.QueryOp q -> {
                st.trackBuf(q.bufSlot());
                st.shape.append("Q").append(q.kind().ordinal()).append(',').append(q.bufSlot())
                        .append(',').append(q.originAKind()).append(',').append(q.originASlot())
                        .append(',').append(q.originBKind()).append(',').append(q.originBSlot())
                        .append(',').append(q.teamOrdinal()).append(',').append(q.excludePassive() ? 1 : 0)
                        .append(',').append(q.sortOrdinal()).append('(');
                MathNode pA = q.paramA() != null ? liftMath(q.paramA(), st) : null;
                MathNode pB = q.paramB() != null ? liftMath(q.paramB(), st) : null;
                MathNode maxN = q.maxOrBounces() != null ? liftIntMath(q.maxOrBounces(), st) : null;
                Object custom = q.customTargeter();
                if (custom != null) {
                    custom = st.internClassData(custom, q.canonicalQueryKey());
                }
                int popIdx = q.selectorPopulator() != null
                        ? st.internSingleton(q.selectorPopulator(), "sel:" + q.canonicalQueryKey())
                        : -1;
                st.shape.append(");");
                yield new LoweredOp.QueryOp(q.bufSlot(), q.kind(), q.canonicalQueryKey(),
                        q.originAKind(), q.originASlot(), q.originBKind(), q.originBSlot(),
                        pA, pB, q.teamOrdinal(), q.excludePassive(), maxN, q.sortOrdinal(),
                        custom, q.selectorPopulator(), popIdx);
            }
            case LoweredOp.GuardGate g -> {
                st.shape.append("GT").append(g.gateId()).append('(');
                MathNode cd = liftMath(g.cooldownMs(), st);
                MathNode chg = liftIntMath(g.maxCharges(), st);
                Object handle = g.gateHandle();
                if (handle != null) {
                    handle = st.internClassData(handle, "gate:" + g.gateId());
                }
                st.shape.append("){");
                List<LoweredOp> nextBody = new ArrayList<>(g.body().size());
                for (LoweredOp sub : g.body()) nextBody.add(liftOp(sub, st));
                st.shape.append("};");
                yield new LoweredOp.GuardGate(g.gateId(), cd, chg, handle, nextBody);
            }
            case LoweredOp.DeliverOp dl -> {
                st.shape.append("DLV").append(dl.hasAnchorSpawn() ? '1' : '0').append('(');
                int execIdx = st.internSingleton(dl.deliveryType().executor(), "dlv:" + dl.deliveryType().id());
                int specIdx = st.internClassData(dl.compiledDelivery(), "dlvSpec:" + dl.deliveryType().id() + ":" + dl.compiledDelivery());
                // Lift nested delivery body against the SAME shared dConsts / iConsts pools so
                // Lv.1..Lv.5 players share BOTH the outer and inner Hidden Class archetypes!
                State subState = new State(st.registry, st.dConsts, st.iConsts);
                DagNode subLiftedDag = liftDag(new DagNode.Block(dl.body()), subState);
                LiftedProgram subProgram = new LiftedProgram(
                        subLiftedDag,
                        "DLVBODY|" + subState.shape,
                        CompiledTriggerHandler.EMPTY_DOUBLES,
                        CompiledTriggerHandler.EMPTY_INTS,
                        List.copyOf(subState.classData),
                        subState.maxBufSlots,
                        subState.maxHoistedRegs
                );
                CompiledTriggerHandler bodyHandler = FoldBytecodeCompiler.compile(subProgram).handler();
                int bodyIdx = st.internClassData(bodyHandler, subProgram.shapeKey());
                st.shape.append(");");
                yield new LoweredOp.DeliverOp(dl.deliveryType(), dl.compiledDelivery(), dl.hasAnchorSpawn(),
                        dl.body(), execIdx, specIdx, bodyIdx);
            }
            case LoweredOp.ForEachTarget fe -> {
                st.trackBuf(fe.bufSlot());
                st.shape.append("FE").append(fe.bufSlot()).append('[');
                List<LoweredOp.ForEachTarget.HoistedExpr> nextHoisted = new ArrayList<>(fe.hoisted().size());
                for (var h : fe.hoisted()) {
                    st.trackReg(h.localRegIndex());
                    st.shape.append("H").append(h.localRegIndex()).append('=');
                    nextHoisted.add(new LoweredOp.ForEachTarget.HoistedExpr(h.localRegIndex(), liftMath(h.expr(), st)));
                }
                st.shape.append("]{");
                List<LoweredOp> nextBody = new ArrayList<>(fe.body().size());
                for (LoweredOp sub : fe.body()) nextBody.add(liftOp(sub, st));
                st.shape.append("};");
                yield new LoweredOp.ForEachTarget(fe.bufSlot(), nextHoisted, nextBody);
            }
            case LoweredOp.FlushStagedDamageOp f -> {
                st.shape.append("FLS;");
                yield f;
            }
            case LoweredOp.LoweredAction act -> liftAction(act, st);
        };
    }

    private static LoweredOp.LoweredAction liftAction(LoweredOp.LoweredAction act, State st) {
        LoweredActionSpec spec = act.spec();
        if (spec.bufSlot() >= 0) st.trackBuf(spec.bufSlot());
        st.shape.append("ACT:").append(spec.type().id()).append(',')
                .append(spec.bufSlot()).append(',').append(spec.inTargetLoop() ? 1 : 0).append(':');
        appendMetaShape(spec.metadata(), st.shape);

        int execIdx = -1;
        Object execHandle = spec.binding().handleObject();
        if (execHandle != null) {
            execIdx = st.internSingleton(execHandle, "ex:" + spec.type().id());
        }

        Object[] handles = spec.condyHandles();
        String[] tags = spec.condyTags();
        int[] handleIndices = handles.length == 0 ? FoldIr.EMPTY_INT_INDICES : new int[handles.length];
        for (int i = 0; i < handles.length; i++) {
            String tag = i < tags.length ? tags[i] : ("h" + i);
            handleIndices[i] = st.internClassData(handles[i], tag);
        }

        MathNode[] dArgs = spec.dArgs();
        MathNode[] nextD = dArgs.length == 0 ? dArgs : new MathNode[dArgs.length];
        st.shape.append("D(");
        for (int i = 0; i < dArgs.length; i++) nextD[i] = liftMath(dArgs[i], st);
        st.shape.append(")I(");
        MathNode[] iArgs = spec.iArgs();
        MathNode[] nextI = iArgs.length == 0 ? iArgs : new MathNode[iArgs.length];
        for (int i = 0; i < iArgs.length; i++) nextI[i] = liftIntMath(iArgs[i], st);
        st.shape.append(");");

        return new LoweredOp.LoweredAction(spec.withArgs(nextD, nextI), handleIndices, execIdx);
    }

    private static void appendMetaShape(Object meta, StringBuilder shape) {
        if (meta == null) return;
        switch (meta) {
            case DamageMeta dm -> shape.append(dm.staged() ? "DS" : "DD")
                    .append(dm.primaryElemSlot()).append(',').append(dm.secondaryElemSlot())
                    .append(',').append(dm.moduleSlot()).append(',')
                    .append(Double.doubleToLongBits(dm.convertRatio())).append(';');
            case StateWriteMeta sw -> shape.append("SW").append(sw.scope().ordinal()).append(',')
                    .append(sw.stateSlot()).append(',').append(sw.isDouble() ? 'D' : 'I')
                    .append(',').append(sw.op().ordinal()).append(';');
            case Integer i -> shape.append("MI").append(i).append(';');
            default -> shape.append("MO").append(meta.getClass().getSimpleName()).append(';');
        }
    }

    private static MathNode liftIntMath(MathNode node, State st) {
        if (node instanceof MathNode.LiteralNode(double v)) {
            int iv = (int) Math.round(v);
            if (iv == 0 || iv == 1) {
                st.shape.append("LI").append(iv).append(';');
                return new MathNode.LiteralNode(iv);
            }
            int idx = st.addInt(iv);
            return new MathNode.VariableNode(FoldFormulaBinder.VAR_ICONST, idx, Double.NaN);
        }
        return liftMath(node, st);
    }

    private static MathNode liftMath(MathNode node, State st) {
        return switch (node) {
            case MathNode.LiteralNode(double v) -> {
                if (v == 0.0 || v == 1.0) {
                    st.shape.append('L').append(v == 0.0 ? '0' : '1').append(';');
                    yield node;
                }
                int idx = st.addDouble(v);
                yield new MathNode.VariableNode(FoldFormulaBinder.VAR_DCONST, idx, Double.NaN);
            }
            case MathNode.VariableNode v -> {
                if (FoldFormulaBinder.VAR_METRIC.equals(v.name())) {
                    FoldMetric m = st.registry.metricAtSlot(v.index());
                    if (m != null) {
                        st.shape.append("VM");
                        int cdIdx = st.internSingleton(m.reader(), "m:" + m.id());
                        yield new MathNode.VariableNode(FoldFormulaBinder.VAR_METRIC_CONDY, cdIdx, v.defaultVal());
                    }
                }
                st.shape.append('V').append(v.name()).append('#').append(v.index()).append(';');
                yield v;
            }
            case MathNode.UnaryNode u -> {
                st.shape.append(u.isNegation() ? "U-(" : "U+(");
                MathNode inner = liftMath(u.operand(), st);
                st.shape.append(')');
                yield new MathNode.UnaryNode(inner, u.isNegation());
            }
            case MathNode.BinaryNode b -> {
                st.shape.append('B').append(b.op().ordinal()).append('(');
                MathNode left = liftMath(b.left(), st);
                MathNode right;
                if (b.op() == Operator.POWER && b.right() instanceof MathNode.LiteralNode(double exp) && isInlinePowerExp(exp)) {
                    st.shape.append('P').append(exp).append(';');
                    right = b.right();
                } else {
                    right = liftMath(b.right(), st);
                }
                st.shape.append(')');
                yield new MathNode.BinaryNode(left, right, b.op());
            }
            case MathNode.FunctionNode f -> {
                st.shape.append('F').append(f.function().ordinal()).append('(');
                List<MathNode> next = new ArrayList<>(f.arguments().size());
                for (MathNode a : f.arguments()) next.add(liftMath(a, st));
                st.shape.append(')');
                yield new MathNode.FunctionNode(f.function(), next);
            }
            case MathNode.TernaryNode t -> {
                st.shape.append("T(");
                MathNode c = liftMath(t.condition(), st);
                MathNode tr = liftMath(t.trueExpr(), st);
                MathNode fa = liftMath(t.falseExpr(), st);
                st.shape.append(')');
                yield new MathNode.TernaryNode(c, tr, fa);
            }
        };
    }

    private static boolean isInlinePowerExp(double exp) {
        return exp == 0.5 || (Double.isFinite(exp) && exp == Math.rint(exp) && exp >= -16.0 && exp <= 16.0);
    }

    private static double[] toDoubleArray(List<Double> list) {
        double[] arr = new double[list.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
        return arr;
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] arr = new int[list.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
        return arr;
    }
}

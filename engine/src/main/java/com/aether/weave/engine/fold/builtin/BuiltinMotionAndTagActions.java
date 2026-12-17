package com.aether.weave.engine.fold.builtin;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathNode;
import com.aether.weave.api.fold.FoldRuntimeContext;
import com.aether.weave.api.fold.MutationNode;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldActionType;
import com.aether.weave.api.fold.registry.FoldExec;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldStepSchema.StepSpec;
import com.aether.weave.engine.compile.parser.ModuleSubSpecParser;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import static com.aether.weave.api.fold.registry.FoldStepSchema.*;
import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/**
 * Registers the motion, cleanse, entity-tag, and cue {@link FoldActionType}s:
 * {@code velocity} ({@code dash}/{@code push}/{@code pull}/{@code launch}),
 * {@code cleanse} ({@code cleanse_debuffs}/{@code cleanse_curses}),
 * {@code tag} ({@code entity_tag}), and {@code vfx} ({@code cue}).
 */
public final class BuiltinMotionAndTagActions {

    private static final List<String> VELOCITY_MODES = List.of("DASH", "PUSH", "PULL", "LAUNCH");
    private static final Map<String, MutationNode.Velocity.Mode> MODE_BY_KEY = Map.of(
            "dash", MutationNode.Velocity.Mode.DASH,
            "push", MutationNode.Velocity.Mode.PUSH,
            "pull", MutationNode.Velocity.Mode.PULL,
            "launch", MutationNode.Velocity.Mode.LAUNCH
    );

    private static final FoldExec.ActionExec2D1I VELOCITY_EXEC =
            (ctx, buf, idx, power, y, modeOrd) -> ctx.velocity(buf, idx, modeOrd, power, y);
    private static final FoldExec.ActionExec1I CLEANSE_EXEC =
            (ctx, buf, idx, flags) -> ctx.cleanse(buf, idx, (flags & 1) != 0, (flags & 2) != 0);
    private static final FoldExec.ActionExec1O2I TAG_EXEC =
            (ctx, buf, idx, tag, remFlag, dur) -> ctx.entityTag(buf, idx, tag, remFlag != 0, dur);
    private static final FoldExec.ActionExec1O CUE_EXEC =
            (ctx, buf, _, batch) -> ctx.playCue(buf, batch);

    private BuiltinMotionAndTagActions() {}

    public static void registerAll(FoldRegistry registry) {
        registry.registerAction(new VelocityType());
        registry.registerAction(new CleanseType());
        registry.registerAction(new EntityTagType());
        registry.registerAction(new PlayCueType());
    }

    public static final class VelocityType implements FoldActionType<MutationNode.Velocity> {
        private static final StepSpec STEP = new StepSpec(
                "velocity", List.of("dash", "push", "pull", "launch"), "combat", "位移 / 冲刺 / 击退",
                "以 {mode} 模式推动{target}（力度 {power}，抬升 {y}）", false, false,
                map("target", "self", "mode", "DASH", "power", "1.1", "y", "0.25"),
                List.of(
                        sel("mode", "位移模式", "DASH", VELOCITY_MODES),
                        req("power", "水平力度", "formula", "1.1", "例: 1.1"),
                        opt("y", "垂直抬升", "formula", "0.25"),
                        opt("target", "目标", "target", "self")
                ));
        private final ExecBinding binding;

        public VelocityType() { this(VELOCITY_EXEC); }
        public VelocityType(FoldExec.ActionExec2D1I exec) { this.binding = new ExecBinding.Exec2D1I(exec); }

        @Override public String id() { return "velocity"; }
        @Override public List<String> aliases() { return List.of("dash", "push", "pull", "launch"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.Velocity parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                           @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            MutationNode.Velocity.Mode mode = MODE_BY_KEY.get(key);
            if (mode == null) {
                mode = m != null ? MutationNode.Velocity.Mode.valueOf(str(m, "mode", "DASH").toUpperCase(Locale.ROOT))
                        : MutationNode.Velocity.Mode.DASH;
            }
            if (m != null) {
                return new MutationNode.Velocity(targets.apply(m.child("target")), mode,
                        str(m, "power", str(m, "speed", "1.0")), str(m, "y", "0.2"));
            }
            TargetExpr defTarget = mode == MutationNode.Velocity.Mode.DASH ? TargetExpr.Self.INSTANCE : TargetExpr.Victim.INSTANCE;
            return new MutationNode.Velocity(defTarget, mode, sc != null ? sc : "1.0", "0.2");
        }

        @Override
        public LoweredActionSpec lower(MutationNode.Velocity vel, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(vel.target());
            MathNode pwr = ctx.bindNumber(vel.powerExpr(), 1.0);
            MathNode y = ctx.bindNumber(vel.yExpr(), 0.2);
            ctx.invalidateActiveQueries();
            return new LoweredActionSpec(this, buf, vel.target().isSpatialQuery(), true, true,
                    new MathNode[]{pwr, y}, new MathNode[]{new MathNode.LiteralNode(vel.mode().ordinal())},
                    EMPTY_OBJECTS, EMPTY_STRINGS, binding, null, null);
        }
    }

    public static final class CleanseType implements FoldActionType<MutationNode.Cleanse> {
        private static final StepSpec STEP = new StepSpec(
                "cleanse", List.of("cleanse_debuffs", "cleanse_curses"), "combat", "净化负面/诅咒",
                "净化{target}的负面效果", false, false,
                map("target", "self", "debuffs", true, "curses", false),
                List.of(
                        opt("debuffs", "清除负面药水", "boolean", true),
                        opt("curses", "清除手持诅咒", "boolean", false),
                        opt("target", "目标", "target", "self")
                ));
        private final ExecBinding binding;

        public CleanseType() { this(CLEANSE_EXEC); }
        public CleanseType(FoldExec.ActionExec1I exec) { this.binding = new ExecBinding.Exec1I(exec); }

        @Override public String id() { return "cleanse"; }
        @Override public List<String> aliases() { return List.of("cleanse_debuffs", "cleanse_curses"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.Cleanse parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                          @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if ("cleanse_debuffs".equals(key)) return new MutationNode.Cleanse(TargetExpr.Self.INSTANCE, true, false);
            if ("cleanse_curses".equals(key)) return new MutationNode.Cleanse(TargetExpr.Self.INSTANCE, false, true);
            return m != null
                    ? new MutationNode.Cleanse(targets.apply(m.child("target")), boolVal(m, "debuffs", true), boolVal(m, "curses", false))
                    : new MutationNode.Cleanse(TargetExpr.Self.INSTANCE, true, false);
        }

        @Override
        public LoweredActionSpec lower(MutationNode.Cleanse cl, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(cl.target());
            int flags = (cl.debuffs() ? 1 : 0) | (cl.curses() ? 2 : 0);
            return new LoweredActionSpec(this, buf, cl.target().isSpatialQuery(), false, false,
                    EMPTY_MATH, new MathNode[]{new MathNode.LiteralNode(flags)},
                    EMPTY_OBJECTS, EMPTY_STRINGS, binding, null, null);
        }
    }

    public static final class EntityTagType implements FoldActionType<MutationNode.EntityTagOp> {
        private static final StepSpec STEP = new StepSpec(
                "tag", List.of("entity_tag"), "combat", "标记实体标签",
                "为{target}写入标签 {tag}（持续 {duration}）", false, false,
                map("target", "victim", "tag", "weave.marked", "remove", false, "duration", "5s"),
                List.of(
                        req("tag", "标签名", "text", "weave.marked", "例: weave.marked"),
                        opt("duration", "持续时间", "duration", "5s"),
                        opt("remove", "移除标签", "boolean", false),
                        opt("target", "目标", "target", "victim")
                ));
        private final ExecBinding binding;

        public EntityTagType() { this(TAG_EXEC); }
        public EntityTagType(FoldExec.ActionExec1O2I exec) { this.binding = new ExecBinding.Exec1O2I(exec); }

        @Override public String id() { return "tag"; }
        @Override public List<String> aliases() { return List.of("entity_tag"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.EntityTagOp parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                              @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            if (m != null) {
                return new MutationNode.EntityTagOp(targets.apply(m.child("target")),
                        str(m, "tag", ""), boolVal(m, "remove", false), str(m, "duration", "5s"));
            }
            if (sc == null || sc.isBlank()) return new MutationNode.EntityTagOp(TargetExpr.Victim.INSTANCE, "marked", false, "5s");
            String[] parts = sc.trim().split("\\s+");
            String tok = parts[0];
            boolean remove = tok.startsWith("-");
            String tag = (tok.startsWith("+") || tok.startsWith("-")) ? tok.substring(1) : tok;
            return new MutationNode.EntityTagOp(TargetExpr.Victim.INSTANCE, tag, remove, parts.length >= 2 ? parts[1] : "5s");
        }

        @Override
        public void collectSlots(MutationNode.EntityTagOp action, SlotCollector collector) {
            collector.addTag(action.tag());
        }

        @Override
        public LoweredActionSpec lower(MutationNode.EntityTagOp et, ActionLowerContext ctx) {
            int buf = ctx.resolveTargetBuf(et.target());
            MathNode dur = ctx.bindDurationTicks(et.durationExpr(), 100.0);
            Object handle = ctx.compileContext().compileTagHandle(et.tag());
            return new LoweredActionSpec(this, buf, et.target().isSpatialQuery(), false, false,
                    EMPTY_MATH, new MathNode[]{new MathNode.LiteralNode(et.remove() ? 1 : 0), dur},
                    new Object[]{handle}, new String[]{"tag:" + et.tag()}, binding, null, null);
        }
    }

    public static final class PlayCueType implements FoldActionType<MutationNode.PlayCue> {
        private static final StepSpec STEP = new StepSpec(
                "vfx", List.of("cue"), "combat", "播放特效 / 音效",
                "在{target}播放特效 {cue}", false, false,
                map("target", "self", "cue", ""),
                List.of(
                        req("cue", "特效 Cue / 列表", "cue", "", "选择已定义 Cue"),
                        opt("target", "播放位置", "target", "self")
                ));
        private final ExecBinding binding;

        public PlayCueType() { this(CUE_EXEC); }
        public PlayCueType(FoldExec.ActionExec1O exec) { this.binding = new ExecBinding.Exec1O(exec); }

        @Override public String id() { return "vfx"; }
        @Override public List<String> aliases() { return List.of("cue"); }
        @Override public StepSpec stepSchema() { return STEP; }

        @Override
        public MutationNode.PlayCue parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                          @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
            TargetExpr target = m != null && m.child("target") != null ? targets.apply(m.child("target")) : null;
            return new MutationNode.PlayCue(target, ModuleSubSpecParser.parseCues(val));
        }

        @Override
        public @Nullable LoweredActionSpec lower(MutationNode.PlayCue cue, ActionLowerContext ctx) {
            if (cue.cues().isEmpty()) return null;
            TargetExpr at = cue.at() != null ? cue.at() : TargetExpr.Self.INSTANCE;
            int buf = ctx.resolveTargetBuf(at);
            Object handle = ctx.compileContext().compileCueBatch(cue.cues(), ctx.t1Constants());
            return new LoweredActionSpec(this, buf, false, false, false,
                    EMPTY_MATH, EMPTY_MATH, new Object[]{handle}, new String[]{"cue:" + cue.cues()}, binding, null, null);
        }
    }
}

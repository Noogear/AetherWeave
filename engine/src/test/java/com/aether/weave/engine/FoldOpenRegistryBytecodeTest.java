package com.aether.weave.engine;

import com.aether.config.node.ConfigNode;
import com.aether.math.MathNode;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.fold.registry.*;
import com.aether.weave.api.fold.registry.FoldExec.ExecBinding;
import com.aether.weave.api.model.ModifierOp;
import com.aether.weave.engine.compile.SlotTables;
import com.aether.weave.engine.compile.WeaveCompiler;
import com.aether.weave.engine.fold.*;
import com.aether.weave.engine.fold.FoldIr.RuleInstance;
import com.aether.weave.engine.fold.FoldOptimizer.ProfileFacts;
import com.aether.weave.engine.fold.FoldViewModels.CompiledPlayerBrain;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import com.aether.weave.engine.registry.DefaultStrandRegistry;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that third-party custom {@link FoldActionType}, {@link FoldMetric}, {@link FoldEntityCheck},
 * {@link FoldEventModifier}, {@link FoldTargetSelector} (block buffer), and {@link FoldDeliveryType}
 * compile directly to JDK 25 Hidden Class bytecode with zero compiler edits and 100% interpreter parity.
 */
class FoldOpenRegistryBytecodeTest {

    @BeforeEach
    void resetCache() {
        FoldBytecodeCompiler.clearCache();
    }

    record LaserBeamAction(TargetExpr target, String powerExpr, String stacksExpr) implements FoldAction {
        @Override public String actionTypeId() { return "custom_laser"; }
        @Override public AlgebraicLaw algebraicLaw() { return AlgebraicLaw.COMMUTATIVE_ADD; }
    }

    static final class CustomCtx implements FoldRuntimeContext {
        double rage = 0.0;
        String weatherTag = "solar";
        double absorptionMod = 1.0;
        double laserTotalPower = 0.0;
        int laserLastStacks = 0;
        int deliveryInvocations = 0;
        final List<String> brokenBlocks = new ArrayList<>();
        final Map<Integer, List<?>> blockBufs = new HashMap<>();
        final int[] entityCounts = new int[8];

        @Override public long bitmaskWord(int w) { return 0L; }
        @Override public int readPlayerInt(int s) { return 0; }
        @Override public double readPlayerDouble(int s) { return 0.0; }
        @Override public void writePlayerInt(int s, int v) {}
        @Override public void writePlayerDouble(int s, double v) {}
        @Override public int readEntityInt(int b, int i, int s) { return 0; }
        @Override public double readEntityDouble(int b, int i, int s) { return 0.0; }
        @Override public void writeEntityInt(int b, int i, int s, int v, int d) {}
        @Override public void writeEntityDouble(int b, int i, int s, double v, int d) {}
        @Override public double readFrameDouble(int s) { return 0.0; }
        @Override public void writeFrameDouble(int s, double v) {}
        @Override public boolean anchorExists(int s) { return false; }
        @Override public void spawnAnchor(int s, int ok, int os, int ttl, double r) {}
        @Override public void clearAnchor(int s) {}
        @Override public void swapWithAnchor(int s) {}
        @Override public void teleportToAnchor(int s) {}
        @Override public double readMetric(int id) { return 0.0; }
        @Override public double readResource(int s) { return 0.0; }
        @Override public double readMaxResource(int s) { return 0.0; }
        @Override public double readStat(int s) { return 0.0; }
        @Override public double readTargetStat(int s) { return 0.0; }
        @Override public double distanceBetween(int a, int b, int c, int d) { return 0.0; }
        @Override public boolean checkEntity(int k, int a, @Nullable Object c) { return false; }
        @Override public boolean rollChance(double p) { return true; }
        @Override public double readPapiDouble(int s) { return 0.0; }
        @Override public @Nullable String readPapiString(int s) { return ""; }
        @Override public boolean checkCustomCond(Object c) { return false; }
        @Override public boolean tryGate(int id, double cd, int chg, @Nullable Object h) { return true; }
        @Override public boolean checkBudget() { return true; }
        @Override public int querySelf(int b) { entityCounts[b] = 1; return 1; }
        @Override public int queryVictim(int b) { entityCounts[b] = 1; return 1; }
        @Override public int queryEventBlock(int b) { return 0; }
        @Override public int queryAnchorPoint(int b, int a) { return 0; }
        @Override public int querySphere(int b, int ok, int os, double r, int t, boolean ex, int m, int s) { return 0; }
        @Override public int queryLine(int b, int fk, int fs, int tk, int ts, double l, double w, int t, boolean ex, int m) { return 0; }
        @Override public int queryCone(int b, int ok, int os, double r, double a, int t, boolean ex, int m) { return 0; }
        @Override public int queryChain(int b, int sk, int ss, int bnc, double r, int t, boolean ex) { return 0; }
        @Override public int queryRaycast(int b, double r, boolean st, int t, boolean ex) { return 0; }
        @Override public int queryCustom(int b, Object c) { return 0; }
        @Override public int targetCount(int b) { return entityCounts[b]; }
        @Override public void bindCurrentTarget(int b, int idx) {}
        @Override public void dealDamageDirect(int b, int i, int p, int s, double r, double a, int m) {}
        @Override public void stageDamage(int b, int i, int p, int s, double r, double a, int m) {}
        @Override public void flushStagedDamage() {}
        @Override public void applyPotion(int b, int i, @Nullable Object p, int a, int d) {}
        @Override public void heal(int b, int i, double a) {}
        @Override public void shield(int b, int i, double a, int d) {}
        @Override public void ignite(int b, int i, int d) {}
        @Override public void velocity(int b, int i, int m, double p, double y) {}
        @Override public void cleanse(int b, int i, boolean d, boolean c) {}
        @Override public void entityTag(int b, int i, Object t, boolean r, int d) {}
        @Override public void applyEventModifier(int f, int o, double v) {}
        @Override public void playCue(int b, Object c) {}
        @Override public void invokeAtomicEffect(int b, Object c) {}
        @Override public void emitSignal(int s, double a0, double a1, double a2, double a3) {}

        @Override public int setBlocks(int bufSlot, List<?> blocks, @Nullable Object originLoc) {
            blockBufs.put(bufSlot, List.copyOf(blocks));
            return blocks.size();
        }
        @Override public int blockCount(int bufSlot) { return blockBufs.getOrDefault(bufSlot, List.of()).size(); }
        @Override public @Nullable Object blockAt(int bufSlot, int idx) {
            List<?> list = blockBufs.get(bufSlot);
            return (list != null && idx >= 0 && idx < list.size()) ? list.get(idx) : null;
        }
    }

    @Test
    void customRegistryExtensionsCompileToSharedHiddenClassesAndMatchInterpreter(@TempDir Path dir) throws Exception {
        FoldRegistry registry = BuiltinFoldRegistry.createDefault();

        // 1. Custom Metric (used in both `when` predicate & `amount` formula!)
        registry.registerMetric(new FoldMetric(
                "rage", List.of(), "怒气值", 3, false, false, 0.0, 100.0,
                ctx -> ((CustomCtx) ctx).rage
        ), "test", FoldRegistry.PRIORITY_ADDON);

        // 2. Custom EntityCheck with arg compiler
        registry.registerEntityCheck(new FoldEntityCheck(
                "astro_phase", List.of(), "星象相位", "text", 4,
                (arg, _) -> arg.trim().toLowerCase(Locale.ROOT),
                (ctx, arg) -> arg != null && arg.equals(((CustomCtx) ctx).weatherTag)
        ), "test", FoldRegistry.PRIORITY_ADDON);

        // 3. Custom EventModifier
        registry.registerEventModifier(new FoldEventModifier(
                "absorption_damage", List.of(), "护盾伤害倍率",
                FoldEventModifier.ValueKind.FORMULA, "mul", "0.5",
                (ctx, opOrd, val) -> {
                    CustomCtx c = (CustomCtx) ctx;
                    c.absorptionMod = ModifierOp.values()[opOrd].apply(c.absorptionMod, val);
                }
        ), "test", FoldRegistry.PRIORITY_ADDON);

        // 4. Custom Block-producing TargetSelector
        registry.registerTargetSelector(FoldTargetSelector.custom(
                "vein_test", List.of(), "Test block vein selector", false, true,
                (m, sc, _, _) -> new TargetExpr.Custom("vein_test",
                        m != null ? toRawMap(m) : Map.of("max", sc != null ? sc : "3"), false),
                (expr, _, _) -> Integer.parseInt(String.valueOf(expr.params().getOrDefault("max", "3"))),
                (ctx, buf, spec) -> {
                    int n = spec instanceof Integer i ? i : 3;
                    List<String> blocks = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) blocks.add("ORE#" + i);
                    return ctx.setBlocks(buf, blocks, null);
                }
        ), "test", FoldRegistry.PRIORITY_ADDON);

        // 5. Custom ActionType using zero-boxing ActionExec1D1I + block buffer inspection + algebraic fusion
        FoldExec.ActionExec1D1I laserExec = (ctx, buf, _, power, stacks) -> {
            CustomCtx c = (CustomCtx) ctx;
            c.laserTotalPower += power;
            c.laserLastStacks = stacks;
            for (int i = 0; i < ctx.blockCount(buf); i++) {
                c.brokenBlocks.add(String.valueOf(ctx.blockAt(buf, i)));
            }
        };
        registry.registerAction(new FoldActionType<LaserBeamAction>() {
            @Override public String id() { return "custom_laser"; }
            @Override public LaserBeamAction parse(String key, ConfigNode val, @Nullable ConfigNode.MapNode m,
                                                   @Nullable String sc, Function<@Nullable ConfigNode, TargetExpr> targets) {
                return new LaserBeamAction(
                        m != null && m.child("target") != null ? targets.apply(m.child("target")) : TargetExpr.Victim.INSTANCE,
                        m != null ? str(m, "power", "5") : (sc != null ? sc : "5"),
                        m != null ? str(m, "stacks", "1") : "1");
            }
            @Override public LoweredActionSpec lower(LaserBeamAction a, ActionLowerContext ctx) {
                int buf = ctx.resolveTargetBuf(a.target());
                MathNode pwr = ctx.bindNumber(a.powerExpr(), 0.0);
                MathNode stks = ctx.bindNumber(a.stacksExpr(), 1.0);
                return new LoweredActionSpec(this, buf, false, false, false,
                        new MathNode[]{pwr}, new MathNode[]{stks}, EMPTY_OBJECTS, EMPTY_STRINGS,
                        new ExecBinding.Exec1D1I(laserExec), "laser|" + buf, null);
            }
            @Override public LoweredActionSpec tryFuse(LoweredActionSpec prev, LoweredActionSpec cur) {
                return prev.withArgs(
                        new MathNode[]{FoldFormulaBinder.combineAdd(prev.dArgs()[0], cur.dArgs()[0])},
                        cur.iArgs());
            }
        }, "test", FoldRegistry.PRIORITY_ADDON);

        // 6. Custom DeliveryType invoking compiled shared body twice (double-pulse)
        registry.registerDelivery(new FoldDeliveryType(
                "double_pulse", List.of(), "Invokes body twice",
                (spec, _, _) -> Integer.parseInt(String.valueOf(spec.params().getOrDefault("pulses", "2"))),
                (ctx, spec, _, body, dConsts, iConsts) -> {
                    int pulses = spec instanceof Integer n ? n : 2;
                    ((CustomCtx) ctx).deliveryInvocations += pulses;
                    for (int i = 0; i < pulses; i++) body.execute(ctx, dConsts, iConsts);
                }
        ), "test", FoldRegistry.PRIORITY_ADDON);

        Files.createDirectories(dir.resolve("disciplines"));
        Files.createDirectories(dir.resolve("skills/astro"));
        Files.writeString(dir.resolve("disciplines/astro.yml"), """
                id: astro
                name: "Astro"
                icon: NETHER_STAR
                max-level: 10
                """);
        Files.writeString(dir.resolve("skills/astro/solar_lance.yml"), """
                skills:
                  solar_lance:
                    name: "Solar Lance"
                    icon: BLAZE_ROD
                    max-level: 5
                    rules:
                      - id: fire_laser
                        on: attack
                        when: ["rage >= 20", "astro_phase:solar"]
                        delivery: { type: double_pulse, pulses: 2 }
                        modifiers:
                          absorption_damage: "* 0.5"
                        do:
                          - custom_laser: { target: { type: vein_test, max: 3 }, power: "rage * 0.5 + level * 2", stacks: "level" }
                """);

        var compileRes = new WeaveCompiler(new DefaultStrandRegistry(), registry).compile(dir);
        assertTrue(compileRes.isSuccess(), () -> compileRes.diagnostics().formatAll());
        var snap = compileRes.snapshot();
        FoldModule mod = snap.skill(WeaveKey.of("astro", "solar_lance"));
        assertNotNull(mod);

        FoldCompileSupport support = new FoldCompileSupport() {
            @Override public FoldRegistry foldRegistry() { return registry; }
        };

        ProfileFacts pLv2 = new ProfileFacts(1, 0, Map.of(mod.id(), 2), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        ProfileFacts pLv5 = new ProfileFacts(1, 0, Map.of(mod.id(), 5), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());

        CompiledPlayerBrain brain2 = FoldReferenceInterpreter.compileStandalone(List.of(mod), pLv2, snap.slots(), support);
        CompiledPlayerBrain brain5 = FoldReferenceInterpreter.compileStandalone(List.of(mod), pLv5, snap.slots(), support);

        int slot = snap.slots().triggerSlot("attack");
        assertNotNull(brain2.triggerAt(slot));
        assertSame(brain2.triggerAt(slot).handler(), brain5.triggerAt(slot).handler(),
                "Custom actions, metrics, checks, targeters, and deliveries MUST share Hidden Classes across levels!");

        // Execute Lv.5 compiled Hidden Class vs Reference Interpreter
        CustomCtx compiledCtx = new CustomCtx();
        compiledCtx.rage = 40.0; // power per pulse = 40*0.5 + 5*2 = 30.0 -> 2 pulses = 60.0!
        brain5.triggerAt(slot).execute(compiledCtx);

        CustomCtx refCtx = new CustomCtx();
        refCtx.rage = 40.0;
        Map<String, Double> t1 = Map.of("level", 5.0, "skill_level", 5.0, "max_level", 5.0,
                "discipline_level", 1.0, "master_level", 1.0, "prestige", 0.0);
        List<RuleInstance> raw = mod.rules().stream()
                .map(r -> new RuleInstance(mod.id(), 0, 5, 5, 1, 1, 0, 1.0, r, t1)).toList();
        FoldReferenceInterpreter.executeRaw(raw, pLv5, snap.slots().bitmasks(), support, refCtx);

        assertEquals(2, compiledCtx.deliveryInvocations);
        assertEquals(60.0, compiledCtx.laserTotalPower, 1e-6);
        assertEquals(5, compiledCtx.laserLastStacks);
        assertEquals(0.25, compiledCtx.absorptionMod, 1e-6); // 1.0 * 0.5 * 0.5 over 2 pulses
        assertEquals(List.of("ORE#0", "ORE#1", "ORE#2", "ORE#0", "ORE#1", "ORE#2"), compiledCtx.brokenBlocks);

        // 100% parity with Reference Interpreter
        assertEquals(refCtx.deliveryInvocations, compiledCtx.deliveryInvocations);
        assertEquals(refCtx.laserTotalPower, compiledCtx.laserTotalPower, 1e-6);
        assertEquals(refCtx.laserLastStacks, compiledCtx.laserLastStacks);
        assertEquals(refCtx.absorptionMod, compiledCtx.absorptionMod, 1e-6);
        assertEquals(refCtx.brokenBlocks, compiledCtx.brokenBlocks);

        // Also confirm Lv.2 produces different constant values from the SAME Hidden Class!
        CustomCtx lv2Ctx = new CustomCtx();
        lv2Ctx.rage = 40.0; // power per pulse = 40*0.5 + 2*2 = 24.0 -> 2 pulses = 48.0!
        brain2.triggerAt(slot).execute(lv2Ctx);
        assertEquals(48.0, lv2Ctx.laserTotalPower, 1e-6);
        assertEquals(2, lv2Ctx.laserLastStacks);

        // Confirm negative check short-circuits
        CustomCtx skippedCtx = new CustomCtx();
        skippedCtx.rage = 40.0;
        skippedCtx.weatherTag = "lunar";
        brain5.triggerAt(slot).execute(skippedCtx);
        assertEquals(0, skippedCtx.deliveryInvocations);
        assertEquals(0.0, skippedCtx.laserTotalPower, 1e-6);
    }
}

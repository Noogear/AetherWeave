package com.aether.weave.plugin.sandbox;

import com.aether.math.bound.BoundNumber;
import com.aether.packet.PacketDispatcher;
import com.aether.packet.SpatialViewerTracker;
import com.aether.packet.fx.CuePlayer.ParticleShape;
import com.aether.packet.fx.CuePlayer.ResolvedSound;
import com.aether.packet.fx.FxBudget;
import com.aether.text.CuePriority;
import com.aether.text.ParticleSpec;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.plugin.ui.HudCompositor;
import com.github.retrooper.packetevents.protocol.player.User;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Weave-specific {@link CueSpec} AOT batch compiler delegating all VFX/SFX playback, PacketEvents
 * spatial dispatch, shape geometry, and shared {@link FxBudget} gating to AetherLib's
 * {@link com.aether.packet.fx.CuePlayer}.
 */
public final class CuePlayer {

    private record CompiledCue(
            CueKind kind,
            CuePriority priority,
            @Nullable BoundValue<Particle> particle,
            @Nullable String staticParticleName,
            boolean staticPacketSupported,
            @Nullable ParticleSpec staticPacketSpec,
            int staticPointCount,
            ParticleShape shape,
            BoundNumber<VarScope> points,
            BoundNumber<VarScope> radius,
            BoundNumber<VarScope> speed,
            BoundNumber<VarScope> height,
            BoundNumber<VarScope> spread,
            boolean groundBelow,
            @Nullable Object staticParticleData,
            @Nullable BoundValue<ResolvedSound> sound,
            BoundNumber<VarScope> volume,
            BoundNumber<VarScope> pitch,
            BoundText text,
            BoundText subtitle,
            BoundNumber<VarScope> durationMs,
            int staticFadeInTicks,
            int staticStayTicks,
            int staticFadeOutTicks,
            BoundNumber<VarScope> fadeInMs,
            BoundNumber<VarScope> stayMs,
            BoundNumber<VarScope> fadeOutMs
    ) {}

    private record CompiledBatch(CompiledCue[] items) implements CompiledCueBatch {
        @Override public boolean isEmpty() { return items.length == 0; }
    }

    private final com.aether.packet.fx.CuePlayer delegate;
    private final HudCompositor hud;

    public CuePlayer(FxBudget budget, HudCompositor hud) {
        this(budget, hud, null, null);
    }

    public CuePlayer(FxBudget budget, HudCompositor hud, @Nullable PacketDispatcher dispatcher) {
        this(budget, hud, dispatcher, null);
    }

    public CuePlayer(
            FxBudget budget,
            HudCompositor hud,
            @Nullable PacketDispatcher dispatcher,
            @Nullable SpatialViewerTracker viewerTracker
    ) {
        this.delegate = new com.aether.packet.fx.CuePlayer(budget, dispatcher, viewerTracker);
        this.hud = hud;
    }

    public FxBudget budget() {
        return delegate.budget();
    }

    /** Flattens and compiles a cue list once during behavior compilation (expanding {@code ref:} up to depth 4). */
    public CompiledCueBatch compileBatch(List<CueSpec> specs, WeaveRegistrySnapshot snapshot, CompileContext cctx) {
        if (specs == null || specs.isEmpty()) return CompiledCueBatch.EMPTY;
        List<CompiledCue> out = new ArrayList<>(specs.size());
        collectCompiled(specs, snapshot, cctx, out, 0);
        return out.isEmpty() ? CompiledCueBatch.EMPTY : new CompiledBatch(out.toArray(CompiledCue[]::new));
    }

    private void collectCompiled(List<CueSpec> specs, WeaveRegistrySnapshot snapshot, CompileContext cctx, List<CompiledCue> out, int depth) {
        if (depth > 4) return;
        for (CueSpec cue : specs) {
            if (cue.kind() == CueKind.REF) {
                Object ref = cue.params().get("ref");
                if (ref != null) {
                    List<CueSpec> nested = snapshot.strands().cues().get(ref.toString());
                    if (nested != null && !nested.isEmpty()) {
                        collectCompiled(nested, snapshot, cctx, out, depth + 1);
                    }
                }
                continue;
            }
            CompiledCue compiled = compileOne(cue, cctx);
            if (compiled != null) out.add(compiled);
        }
    }

    private @Nullable CompiledCue compileOne(CueSpec cue, CompileContext cctx) {
        ParamReader pr = cctx.params(cue.params());
        CuePriority prio = cue.priority();
        return switch (cue.kind()) {
            case PARTICLE -> {
                Object rawType = pr.raw("type", "value");
                BoundValue<Particle> particle = cctx.value(
                        rawType != null ? rawType : "CRIT", Particle.CRIT, com.aether.packet.fx.CuePlayer::resolveParticle);
                ParticleShape shape = ParticleShape.parse(pr.lower("shape", "point"));
                boolean groundBelow = false;
                Object staticData = null;
                Particle staticP = particle.isConstant() ? particle.constantValue() : null;
                if (staticP != null && Bukkit.getServer() != null) {
                    Class<?> dataType = staticP.getDataType();
                    if (dataType == BlockData.class) {
                        String matRaw = pr.str("material", "");
                        if ("ground-below".equalsIgnoreCase(matRaw.trim())) {
                            groundBelow = true;
                        } else {
                            Material mat = !matRaw.isBlank() ? Material.matchMaterial(matRaw) : Material.STONE;
                            staticData = (mat != null && mat.isBlock() ? mat : Material.STONE).createBlockData();
                        }
                    } else if (dataType == Particle.DustOptions.class) {
                        Color c = Color.AQUA;
                        String hex = pr.str("color", "").trim().replace("#", "");
                        if (!hex.isEmpty()) {
                            try { c = Color.fromRGB(Integer.parseInt(hex, 16) & 0xFFFFFF); } catch (NumberFormatException ignored) {}
                        }
                        staticData = new Particle.DustOptions(c, 1.0f);
                    }
                }
                BoundNumber<VarScope> bPoints = pr.num("points", "count", 8.0);
                BoundNumber<VarScope> bRadius = pr.num("radius", 1.2);
                BoundNumber<VarScope> bSpeed = pr.num("speed", 0.02);
                BoundNumber<VarScope> bHeight = pr.num("height", 2.2);
                BoundNumber<VarScope> bSpread = pr.num("spread", 0.25);
                String staticName = staticP != null ? staticP.name().toLowerCase(Locale.ROOT) : null;
                boolean packetSupported = delegate.supportsPacketParticle(staticName);
                ParticleSpec staticSpec = null;
                int staticPointCount = -1;
                if (packetSupported && !groundBelow && bSpeed.isConstant()) {
                    if (shape != ParticleShape.POINT) {
                        staticSpec = com.aether.packet.fx.CuePlayer.buildPacketParticleSpec(
                                staticP, staticName, staticData, 1, 0.0, bSpeed.constantValue());
                    } else if (bPoints.isConstant() && bSpread.isConstant()) {
                        staticPointCount = Math.max(1, (int) Math.round(bPoints.constantValue()));
                        staticSpec = com.aether.packet.fx.CuePlayer.buildPacketParticleSpec(
                                staticP, staticName, staticData, staticPointCount, bSpread.constantValue(), bSpeed.constantValue());
                    }
                }
                yield new CompiledCue(
                        CueKind.PARTICLE, prio, particle, staticName, packetSupported, staticSpec, staticPointCount, shape,
                        bPoints, bRadius, bSpeed, bHeight, bSpread,
                        groundBelow, staticData, null,
                        BoundNumber.zero(), BoundNumber.zero(),
                        BoundText.EMPTY, BoundText.EMPTY,
                        BoundNumber.zero(), -1, -1, -1,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero()
                );
            }
            case SOUND -> {
                Object rawId = pr.raw("id", "value");
                if (rawId == null || rawId.toString().isBlank()) yield null;
                BoundValue<ResolvedSound> sound = cctx.value(rawId, null, com.aether.packet.fx.CuePlayer::parseSound);
                yield new CompiledCue(
                        CueKind.SOUND, prio, null, null, false, null, -1, ParticleShape.POINT,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(),
                        false, null, sound,
                        pr.num("volume", 0.8).clamped(0.0, 4.0),
                        pr.num("pitch", 1.0).clamped(0.5, 2.0),
                        BoundText.EMPTY, BoundText.EMPTY,
                        BoundNumber.zero(), -1, -1, -1,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero()
                );
            }
            case ACTIONBAR -> {
                Object rawText = pr.raw("value", "text");
                if (rawText == null) rawText = pr.raw("title");
                yield new CompiledCue(
                        CueKind.ACTIONBAR, prio, null, null, false, null, -1, ParticleShape.POINT,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(),
                        false, null, null,
                        BoundNumber.zero(), BoundNumber.zero(),
                        cctx.text(rawText, ""), BoundText.EMPTY,
                        pr.millis("duration", 2000L), -1, -1, -1,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero()
                );
            }
            case TITLE -> {
                Object rawTitle = pr.raw("title", "value");
                if (rawTitle == null) rawTitle = pr.raw("text");
                BoundNumber<VarScope> fadeIn = pr.millis("fade-in", 200L);
                BoundNumber<VarScope> stay = pr.millis("stay", 1600L);
                BoundNumber<VarScope> fadeOut = pr.millis("fade-out", 300L);
                boolean constTimes = fadeIn.isConstant() && stay.isConstant() && fadeOut.isConstant();
                yield new CompiledCue(
                        CueKind.TITLE, prio, null, null, false, null, -1, ParticleShape.POINT,
                        BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(), BoundNumber.zero(),
                        false, null, null,
                        BoundNumber.zero(), BoundNumber.zero(),
                        cctx.text(rawTitle, ""), pr.text("subtitle", ""),
                        BoundNumber.zero(),
                        constTimes ? msToTicks(fadeIn.constantValue()) : -1,
                        constTimes ? msToTicks(stay.constantValue()) : -1,
                        constTimes ? msToTicks(fadeOut.constantValue()) : -1,
                        fadeIn, stay, fadeOut
                );
            }
            case REF -> null;
        };
    }

    /** Executes a pre-compiled cue batch with zero cache lookups or YAML parameter resolution. */
    public void playBatch(CompiledCueBatch batch, Location origin, @Nullable Player actor, @Nullable Location endPoint, InvocationContext ctx) {
        if (!(batch instanceof CompiledBatch cb) || cb.items.length == 0 || origin == null || origin.getWorld() == null) return;
        long bucket = FxBudget.currentBucket();
        VarScope vars = ctx.vars();
        for (CompiledCue cc : cb.items) {
            switch (cc.kind) {
                case PARTICLE -> {
                    Particle particle = cc.particle != null ? cc.particle.resolve(ctx) : null;
                    if (particle == null) continue;
                    int reqPoints = Math.max(1, (int) Math.round(cc.points.eval(vars)));
                    double radius = cc.radius.eval(vars);
                    double speed = cc.speed.eval(vars);
                    double height = cc.shape == ParticleShape.HELIX ? cc.height.eval(vars) : 0.0;
                    double spread = cc.shape == ParticleShape.POINT ? cc.spread.eval(vars) : 0.0;
                    delegate.playParticle(
                            cc.priority, particle, cc.staticParticleName, cc.staticPacketSupported,
                            cc.staticPacketSpec, cc.staticPointCount, cc.shape,
                            reqPoints, radius, speed, height, spread,
                            cc.groundBelow, cc.staticParticleData, origin, endPoint, bucket
                    );
                }
                case SOUND -> {
                    ResolvedSound rs = cc.sound != null ? cc.sound.resolve(ctx) : null;
                    if (rs != null) {
                        delegate.playSound(rs, origin, (float) cc.volume.eval(vars), (float) cc.pitch.eval(vars));
                    }
                }
                case ACTIONBAR -> {
                    if (actor != null && hud != null) {
                        Component comp = cc.text.evalComponent(ctx);
                        if (comp != null) {
                            hud.pushActionBar(actor, "cue_ab", HudCompositor.Priority.HINT, comp, Math.max(0L, Math.round(cc.durationMs.eval(vars))));
                        }
                    }
                }
                case TITLE -> {
                    if (actor != null && hud != null) {
                        Component main = cc.text.evalComponent(ctx);
                        Component sub = cc.subtitle.evalComponent(ctx);
                        int fadeIn = cc.staticFadeInTicks >= 0 ? cc.staticFadeInTicks : msToTicks(cc.fadeInMs.eval(vars));
                        int stay = cc.staticStayTicks >= 0 ? cc.staticStayTicks : msToTicks(cc.stayMs.eval(vars));
                        int fadeOut = cc.staticFadeOutTicks >= 0 ? cc.staticFadeOutTicks : msToTicks(cc.fadeOutMs.eval(vars));
                        hud.showTitle(actor, main, sub, fadeIn, stay, fadeOut);
                    }
                }
                case REF -> {}
            }
        }
    }

    @Nullable List<User> nearbyViewers(World world, double x, double y, double z) {
        return delegate.nearbyViewers(world, x, y, z);
    }

    private static int msToTicks(double ms) {
        if (!Double.isFinite(ms) || ms <= 0.0) return 0;
        return (int) Math.min(Integer.MAX_VALUE, Math.round(ms / 50.0));
    }
}

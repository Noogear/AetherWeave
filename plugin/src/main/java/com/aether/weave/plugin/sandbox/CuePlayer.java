package com.aether.weave.plugin.sandbox;

import com.aether.packet.PacketDispatcher;
import com.aether.packet.ParticleEmitter;
import com.aether.packet.SpatialViewerTracker;
import com.aether.packet.WorldSpatialGrid;
import com.aether.text.ParticleSpec;
import com.aether.weave.api.model.CuePriority;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.spi.BoundNumber;
import com.aether.weave.api.spi.BoundValues.BoundText;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.BoundValues.CompiledCueBatch;
import com.aether.weave.api.spi.ParamReader;
import com.aether.weave.api.spi.StrandRuntime.CompileContext;
import com.aether.weave.api.spi.StrandRuntime.InvocationContext;
import com.aether.weave.api.spi.StrandRuntime.VarScope;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import com.aether.weave.engine.runtime.FxBudget;
import com.aether.weave.plugin.ui.HudCompositor;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.Vector3d;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Compile-once semantic VFX/SFX cue player gated by {@link FxBudget}.
 * Expands {@code ref:} cues recursively into a flat {@link CompiledBatch} at behavior compile time
 * with adaptive {@link BoundNumber}, {@link BoundText}, and {@link BoundValue} parameters (zero runtime
 * cache lookups, full skill-variable and lock-free PlaceholderAPI support).
 */
public final class CuePlayer {

    private enum ParticleShape {
        POINT,
        RING,
        HELIX,
        SPHERE,
        LINE;

        static ParticleShape parse(String raw) {
            return switch (raw) {
                case "ring", "circle" -> RING;
                case "helix", "spiral" -> HELIX;
                case "sphere" -> SPHERE;
                case "line", "beam" -> LINE;
                default -> POINT;
            };
        }
    }

    private record ResolvedSound(@Nullable Sound sound, String fallbackKey) {}

    private record CompiledCue(
            CueKind kind,
            CuePriority priority,
            @Nullable BoundValue<Particle> particle,
            ParticleShape shape,
            BoundNumber points,
            BoundNumber radius,
            BoundNumber speed,
            BoundNumber height,
            BoundNumber spread,
            boolean groundBelow,
            @Nullable Object staticParticleData,
            @Nullable BoundValue<ResolvedSound> sound,
            BoundNumber volume,
            BoundNumber pitch,
            BoundText text,
            BoundText subtitle,
            BoundNumber durationMs,
            int staticFadeInTicks,
            int staticStayTicks,
            int staticFadeOutTicks,
            BoundNumber fadeInMs,
            BoundNumber stayMs,
            BoundNumber fadeOutMs
    ) {}

    private record CompiledBatch(CompiledCue[] items) implements CompiledCueBatch {
        @Override public boolean isEmpty() { return items.length == 0; }
    }

    private final FxBudget budget;
    private final HudCompositor hud;
    private final @Nullable ParticleEmitter particleEmitter;
    private final @Nullable SpatialViewerTracker viewerTracker;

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
        this.budget = budget;
        this.hud = hud;
        this.particleEmitter = dispatcher != null ? new ParticleEmitter(dispatcher) : null;
        this.viewerTracker = viewerTracker;
    }

    public FxBudget budget() {
        return budget;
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

    private static @Nullable CompiledCue compileOne(CueSpec cue, CompileContext cctx) {
        ParamReader pr = cctx.params(cue.params());
        CuePriority prio = cue.priority();
        return switch (cue.kind()) {
            case PARTICLE -> {
                Object rawType = pr.raw("type", "value");
                BoundValue<Particle> particle = cctx.value(rawType != null ? rawType : "CRIT", Particle.CRIT, CuePlayer::resolveParticle);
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
                yield new CompiledCue(
                        CueKind.PARTICLE, prio, particle, shape,
                        pr.num("points", "count", 8.0),
                        pr.num("radius", 1.2),
                        pr.num("speed", 0.02),
                        pr.num("height", 2.2),
                        pr.num("spread", 0.25),
                        groundBelow, staticData, null,
                        BoundNumber.ZERO, BoundNumber.ZERO,
                        BoundText.EMPTY, BoundText.EMPTY,
                        BoundNumber.ZERO, -1, -1, -1,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO
                );
            }
            case SOUND -> {
                Object rawId = pr.raw("id", "value");
                if (rawId == null || rawId.toString().isBlank()) yield null;
                BoundValue<ResolvedSound> sound = cctx.value(rawId, null, CuePlayer::parseSound);
                yield new CompiledCue(
                        CueKind.SOUND, prio, null, ParticleShape.POINT,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO,
                        false, null, sound,
                        pr.num("volume", 0.8).clamped(0.0, 4.0),
                        pr.num("pitch", 1.0).clamped(0.5, 2.0),
                        BoundText.EMPTY, BoundText.EMPTY,
                        BoundNumber.ZERO, -1, -1, -1,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO
                );
            }
            case ACTIONBAR -> {
                Object rawText = pr.raw("value", "text");
                if (rawText == null) rawText = pr.raw("title");
                yield new CompiledCue(
                        CueKind.ACTIONBAR, prio, null, ParticleShape.POINT,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO,
                        false, null, null,
                        BoundNumber.ZERO, BoundNumber.ZERO,
                        cctx.text(rawText, ""), BoundText.EMPTY,
                        pr.millis("duration", 2000L), -1, -1, -1,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO
                );
            }
            case TITLE -> {
                Object rawTitle = pr.raw("title", "value");
                if (rawTitle == null) rawTitle = pr.raw("text");
                BoundNumber fadeIn = pr.millis("fade-in", 200L);
                BoundNumber stay = pr.millis("stay", 1600L);
                BoundNumber fadeOut = pr.millis("fade-out", 300L);
                boolean constTimes = fadeIn.isConstant() && stay.isConstant() && fadeOut.isConstant();
                yield new CompiledCue(
                        CueKind.TITLE, prio, null, ParticleShape.POINT,
                        BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO, BoundNumber.ZERO,
                        false, null, null,
                        BoundNumber.ZERO, BoundNumber.ZERO,
                        cctx.text(rawTitle, ""), pr.text("subtitle", ""),
                        BoundNumber.ZERO,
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
                case PARTICLE -> playParticle(cc, origin, endPoint, ctx, vars, bucket);
                case SOUND -> playSound(cc, origin, ctx, vars);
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

    private static int msToTicks(double ms) {
        if (!Double.isFinite(ms) || ms <= 0.0) return 0;
        return (int) Math.min(Integer.MAX_VALUE, Math.round(ms / 50.0));
    }

    private void playParticle(CompiledCue cc, Location origin, @Nullable Location endPoint, InvocationContext ctx, VarScope vars, long bucket) {
        World world = origin.getWorld();
        Particle particle = cc.particle != null ? cc.particle.resolve(ctx) : null;
        if (world == null || particle == null) return;

        int reqPoints = Math.max(1, (int) Math.round(cc.points.eval(vars)));
        int points = budget.allocatePoints(cc.priority, reqPoints, bucket);
        if (points <= 0) return;

        double radius = cc.radius.eval(vars);
        double speed = cc.speed.eval(vars);
        Object extraData = cc.groundBelow ? sampleGroundBelow(origin) : cc.staticParticleData;
        double ox = origin.getX();
        double oy = origin.getY();
        double oz = origin.getZ();

        if (particleEmitter != null && viewerTracker != null) {
            String particleName = particle.name().toLowerCase(Locale.ROOT);
            if (particleEmitter.resolveParticleType(particleName) != null) {
                List<User> viewers = nearbyViewers(world, ox, oy, oz);
                if (viewers != null && !viewers.isEmpty()) {
                    if (cc.shape == ParticleShape.POINT) {
                        double spread = cc.spread.eval(vars);
                        ParticleSpec spec = packetParticleSpec(particle, particleName, extraData, points, spread, speed);
                        if (spec != null) {
                            particleEmitter.emit(viewers, spec, ox, oy + 0.5, oz);
                            return;
                        }
                    } else {
                        ParticleSpec spec = packetParticleSpec(particle, particleName, extraData, 1, 0.0, speed);
                        if (spec != null) {
                            double height = cc.shape == ParticleShape.HELIX ? cc.height.eval(vars) : 0.0;
                            List<Vector3d> shapePoints = buildShapePoints(
                                    cc.shape, points, ox, oy, oz, radius, height, origin, endPoint);
                            particleEmitter.emitAtPoints(viewers, spec, shapePoints);
                            return;
                        }
                    }
                }
            }
        }

        switch (cc.shape) {
            case RING -> {
                double step = (Math.PI * 2.0) / points;
                for (int i = 0; i < points; i++) {
                    double a = i * step;
                    spawnSafe(world, particle, ox + Math.cos(a) * radius, oy + 0.15, oz + Math.sin(a) * radius, 1, 0, 0, 0, speed, extraData);
                }
            }
            case HELIX -> {
                double height = cc.height.eval(vars);
                int denom = Math.max(1, points - 1);
                for (int i = 0; i < points; i++) {
                    double t = (double) i / denom;
                    double a = t * Math.PI * 4.0;
                    spawnSafe(world, particle, ox + Math.cos(a) * radius, oy + t * height, oz + Math.sin(a) * radius, 1, 0, 0, 0, speed, extraData);
                }
            }
            case SPHERE -> {
                double golden = Math.PI * (3.0 - Math.sqrt(5.0));
                int denom = Math.max(1, points - 1);
                for (int i = 0; i < points; i++) {
                    double y = 1.0 - (i / (double) denom) * 2.0;
                    double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
                    double theta = golden * i;
                    spawnSafe(world, particle, ox + Math.cos(theta) * r * radius, oy + 1.0 + y * radius, oz + Math.sin(theta) * r * radius, 1, 0, 0, 0, speed, extraData);
                }
            }
            case LINE -> {
                double toX, toY, toZ;
                if (endPoint != null) {
                    toX = endPoint.getX();
                    toY = endPoint.getY();
                    toZ = endPoint.getZ();
                } else {
                    var dir = origin.getDirection();
                    double len = Math.max(2.0, radius);
                    toX = ox + dir.getX() * len;
                    toY = oy + dir.getY() * len;
                    toZ = oz + dir.getZ() * len;
                }
                int denom = Math.max(1, points - 1);
                double dx = (toX - ox) / denom;
                double dy = (toY - oy) / denom;
                double dz = (toZ - oz) / denom;
                for (int i = 0; i < points; i++) {
                    spawnSafe(world, particle, ox + dx * i, oy + dy * i, oz + dz * i, 1, 0, 0, 0, speed, extraData);
                }
            }
            case POINT -> {
                double spread = cc.spread.eval(vars);
                spawnSafe(world, particle, ox, oy + 0.5, oz, points, spread, spread, spread, speed, extraData);
            }
        }
    }

    private static @Nullable ParticleSpec packetParticleSpec(
            Particle particle,
            String particleName,
            @Nullable Object extraData,
            int count,
            double spread,
            double speed
    ) {
        Class<?> dataType = particle.getDataType();
        Color dustColor = null;
        float dustSize = 1.0f;
        Material blockMaterial = null;
        if (dataType == Void.class) {
            // no payload
        } else if (dataType == Particle.DustOptions.class && extraData instanceof Particle.DustOptions dust) {
            dustColor = dust.getColor();
            dustSize = dust.getSize();
        } else if (dataType == BlockData.class && extraData instanceof BlockData blockData) {
            blockMaterial = blockData.getMaterial();
        } else {
            return null;
        }
        return new ParticleSpec(particleName, count, spread, spread, spread, speed, false,
                dustColor, dustSize, blockMaterial, null);
    }

    private static List<Vector3d> buildShapePoints(
            ParticleShape shape,
            int points,
            double ox,
            double oy,
            double oz,
            double radius,
            double height,
            Location origin,
            @Nullable Location endPoint
    ) {
        List<Vector3d> out = new ArrayList<>(points);
        switch (shape) {
            case RING -> {
                double step = (Math.PI * 2.0) / points;
                for (int i = 0; i < points; i++) {
                    double a = i * step;
                    out.add(new Vector3d(ox + Math.cos(a) * radius, oy + 0.15, oz + Math.sin(a) * radius));
                }
            }
            case HELIX -> {
                int denom = Math.max(1, points - 1);
                for (int i = 0; i < points; i++) {
                    double t = (double) i / denom;
                    double a = t * Math.PI * 4.0;
                    out.add(new Vector3d(ox + Math.cos(a) * radius, oy + t * height, oz + Math.sin(a) * radius));
                }
            }
            case SPHERE -> {
                double golden = Math.PI * (3.0 - Math.sqrt(5.0));
                int denom = Math.max(1, points - 1);
                for (int i = 0; i < points; i++) {
                    double y = 1.0 - (i / (double) denom) * 2.0;
                    double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
                    double theta = golden * i;
                    out.add(new Vector3d(ox + Math.cos(theta) * r * radius, oy + 1.0 + y * radius,
                            oz + Math.sin(theta) * r * radius));
                }
            }
            case LINE -> {
                double toX, toY, toZ;
                if (endPoint != null) {
                    toX = endPoint.getX();
                    toY = endPoint.getY();
                    toZ = endPoint.getZ();
                } else {
                    var dir = origin.getDirection();
                    double len = Math.max(2.0, radius);
                    toX = ox + dir.getX() * len;
                    toY = oy + dir.getY() * len;
                    toZ = oz + dir.getZ() * len;
                }
                int denom = Math.max(1, points - 1);
                double dx = (toX - ox) / denom;
                double dy = (toY - oy) / denom;
                double dz = (toZ - oz) / denom;
                for (int i = 0; i < points; i++) {
                    out.add(new Vector3d(ox + dx * i, oy + dy * i, oz + dz * i));
                }
            }
            case POINT -> out.add(new Vector3d(ox, oy + 0.5, oz));
        }
        return out;
    }

    @Nullable List<User> nearbyViewers(World world, double x, double y, double z) {
        SpatialViewerTracker tracker = this.viewerTracker;
        if (tracker == null) {
            return null;
        }
        UUID worldId = world.getUID();
        if (worldId == null) {
            return List.of();
        }
        List<WorldSpatialGrid.ViewerEntry> entries = tracker.queryNearbyViewers(worldId, x, y, z, 32.0);
        if (entries.isEmpty()) {
            return List.of();
        }
        List<User> users = new ArrayList<>(entries.size());
        for (int i = 0, size = entries.size(); i < size; i++) {
            WorldSpatialGrid.ViewerEntry entry = entries.get(i);
            if (entry != null && entry.user() != null) {
                users.add(entry.user());
            }
        }
        return users;
    }

    private void playSound(CompiledCue cc, Location origin, InvocationContext ctx, VarScope vars) {
        World world = origin.getWorld();
        ResolvedSound rs = cc.sound != null ? cc.sound.resolve(ctx) : null;
        if (world == null || rs == null || (rs.sound == null && rs.fallbackKey.isEmpty())) return;
        float vol = (float) cc.volume.eval(vars);
        float pitch = (float) cc.pitch.eval(vars);
        if (rs.sound != null) {
            world.playSound(origin, rs.sound, vol, pitch);
        } else {
            world.playSound(origin, rs.fallbackKey, vol, pitch);
        }
    }

    private static BlockData sampleGroundBelow(Location origin) {
        BlockData below = origin.getWorld().getBlockData(origin.getBlockX(), (int) Math.floor(origin.getY() - 0.6), origin.getBlockZ());
        return below.getMaterial().isAir() ? Material.STONE.createBlockData() : below;
    }

    private static void spawnSafe(World w, Particle p, double x, double y, double z, int count,
                                  double ox, double oy, double oz, double speed, @Nullable Object data) {
        if (p.getDataType() == Void.class) {
            w.spawnParticle(p, x, y, z, count, ox, oy, oz, speed);
        } else if (data != null && p.getDataType().isInstance(data)) {
            w.spawnParticle(p, x, y, z, count, ox, oy, oz, speed, data);
        }
    }

    private static @Nullable Particle resolveParticle(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Particle.valueOf(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static @Nullable ResolvedSound parseSound(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        Sound sound = null;
        if (Bukkit.getServer() != null) {
            String keyStr = trimmed.toLowerCase(Locale.ROOT);
            if (!keyStr.contains(".")) keyStr = keyStr.replace('_', '.');
            NamespacedKey key = keyStr.contains(":") ? NamespacedKey.fromString(keyStr) : NamespacedKey.minecraft(keyStr);
            if (key != null) {
                sound = RegistryAccess.registryAccess().getRegistry(RegistryKey.SOUND_EVENT).get(key);
            }
        }
        return new ResolvedSound(sound, trimmed.toLowerCase(Locale.ROOT).replace('_', '.'));
    }
}

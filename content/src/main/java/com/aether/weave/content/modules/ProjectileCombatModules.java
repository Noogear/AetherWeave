package com.aether.weave.content.modules;

import com.aether.math.bound.BoundNumber;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.spi.BoundValues.BoundValue;
import com.aether.weave.api.spi.ParamKey;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;
import com.aether.weave.api.spi.PrimitiveMetadata.MechanicModule;
import com.aether.weave.api.spi.PrimitiveMetadata.StrandRegistry;
import com.aether.weave.api.spi.StrandRuntime.*;
import com.aether.weave.api.spi.WeaveCapabilities.ItemEscrowCapability;
import com.aether.weave.api.spi.WeaveCapabilities.PrivateVisualCapability;
import org.bukkit.*;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.*;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Projectile &amp; trajectory Tier 3 mechanic modules ({@code throwing_axe}, {@code trajectory_sight}, {@code pearl_rebound}). */
public final class ProjectileCombatModules {

    private ProjectileCombatModules() {}

    public static void registerAll(StrandRegistry registry) {
        registry.registerModule(new ThrowingAxeModule());
        registry.registerModule(new TrajectorySightModule());
        registry.registerModule(new PearlReboundModule());
    }

    private static final class ThrowingAxeModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "throwing_axe");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_DAMAGE = ParamKey.formula("damage", ctx -> 7.0 + ctx.activeLevel() * 2.5);
        private static final ParamKey<BoundNumber<VarScope>> PARAM_RANGE = ParamKey.formula("range", ctx -> 14.0 + ctx.activeLevel() * 2.0);
        private static final ParamKey<BoundValue<Integer>> PARAM_ELEMENT = ParamKey.damageType("element");

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Boomerang throwing axe with item escrow", null,
                    PARAM_DAMAGE, PARAM_RANGE, PARAM_ELEMENT);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> dmgNum = PARAM_DAMAGE.read(config, cctx);
            BoundNumber<VarScope> rangeNum = PARAM_RANGE.read(config, cctx).clamped(8.0, 28.0);
            int defElem = cctx.defaultDamageTypeSlot();
            BoundValue<Integer> elemSlot = PARAM_ELEMENT.read(config, cctx);
            String sourceSkill = (cctx.skillId() != null ? cctx.skillId() : ID).asString();
            ItemEscrowCapability boundEscrow = cctx.capability(ItemEscrowCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                WeaveServices svc = ctx.services();
                ItemStack hand = p.getInventory().getItemInMainHand();
                if (!Tag.ITEMS_AXES.isTagged(hand.getType())) return 0;
                String token = "throw_axe:" + UUID.randomUUID();
                ItemStack snapshot = hand.clone();
                boolean creative = p.getGameMode() == GameMode.CREATIVE;
                ItemEscrowCapability escrow = boundEscrow != null ? boundEscrow : svc.capabilityOrNull(ItemEscrowCapability.class);
                if (!creative) {
                    if (escrow == null || !escrow.escrow(p.getUniqueId(), token, snapshot)) return 0;
                    p.getInventory().setItemInMainHand(null);
                }
                double dmg = dmgNum.eval(ctx.vars());
                int maxSteps = (int) Math.round(rangeNum.eval(ctx.vars()));
                Integer resolvedElem = elemSlot.resolve(ctx);
                int elem = resolvedElem != null ? resolvedElem : defElem;
                Location origin = p.getEyeLocation().clone();
                Vector dir = origin.getDirection().normalize();
                ItemDisplay display = origin.getWorld().spawn(origin, ItemDisplay.class, d -> {
                    d.setPersistent(false);
                    d.setItemStack(snapshot.clone());
                    d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                });
                origin.getWorld().playSound(origin, Sound.ITEM_TRIDENT_THROW, 0.9f, 1.1f);
                stepAxe(svc, escrow, p, display, origin, dir, 0, maxSteps, false, dmg, elem, token, creative,
                        ConcurrentHashMap.newKeySet(), sourceSkill, ctx.sourceTag());
                return 1;
            };
        }

        private void stepAxe(
                WeaveServices svc, @Nullable ItemEscrowCapability escrow, Player owner, ItemDisplay display,
                Location pos, Vector dir, int step, int maxSteps, boolean returning, double dmg, int elemSlot,
                String token, boolean creative, Set<UUID> hit, String sourceSkill, @Nullable String sourceTag
        ) {
            Runnable releaseEscrow = () -> { if (!creative && escrow != null) escrow.returnItem(owner.getUniqueId(), token); };
            if (!display.isValid() || !owner.isOnline() || owner.isDead()
                    || !Bukkit.isOwnedByCurrentRegion(owner) || display.getWorld() != owner.getWorld()) {
                if (display.isValid()) display.remove();
                releaseEscrow.run();
                return;
            }
            boolean nextRet = returning || step >= maxSteps;
            Location nextPos;
            if (nextRet) {
                Location target = owner.getEyeLocation();
                Vector toOwner = target.toVector().subtract(pos.toVector());
                if (toOwner.lengthSquared() <= 2.2 || step > maxSteps * 2 + 12) {
                    display.remove();
                    releaseEscrow.run();
                    owner.playSound(target, Sound.ENTITY_ITEM_PICKUP, 0.7f, 1.3f);
                    return;
                }
                nextPos = pos.clone().add(toOwner.normalize().multiply(1.25));
            } else {
                nextPos = pos.clone().add(dir.getX() * 1.05, dir.getY() * 1.05, dir.getZ() * 1.05);
                if (!nextPos.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(nextPos)) nextRet = true;
                else if (nextPos.getBlock().getType().isSolid()) {
                    nextRet = true;
                    nextPos.getWorld().playSound(nextPos, Sound.BLOCK_WOOD_HIT, 0.8f, 0.9f);
                }
            }
            display.setTransformation(new Transformation(
                    new Vector3f(0, 0, 0), new AxisAngle4f(step * 0.95f, 0, 0, 1),
                    new Vector3f(0.85f, 0.85f, 0.85f), new AxisAngle4f(0, 1, 0, 0)));
            display.teleportAsync(nextPos);
            if (!nextRet && nextPos.isChunkLoaded() && Bukkit.isOwnedByCurrentRegion(nextPos)) {
                for (Entity e : nextPos.getWorld().getNearbyEntities(nextPos, 1.2, 1.2, 1.2)) {
                    if (e instanceof LivingEntity le && !le.getUniqueId().equals(owner.getUniqueId())
                            && hit.add(le.getUniqueId()) && svc.canDamageEntity(owner, le)) {
                        svc.dealSkillDamage(owner, le, dmg, elemSlot, -1, 0.0, sourceSkill, sourceTag);
                    }
                }
            }
            final boolean fr = nextRet;
            svc.scheduleEntityLater(display, 1L,
                    () -> stepAxe(svc, escrow, owner, display, nextPos, dir, step + 1, maxSteps, fr, dmg, elemSlot, token, creative, hit, sourceSkill, sourceTag),
                    releaseEscrow);
        }
    }

    private static final class TrajectorySightModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "trajectory_sight");
        private static final ParamKey<BoundNumber<VarScope>> PARAM_STEPS = ParamKey.formula("steps", ctx -> 22.0 + ctx.activeLevel() * 3.0);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Private single-viewer bow parabola preview", null, PARAM_STEPS);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            BoundNumber<VarScope> stepsNum = PARAM_STEPS.read(config, cctx).clamped(10.0, 36.0);
            PrivateVisualCapability boundVis = cctx.capability(PrivateVisualCapability.class);
            return (ctx, _) -> {
                Player p = ctx.actor();
                Material hand = p.getInventory().getItemInMainHand().getType();
                if (hand != Material.BOW && hand != Material.CROSSBOW) return 0;
                PrivateVisualCapability vis = boundVis != null ? boundVis : ctx.services().capabilityOrNull(PrivateVisualCapability.class);
                if (vis == null) return 0;
                int steps = (int) Math.round(stepsNum.eval(ctx.vars()));
                double speed = hand == Material.CROSSBOW ? 3.15 : 3.0;
                Location pos = p.getEyeLocation().clone().add(0, -0.1, 0);
                Vector vel = pos.getDirection().normalize().multiply(speed);
                int drawn = 0;
                for (int i = 0; i < steps; i++) {
                    pos.add(vel);
                    vel.multiply(0.99);
                    vel.setY(vel.getY() - 0.05);
                    if (!pos.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(pos)) break;
                    if (pos.getBlock().getType().isSolid()) {
                        vis.spawnPrivateParticle(p, Particle.FLAME, pos, 2);
                        drawn++;
                        break;
                    }
                    if ((i & 1) == 0) { vis.spawnPrivateParticle(p, Particle.END_ROD, pos, 1); drawn++; }
                }
                return drawn;
            };
        }
    }

    private static final class PearlReboundModule implements MechanicModule {
        private static final WeaveKey ID = WeaveKey.of("weave", "pearl_rebound");
        private static final NamespacedKey REBOUNDED_KEY = new NamespacedKey("aetherweave", "pearl_rebounded");
        private static final ParamKey<Boolean> PARAM_IGNORE_SNEAKING = ParamKey.bool("ignore-sneaking", true);

        @Override public WeaveKey id() { return ID; }
        @Override public PrimitiveMetadata metadata() {
            return PrimitiveMetadata.of(Category.MODULE, ID.asString(), "Bounces ender pearl off solid surfaces", null, PARAM_IGNORE_SNEAKING);
        }

        @Override
        public CompiledEffect compile(Map<String, Object> config, CompileContext cctx) {
            boolean ignoreSneaking = PARAM_IGNORE_SNEAKING.read(config, cctx);
            return (ctx, _) -> {
                Player p = ctx.actor();
                if (ignoreSneaking && p.isSneaking()) return 0;
                if (!(ctx.rawEvent() instanceof ProjectileHitEvent phe)) return 0;
                if (!(phe.getEntity() instanceof EnderPearl pearl) || phe.getHitBlockFace() == null) return 0;
                if (pearl.getPersistentDataContainer().has(REBOUNDED_KEY, PersistentDataType.BYTE)) return 0;
                BlockFace face = phe.getHitBlockFace();
                Vector n = new Vector(face.getModX(), face.getModY(), face.getModZ());
                Vector v = pearl.getVelocity();
                Vector refl = v.subtract(n.multiply(2.0 * v.dot(n))).multiply(0.85);
                Location spawnLoc = pearl.getLocation().add(face.getModX() * 0.25, face.getModY() * 0.25, face.getModZ() * 0.25);
                if (spawnLoc.getWorld() == null || !spawnLoc.isChunkLoaded() || !Bukkit.isOwnedByCurrentRegion(spawnLoc)) return 0;
                spawnLoc.getWorld().spawn(spawnLoc, EnderPearl.class, ep -> {
                    ep.setShooter(p);
                    ep.setVelocity(refl);
                    ep.getPersistentDataContainer().set(REBOUNDED_KEY, PersistentDataType.BYTE, (byte) 1);
                });
                pearl.remove();
                ctx.setCancelled(true);
                spawnLoc.getWorld().playSound(spawnLoc, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 1.5f);
                spawnLoc.getWorld().spawnParticle(Particle.PORTAL, spawnLoc, 10, 0.2, 0.2, 0.2, 0.1);
                return 1;
            };
        }
    }
}

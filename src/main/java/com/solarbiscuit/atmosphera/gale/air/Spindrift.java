package com.solarbiscuit.atmosphera.gale.air;

import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.wind.Breeze;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.SandRule;
import com.solarbiscuit.atmosphera.lib.world.SandSignal;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.SplittableRandom;

/**
 * Gale 0.11.0 spindrift: strong wind lifts snow and sand off the ground in low wisps. A few times a second it looks at
 * one column near the camera; where the top block is snow or sand, a wisp starts there. So the wisps follow the ground
 * itself and stop at the edge of a snowfield, with no biome list. Crests give more than hollows, and a wisp that leaves
 * one carries on over the drop. Drawn by {@link AirStreaks}. Render thread only.
 */
final class Spindrift {
    private static final int TARGET = 48;
    private static final double RANGE = 22.0;
    private static final SplittableRandom RANDOM = new SplittableRandom();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static double due;

    private Spindrift() {
    }

    static void step(ClientLevel level, Vec3 camera, double dt, WindVector wind) {
        double blow = AtmosMath.smoothstep(0.42f, 0.95f, Breeze.drive());
        if (!GaleConfig.spindrift.get() || blow <= 0.0) {
            due = 0.0;
            return;
        }
        double target = Math.min(TARGET, 32.0 * GaleConfig.spindriftAmount.get() * (0.3 + 0.7 * blow));
        // Life 1.6-2.8 s, so this many a second keep the target alive on snow or sand everywhere (half are refused).
        due = Math.min(due + dt * target, 4.0);
        while (due >= 1.0) {
            due -= 1.0;
            if (AirItems.count(AirItems.SNOW) + AirItems.count(AirItems.SAND) + AirItems.count(AirItems.RED_SAND) < target) {
                tryStart(level, camera, wind, blow);
            }
        }
    }

    private static void tryStart(ClientLevel level, Vec3 camera, WindVector wind, double blow) {
        double angle = RANDOM.nextDouble() * Math.PI * 2.0;
        double distance = 2.0 + Math.sqrt(RANDOM.nextDouble()) * (RANGE - 2.0);
        double x = camera.x + Math.cos(angle) * distance;
        double z = camera.z + Math.sin(angle) * distance;
        int bx = Mth.floor(x);
        int bz = Mth.floor(z);
        int surface = GaleWind.surface(level, bx, bz);
        if (surface == GaleWind.NO_SURFACE || Math.abs(surface - camera.y) > 16.0) {
            return;
        }
        // Thin snow layers do not count as the surface, so look at the block on top of it first.
        BlockState top = level.getBlockState(POS.set(bx, surface, bz));
        double y = surface;
        if (top.is(BlockTags.SNOW)) {
            y += 0.125;
        } else {
            top = level.getBlockState(POS.set(bx, surface - 1, bz));
        }
        int kind;
        boolean raining = level.getRainLevel(1f) > 0.05f;
        if (raining && level.getBiome(POS).value().getPrecipitationAt(POS) == Biome.Precipitation.RAIN) {
            return; // wet snow and wet sand lie still
        }
        if (top.is(BlockTags.SNOW)) {
            kind = AirItems.SNOW;
        } else if (top.is(BlockTags.SAND)) {
            // 0.11.6: only where Stratos blows sand of its own right now. It was "Stratos is there and it rains", which
            // also stilled the wisps on a snowy beach, in a dust storm and with Stratos's sandstorms switched off.
            if (raining && SandSignal.live(AtmosClient.frame()) && SandRule.sandAt(level, POS).isSand()) {
                return;
            }
            kind = top.is(Blocks.RED_SAND) ? AirItems.RED_SAND : AirItems.SAND;
        } else {
            return;
        }
        // The terrain factor is 0.6 in the lee, 1 on flat land and up to 1.8 on a crest.
        double exposure = GaleWind.terrainFactor(level, bx, bz, wind.dirX, wind.dirZ);
        if (RANDOM.nextDouble() > 0.55 + (exposure - 1.0) * 1.2) {
            return;
        }
        double life = 1.6 + 1.2 * RANDOM.nextDouble();
        double speed = (2.5 + 5.0 * blow) * exposure;
        double veer = (RANDOM.nextDouble() - 0.5) * 0.3;
        double dirX = wind.dirX - wind.dirZ * veer;
        double dirZ = wind.dirZ + wind.dirX * veer;
        // Uphill the wisp climbs with the ground; downhill it keeps its height and trails off the crest.
        double run = speed * life;
        int ahead = GaleWind.surface(level, Mth.floor(x + dirX * run), Mth.floor(z + dirZ * run));
        double climb = ahead == GaleWind.NO_SURFACE ? 0.0 : Mth.clamp(ahead - surface, -0.6, 2.5);
        double length = 1.6 + 2.2 * RANDOM.nextDouble() + 1.5 * blow;
        AirItems.add(kind, x, y + 0.12 + 0.35 * RANDOM.nextDouble(), z, dirX * speed, climb / life, dirZ * speed,
                dirX * length, climb / Math.max(run, 1.0) * length, dirZ * length, life, 0.4 + 0.6 * blow);
    }
}

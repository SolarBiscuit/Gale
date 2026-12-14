package com.solarbiscuit.atmosphera.gale.waving;

import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.SplittableRandom;

/**
 * Gale 0.11.0 local gusts: up to {@link #MAX} gusts, each a patch 3 to 6 blocks in radius that crosses the land near the
 * camera on the wind. Foliage inside one sways harder and leans downwind (the vertex shader's {@code gale_puff}); some of
 * the streaks in the air ride on them ({@code air.AirPool}).
 * <p>
 * A gust has no height: it reaches every plant and leaf in its circle, and the shelter term keeps covered ones calm. Its
 * place is integrated, so a turning wind bends its path. Fixed arrays, no allocation; render thread only.
 */
public final class Puffs {
    public static final int MAX = 4;
    /** Gusts live, and start, within this distance of the camera. */
    private static final double RANGE = 36.0;
    private static final SplittableRandom RANDOM = new SplittableRandom();

    private static final double[] X = new double[MAX];
    private static final double[] Z = new double[MAX];
    /** Height of the ground (or canopy) under the gust, eased, for the streaks that ride on it. */
    private static final double[] Y = new double[MAX];
    private static final double[] RADIUS = new double[MAX];
    private static final double[] AGE = new double[MAX];
    private static final double[] LIFE = new double[MAX];
    private static double wait;

    /** This frame's values, camera-relative. Slot layout: x, z, 1 / radius squared, strength (0 = none). */
    private static final float[] OUT = new float[MAX * 4];
    /** Bounding circle of all live gusts: x, z, radius squared (0 = no gust). */
    private static final float[] BOUND = new float[4];

    private static double dirX = 1.0;
    private static double dirZ;
    private static double speed;

    private Puffs() {
    }

    public static void clear() {
        java.util.Arrays.fill(LIFE, 0.0);
        java.util.Arrays.fill(OUT, 0f);
        java.util.Arrays.fill(BOUND, 0f);
        wait = 0.0;
    }

    /**
     * Once per frame.
     *
     * @param strength the "Local gusts" amount, 0 = off
     * @param breeze   {@code Breeze.level()}: how many gusts there are and how strong
     * @param lean     the smoothed wind strength, for the speed (4 to 10 blocks a second)
     */
    static void step(ClientLevel level, Vec3 camera, double dt, double strength, double breeze, double lean, double windX,
                     double windZ) {
        if (strength <= 0.0) {
            if (BOUND[2] != 0f) {
                clear();
            }
            return;
        }
        dirX = windX;
        dirZ = windZ;
        speed = 4.0 + 6.0 * Mth.clamp(lean, 0.0, 1.0);
        wait -= dt;
        double minX = Double.MAX_VALUE;
        double minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxZ = -Double.MAX_VALUE;
        for (int i = 0; i < MAX; i++) {
            int o = i * 4;
            if (LIFE[i] <= 0.0) {
                if (dt > 0.0 && wait <= 0.0 && breeze > 0.08) {
                    start(i, level, camera);
                    // The next one follows after 1.5 to 4 s in a breeze, sooner in a storm.
                    wait = (1.5 + 2.5 * RANDOM.nextDouble()) / (0.35 + breeze);
                } else {
                    OUT[o + 3] = 0f;
                    continue;
                }
            }
            AGE[i] += dt;
            X[i] += dirX * speed * dt;
            Z[i] += dirZ * speed * dt;
            double rx = X[i] - camera.x;
            double rz = Z[i] - camera.z;
            if (AGE[i] >= LIFE[i] || rx * rx + rz * rz > 4.0 * RANGE * RANGE) {
                LIFE[i] = 0.0;
                OUT[o + 3] = 0f;
                continue;
            }
            int surface = GaleWind.surface(level, Mth.floor(X[i]), Mth.floor(Z[i]));
            if (surface != GaleWind.NO_SURFACE) {
                Y[i] = AGE[i] <= dt ? surface : Y[i] + (surface - Y[i]) * (1.0 - Math.exp(-dt / 0.6));
            }
            double t = AGE[i] / LIFE[i];
            double envelope = AtmosMath.smoothstep(0f, 0.25f, (float) t) * (1.0 - AtmosMath.smoothstep(0.7f, 1f, (float) t));
            OUT[o] = (float) rx;
            OUT[o + 1] = (float) rz;
            OUT[o + 2] = (float) (1.0 / (RADIUS[i] * RADIUS[i]));
            OUT[o + 3] = (float) (strength * envelope * (0.45 + 0.55 * breeze));
            minX = Math.min(minX, rx - RADIUS[i]);
            maxX = Math.max(maxX, rx + RADIUS[i]);
            minZ = Math.min(minZ, rz - RADIUS[i]);
            maxZ = Math.max(maxZ, rz + RADIUS[i]);
        }
        if (minX > maxX) {
            BOUND[2] = 0f;
            return;
        }
        double hx = (maxX - minX) * 0.5;
        double hz = (maxZ - minZ) * 0.5;
        BOUND[0] = (float) (minX + hx);
        BOUND[1] = (float) (minZ + hz);
        BOUND[2] = (float) (hx * hx + hz * hz);
    }

    /** A new gust, upwind of the camera and off to a side, so that it passes by. */
    private static void start(int i, ClientLevel level, Vec3 camera) {
        double back = 6.0 + 16.0 * RANDOM.nextDouble();
        double side = (RANDOM.nextDouble() * 2.0 - 1.0) * 14.0;
        X[i] = camera.x - dirX * back - dirZ * side;
        Z[i] = camera.z - dirZ * back + dirX * side;
        Y[i] = camera.y;
        RADIUS[i] = 3.0 + 3.0 * RANDOM.nextDouble();
        AGE[i] = 0.0;
        LIFE[i] = 4.0 + 3.0 * RANDOM.nextDouble();
    }

    /** Whether gust {@code i} is blowing. */
    public static boolean live(int i) {
        return OUT[i * 4 + 3] > 0.05f;
    }

    public static double x(int i) {
        return X[i];
    }

    public static double y(int i) {
        return Y[i];
    }

    public static double z(int i) {
        return Z[i];
    }

    public static double radius(int i) {
        return RADIUS[i];
    }

    /** Blocks a second, downwind. */
    public static double speed() {
        return speed;
    }

    static void write(int i, float[] out) {
        System.arraycopy(OUT, i * 4, out, 0, 4);
    }

    static void writeBound(float[] out) {
        System.arraycopy(BOUND, 0, out, 0, 4);
    }
}

package com.solarbiscuit.atmosphera.gale.air;

import net.minecraft.world.phys.Vec3;

import java.nio.FloatBuffer;

/**
 * Gale 0.11.0: the pieces of visible wind in the air, a fixed pool of {@link #MAX} (no allocation). Each is a line in the
 * world with a place, a drift, an axis (direction times length) and an age; {@link AirStreaks} draws them all with one
 * instanced draw. They are placed by the CPU, a handful a second, so every one starts where it belongs (open sky, a real
 * snow or sand block) and a change of the wind never moves the ones already flying. Render thread only.
 */
final class AirItems {
    /** Two vec4 uniforms each: 224, inside the 256 every GL 3.3 driver has for a vertex shader. */
    static final int MAX = 112;

    static final int STREAK = 0;
    static final int SPEED = 1;
    static final int SNOW = 2;
    static final int SAND = 3;
    static final int RED_SAND = 4;
    static final int KINDS = 5;

    private static final double[] X = new double[MAX];
    private static final double[] Y = new double[MAX];
    private static final double[] Z = new double[MAX];
    private static final float[] VX = new float[MAX];
    private static final float[] VY = new float[MAX];
    private static final float[] VZ = new float[MAX];
    private static final float[] AX = new float[MAX];
    private static final float[] AY = new float[MAX];
    private static final float[] AZ = new float[MAX];
    private static final float[] AGE = new float[MAX];
    private static final float[] LIFE = new float[MAX];
    private static final float[] STRENGTH = new float[MAX];
    private static final int[] SEED = new int[MAX];
    private static final int[] KIND = new int[MAX];
    private static final int[] COUNT = new int[KINDS];
    private static int live;
    private static int nextSeed;

    private AirItems() {
    }

    static void clear() {
        live = 0;
        java.util.Arrays.fill(COUNT, 0);
    }

    static int count() {
        return live;
    }

    static int count(int kind) {
        return COUNT[kind];
    }

    /** Adds one, centred on (x, y, z); dropped when the pool is full. The axis is the direction times the length. */
    static void add(int kind, double x, double y, double z, double vx, double vy, double vz, double ax, double ay, double az,
                    double life, double strength) {
        // 0.14.4 (GALE-010): written so that a NaN or an infinity (a broken wind) adds nothing. A NaN life never ended and
        // kept its slot, and a NaN strength reached the shader as the kind, which picks the color.
        if (live >= MAX || !(strength > 0.0) || !(life > 0.0)
                || !Double.isFinite(x + y + z + vx + vy + vz + ax + ay + az + life + strength)) {
            return;
        }
        int i = live++;
        KIND[i] = kind;
        COUNT[kind]++;
        X[i] = x;
        Y[i] = y;
        Z[i] = z;
        VX[i] = (float) vx;
        VY[i] = (float) vy;
        VZ[i] = (float) vz;
        AX[i] = (float) ax;
        AY[i] = (float) ay;
        AZ[i] = (float) az;
        AGE[i] = 0f;
        LIFE[i] = (float) life;
        STRENGTH[i] = (float) Math.min(1.0, strength);
        nextSeed = nextSeed * 541 + 17 & 1023;
        SEED[i] = nextSeed;
    }

    /** Moves and ages all; the dead are replaced by the last, so the live ones stay packed at the front. */
    static void step(float dt) {
        for (int i = 0; i < live; i++) {
            AGE[i] += dt;
            if (AGE[i] >= LIFE[i]) {
                COUNT[KIND[i]]--;
                int last = --live;
                if (i != last) {
                    copy(last, i);
                    i--;
                }
                continue;
            }
            X[i] += VX[i] * dt;
            Y[i] += VY[i] * dt;
            Z[i] += VZ[i] * dt;
        }
    }

    private static void copy(int from, int to) {
        X[to] = X[from];
        Y[to] = Y[from];
        Z[to] = Z[from];
        VX[to] = VX[from];
        VY[to] = VY[from];
        VZ[to] = VZ[from];
        AX[to] = AX[from];
        AY[to] = AY[from];
        AZ[to] = AZ[from];
        AGE[to] = AGE[from];
        LIFE[to] = LIFE[from];
        STRENGTH[to] = STRENGTH[from];
        SEED[to] = SEED[from];
        KIND[to] = KIND[from];
    }

    /**
     * Two vec4 per item: the centre relative to the camera and the age (0..1); the axis times the length and
     * {@code kind * 1024 + seed + strength} (the strength in the fraction).
     */
    static void pack(FloatBuffer out, Vec3 camera) {
        out.clear();
        for (int i = 0; i < live; i++) {
            out.put((float) (X[i] - camera.x)).put((float) (Y[i] - camera.y)).put((float) (Z[i] - camera.z))
                    .put(AGE[i] / LIFE[i]);
            out.put(AX[i]).put(AY[i]).put(AZ[i]).put(KIND[i] * 1024f + SEED[i] + STRENGTH[i] * 0.99f);
        }
        out.flip();
    }
}

package com.solarbiscuit.atmosphera.gale.waving;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.phys.Vec3;

/**
 * Gale 0.3.0 entity bending: the {@link #MAX} entities nearest the camera that can push plants aside (mobs, players,
 * boats), with their feet position interpolated to this frame and a push radius from their width. Filled once per frame
 * on the render thread into fixed arrays (no allocation besides the level's entity iterator); written to the frame
 * slots {@code gale_Push0..7} camera-relative.
 */
final class EntityPush {
    static final int MAX = 8;
    /** Entities further than this from the camera are ignored (the bend is invisible past it). */
    private static final double RANGE = 32.0;

    static final double[] X = new double[MAX];
    static final double[] Y = new double[MAX];
    static final double[] Z = new double[MAX];
    static final float[] RADIUS = new float[MAX];
    /** 0.6.0: 0.6 standing to 1.0 at a sprint (0.28 blocks per tick and faster), from the horizontal speed. */
    static final float[] INTENSITY = new float[MAX];
    private static final double SPRINT_PER_TICK = 0.28;
    private static final double[] DIST = new double[MAX];
    static int count;
    /**
     * 0.10.3: the entities picked by the last scan. Walking every rendered entity each frame cost the most in crowded
     * places; the nearest {@link #MAX} are now picked 20 times a second, and their positions are still read every
     * frame, so the bend never lags behind the entity.
     */
    private static final Entity[] CHOSEN = new Entity[MAX];
    private static int chosen;
    private static long nextScan;
    private static final long SCAN_INTERVAL_NS = 50_000_000L;

    private EntityPush() {
    }

    /** The client left a level (0.10.3): forget its entities. */
    static void clear() {
        java.util.Arrays.fill(CHOSEN, null);
        chosen = 0;
        count = 0;
        nextScan = 0L;
    }

    /** Render thread, once per frame. */
    static void update(ClientLevel level, Vec3 camera, float partial) {
        long now = System.nanoTime();
        if (now - nextScan >= 0) {
            nextScan = now + SCAN_INTERVAL_NS;
            scan(level, camera, partial);
        }
        count = 0;
        for (int i = 0; i < chosen; i++) {
            Entity entity = CHOSEN[i];
            if (entity.isRemoved() || entity.level() != level) {
                continue;
            }
            X[count] = entity.xo + (entity.getX() - entity.xo) * partial;
            Y[count] = entity.yo + (entity.getY() - entity.yo) * partial;
            Z[count] = entity.zo + (entity.getZ() - entity.zo) * partial;
            RADIUS[count] = Math.min(1.5f, entity.getBbWidth() * 0.5f + 0.2f);
            double speed = Math.hypot(entity.getX() - entity.xo, entity.getZ() - entity.zo);
            INTENSITY[count] = (float) (0.6 + 0.4 * Math.min(speed / SPRINT_PER_TICK, 1.0));
            count++;
        }
    }

    /** The nearest {@link #MAX} entities that bend plants, by distance from the camera. */
    private static void scan(ClientLevel level, Vec3 camera, float partial) {
        chosen = 0;
        for (Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof LivingEntity || entity instanceof Boat) || entity.isSpectator() || entity.isRemoved()) {
                continue;
            }
            double x = entity.xo + (entity.getX() - entity.xo) * partial;
            double y = entity.yo + (entity.getY() - entity.yo) * partial;
            double z = entity.zo + (entity.getZ() - entity.zo) * partial;
            double dx = x - camera.x;
            double dy = y - camera.y;
            double dz = z - camera.z;
            double d = dx * dx + dy * dy + dz * dz;
            if (d > RANGE * RANGE) {
                continue;
            }
            // Insertion into the nearest MAX, sorted by distance.
            int at = chosen < MAX ? chosen : MAX;
            while (at > 0 && DIST[at - 1] > d) {
                at--;
            }
            if (at >= MAX) {
                continue;
            }
            int last = Math.min(chosen, MAX - 1);
            for (int i = last; i > at; i--) {
                CHOSEN[i] = CHOSEN[i - 1];
                DIST[i] = DIST[i - 1];
            }
            CHOSEN[at] = entity;
            DIST[at] = d;
            if (chosen < MAX) {
                chosen++;
            }
        }
        for (int i = chosen; i < MAX; i++) {
            CHOSEN[i] = null;
        }
    }

    /** Frame slot {@code gale_Push<i>}: xyz feet position relative to the camera, w radius and intensity (0 = none). */
    static void write(int i, float[] out) {
        if (i >= count) {
            out[0] = out[1] = out[2] = out[3] = 0f;
            return;
        }
        Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        out[0] = (float) (X[i] - camera.x);
        out[1] = (float) (Y[i] - camera.y);
        out[2] = (float) (Z[i] - camera.z);
        // 0.6.0: radius (< 2) + 2 * round(7 * intensity) (>= 8, so w > 0 still means "an entity").
        out[3] = RADIUS[i] + 2f * Math.round(7f * INTENSITY[i]);
    }
}

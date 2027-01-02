package com.solarbiscuit.atmosphera.gale.leaves;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.TextureSheetParticle;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;

/**
 * A falling leaf (Gale 0.14.0). Unlike other particles it does not face the camera: it is a small flat thing with a heading, a pitch and a
 * roll, so it glints and thins as it turns. Each leaf falls in one of three ways:
 * <ul>
 *   <li>{@link Way#FLUTTER}: swings from side to side, slowest at the end of each swing, leaning into it;</li>
 *   <li>{@link Way#TUMBLE}: turns over and over about its length, falls faster and slips to one side;</li>
 *   <li>{@link Way#SPIRAL}: comes down in circles with one edge low, as a maple seed does.</li>
 * </ul>
 * Gale's wind carries it: it eases towards the wind at its place, read every fourth tick. It lands on blocks and on water, lies flat for a while and
 * fades. The collision code is from the author's own Falling Leaves fork (MIT).
 * <p>
 * Particle Core may tick particles on other threads: a leaf touches only its own fields, reads the level and the wind (both safe there) and counts
 * itself through {@link LeafFall#countAlive}.
 */
final class Leaf extends TextureSheetParticle {
    enum Way { FLUTTER, TUMBLE, SPIRAL }

    private static final float FADE_TICKS = 20f;
    /** Within this many blocks of the eye, the plane of a leaf gets both its sides: view bobbing moves the real eye up to 0.1 from the camera. */
    private static final float BOTH_SIDES = 0.25f;
    private static final ThreadLocal<WindVector> WIND = ThreadLocal.withInitial(WindVector::new);

    private final Way way;
    /** Radians a tick of the swing, the tumbling or the circling, with its sense of turn. */
    private final float rate;
    private final float fall;
    private final int restTicks;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private float phase;
    private float windX;
    private float windZ;
    private float windStrength;
    private float heading;
    private float pitch;
    private float turn;
    private float oHeading;
    private float oPitch;
    private float oTurn;
    private boolean resting;
    private int light;
    private long lightAt = Long.MIN_VALUE;

    Leaf(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite, float size, float red, float green, float blue, float torn) {
        super(level, x, y, z);
        this.setSprite(sprite);
        this.way = way(this.random.nextFloat(), torn);
        float sense = this.random.nextBoolean() ? 1f : -1f;
        this.rate = sense * switch (this.way) {
            case FLUTTER -> 0.13f + this.random.nextFloat() * 0.09f;
            case TUMBLE -> 0.22f + this.random.nextFloat() * 0.20f;
            case SPIRAL -> 0.16f + this.random.nextFloat() * 0.12f;
        };
        this.fall = 0.040f + this.random.nextFloat() * 0.025f;
        this.quadSize = size * (0.8f + this.random.nextFloat() * 0.45f);
        this.setSize(0.12f, 0.02f);
        this.setPos(x, y, z);
        this.rCol = red;
        this.gCol = green;
        this.bCol = blue;
        this.lifetime = 600;
        this.restTicks = 80 + this.random.nextInt(100);
        this.phase = this.random.nextFloat() * Mth.TWO_PI;
        this.heading = this.random.nextFloat() * Mth.TWO_PI;
        this.pitch = this.random.nextFloat() - 0.5f;
        this.turn = this.random.nextFloat() - 0.5f;
        this.oHeading = this.heading;
        this.oPitch = this.pitch;
        this.oTurn = this.turn;
        this.age = 0;
        readWind(1f);
        if (torn > 0f) { // torn off by the storm: at the wind's speed at once
            this.xd = this.windX * torn;
            this.zd = this.windZ * torn;
        }
        updateLight();
    }

    /** Half flutter; strong wind makes more of them tumble. */
    static Way way(float roll, float torn) {
        return roll < 0.5f - 0.3f * torn ? Way.FLUTTER : roll < 0.75f + 0.1f * torn ? Way.TUMBLE : Way.SPIRAL;
    }

    /** Blocks a tick at a wind strength: a drift of half a block a second in light air, about four in a storm, so that leaves land near their tree. */
    static float speed(float strength) {
        float s = Mth.clamp(strength, 0f, 1.5f);
        return 0.06f * s + 0.13f * s * s;
    }

    /** The speed of the fall (blocks a tick, at least 0) for a way and its phase, before the leaf's own weight. */
    static float sink(Way way, float phase) {
        return switch (way) {
            case FLUTTER -> {
                float c = Mth.cos(phase);
                yield 0.45f + 0.85f * c * c;
            }
            case TUMBLE -> 1.25f + 0.2f * Mth.sin(phase);
            case SPIRAL -> 0.85f;
        };
    }

    private void readWind(float share) {
        WindVector w = WIND.get();
        Wind.sample(this.level, this.x, this.y, this.z, 1f, w);
        float v = speed(w.strength);
        this.windX += (w.dirX * v - this.windX) * share;
        this.windZ += (w.dirZ * v - this.windZ) * share;
        this.windStrength = w.strength;
    }

    @Override
    public ParticleRenderType getRenderType() {
        return ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT;
    }

    @Override
    public void tick() {
        this.xo = this.x;
        this.yo = this.y;
        this.zo = this.z;
        this.oHeading = this.heading;
        this.oPitch = this.pitch;
        this.oTurn = this.turn;
        if (++this.age >= this.lifetime) {
            this.remove();
            return;
        }
        LeafFall.countAlive(this.x, this.y, this.z);
        if (this.resting) {
            this.pitch *= 0.7f;
            this.turn *= 0.7f;
            if ((this.age & 15) == 0) {
                updateLight();
                if (!supported()) {
                    this.resting = false;
                }
            }
            return;
        }
        if (((this.age + System.identityHashCode(this)) & 3) == 0) {
            readWind(0.5f);
        }
        // A light flat body takes up the wind's speed within a second or so.
        this.xd += (this.windX - this.xd) * 0.09;
        this.zd += (this.windZ - this.zd) * 0.09;
        float in = Math.min(1f, this.age / 12f);
        double mx = this.xd;
        double mz = this.zd;
        this.phase += this.rate * (1f + 0.5f * Math.min(1f, this.windStrength));
        float hx = Mth.cos(this.heading);
        float hz = Mth.sin(this.heading);
        switch (this.way) {
            case FLUTTER -> {
                float swing = 0.055f * Mth.cos(this.phase) * in;
                mx += hx * swing;
                mz += hz * swing;
                this.pitch = 0.75f * Mth.sin(this.phase);
                this.turn = 0.25f * Mth.cos(this.phase * 0.5f);
                this.heading += this.rate * 0.06f;
            }
            case TUMBLE -> {
                float slip = 0.022f * Math.signum(this.rate) * in;
                mx -= hz * slip;
                mz += hx * slip;
                this.pitch = 0.35f * Mth.sin(this.phase * 0.31f);
                this.turn = this.phase;
                this.heading += 0.01f * Mth.sin(this.phase * 0.17f);
            }
            case SPIRAL -> {
                mx += hx * 0.06f * in;
                mz += hz * 0.06f * in;
                this.heading += this.rate;
                this.pitch = 0.2f;
                this.turn = 0.55f * Math.signum(this.rate);
            }
        }
        this.yd = -this.fall * sink(this.way, this.phase) * (0.3f + 0.7f * in);
        move(mx, this.yd, mz);
        if (this.onGround) {
            this.resting = true;
            this.xd = 0.0;
            this.zd = 0.0;
            // The nearest flat pose, so a leaf that tumbled does not spin back.
            float half = Mth.PI * Math.round(this.turn / Mth.PI);
            this.turn -= half;
            this.oTurn = this.turn;
            this.lifetime = Math.min(this.lifetime, this.age + this.restTicks);
        }
        updateLight();
    }

    @Override
    public void move(double dx, double dy, double dz) {
        double wantX = dx;
        double wantY = dy;
        double wantZ = dz;
        AABB box = this.getBoundingBox();
        List<VoxelShape> shapes = shapes(box.expandTowards(dx, dy, dz));
        if (!shapes.isEmpty()) {
            dy = Shapes.collide(Direction.Axis.Y, box, shapes, dy);
            box = box.move(0.0, dy, 0.0);
            dx = Shapes.collide(Direction.Axis.X, box, shapes, dx);
            box = box.move(dx, 0.0, 0.0);
            dz = Shapes.collide(Direction.Axis.Z, box, shapes, dz);
            box = box.move(0.0, 0.0, dz);
        } else {
            box = box.move(dx, dy, dz);
        }
        this.setBoundingBox(box);
        this.setLocationFromBoundingbox();
        this.onGround = wantY != dy && wantY < 0.0;
        if (wantX != dx) {
            this.xd = 0.0;
        }
        if (wantZ != dz) {
            this.zd = 0.0;
        }
    }

    /** Shapes of the blocks and water surfaces in the swept box; empty in open air, which allocates nothing. */
    private List<VoxelShape> shapes(AABB swept) {
        int x0 = Mth.floor(swept.minX - 1.0E-7);
        int x1 = Mth.floor(swept.maxX + 1.0E-7);
        int y0 = Mth.floor(swept.minY - 1.0E-7);
        int y1 = Mth.floor(swept.maxY + 1.0E-7);
        int z0 = Mth.floor(swept.minZ - 1.0E-7);
        int z1 = Mth.floor(swept.maxZ + 1.0E-7);
        List<VoxelShape> out = null;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    BlockState state = this.level.getBlockState(this.cursor.set(x, y, z));
                    if (state.isAir()) {
                        continue;
                    }
                    VoxelShape shape = state.getCollisionShape(this.level, this.cursor);
                    FluidState fluid = state.getFluidState();
                    if (shape.isEmpty() && fluid.isEmpty()) {
                        continue;
                    }
                    if (out == null) {
                        out = new ArrayList<>(4);
                    }
                    if (!shape.isEmpty()) {
                        out.add(shape.move(x, y, z));
                    }
                    if (!fluid.isEmpty()) {
                        out.add(Shapes.create(x, y, z, x + 1.0, y + Math.max(0.05f, fluid.getOwnHeight()), z + 1.0));
                    }
                }
            }
        }
        return out == null ? List.of() : out;
    }

    /** Whether something still holds a lying leaf up (the block may have been broken). */
    private boolean supported() {
        AABB box = this.getBoundingBox();
        List<VoxelShape> shapes = shapes(box.expandTowards(0.0, -0.02, 0.0));
        return !shapes.isEmpty() && Shapes.collide(Direction.Axis.Y, box, shapes, -0.02) != -0.02;
    }

    private void updateLight() {
        BlockPos.MutableBlockPos pos = this.cursor.set(Mth.floor(this.x), Mth.floor(this.y), Mth.floor(this.z));
        long key = pos.asLong();
        if (key != this.lightAt || (this.age & 15) == 0) {
            this.lightAt = key;
            this.light = this.level.hasChunkAt(pos) ? LevelRenderer.getLightColor(this.level, pos) : 0;
        }
    }

    @Override
    protected int getLightColor(float partialTick) {
        return this.light;
    }

    @Override
    public void render(VertexConsumer buffer, Camera camera, float partial) {
        Vec3 eye = camera.getPosition();
        float px = (float) (Mth.lerp(partial, this.xo, this.x) - eye.x);
        float py = (float) (Mth.lerp(partial, this.yo, this.y) - eye.y) + 0.012f;
        float pz = (float) (Mth.lerp(partial, this.zo, this.z) - eye.z);
        float yaw = Mth.lerp(partial, this.oHeading, this.heading);
        float tilt = Mth.lerp(partial, this.oPitch, this.pitch);
        float roll = Mth.lerp(partial, this.oTurn, this.turn);
        float cy = Mth.cos(yaw);
        float sy = Mth.sin(yaw);
        float ct = Mth.cos(tilt);
        float st = Mth.sin(tilt);
        float cr = Mth.cos(roll) * this.quadSize;
        float sr = Mth.sin(roll) * this.quadSize;
        // Along the leaf: the heading, tilted up; across it: sideways, turned about its length.
        float ax = cy * ct * this.quadSize;
        float ay = st * this.quadSize;
        float az = sy * ct * this.quadSize;
        float bx = -sy * cr - cy * st * sr;
        float by = ct * sr;
        float bz = cy * cr - sy * st * sr;
        float area = this.quadSize * this.quadSize;
        // Flat to the sky it is brightest, on edge a little darker, so it glints as it turns.
        float shade = 0.8f + 0.2f * Math.abs(az * bx - ax * bz) / area;
        float a = Mth.clamp((this.lifetime - this.age - partial) / FADE_TICKS, 0f, 1f);
        float u0 = getU0();
        float u1 = getU1();
        float v0 = getV0();
        float v1 = getV1();
        // The particle pass draws only the front of a quad. 0.14.8: so only the side turned to the eye is sent, which halves the vertices.
        float away = facing(ax, ay, az, bx, by, bz, px, py, pz) / area;
        if (away < BOTH_SIDES) {
            vertex(buffer, px - ax - bx, py - ay - by, pz - az - bz, u1, v1, shade, a);
            vertex(buffer, px - ax + bx, py - ay + by, pz - az + bz, u1, v0, shade, a);
            vertex(buffer, px + ax + bx, py + ay + by, pz + az + bz, u0, v0, shade, a);
            vertex(buffer, px + ax - bx, py + ay - by, pz + az - bz, u0, v1, shade, a);
        }
        if (away > -BOTH_SIDES) {
            vertex(buffer, px + ax - bx, py + ay - by, pz + az - bz, u0, v1, shade, a);
            vertex(buffer, px + ax + bx, py + ay + by, pz + az + bz, u0, v0, shade, a);
            vertex(buffer, px - ax + bx, py - ay + by, pz - az + bz, u1, v0, shade, a);
            vertex(buffer, px - ax - bx, py - ay - by, pz - az - bz, u1, v1, shade, a);
        }
    }

    /**
     * Which side of a leaf with the half axes a and b, at p from the eye, the eye sees: below 0 the first quad of {@link #render}, above 0 the second.
     * The value is the distance from the eye to the leaf's plane, times the length of a and of b.
     */
    static float facing(float ax, float ay, float az, float bx, float by, float bz, float px, float py, float pz) {
        return (by * az - bz * ay) * px + (bz * ax - bx * az) * py + (bx * ay - by * ax) * pz;
    }

    private void vertex(VertexConsumer out, float x, float y, float z, float u, float v, float shade, float a) {
        out.vertex(x, y, z).uv(u, v).color(this.rCol * shade, this.gCol * shade, this.bCol * shade, a).uv2(this.light).endVertex();
    }
}

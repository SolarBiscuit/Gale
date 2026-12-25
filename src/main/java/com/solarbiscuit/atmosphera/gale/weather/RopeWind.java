package com.solarbiscuit.atmosphera.gale.weather;

import com.mojang.blaze3d.vertex.PoseStack;
import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.waving.WavingFeatures;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Gale 0.7.0: Connectible Chains spans swing in the wind. The mod caches each span's baked geometry, so instead of
 * re-baking, the whole span (with its buntings, banners and hangings) is rotated about its chord, the line between
 * its two ends, before the mod applies its own local rotation. The origin is the span's start, so both ends stay in
 * place and only the sag swings sideways. Render thread only; no allocation per span.
 * <p>
 * The mod's {@code ChainData} is read through cached getters for its public fields, so Gale does not compile against
 * the mod; if they are missing, the feature switches itself off once with a warning.
 */
public final class RopeWind {
    /**
     * 0.10.6: the wind at each span's midpoint block, re-sampled at most 20 times a second instead of every frame
     * (a full {@code Wind.sample} and shelter test per span per frame); the swing phase still moves every frame.
     */
    private static final WindSamples SAMPLES = new WindSamples();
    private static final Quaternionf ROTATION = new Quaternionf();
    /** Swing: 150 cycles per 200 s of sway time (whole cycles per wrap), slower than lanterns. */
    private static final double SWING_CYCLES = 150.0 / 200.0;
    private static final float MAX_ANGLE = 0.6f;

    private static Class<?> dataClass;
    private static MethodHandle startPos;
    private static MethodHandle endPos;
    private static boolean broken;

    private RopeWind() {
    }

    /** Once per frame (0.10.6): drops the wind samples of spans not drawn for a second. */
    public static void newFrame() {
        SAMPLES.sweep();
    }

    /** The client left a level (0.10.6): nothing of it is kept. */
    public static void forgetLevel() {
        SAMPLES.clear();
    }

    /** Called by the Connectible Chains mixin with the pose translated to the span's start. */
    public static void swing(PoseStack pose, Object data) {
        if (broken || data == null || !GaleConfig.connectibleChains.get() || !GaleConfig.moduleOn()) {
            return;
        }
        float amount = GaleConfig.chainSway.get().floatValue();
        Level level = Minecraft.getInstance().level;
        if (amount <= 0f || level == null) {
            return;
        }
        Vec3 start;
        Vec3 end;
        try {
            if (data.getClass() != dataClass) {
                bind(data.getClass());
            }
            start = (Vec3) startPos.invokeExact(data);
            end = (Vec3) endPos.invokeExact(data);
        } catch (VirtualMachineError e) {
            throw e; // 0.14.4 (GALE-013): out of memory says nothing about the chain data
        } catch (Throwable t) {
            broken = true;
            Gale.LOGGER.warn("Connectible Chains swing off: its chain data changed ({})", t.toString());
            return;
        }
        if (start == null || end == null) {
            return;
        }
        float ax = (float) (end.x - start.x);
        float ay = (float) (end.y - start.y);
        float az = (float) (end.z - start.z);
        float length = Mth.sqrt(ax * ax + ay * ay + az * az);
        if (length < 1e-3f) {
            return;
        }
        ax /= length;
        ay /= length;
        az /= length;
        // The sag hangs down; rotating it about the chord a by +theta moves it towards m = a x (0, -1, 0) = (az, 0, -ax).
        float horizontal = Mth.sqrt(ax * ax + az * az);
        if (horizontal < 0.2f) {
            return; // a nearly vertical span has no sag to swing
        }
        float mx = az / horizontal;
        float mz = -ax / horizontal;
        double midX = (start.x + end.x) * 0.5;
        double midY = (start.y + end.y) * 0.5;
        double midZ = (start.z + end.z) * 0.5;
        long key = BlockPos.asLong(Mth.floor(midX), Mth.floor(midY), Mth.floor(midZ));
        WindSamples.Sample wind = SAMPLES.get(level, key, midX, midY, midZ, Minecraft.getInstance().getFrameTime());
        float cross = wind.dirX * mx + wind.dirZ * mz;
        // 0.7.1: a roof just above the span shelters it; the gust swing reads the global gust, so it is scaled too.
        float shelter = wind.shelter;
        float drive = Math.min(wind.strength * shelter, 1.6f);
        double phase = WavingFeatures.swayTime() * SWING_CYCLES + ((int) Math.floor(midX * 3 + midZ * 5) & 1023) * 0.0619;
        float theta = amount * horizontal
                * (0.30f * drive * cross + 0.10f * shelter * wind.gust * (float) Math.sin(Mth.TWO_PI * phase));
        theta = Mth.clamp(theta, -MAX_ANGLE, MAX_ANGLE);
        if (Math.abs(theta) < 1e-4f) {
            return;
        }
        pose.mulPose(ROTATION.identity().rotateAxis(theta, ax, ay, az));
    }

    private static void bind(Class<?> type) throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        // 0.10.6: adapted once to (Object)Vec3, so the per-span calls are invokeExact with no per-call type check. A
        // field that is no longer a Vec3 fails here, and the feature switches off as before.
        MethodType exact = MethodType.methodType(Vec3.class, Object.class);
        startPos = lookup.unreflectGetter(type.getField("startPos")).asType(exact);
        endPos = lookup.unreflectGetter(type.getField("endPos")).asType(exact);
        dataClass = type;
    }
}

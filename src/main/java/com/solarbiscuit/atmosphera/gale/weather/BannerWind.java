package com.solarbiscuit.atmosphera.gale.weather;

import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.waving.WavingFeatures;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.WallBannerBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RotationSegment;

/**
 * Gale 0.7.0: banner flags in the wind. Vanilla swings the flag with a small fixed sine of game time
 * ({@code (-0.0125 + 0.01 cos(2 pi f)) pi}); this replaces it with a lift from the wind across the banner's face
 * (the free end blows downwind) plus a flutter that grows with the wind and follows Gale's sway time (storm tempo,
 * dev clock override). Render thread only.
 * <p>
 * Geometry ({@code BannerRenderer.render}): the pose is yawed by {@code yaw}, then scaled (2/3, -2/3, -2/3); a positive
 * {@code flag.xRot} moves the flag's free end towards {@code R_y(yaw) (0, 0, -1) = (-sin yaw, 0, -cos yaw)}.
 */
public final class BannerWind {
    private static final WindVector WIND = new WindVector();
    /** Flutter: 260 cycles per 200 s of sway time (whole cycles per wrap), about 0.4 Hz at the default speed. */
    private static final double FLUTTER_CYCLES = 260.0 / 200.0;
    private static final float MAX_LIFT = 0.6f;

    // 0.7.2: the banner the renderer is drawing, from the head of BannerRenderer.render until renderPatterns.
    private static BannerBlockEntity current;
    private static float currentPartialTick;
    private static ModelPart currentFlag;

    /**
     * 0.10.3: the wind at each banner (direction x, z and sheltered strength) with the time it was sampled. A full
     * {@code Wind.sample} plus the shelter test per banner per frame added up in villages; the wind there changes over
     * seconds, so each banner re-samples at most 20 times a second. The flutter still moves every frame. Entries not
     * used for a second are dropped. Render thread.
     */
    private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Sample> SAMPLES =
            new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

    private static final class Sample {
        float dirX;
        float dirZ;
        float strength;
        long at;
    }
    private static final long RESAMPLE_NS = 50_000_000L;
    private static final long FORGET_NS = 1_000_000_000L;
    private static long sweptAt;
    private static Level samplesLevel;

    private BannerWind() {
    }

    /**
     * Once per frame (0.10.3): forgets the banner of the last frame if its flag was never set (a mod drawing banners
     * itself), which kept that block entity and its level alive, and drops stale wind samples.
     */
    public static void newFrame() {
        current = null;
        currentFlag = null;
        long now = System.nanoTime();
        if (now - sweptAt > FORGET_NS) {
            sweptAt = now;
            SAMPLES.values().removeIf(s -> now - s.at > FORGET_NS);
        }
    }

    /** The client left a level (0.10.3): nothing of it is kept. */
    public static void forgetLevel() {
        current = null;
        currentFlag = null;
        SAMPLES.clear();
        samplesLevel = null;
    }

    /** Head of {@code BannerRenderer.render}: remembers the banner and the renderer's flag part. */
    public static void begin(BannerBlockEntity banner, float partialTick, ModelPart flag) {
        current = banner;
        currentPartialTick = partialTick;
        currentFlag = flag;
    }

    /**
     * Head of {@code renderPatterns} for a banner: sets the flag angle, after vanilla (or a mod drawing the banner
     * itself, such as OBE) has set its own. Only for the flag of the banner begun last, once.
     */
    public static void apply(ModelPart part) {
        BannerBlockEntity banner = current;
        if (banner == null || part != currentFlag) {
            return;
        }
        current = null;
        part.xRot = flagAngle(banner, currentPartialTick, part.xRot);
    }

    /** The flag angle for this banner this frame, or {@code vanilla} when the option is off or there is no level. */
    public static float flagAngle(BannerBlockEntity banner, float partialTick, float vanilla) {
        Level level = banner.getLevel();
        if (level == null || !GaleConfig.banners.get()) {
            return vanilla;
        }
        BlockState state = banner.getBlockState();
        float yawDeg;
        if (state.getBlock() instanceof BannerBlock) {
            yawDeg = -RotationSegment.convertToDegrees(state.getValue(BannerBlock.ROTATION));
        } else if (state.getBlock() instanceof WallBannerBlock) {
            yawDeg = -state.getValue(WallBannerBlock.FACING).toYRot();
        } else {
            return vanilla;
        }
        BlockPos pos = banner.getBlockPos();
        if (level != samplesLevel) {
            SAMPLES.clear();
            samplesLevel = level;
        }
        long now = System.nanoTime();
        Sample s = SAMPLES.get(pos.asLong());
        if (s == null || now - s.at > RESAMPLE_NS) {
            if (s == null) {
                s = new Sample();
                SAMPLES.put(pos.asLong(), s);
            }
            Wind.sample(level, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, partialTick, WIND);
            // 0.7.1: a roof or canopy just above the banner shelters it (the sample only counts deep shelter).
            s.dirX = WIND.dirX;
            s.dirZ = WIND.dirZ;
            s.strength = WIND.strength * LocalShelter.factor(level, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5);
            s.at = now;
        }
        float amount = (float) Math.min(2.0, GaleConfig.amplitude.get());
        float drive = Math.min(s.strength, 1.6f) * amount;
        float yaw = yawDeg * Mth.DEG_TO_RAD;
        // Wind component through the banner's face, towards its back (+: the free end blows to the back).
        float through = s.dirX * -Mth.sin(yaw) + s.dirZ * -Mth.cos(yaw);
        float lift = Mth.clamp(0.40f * drive * through, -MAX_LIFT, MAX_LIFT);
        double phase = WavingFeatures.swayTime() * FLUTTER_CYCLES
                + ((pos.getX() * 7 + pos.getY() * 9 + pos.getZ() * 13) & 1023) * 0.0619;
        float flutter = (0.01f * Mth.PI + 0.045f * drive) * (float) Math.cos(Mth.TWO_PI * phase);
        return -0.0125f * Mth.PI + lift + flutter;
    }
}

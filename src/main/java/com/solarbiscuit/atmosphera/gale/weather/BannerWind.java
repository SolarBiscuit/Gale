package com.solarbiscuit.atmosphera.gale.weather;

import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.waving.WavingFeatures;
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
 * <p>
 * Public API (0.11.5): {@link #flagAngle(Level, BlockPos, float, float, float)}, for banners of other mods that are not a
 * {@link BannerBlockEntity} and have their own renderer. Its signature stays; the rest of this class is Gale's own.
 */
public final class BannerWind {
    /** Flutter: 260 cycles per 200 s of sway time (whole cycles per wrap), about 0.4 Hz at the default speed. */
    private static final double FLUTTER_CYCLES = 260.0 / 200.0;
    private static final float MAX_LIFT = 0.6f;

    // 0.7.2: the banner the renderer is drawing, from the head of BannerRenderer.render until renderPatterns.
    private static BannerBlockEntity current;
    private static float currentPartialTick;
    private static ModelPart currentFlag;

    /**
     * 0.10.3: the wind at each banner, re-sampled at most 20 times a second (0.10.6: the cache shared with
     * {@link RopeWind}). The flutter still moves every frame. Render thread.
     */
    private static final WindSamples SAMPLES = new WindSamples();

    private BannerWind() {
    }

    /**
     * Once per frame (0.10.3): forgets the banner of the last frame if its flag was never set (a mod drawing banners
     * itself), which kept that block entity and its level alive, and drops stale wind samples.
     */
    public static void newFrame() {
        current = null;
        currentFlag = null;
        SAMPLES.sweep();
    }

    /** The client left a level (0.10.3): nothing of it is kept. */
    public static void forgetLevel() {
        current = null;
        currentFlag = null;
        SAMPLES.clear();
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
        BlockState state = banner.getBlockState();
        float yawDeg;
        if (state.getBlock() instanceof BannerBlock) {
            yawDeg = -RotationSegment.convertToDegrees(state.getValue(BannerBlock.ROTATION));
        } else if (state.getBlock() instanceof WallBannerBlock) {
            yawDeg = -state.getValue(WallBannerBlock.FACING).toYRot();
        } else {
            return vanilla;
        }
        return flagAngle(banner.getLevel(), banner.getBlockPos(), yawDeg, partialTick, vanilla);
    }

    /**
     * Public API (0.11.5): the flag angle this frame for any banner drawn like vanilla's, whatever its block entity. Call
     * it once per banner per frame from its renderer and put the result in the flag part's {@code xRot}.
     * <p>
     * Render thread only. Allocates nothing per frame: the wind is sampled at most 20 times a second per position
     * ({@link WindSamples}), so two banners must not share a {@code pos}. The flag must hang as vanilla's does: after the
     * yaw the pose is scaled by (+, -, -), so a positive angle moves the free end to the banner's back.
     *
     * @param level       the client level the banner stands in; {@code null} (an item, a GUI) returns {@code vanilla}
     * @param pos         the block position of the banner; not kept
     * @param yawDeg      the yaw of the renderer's pose in degrees, exactly what it passes to
     *                    {@code Axis.YP.rotationDegrees}. Vanilla: {@code -RotationSegment.convertToDegrees(rotation)}
     *                    standing, {@code -facing.toYRot()} on a wall. A renderer that turns its wall banners by another 180 degrees
     *                    must include them. Nothing else depends on standing or wall, so there is no flag for it
     * @param partialTick the renderer's partial tick
     * @param vanilla     the angle to keep, in radians, when banner wind or all of Gale is switched off
     * @return the angle in radians for the flag's {@code xRot}
     */
    public static float flagAngle(Level level, BlockPos pos, float yawDeg, float partialTick, float vanilla) {
        if (level == null || !GaleConfig.banners.get() || !GaleConfig.moduleOn()) {
            return vanilla;
        }
        WindSamples.Sample s = SAMPLES.get(level, pos.asLong(), pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5,
                partialTick);
        float amount = (float) Math.min(2.0, GaleConfig.amplitude.get());
        float drive = Math.min(s.strength * s.shelter, 1.6f) * amount;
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

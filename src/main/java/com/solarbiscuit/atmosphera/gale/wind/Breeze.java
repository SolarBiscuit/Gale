package com.solarbiscuit.atmosphera.gale.wind;

import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import net.minecraft.world.level.Level;

/**
 * Gale 0.11.0 "Visible wind": how breezy it is at the camera, one eased 0..1 value for everything that shows the wind
 * (local gusts, streaks, spindrift). About 0 in calm weather, it rises while a gust passes over open land, is high in
 * rain and full in storms; forests take less, caves, the Nether and the End none. Client only, render thread.
 */
public final class Breeze {
    /** Eases over this many seconds, so effects build up and die away instead of switching. */
    private static final float EASE = 2.0f;
    private static final Weather.Sample WEATHER = new Weather.Sample();
    private static float level;
    private static float drive;

    private Breeze() {
    }

    /**
     * Once per frame, after Gale's wind oscillators.
     *
     * @param lean     the smoothed wind strength (about 0.22 calm, 0.5 rain, 0.8 and more in thunder; gusts included)
     * @param openness the biome openness at the camera (0.35 caves to 1.4 peaks)
     */
    public static void step(Level world, double lean, double openness, float partialTick) {
        Weather.current(world, partialTick, WEATHER);
        // A weather mod can call a dry spell windy; the wind itself only scales its rain and thunder terms by that.
        double windy = 0.25 * Math.max(-0.5, Math.min(1.0, WEATHER.windFactor - 1.0));
        double target = world.dimensionType().hasSkyLight() && !world.dimensionType().hasCeiling()
                ? Math.max(0.0, (Math.max(0.0, lean) + windy) * openness) : 0.0;
        if (!Double.isFinite(target)) {
            target = 0.0; // 0.14.4 (GALE-020): a weather mod's wind factor; the eased value would never recover
        }
        double dt = AtmosClock.deltaSeconds();
        if (dt > 0.0) {
            drive = AtmosMath.approach(drive, (float) target, (float) Math.min(dt, 0.25), EASE);
        } else if (!Double.isNaN(AtmosClock.overrideSeconds())) {
            drive = (float) target; // a held clock (test shots) snaps; a paused game holds
        }
        level = AtmosMath.smoothstep(0.30f, 0.70f, drive);
    }

    /** No level: calm. */
    public static void clear() {
        level = 0f;
        drive = 0f;
    }

    /** 0 (calm) to 1 (storm on open land). */
    public static float level() {
        return level;
    }

    /** The eased wind at the camera behind {@link #level}: strength times openness, about 0..1.4. */
    public static float drive() {
        return drive;
    }
}

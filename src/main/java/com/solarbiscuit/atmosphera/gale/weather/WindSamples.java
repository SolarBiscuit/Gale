package com.solarbiscuit.atmosphera.gale.weather;

import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.indoor.IndoorAir;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;

/**
 * Gale 0.10.6: the wind at renderer-side positions (banners, Connectible Chains spans), sampled at most 20 times a
 * second each. A full {@code Wind.sample} plus the shelter test per object per frame added up in villages and
 * rope-heavy builds; the wind there changes over seconds, so a sample is reused for 50 ms. Entries not used for a
 * second are dropped, and everything is dropped when the level changes. Render thread only; one {@link Sample} per
 * position, none per frame.
 * <p>
 * Each user keeps its own instance (0.10.3 had this inside {@link BannerWind}).
 */
final class WindSamples {
    /** The wind at a position: heading, unsheltered strength, the global gust, and the local shelter factor. */
    static final class Sample {
        float dirX;
        float dirZ;
        float strength;
        float gust;
        float shelter;
        long at;
    }

    private static final long RESAMPLE_NS = 50_000_000L;
    private static final long FORGET_NS = 1_000_000_000L;
    private static final WindVector WIND = new WindVector();

    private final Long2ObjectOpenHashMap<Sample> samples = new Long2ObjectOpenHashMap<>();
    private long sweptAt;
    private Level level;

    /**
     * The sample for {@code key} (a block position), taken at (x, y, z) when missing or older than 50 ms. The wind
     * itself is not interpolated: its 20 Hz steps are a small fraction of a degree of swing.
     */
    Sample get(Level level, long key, double x, double y, double z, float partialTick) {
        if (level != this.level) {
            samples.clear();
            this.level = level;
        }
        long now = System.nanoTime();
        Sample s = samples.get(key);
        if (s == null || now - s.at > RESAMPLE_NS) {
            if (s == null) {
                s = new Sample();
                samples.put(key, s);
            }
            Wind.sample(level, x, y, z, partialTick, WIND);
            GaleWind.calmIfBroken(WIND);
            s.dirX = WIND.dirX;
            s.dirZ = WIND.dirZ;
            s.strength = WIND.strength;
            s.gust = WIND.gust;
            // 0.7.1: a roof or canopy just above shelters it (the sample only counts deep shelter).
            s.shelter = LocalShelter.factor(level, x, y, z);
            indoors(s, level, x, y, z);
            s.at = now;
        }
        return s;
    }

    /** 0.13.0: inside the indoor air's window the room decides instead: how much wind gets in, and from where. */
    private static void indoors(Sample s, Level level, double x, double y, double z) {
        float amount = GaleConfig.shelter.get().floatValue();
        if (!GaleConfig.shelterOn.get() || amount <= 0f || !IndoorAir.read(x, y, z)) {
            return;
        }
        float share = IndoorAir.outShare;
        if (Wind.provider() == GaleWind.INSTANCE && GaleWind.deepSheltered(level, x, y, z)) {
            // Gale's own sample took 35% for being under the surface, which the air already counts.
            s.strength /= 1f - 0.65f * share;
        }
        s.shelter = Mth.lerp(share, s.shelter, 1f - amount * (1f - IndoorAir.outFactor));
        if (IndoorAir.outDirX != 0f || IndoorAir.outDirZ != 0f) {
            s.dirX = Mth.lerp(share, s.dirX, IndoorAir.outDirX);
            s.dirZ = Mth.lerp(share, s.dirZ, IndoorAir.outDirZ);
        }
    }

    /** Once per frame: drops the samples not used for a second (checked once a second). */
    void sweep() {
        long now = System.nanoTime();
        if (now - sweptAt > FORGET_NS) {
            sweptAt = now;
            samples.values().removeIf(s -> now - s.at > FORGET_NS);
        }
    }

    /** The client left a level: nothing of it is kept. */
    void clear() {
        samples.clear();
        level = null;
    }
}

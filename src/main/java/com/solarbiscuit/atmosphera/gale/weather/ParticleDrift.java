package com.solarbiscuit.atmosphera.gale.weather;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.indoor.IndoorAir;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import it.unimi.dsi.fastutil.objects.Reference2FloatOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.Mth;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.phys.Vec3;

import java.io.Reader;
import java.util.List;
import java.util.Map;

/**
 * Gale 0.11.0 particle drift: smoke, petals and other light particles are carried by the wind under open sky.
 * <p>
 * Only listed particle types take part: {@code assets/<namespace>/wind/particles.json} maps a particle id to how much
 * of the wind it takes ({@code {"minecraft:smoke": 1.0}}, 0 takes one out again; later packs win). The type is looked
 * up once, when the particle is made, so every other particle costs one field read per tick.
 * <p>
 * The drift is added to the particle's own step, not to its speed, so it never builds up, and vanilla's collision
 * still stops it. Under a roof (below the motion-blocking surface) there is none, so a torch's smoke indoors rises as
 * always; 0.13.0: unless the indoor air finds a draft there. Each particle reads the wind every fourth tick, and at most {@link #BUDGET} do in one tick; the others keep
 * their last value. Main thread; particles a mod ticks on its own threads do not drift.
 */
public final class ParticleDrift extends SimplePreparableReloadListener<Reference2FloatOpenHashMap<ParticleType<?>>> {
    /** Wind readings per tick, about 0.1 ms. */
    private static final int BUDGET = 512;
    private static final double RANGE_SQ = 48.0 * 48.0;
    /** Blocks per tick at wind strength 1 (3.6 blocks a second), falling with the square: calm air hardly moves smoke. */
    private static final double SPEED = 0.18;
    /** 0.13.0: indoor air at or below this share of the wind does not carry a particle (a cave has 35%). */
    private static final float STILL = 0.36f;
    private static final WindVector WIND = new WindVector();
    private static volatile Reference2FloatOpenHashMap<ParticleType<?>> responses = new Reference2FloatOpenHashMap<>();

    private static long budgetTick = Long.MIN_VALUE;
    private static int readings;
    private static double cameraX;
    private static double cameraZ;
    private static double strength;

    /** Where {@link #read} leaves the drift, in blocks per tick. */
    public static float outX;
    public static float outZ;

    /** The engine made a particle of this type. */
    public static void made(Particle particle, ParticleType<?> type) {
        float response = responses.getFloat(type);
        if (response > 0f && particle instanceof DriftingParticle drifting) {
            drifting.gale$setWindResponse(response);
        }
    }

    /**
     * Reads the drift for a particle into {@link #outX} and {@link #outZ}.
     *
     * @return false to keep the particle's last value (this tick's readings are used up)
     */
    public static boolean read(ClientLevel level, double x, double y, double z, float response) {
        if (level == null) { // 0.14.4 (GALE-014): a particle a mod made outside a world
            outX = 0f;
            outZ = 0f;
            return true;
        }
        long tick = level.getGameTime();
        if (tick != budgetTick) {
            budgetTick = tick;
            readings = 0;
            strength = GaleConfig.particleDrift.get() && GaleConfig.moduleOn() ? GaleConfig.particleDriftStrength.get() : 0.0;
            Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            cameraX = camera.x;
            cameraZ = camera.z;
        }
        outX = 0f;
        outZ = 0f;
        double dx = x - cameraX;
        double dz = z - cameraZ;
        if (strength <= 0.0 || dx * dx + dz * dz > RANGE_SQ) {
            return true;
        }
        if (readings++ >= BUDGET) {
            return false;
        }
        int surface = GaleWind.surface(level, Mth.floor(x), Mth.floor(z));
        if (surface == GaleWind.NO_SURFACE) {
            return true;
        }
        float air = 1f;
        boolean roof = y < surface - 0.5;
        float dirX = 0f;
        float dirZ = 0f;
        if (roof) {
            if (!IndoorAir.read(x, y, z) || IndoorAir.outFactor <= STILL) {
                return true;
            }
            air = IndoorAir.outShare * (IndoorAir.outFactor - STILL) / (1f - STILL);
            dirX = IndoorAir.outDirX;
            dirZ = IndoorAir.outDirZ;
        }
        Wind.sample(level, x, y, z, 1f, WIND);
        if (roof && Wind.provider() == GaleWind.INSTANCE && GaleWind.deepSheltered(surface, y)) {
            WIND.strength = GaleWind.withoutDeepShelter(WIND.strength, 1f); // the air already counts the roof
        }
        if (dirX != 0f || dirZ != 0f) {
            WIND.dirX = dirX;
            WIND.dirZ = dirZ;
        }
        double step = SPEED * strength * response * WIND.strength * WIND.strength * air;
        if (Double.isFinite(step)) {
            outX = (float) (WIND.dirX * step);
            outZ = (float) (WIND.dirZ * step);
        }
        return true;
    }

    // ---- the list of particles ----

    @Override
    protected Reference2FloatOpenHashMap<ParticleType<?>> prepare(ResourceManager manager, ProfilerFiller profiler) {
        Reference2FloatOpenHashMap<ParticleType<?>> out = new Reference2FloatOpenHashMap<>();
        for (Map.Entry<ResourceLocation, List<Resource>> file
                : manager.listResourceStacks("wind", path -> path.getPath().endsWith("/particles.json")).entrySet()) {
            for (Resource resource : file.getValue()) {
                try (Reader reader = resource.openAsReader()) {
                    JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                    for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                        ResourceLocation id = ResourceLocation.tryParse(entry.getKey());
                        if (id == null || entry.getKey().startsWith("_")) {
                            continue;
                        }
                        float response = entry.getValue().getAsFloat();
                        BuiltInRegistries.PARTICLE_TYPE.getOptional(id).ifPresent(type ->
                                out.put(type, Float.isFinite(response) ? Mth.clamp(response, 0f, 3f) : 0f));
                    }
                } catch (Exception e) {
                    Gale.LOGGER.warn("Bad particle wind file {} in {}: {}", file.getKey(), resource.sourcePackId(), e.toString());
                }
            }
        }
        return out;
    }

    @Override
    protected void apply(Reference2FloatOpenHashMap<ParticleType<?>> result, ResourceManager manager, ProfilerFiller profiler) {
        responses = result;
    }
}

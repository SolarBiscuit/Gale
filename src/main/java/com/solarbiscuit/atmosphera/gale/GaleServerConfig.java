package com.solarbiscuit.atmosphera.gale;

import com.solarbiscuit.atmosphera.lib.options.AtmosPaths;
import com.solarbiscuit.atmosphera.lib.options.TomlComments;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.Map;

/**
 * {@code config/Atmosphera/gale-server.toml} (0.9.0): what Gale does to gameplay. Common code (a plain Forge spec;
 * the library's {@code AtmosConfig} is client-only) that loads on a dedicated server and in singleplayer.
 * <p>
 * {@code flight.mode}: AUTO is on when the server is the integrated one (singleplayer, LAN) and off on a dedicated
 * server, until its owner turns it on. The server announces the result to clients through the library's settings
 * handshake ({@link #settings}); a client applies the elytra wind only when it was announced.
 */
public final class GaleServerConfig {
    /** When the wind acts on a gliding player. */
    public enum FlightMode {
        AUTO, ON, OFF
    }

    static final ForgeConfigSpec SPEC;
    static final ForgeConfigSpec.EnumValue<FlightMode> MODE; // package: GaleClient shows it to the host (0.10.2)
    static final ForgeConfigSpec.DoubleValue STRENGTH;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        String place = "Gale > World (server)";
        String applies = "Applies when the world or the server starts, or when the game notices the saved file.";
        builder.comment(TomlComments.section("Flight: the wind pushes a gliding player (elytra and other fall-flying gear).")).push("flight");
        MODE = builder.comment(TomlComments.of("Elytra wind (server)").inGame(place)
                        .about("Whether the wind pushes gliding players in this world. Each player can still decline it with \"Wind on the elytra\".")
                        .values(FlightMode.values(), "on in singleplayer and LAN worlds, off on a dedicated server.", "always on.", "always off.")
                        .plain(FlightMode.AUTO).applies(applies).lines())
                .defineEnum("mode", FlightMode.AUTO);
        STRENGTH = builder.comment(TomlComments.of("Elytra wind strength (server)").inGame(place)
                        .about("How strongly the wind acts on gliders in this world; 0 is none.")
                        .percent(1.0).applies(applies).lines())
                .defineInRange("strength", 1.0, 0.0, 2.0);
        builder.pop();
        SPEC = builder.build();
    }

    private GaleServerConfig() {
    }

    /** Both sides, from the mod constructor. */
    static void register() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SPEC, AtmosPaths.relative("gale-server.toml"));
    }

    /** Whether the wind acts on gliders on this server. */
    public static boolean flightOn(MinecraftServer server) {
        FlightMode mode;
        try {
            mode = MODE.get();
        } catch (IllegalStateException notLoaded) {
            mode = FlightMode.AUTO;
        }
        return switch (mode) {
            case ON -> true;
            case OFF -> false;
            case AUTO -> server != null && !server.isDedicatedServer();
        };
    }

    public static float flightStrength() {
        try {
            return STRENGTH.get().floatValue();
        } catch (IllegalStateException notLoaded) {
            return 1f;
        }
    }

    /** The handshake payload for {@code ServerSettings}: what clients learn about this server. */
    static Map<String, Float> settings() {
        boolean on = flightOn(ServerLifecycleHooks.getCurrentServer());
        return Map.of("flight", on ? 1f : 0f, "flight_strength", flightStrength());
    }
}

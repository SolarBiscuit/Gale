package com.solarbiscuit.atmosphera.gale;

import com.solarbiscuit.atmosphera.gale.air.AirStreaks;
import com.solarbiscuit.atmosphera.gale.flight.FlightClient;
import com.solarbiscuit.atmosphera.gale.indoor.AirFaces;
import com.solarbiscuit.atmosphera.gale.indoor.IndoorAir;
import com.solarbiscuit.atmosphera.gale.waving.WavingFeatures;
import com.solarbiscuit.atmosphera.gale.waving.WavingLoader;
import com.solarbiscuit.atmosphera.gale.waving.WavingTable;
import com.solarbiscuit.atmosphera.gale.weather.ParticleDrift;
import com.solarbiscuit.atmosphera.gale.wind.ClientOpenness;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.state.AtmosState;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;

/**
 * Gale's client part (0.9.0, split out of {@link Gale}): the options tab, the waving features and their reload
 * listeners, the wind's client options and the elytra wind. Only {@link Gale} calls it, and only on the client, so a
 * dedicated server never loads this class or anything it references.
 */
final class GaleClient {
    private GaleClient() {
    }

    static void init(IEventBus modBus) {
        GaleConfig.register();
        // 0.10.2: the server settings, shown to the host of a singleplayer or LAN world.
        com.solarbiscuit.atmosphera.lib.options.AtmosConfig server =
                com.solarbiscuit.atmosphera.lib.options.AtmosConfig.serverView(Gale.MOD_ID, "Gale");
        server.wrapChoice(GaleServerConfig.MODE, GaleServerConfig.FlightMode.class, "flight.mode", "Elytra wind (server)",
                "Whether the wind pushes gliding players in this world. AUTO: on in singleplayer and LAN, off on a "
                        + "dedicated server. Each player can still decline it with \"Wind on the elytra\".");
        server.wrapPercent(GaleServerConfig.STRENGTH, 0.0, 2.0, "flight.strength", "Elytra wind strength (server)",
                "How strongly the wind acts on gliders in this world; 100% is the designed amount.");
        WavingFeatures.register();
        IndoorAir.register();
        AirStreaks.register();
        com.solarbiscuit.atmosphera.gale.leaves.LeafFall.register();
        // The options only a client has; the server runs the wind with the defaults.
        GaleWind.INSTANCE.setTuning(new GaleWind.Tuning() {
            @Override
            public boolean terrain() {
                return GaleConfig.terrain.get();
            }

            @Override
            public float stormStrength() {
                return GaleConfig.stormStrength.get().floatValue();
            }
        });
        FlightClient.register();
        // 0.10.3: the left world's entities and banners are let go at once (lib 0.10.3 hook).
        com.solarbiscuit.atmosphera.lib.client.AtmosClient.onLeaveLevel(() -> {
            com.solarbiscuit.atmosphera.gale.weather.BannerWind.forgetLevel();
            com.solarbiscuit.atmosphera.gale.weather.RopeWind.forgetLevel();
            WavingFeatures.forgetLevel();
            ClientOpenness.clear();
            IndoorAir.release();
        });
        // For RatTest Driver, as the lib's own ops: how many leaves there are.
        modBus.addListener((net.minecraftforge.fml.event.lifecycle.InterModEnqueueEvent e) -> net.minecraftforge.fml.InterModComms.sendTo(
                "rattest", "register_op", () -> java.util.Map.of("name", "leaves", "timeout_ms", 10_000, "help",
                        "leaves in the air and on the ground, and whether they may fall",
                        "handler", (java.util.function.Function<com.google.gson.JsonObject, com.google.gson.JsonObject>)
                                args -> com.solarbiscuit.atmosphera.gale.leaves.LeafFall.report())));
        modBus.addListener((RegisterClientReloadListenersEvent e) -> {
            e.registerReloadListener(new WavingLoader());
            e.registerReloadListener(new ParticleDrift());
            e.registerReloadListener((net.minecraft.server.packs.resources.ResourceManagerReloadListener)
                    manager -> com.solarbiscuit.atmosphera.gale.leaves.LeafFall.forget());
        });
        // LOW: after AtmospheraLib has stepped its world clock for this frame (it listens at NORMAL).
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOW, false, TickEvent.RenderTickEvent.class, e -> {
            if (e.phase == TickEvent.Phase.START) {
                WavingFeatures.stepSwayTime();
            }
        });
        // Forge reassigns block-state ids from the registry snapshot when joining a world or server.
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> {
            WavingTable.index("login");
            AirFaces.reset();
        });
        // 0.7.3: tags are bound only when the server's tag packet arrives (never during the resource reload), so the
        // "#tag" entries of the waving files resolve here. The integrated server's own load is not the client's.
        MinecraftForge.EVENT_BUS.addListener((TagsUpdatedEvent e) -> {
            if (e.getUpdateCause() == TagsUpdatedEvent.UpdateCause.CLIENT_PACKET_RECEIVED) {
                WavingLoader.onTagsUpdated();
                AirFaces.reset();
            }
        });
        // waving.blacklist is a list option the lib only remeshes for; this reclassifies first when it changed.
        // 0.14.4 (GALE-007): the lib rebuilds the chunks itself right after its listeners, so Gale does not do it as well.
        AtmosState.addListener((state, tier) ->
                WavingLoader.onSettingsRefresh(tier == com.solarbiscuit.atmosphera.lib.options.ChangeTier.REMESH));
    }
}

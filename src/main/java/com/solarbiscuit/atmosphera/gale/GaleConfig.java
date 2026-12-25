package com.solarbiscuit.atmosphera.gale;

import com.solarbiscuit.atmosphera.lib.feature.AtmosModules;
import com.solarbiscuit.atmosphera.lib.options.AtmosConfig;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.options.ChangeTier;

import java.util.List;

/** {@code config/Atmosphera/gale-client.toml} and the Gale group in Video Settings > Atmosphera. */
public final class GaleConfig {
    public static AtmosConfig.FeatureSwitch waving;
    public static AtmosOption<Boolean> leaves;
    public static AtmosOption<Boolean> plants;
    public static AtmosOption<Boolean> hanging;
    public static AtmosOption<Boolean> aquatic;
    public static AtmosOption<Double> amplitude;
    public static AtmosOption<Double> speed;
    public static AtmosOption<Boolean> lodSway;
    public static AtmosOption<Double> lodSwayDistance;
    public static AtmosOption<Double> lodShimmer;
    public static AtmosOption<Integer> lodSwayRefresh;
    public static AtmosOption<Boolean> hangingSwing;
    public static AtmosOption<Double> leafFlutter;
    public static AtmosOption<Boolean> entityBendingOn;
    public static AtmosOption<Double> entityBending;
    public static AtmosOption<Boolean> shelterOn;
    public static AtmosOption<Double> shelter;
    /** 0.13.0: rooms, doors and drafts ({@code indoor.IndoorAir}), and what is left of the sway where no air gets in. */
    public static AtmosOption<Boolean> indoorAir;
    public static AtmosOption<Double> indoorSway;
    public static AtmosOption<Boolean> chainSwing;
    public static AtmosOption<Double> chainSway;
    public static AtmosOption<Boolean> banners;
    public static AtmosOption<Boolean> connectibleChains;
    public static AtmosOption<Boolean> plantBend;
    /** 0.12.0: how much of the sway a placed leaf block keeps. */
    public static AtmosOption<Double> placedLeaves;
    public static AtmosOption<Boolean> explosionWave;
    public static AtmosOption<Boolean> gustPatches;
    public static AtmosOption<Boolean> windSheen;
    public static AtmosOption<Boolean> stormTempo;
    /** 0.7.3: TOML only; applied by {@code WavingLoader} (it reclassifies the blocks, not only a remesh). */
    public static AtmosOption<List<? extends String>> blacklist;
    public static AtmosOption<Boolean> rainTiltOn;
    public static AtmosOption<Double> rainTilt;
    /** 0.8.0: TOML only; the channel and ridge speed-up of the wind ({@code wind.GaleWind}). */
    public static AtmosOption<Boolean> terrain;
    /** 0.8.0: TOML only; multiplies the rain and thunder terms of the wind. */
    public static AtmosOption<Double> stormStrength;
    /** 0.10.0: TOML only; lets the player decline the elytra wind the server announced. */
    public static AtmosOption<Boolean> elytra;

    /** 0.11.0 "Visible wind", the {@code [air]} section. */
    public static AtmosOption<Boolean> streaks;
    public static AtmosOption<Double> streakAmount;
    public static AtmosOption<Boolean> speedStreaks;
    public static AtmosOption<Boolean> spindrift;
    public static AtmosOption<Double> spindriftAmount;
    public static AtmosOption<Boolean> localGusts;
    public static AtmosOption<Double> localGustStrength;
    public static AtmosOption<Boolean> particleDrift;
    public static AtmosOption<Double> particleDriftStrength;

    /** 0.14.0 "Leaf fall", the {@code [falling_leaves]} section ({@code leaves.LeafFall}). */
    public static AtmosOption<Boolean> leafFall;
    public static AtmosOption<Double> leafFallAmount;
    public static AtmosOption<Integer> leafFallMax;
    public static AtmosOption<Integer> leafFallDistance;
    public static AtmosOption<Double> leafFallSize;
    /** TOML only. */
    public static AtmosOption<List<? extends String>> leafFallExcluded;
    public static AtmosOption<Boolean> leafFallAnyway;

    private GaleConfig() {
    }

    /**
     * 0.11.0: false while the whole mod is switched off on Atmosphera's Home page (lib 0.15.0). The library then turns
     * off every registered feature by itself; what Gale does outside them (banners, ropes, rain tilt, elytra, particles)
     * asks here. The wind itself goes on: Stratos, the water and the clouds use it.
     */
    public static boolean moduleOn() {
        return AtmosModules.enabled(Gale.MOD_ID);
    }

    static void register() {
        AtmosConfig config = AtmosConfig.create(Gale.MOD_ID, "Gale");
        config.section("waving", "Plants and leaves", "Waving foliage: blocks sway in the shared Atmosphera wind.");
        config.cost("no difference measured in the terrain pass; rooms add 4 MB of video memory and about 10 MB of memory.");
        waving = config.featureSwitch("enabled", true, "Waving foliage",
                "Master switch for every waving class below.");
        leaves = config.toggle("leaves", true, ChangeTier.REMESH, "Waving leaves",
                "Leaves sway gently as a whole.");
        placedLeaves = config.percent("placed_leaves", 0.15, 0.0, 1.0, ChangeTier.LIVE, "Placed leaves",
                "How much leaf blocks move that are not part of a grown tree: those placed by players or structures, and "
                        + "leaf piles. 100% = like the leaves of a tree, 0% = still.");
        plants = config.toggle("plants", true, ChangeTier.REMESH, "Waving plants",
                "Grass, flowers, crops and other ground plants bend from their base.");
        config.group("hanging", "Hanging blocks and chains");
        config.cost("part of the waving foliage, no difference measured.");
        hanging = config.toggle("hanging", true, ChangeTier.REMESH, "Waving hanging blocks",
                "Vines, weeping and cave vines, hanging roots and hanging lanterns swing from their top, each strand in "
                        + "its own time.");
        config.headerSwitch(hanging);
        config.group("waving", "Plants and leaves");
        aquatic = config.toggle("aquatic", true, ChangeTier.REMESH, "Waving water plants",
                "Seagrass and kelp drift slowly from their base.");
        // New keys (were amplitude / speed, where 100% meant 3.3 times today's motion), so every config starts
        // at the new middle.
        amplitude = config.percent("sway_amount", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Sway amount",
                "How far blocks move. 100% is a gentle breeze; movement is always capped at 0.2 blocks.");
        speed = config.percent("sway_speed", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Sway speed",
                "How fast blocks sway. 100% is a calm, natural pace; 0% stops the motion.");

        config.group("hanging", "Hanging blocks and chains");
        hangingSwing = config.toggle("hanging_swing", true, ChangeTier.LIVE, "Hanging swing",
                "Lanterns, chains and vines swing like hanging objects: they lag behind gusts, overshoot and settle, "
                        + "and follow the slow sway more than the quick flutter. Off: they move like ground plants.");
        config.group("waving", "Plants and leaves");
        leafFlutter = config.percent("leaf_flutter", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Leaf flutter",
                "Leaves close to you flicker a little in the light, as if turning in the wind (0% = off).");
        config.group("entities", "Players and entities");
        entityBendingOn = config.toggle("entity_bending_enabled", true, ChangeTier.LIVE, "Plants bend around you",
                "Grass and flowers bend away from players, mobs and boats moving through them (the 8 nearest within "
                        + "32 blocks).");
        entityBending = config.percent("entity_bending", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Bending amount",
                "How far plants bend away.");
        shelterOn = config.toggle("shelter_enabled", true, ChangeTier.LIVE, "Shelter from the wind",
                "Plants, leaves, hanging blocks, banners and strung chains under a roof, a canopy or an overhang sway "
                        + "less.");
        shelter = config.percent("shelter", 1.0, 0.0, 1.0, ChangeTier.LIVE, "Shelter amount",
                "How much calmer sheltered blocks are (100%: down to 35% of the sway under a roof, and to \"Sway in closed "
                        + "rooms\" inside a building).");
        indoorAir = config.toggle("indoor_air", true, ChangeTier.RECOMPILE, "Rooms keep the wind out",
                "The wind blows into a building only through open doors, windows and gaps, further on the side it comes from. "
                        + "Behind closed doors plants, vines, banners and smoke hardly move. Within 64 blocks. Off: only a "
                        + "roof calms them.");
        indoorSway = config.percent("indoor_sway", 0.08, 0.0, 0.35, ChangeTier.LIVE, "Sway in closed rooms",
                "How much is left of the sway where no wind gets in.");
        config.group("hanging", "Hanging blocks and chains");
        chainSwing = config.toggle("chain_swing", true, ChangeTier.REMESH, "Longer chains swing further",
                "Chains, vines and lanterns hanging under other hanging blocks swing further the longer the chain "
                        + "above them (up to two blocks of lever), like a pendulum.");

        // 0.7.3-0.9.x: these were TOML only; 0.10.2 shows them in their dropdown groups.
        chainSway = config.percent("chain_sway", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Chain sway",
                "How far hanging chains sway in the wind (vanilla and modded chains, e.g. Additional Lanterns). "
                        + "0% = chains hold still; lanterns under them still swing from the chain's end.");
        banners = config.toggle("banners", true, ChangeTier.LIVE, "Banners in the wind",
                "Banner flags blow downwind and flutter more as the wind rises; banners under a roof or canopy stay "
                        + "calmer (\"Shelter amount\"). "
                        + "How far follows \"Sway amount\".");
        connectibleChains = config.toggle("connectible_chains", true, ChangeTier.LIVE, "Connectible Chains swing",
                "Chains strung between fences with Connectible Chains (if installed) swing sideways in the wind, with "
                        + "everything hung on them. How far follows \"Chain sway\".");
        config.group("waving", "Plants and leaves");
        plantBend = config.toggle("plant_bend", true, ChangeTier.REMESH, "Tall plants bend from the root",
                "Tall grass, sunflowers, tall crops and sugar cane curve like a stem over up to three blocks: the base "
                        + "hardly moves and the top moves most, more the taller the plant. Kelp curves over its first two blocks.");
        explosionWave = config.toggle("explosion_wave", true, ChangeTier.LIVE, "Explosion shockwaves",
                "Explosions send a short ring outward that flattens plants and shakes leaves (scaled by \"Bending amount\").");
        gustPatches = config.toggle("gust_patches", true, ChangeTier.LIVE, "Gust patches",
                "Gusts sweep over fields and canopies in irregular patches that drift downwind and change shape. "
                        + "Off: the older, regular rolling bands.");
        windSheen = config.toggle("wind_sheen", true, ChangeTier.LIVE, "Wind sheen up close",
                "Grass, crops and leaves near you brighten and darken as gusts pass, like wind rolling over a wheat "
                        + "field. Strength: lod.lod_canopy_shimmer, \"Wind sheen\" in Video Settings (shared with distant foliage).");
        stormTempo = config.toggle("storm_tempo", true, ChangeTier.LIVE, "Storm tempo",
                "Foliage sways faster in strong wind and storms (up to 1.6 times), not only further.");
        blacklist = config.stringList("blacklist", List.of(), ChangeTier.REMESH, "Waving blacklist",
                "Blocks that never wave, whatever the tags, the built-in rules or a resource pack say (vanilla "
                        + "blocks too). Entries: a block id, id[property=value,...], namespace:* or #namespace:tag. "
                        + "Example: [\"croptopia:*\", \"minecraft:grass\", \"minecraft:tall_grass[half=upper]\", "
                        + "\"#minecraft:flowers\"].");

        // 0.11.0 "Visible wind".
        config.section("air", "Visible wind", "Visible wind: streaks in the air, local gusts, blowing snow and sand, drifting "
                + "particles.");
        streaks = config.toggle("streaks", true, ChangeTier.LIVE, "Wind streaks",
                "Thin, faint lines of wind cross open land in breezy weather and storms. Off under a shader pack and with "
                        + "Fabulous graphics.");
        streakAmount = config.percent("streak_amount", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Wind streak amount",
                "How many wind streaks there are.");
        speedStreaks = config.toggle("speed_streaks", true, ChangeTier.LIVE, "Streaks at speed",
                "Lines of air rush past you while you glide or move fast through the air (not in creative or spectator "
                        + "flight). Fades with vanilla's \"Distortion Effects\" setting.");
        localGusts = config.toggle("local_gusts", true, ChangeTier.LIVE, "Local gusts",
                "In breezy weather small gusts run over the land: grass and leaves a few blocks across sway harder and "
                        + "lean as one passes, and all foliage moves a little more.");
        localGustStrength = config.percent("local_gust_strength", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Local gust strength",
                "How hard a local gust hits the foliage.");
        spindrift = config.toggle("spindrift", true, ChangeTier.LIVE, "Blowing snow and sand",
                "Strong wind lifts snow and sand off the ground in low wisps, most of all on crests. Off under a shader pack "
                        + "and with Fabulous graphics; Stratos's sandstorms replace the sand.");
        spindriftAmount = config.percent("spindrift_amount", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Blowing snow and sand amount",
                "How many wisps there are.");
        particleDrift = config.toggle("particle_drift", true, ChangeTier.LIVE, "Particles drift",
                "Smoke, petals and other light particles drift on the wind under open sky. Smoke indoors stays put.");
        particleDriftStrength = config.percent("particle_drift_strength", 1.0, 0.0, 2.0, ChangeTier.LIVE,
                "Particle drift strength", "How fast the wind carries particles.");

        // 0.14.0 "Leaf fall".
        config.section("falling_leaves", "Falling leaves", "Leaves fall from the trees around you and drift on the wind.");
        config.cost("not measured by itself; it grows with the number of leaves (\"Most leaves at once\").");
        leafFall = config.toggle("enabled", true, ChangeTier.LIVE, "Falling leaves",
                "Leaves flutter, tumble and spiral down from trees, carried by the wind; storms tear more of them off. They come to "
                        + "rest on the ground and on water. Off while another mod for falling leaves is installed.");
        config.headerSwitch(leafFall);
        leafFallAmount = config.percent("amount", 1.0, 0.1, 3.0, ChangeTier.LIVE, "Falling leaf amount",
                "How many leaves fall. The vanilla \"Particles\" setting lowers it too.");
        leafFallMax = config.slider("max", 400, 0, 1500, 50, ChangeTier.LIVE, "Most leaves at once",
                "The most leaves in the air and on the ground together.");
        leafFallDistance = config.slider("distance", 32, 16, 64, 8, ChangeTier.LIVE, "Falling leaf distance",
                "Leaves fall within this many blocks of you.");
        leafFallSize = config.percent("size", 1.0, 0.5, 2.0, ChangeTier.LIVE, "Falling leaf size",
                "How large the leaves are.");
        leafFallExcluded = config.stringList("excluded", List.of(), ChangeTier.LIVE, "Trees without falling leaves",
                "Leaf blocks that drop nothing: block ids, or namespace:* for a whole mod. Example: [\"minecraft:mangrove_leaves\"].");
        leafFallAnyway = config.toggle("with_other_mods", false, ChangeTier.LIVE, "Beside other falling leaves",
                "Let these leaves fall even while another mod for falling leaves is installed.");

        config.section("weather", "Rain tilt","Weather: rain and snow follow the wind (works with shader packs too).");
        config.cost("none worth naming.");
        rainTiltOn = config.toggle("rain_tilt_enabled", true, ChangeTier.LIVE, "Rain follows the wind",
                "Rain and snow streaks lean with the wind: more in storms and gusts and in open land, less in "
                        + "forests and caves. Snow drifts twice as far as rain.");
        config.headerSwitch(rainTiltOn);
        rainTilt = config.percent("rain_tilt", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Rain tilt amount",
                "How far the streaks lean. 100%: about 15 degrees in steady rain on open land, up to about 35 degrees "
                        + "in thunderstorm gusts.");

        // 0.8.0 / 0.10.0: the wind itself (TOML only until 0.10.2).
        config.section("wind", "Wind", "Wind: how the shared wind field behaves.");
        terrain = config.toggle("terrain", true, ChangeTier.LIVE, "Wind follows the terrain",
                "The wind speeds up through narrow passes between hills and over crests and ridges, and eases in "
                        + "valleys and in the lee of slopes (up to 1.8 times and down to 0.6 times).");
        stormStrength = config.percent("storm_strength", 1.0, 0.5, 2.0, ChangeTier.LIVE, "Storm strength",
                "Multiplies what rain and thunder add to the wind's strength and to how often it gusts: more makes wilder storms.");
        elytra = config.toggle("elytra", true, ChangeTier.LIVE, "Wind on the elytra",
                "While gliding, the wind pushes you (headwind slows, tailwind speeds you up, crosswind drifts you), "
                        + "when the server runs it (always in singleplayer). Off: you decline it on this client.");

        config.section("lod", "Distant terrain","LODs (NeoVoxy or Distant Horizons): foliage keeps moving past the vanilla render distance (needs AtmospheraLib's LOD shading, no shader pack).");
        lodSway = config.toggle("lod_sway", true, ChangeTier.LIVE, "Sway on LODs",
                "Distant LOD foliage sways too. Close to the render distance it moves exactly like the "
                        + "blocks nearby, further out the motion turns into light rolling over canopies and fields as gusts pass. "
                        + "On Distant Horizons only that light shows: its LOD faces are merged, and moving them would open cracks.");
        lodSwayDistance = config.percent("lod_sway_distance", 2.5, 1.0, 4.0, ChangeTier.LIVE, "LOD sway distance",
                "How far LOD foliage keeps moving, as a share of the vanilla render distance (250% = 2.5 times as far).");
        lodShimmer = config.percent("lod_canopy_shimmer", 0.05, 0.0, 0.15, ChangeTier.LIVE, "Wind sheen",
                "Strength of the waves of light that gusts send over foliage: on distant LOD canopies and fields, and "
                        + "up close while \"Wind sheen up close\" is on (0% = no shading change).");
        lodSwayRefresh = config.slider("lod_sway_refresh", 30, 0, 60, 5, ChangeTier.LIVE, "LOD sway refresh",
                "NeoVoxy only: how many times a second it redraws swaying LODs while the camera stands still (0 = every "
                        + "frame). Lower saves GPU time; the far sway is slow, so 30 looks the same. Distant Horizons draws every frame.");
        config.register();
    }
}

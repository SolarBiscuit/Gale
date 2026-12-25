package com.solarbiscuit.atmosphera.gale.leaves;

import com.google.gson.JsonObject;
import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.compat.AtmosCompat;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Leaves that fall from the trees around the player (Gale 0.14.0 "Leaf fall"). A few columns a tick, picked at random round the camera, are looked up in
 * the height map; where one ends in leaves, a {@link Leaf} drops from the lowest of them, or in a storm is torn off the top. So the cost follows the number
 * of leaves asked for, not the size of the forest, and there is no mixin. Nothing falls while another mod of the kind is installed.
 */
public final class LeafFall {
    /** Leaves a tick in a full forest, calm, at 100% within 32 blocks. */
    private static final float RATE = 0.7f;
    /** Columns tried for each leaf: a few trees in the open then shed nearly as much as they would in a forest. */
    private static final int TRIES = 4;
    private static final int DEEPEST = 24;
    private static final int SPRITES = 8;
    private static final int NONE = Integer.MIN_VALUE;
    private static final String ANIMATE_TICK = "m_214162_";

    /** What falls from a block: a share of the usual number (0: nothing), a size, and the color of its texture when no biome colors it. */
    private record Kind(float share, float size, int color) {
    }

    private static final Kind NOTHING = new Kind(0f, 0f, 0);
    private static final Reference2ObjectOpenHashMap<Block, Kind> KINDS = new Reference2ObjectOpenHashMap<>();
    private static final ResourceLocation[] LEAVES = new ResourceLocation[SPRITES];

    static {
        for (int i = 0; i < SPRITES; i++) {
            LEAVES[i] = new ResourceLocation(Gale.MOD_ID, "leaf_" + i);
        }
    }

    private static final AtomicInteger ALIVE = new AtomicInteger();
    private static final WindVector WIND = new WindVector();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static AtmosFeature feature;
    private static String other;
    private static List<? extends String> excluded = List.of();
    private static float due;
    private static int live;
    private static final AtomicInteger NEAR = new AtomicInteger();
    private static int near;
    private static volatile Vec3 camera = Vec3.ZERO;

    private LeafFall() {
    }

    public static void register() {
        for (String id : new String[]{"fallingleavesforged", "fallingleaves", "fallingleavesplus", "particular"}) {
            if (AtmosCompat.isLoaded(id)) {
                other = id;
                Gale.LOGGER.info("[Atmosphera] Gale falling leaves: off, {} is installed (falling_leaves.with_other_mods turns them on beside it)", id);
                break;
            }
        }
        feature = AtmosFeature.builder(Gale.MOD_ID, "leaf_fall")
                .uses(AtmosFeature.Uses.OTHER)
                .enabledWhen(() -> GaleConfig.leafFall.get() && (other == null || GaleConfig.leafFallAnyway.get()))
                .register();
        AtmosClient.onLeaveLevel(LeafFall::forget);
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END) {
                tick(Minecraft.getInstance());
            }
        });
    }

    /** What falls from each block and its color are worked out again (resource reload, another world). */
    public static void forget() {
        KINDS.clear();
        due = 0f;
        live = 0;
        ALIVE.set(0);
    }

    /** For tests: the leaves in the air and on the ground after the last tick, those within 16 blocks, and whether they may fall. */
    public static JsonObject report() {
        JsonObject out = new JsonObject();
        out.addProperty("live", live);
        out.addProperty("near", near);
        out.addProperty("active", feature != null && feature.isActive());
        out.addProperty("other_mod", other);
        return out;
    }

    static void countAlive(double x, double y, double z) {
        ALIVE.incrementAndGet();
        if (camera.distanceToSqr(x, y, z) < 256.0) {
            NEAR.incrementAndGet();
        }
    }

    /** How much faster leaves fall in this wind: half in calm air, one at a breeze of 0.4, four times in a storm. */
    static float windRate(float strength) {
        float s = Mth.clamp(strength, 0f, 1.3f);
        return 0.5f + 3.1f * s * s;
    }

    private static void tick(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null || mc.isPaused()) {
            return;
        }
        live = ALIVE.getAndSet(0);
        near = NEAR.getAndSet(0);
        camera = mc.gameRenderer.getMainCamera().getPosition();
        if (feature == null || !feature.isActive()) {
            return;
        }
        if (GaleConfig.leafFallExcluded.get() != excluded) {
            excluded = GaleConfig.leafFallExcluded.get();
            KINDS.clear();
        }
        int max = GaleConfig.leafFallMax.get();
        float amount = GaleConfig.leafFallAmount.get().floatValue();
        ParticleStatus particles = mc.options.particles().get();
        amount *= particles == ParticleStatus.MINIMAL ? 0.1f : particles == ParticleStatus.DECREASED ? 0.35f : 1f;
        if (max <= 0 || amount <= 0f || live >= max) {
            return;
        }
        Vec3 eye = mc.gameRenderer.getMainCamera().getPosition();
        Wind.global(level, 1f, WIND);
        float strength = Float.isFinite(WIND.strength) ? WIND.strength : 0f;
        float reach = GaleConfig.leafFallDistance.get();
        due = Math.min(due + RATE * amount * windRate(strength) * (reach * reach) / 1024f, 24f);
        RandomSource random = level.random;
        for (; due >= 1f && live < max; due--) {
            for (int i = 0; i < TRIES; i++) {
                float turn = random.nextFloat() * Mth.TWO_PI;
                float far = Mth.sqrt(random.nextFloat()) * reach;
                if (drop(mc, level, random, eye, eye.x + Mth.cos(turn) * far, eye.z + Mth.sin(turn) * far, reach, strength)) {
                    break;
                }
            }
        }
    }

    /** One column: false when it does not end in leaves, so another may be tried for this leaf. */
    private static boolean drop(Minecraft mc, ClientLevel level, RandomSource random, Vec3 eye, double x, double z, float reach, float strength) {
        int bx = Mth.floor(x);
        int bz = Mth.floor(z);
        int top = GaleWind.surface(level, bx, bz);
        if (top == GaleWind.NO_SURFACE || top <= level.getMinBuildHeight()) {
            return false;
        }
        BlockState leaves = level.getBlockState(POS.set(bx, top - 1, bz));
        Kind kind = kind(leaves);
        if (kind.share <= 0f) {
            return false;
        }
        if (random.nextFloat() >= kind.share) {
            return true;
        }
        if (leaves.hasProperty(LeavesBlock.PERSISTENT) && leaves.getValue(LeavesBlock.PERSISTENT)
                && random.nextFloat() >= GaleConfig.placedLeaves.get().floatValue()) {
            return true;
        }
        float torn = Mth.clamp((strength - 0.5f) * 2f, 0f, 1f);
        double y;
        if (torn > 0f && random.nextFloat() < 0.35f * torn) {
            y = top + 0.1;
        } else {
            int low = top - 1;
            BlockState at = leaves;
            for (int i = 0; i < DEEPEST; i++) {
                BlockState below = level.getBlockState(POS.set(bx, low - 1, bz));
                if (kind(below).share <= 0f) {
                    at = below;
                    break;
                }
                low--;
            }
            if (!at.getCollisionShape(level, POS).isEmpty() || !at.getFluidState().isEmpty()) {
                return true; // no room under them: a log, the ground
            }
            y = low - 0.05;
        }
        if (eye.distanceToSqr(x, y, z) > reach * reach) {
            return true;
        }
        int tint = mc.getBlockColors().getColor(leaves, level, POS.set(bx, top - 1, bz), 0);
        if (tint == -1) {
            tint = kind.color == NONE ? FoliageColor.getDefaultColor() : kind.color;
        }
        // No two alike: a little lighter or darker, and now and then one that has begun to turn.
        float shade = 0.82f + random.nextFloat() * 0.3f;
        float dry = random.nextFloat() < 0.15f ? 0.25f + random.nextFloat() * 0.35f : 0f;
        float r = Mth.lerp(dry, (tint >> 16 & 255) / 255f, 0.72f) * shade;
        float g = Mth.lerp(dry, (tint >> 8 & 255) / 255f, 0.52f) * shade;
        float b = Mth.lerp(dry, (tint & 255) / 255f, 0.18f) * shade;
        TextureAtlasSprite sprite = sprite(mc, random.nextInt(SPRITES));
        if (sprite == null) {
            return true;
        }
        mc.particleEngine.add(new Leaf(level, x, y, z, sprite, kind.size * GaleConfig.leafFallSize.get().floatValue(),
                Math.min(1f, r), Math.min(1f, g), Math.min(1f, b), torn));
        live++;
        return true;
    }

    private static TextureAtlasSprite sprite(Minecraft mc, int i) {
        // Asked for each leaf: a sprite kept over a resource reload would point at the wrong place in the new atlas.
        return mc.getTextureManager().getTexture(TextureAtlas.LOCATION_PARTICLES) instanceof TextureAtlas atlas ? atlas.getSprite(LEAVES[i]) : null;
    }

    private static Kind kind(BlockState state) {
        if (state.isAir()) {
            return NOTHING;
        }
        Block block = state.getBlock();
        Kind kind = KINDS.get(block);
        if (kind == null) {
            kind = classify(state);
            KINDS.put(block, kind);
        }
        return kind;
    }

    private static Kind classify(BlockState state) {
        Block block = state.getBlock();
        // Cherry leaves and others that drop petals or leaves of their own keep to those.
        if (!(block instanceof LeavesBlock) && !state.is(BlockTags.LEAVES) || dropsItsOwn(block)) {
            return NOTHING;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        if (excluded.contains(id.toString()) || excluded.contains(id.getNamespace() + ":*")) {
            return NOTHING;
        }
        String path = id.getPath();
        boolean needles = needles(path);
        return new Kind(needles ? 0.3f : 1f, needles ? 0.085f : 0.14f, color(state));
    }

    /** Trees with needles, by the words of the block's name: they shed little, and small. */
    static boolean needles(String path) {
        for (String word : path.split("_")) {
            switch (word) {
                case "spruce", "pine", "fir", "larch", "cedar", "redwood", "cypress", "juniper", "yew", "hemlock", "needle", "needles" -> {
                    return true;
                }
                default -> {
                }
            }
        }
        return false;
    }

    private static boolean dropsItsOwn(Block block) {
        String name = ObfuscationReflectionHelper.remapName(cpw.mods.modlauncher.api.INameMappingService.Domain.METHOD, ANIMATE_TICK);
        for (Class<?> c = block.getClass(); c != LeavesBlock.class && c != Block.class && c != null; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod(name, BlockState.class, Level.class, BlockPos.class, RandomSource.class);
                return true;
            } catch (NoSuchMethodException e) {
                // the next class up
            } catch (LinkageError e) {
                return false;
            }
        }
        return false;
    }

    /** The average color of the block's texture, or {@link #NONE}. */
    private static int color(BlockState state) {
        try {
            var contents = Minecraft.getInstance().getBlockRenderer().getBlockModelShaper().getParticleIcon(state).contents();
            var image = contents.getOriginalImage();
            long r = 0;
            long g = 0;
            long b = 0;
            int n = 0;
            for (int y = 0; y < contents.height(); y++) {
                for (int x = 0; x < contents.width(); x++) {
                    int abgr = image.getPixelRGBA(x, y);
                    if (abgr >>> 24 >= 32) {
                        r += abgr & 255;
                        g += abgr >> 8 & 255;
                        b += abgr >> 16 & 255;
                        n++;
                    }
                }
            }
            return n == 0 ? NONE : (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
        } catch (RuntimeException e) {
            return NONE; // a mod freed the image after the upload
        }
    }
}

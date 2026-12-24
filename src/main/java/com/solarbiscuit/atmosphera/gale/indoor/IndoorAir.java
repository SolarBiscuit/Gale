package com.solarbiscuit.atmosphera.gale.indoor;

import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.AtmosGl;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lib.gpu.TerrainSamplers;
import com.solarbiscuit.atmosphera.lib.gpu.Textures;
import com.solarbiscuit.atmosphera.lib.gpu.Uploads;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.world.SectionReader;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.ChunkEvent;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL30C;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

/**
 * Gale 0.13.0 {@code gale:indoor_air}, option "Rooms keep the wind out": how much wind reaches each block of the 128 x 64 x
 * 128 blocks round the camera, and from where, so plants, vines, banners and smoke indoors stay calm behind a closed door and
 * move in the draft of an open one.
 * <p>
 * The window is 8 x 4 x 8 chunk sections, addressed toroidally by world coordinates, like Lumis's occupancy volume. Sections
 * are read into {@link AirFaces} within a time budget per frame. {@link AirFlood} then runs on a worker thread, over copies
 * only. Its result goes into the one of two layers that is not shown: both live in one RGBA8UI 3D texture (4 MB; R, G the
 * first layer's sway factor and direction, B, A the second's), a few sections are uploaded per frame, and once all are there
 * the shaders blend from one layer to the other over {@link #RAMP} seconds. Each layer keeps the window it was made for.
 * <p>
 * A new flood starts when a block that matters to air changed, the window moved, the column field learned more, or the wind
 * turned by a sixteenth. Near the edge of a layer's window, outside it, and in dimensions with a ceiling the older shelter
 * under roofs applies. Render thread, except the flood itself.
 */
public final class IndoorAir {
    private static final int NX = 8, NY = 4, NZ = 8;
    private static final int SLOTS = AirFlood.SECTIONS;
    private static final long SCAN_BUDGET_NS = 100_000L;
    private static final int UPLOADS_PER_FRAME = 16;
    /** Seconds one layer blends into the other. */
    private static final double RAMP = 0.8;
    /** Least time between two floods started only because the column field learned more. */
    private static final long LEARN_NS = 1_000_000_000L;
    /** The layer fades to the plain shelter over the last blocks of its window. */
    private static final float EDGE_XZ = 8f, EDGE_Y = 4f;
    /** One sixteenth of a turn, and how far past its middle line the wind must go to count as turned. */
    private static final double SECTOR = Math.PI / 8.0, SECTOR_SLACK = 0.08;

    private static final byte[] OPEN = new byte[4096];
    /** Sections of one kind of block share an array. */
    private static final byte[][] UNIFORM = new byte[256][];

    private static AtmosFeature feature;
    private static TerrainSamplers.Sampler sampler;
    private static boolean running;
    private static ClientLevel runningLevel;
    private static int texture;
    private static ByteBuffer upload;

    // ---- the window: what the blocks are ----
    /** Per slot the section it holds, and its faces ({@code y << 8 | z << 4 | x}), never written once stored. */
    private static final long[] SLOT_KEY = new long[SLOTS];
    private static final byte[][] FACES = new byte[SLOTS][];
    private static int wx0, wy0, wz0;
    private static long windowFor = Long.MIN_VALUE;
    private static final LongLinkedOpenHashSet QUEUE = new LongLinkedOpenHashSet(512);
    private static final SectionReader READER = new SectionReader();
    private static final Collect COLLECT = new Collect();

    // ---- the two layers ----
    private static final byte[][] LAYER = new byte[2][];
    /** Per layer the lowest block of the window it was made for. */
    private static final int[][] LAYER_MIN = new int[2][3];
    private static final boolean[] LAYER_READY = new boolean[2];
    /** The layer shown, or blended away from while a ramp runs. */
    private static int front;
    /** 0: the front layer alone, 1: the other one alone. */
    private static double blend;
    private static long rampStart;

    // ---- the flood ----
    private static final int IDLE = 0, FLOODING = 1, UPLOADING = 2, RAMPING = 3;
    private static int phase;
    private static boolean stale;
    private static long lastFlood;
    private static long learned;
    private static int sector;
    private static boolean sectorSet;
    private static float floodIndoor = -1f;
    private static final boolean[] TO_UPLOAD = new boolean[SLOTS];
    private static int uploadsLeft;
    private static final WindVector WIND = new WindVector();
    private static ThreadPoolExecutor worker;
    private static AirFlood flood;
    /** The flood under way; one of a level that was left finishes unseen. */
    private static Job job;
    private static boolean broken;
    private static int floods;
    private static long floodNs, slowestNs;

    /** One flood: everything the worker reads. */
    private static final class Job implements Runnable {
        final byte[][] sections;
        final int[] min;
        final float windX, windZ, indoor;
        final AirFlood flood;
        final byte[] layer;
        boolean failed;
        long took;
        /** Written last, so the render thread sees the rest once it sees this. */
        volatile boolean done;

        Job(byte[][] sections, int[] min, float windX, float windZ, float indoor, AirFlood flood, byte[] layer) {
            this.sections = sections;
            this.min = min;
            this.windX = windX;
            this.windZ = windZ;
            this.indoor = indoor;
            this.flood = flood;
            this.layer = layer;
        }

        @Override
        public void run() {
            long start = System.nanoTime();
            try {
                for (int sz = 0; sz < NZ; sz++) {
                    for (int sy = 0; sy < NY; sy++) {
                        for (int sx = 0; sx < NX; sx++) {
                            byte[] section = sections[slotOf((min[0] >> 4) + sx, (min[1] >> 4) + sy, (min[2] >> 4) + sz)];
                            for (int y = 0; y < 16; y++) {
                                for (int z = 0; z < 16; z++) {
                                    System.arraycopy(section, y << 8 | z << 4, flood.faces,
                                            (sy << 4 | y) << 14 | (sz << 4 | z) << 7 | sx << 4, 16);
                                }
                            }
                        }
                    }
                }
                flood.run(windX, windZ, indoor, min[0], min[1], min[2], layer);
            } catch (RuntimeException e) {
                failed = true;
                Gale.LOGGER.error("Indoor air failed and is off until the next start", e);
            }
            took = System.nanoTime() - start;
            done = true;
        }
    }

    private IndoorAir() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Gale.MOD_ID, "indoor_air")
                .provides(Capability.WORLD_DATA)
                .uses(AtmosFeature.Uses.TERRAIN_SHADER)
                .switchedBy(GaleConfig.waving)
                .enabledWhen(() -> GaleConfig.waving.enabled().get() && GaleConfig.shelterOn.get() && GaleConfig.indoorAir.get()
                        && (GaleConfig.leaves.get() || GaleConfig.plants.get() || GaleConfig.hanging.get()))
                .register();
        sampler = TerrainSamplers.request(feature, "gale_AirTex", GL12C.GL_TEXTURE_3D, TerrainSamplers.Stage.VERTEX, 10,
                () -> texture);
        for (int i = 0; i < 2; i++) {
            int n = i;
            FrameUniforms.vec4(feature, "gale_Air" + i, "indoor air layer " + i + ": xyz lowest block of its window relative to "
                    + "the camera, w its share (0..1)", out -> writeLayer(n, out));
        }
        // Order -50: after the lib's column field (-100), before Gale's own declarations (0), which call gale_air.
        ShaderSnippets.register(feature, ShaderHook.VERT_DECL, ShaderSnippets.PASS_ALL, -50, GLSL);
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        Arrays.fill(FACES, OPEN);
        MinecraftForge.EVENT_BUS.addListener((ChunkEvent.Load e) -> {
            if (running && e.getLevel() == runningLevel && e.getChunk() instanceof LevelChunk chunk) {
                queueChunk(chunk.getPos().x, chunk.getPos().z);
            }
        });
    }

    private static final String GLSL = """
            #ifndef GALE_AIR
            #define GALE_AIR
            uniform usampler3D gale_AirTex;
            // Where the last gale_air found the air coming from, as a turn (cos, sin) of the wind.
            vec2 gale_AirTurn = vec2(1.0, 0.0);
            // How much a layer has to say at a position relative to its window: 0 outside, 1 from 8 blocks (4 up or down) in.
            float gale_airShare(vec4 galeLayer, vec3 galeRel) {
                vec3 galeP = galeRel - galeLayer.xyz;
                vec3 galeE = min(galeP, vec3(128.0, 64.0, 128.0) - galeP) * vec3(0.125, 0.25, 0.125);
                return galeLayer.w * clamp(min(min(galeE.x, galeE.z), galeE.y), 0.0, 1.0);
            }
            vec2 gale_airFlow(uint galeF) {
                return galeF == 0u ? atmos_Wind.xy : (vec2(float(galeF & 15u), float(galeF >> 4u)) - 8.0) * (1.0 / 7.0);
            }
            #endif
            """;

    /**
     * {@code gale_air}, which the waving code calls through {@code gale_shelterAt}; declared after {@code gale_shelter}
     * ({@code WavingFeatures.DECL}).
     */
    public static final String GLSL_READ = """
            #ifdef GALE_AIR
            // The sway left at a cell, and the way the air moves there. galeCell is the vertex's block (atmos_worldPos space).
            float gale_air(vec3 galeRel, vec3 galeCell) {
                gale_AirTurn = vec2(1.0, 0.0);
                float galeA = gale_airShare(gale_Air0, galeRel);
                float galeB = gale_airShare(gale_Air1, galeRel);
                float galeRest = 1.0 - galeA - galeB;
                float galeSway = galeRest > 0.001 ? galeRest * gale_shelter(galeRel) : 0.0;
                if (galeA + galeB <= 0.0) return galeSway;
                uvec4 galeT = texelFetch(gale_AirTex, ivec3(galeCell) & ivec3(127, 63, 127), 0);
                vec2 galeV = vec2(float(galeT.r), float(galeT.b)) * (1.0 / 255.0);
                galeSway += dot(vec2(galeA, galeB), 1.0 - gale_Contact.y * (1.0 - galeV));
                if (galeT.g + galeT.a != 0u) {
                    vec2 galeF = galeRest * atmos_Wind.xy + galeA * gale_airFlow(galeT.g) + galeB * gale_airFlow(galeT.a);
                    float galeL = dot(galeF, galeF);
                    if (galeL > 0.01) {
                        galeF *= inversesqrt(galeL);
                        gale_AirTurn = vec2(dot(atmos_Wind.xy, galeF), atmos_Wind.x * galeF.y - atmos_Wind.y * galeF.x);
                    }
                }
                return galeSway;
            }
            #endif
            """;

    private static void writeLayer(int layer, float[] out) {
        if (!running || !LAYER_READY[layer]) {
            return;
        }
        double share = layer == front ? 1.0 - blend : blend;
        Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        out[0] = (float) (LAYER_MIN[layer][0] - camera.x);
        out[1] = (float) (LAYER_MIN[layer][1] - camera.y);
        out[2] = (float) (LAYER_MIN[layer][2] - camera.z);
        out[3] = (float) share;
    }

    // ---- readers on the CPU ----

    /** Where {@link #read} leaves its answer: the sway factor (before "Shelter amount"), its share, and the air's direction. */
    public static float outFactor, outShare, outDirX, outDirZ;

    /**
     * How much wind reaches a position, into {@link #outFactor}, for the part {@link #outShare} (below 1 near the window's edge).
     * {@link #outDirX} and {@link #outDirZ} are the direction, or 0, 0 for "as the wind blows".
     *
     * @return false when nothing is known there
     */
    public static boolean read(double x, double y, double z) {
        if (!running) {
            return false;
        }
        int bx = Mth.floor(x);
        int by = Mth.floor(y);
        int bz = Mth.floor(z);
        int at = ((by & 63) << 14 | (bz & 127) << 7 | bx & 127) * AirFlood.CELL_BYTES;
        float factor = 0f;
        float share = 0f;
        float dirX = 0f;
        float dirZ = 0f;
        for (int i = 0; i < 2; i++) {
            float s = share(i, x, y, z);
            if (s <= 0f) {
                continue;
            }
            share += s;
            factor += s * (LAYER[i][at] & 255) / 255f;
            int flow = LAYER[i][at + 1] & 255;
            if (flow != 0) {
                dirX += s * AirFlood.unpackX(flow);
                dirZ += s * AirFlood.unpackZ(flow);
            }
        }
        if (share <= 0f) {
            return false;
        }
        outShare = Math.min(1f, share);
        outFactor = factor / share;
        float length = (float) Math.sqrt(dirX * dirX + dirZ * dirZ);
        outDirX = length > 0.1f ? dirX / length : 0f;
        outDirZ = length > 0.1f ? dirZ / length : 0f;
        return true;
    }

    private static float share(int layer, double x, double y, double z) {
        float s = (float) (layer == front ? 1.0 - blend : blend);
        if (!LAYER_READY[layer] || s <= 0f) {
            return 0f;
        }
        int[] min = LAYER_MIN[layer];
        double px = x - min[0];
        double py = y - min[1];
        double pz = z - min[2];
        double edge = Math.min(Math.min(Math.min(px, AirFlood.SX - px), Math.min(pz, AirFlood.SZ - pz)) / EDGE_XZ,
                Math.min(py, AirFlood.SY - py) / EDGE_Y);
        return s * (float) Mth.clamp(edge, 0.0, 1.0);
    }

    // ---- each frame ----

    /**
     * Once per frame, after the column field was asked for (it gives the height the wind reaches down to).
     *
     * @param waving whether any block sways (nothing else needs the air alone)
     */
    public static void update(Minecraft mc, boolean waving) {
        ClientLevel level = mc.level;
        boolean want = waving && level != null && !broken && feature.isActive() && sampler.unit() >= 0 && GaleConfig.shelter.get() > 0.0
                && !AtmosClient.stopped() && !AtmosClient.leaving(level) && !level.dimensionType().hasCeiling()
                && ColumnField.ready();
        if (!want || level != runningLevel) {
            if (running) {
                release();
            }
            if (!want) {
                return;
            }
        }
        if (!running) {
            start(level);
        }
        BlockPos at = mc.gameRenderer.getMainCamera().getBlockPosition();
        long here = SectionPos.asLong(at.getX() >> 4, at.getY() >> 4, at.getZ() >> 4);
        if (here != windowFor) {
            windowFor = here;
            // Two sections below the camera's and one above: one looks down on houses more than up.
            moveWindow((at.getX() >> 4) - NX / 2, (at.getY() >> 4) - 2, (at.getZ() >> 4) - NZ / 2);
        }
        if (!QUEUE.isEmpty()) {
            scan(level);
        }
        long now = System.nanoTime();
        switch (phase) {
            case FLOODING -> finishFlood();
            case UPLOADING -> uploadSome(now);
            case RAMPING -> {
                blend = Math.min(1.0, (now - rampStart) * 1e-9 / RAMP);
                if (blend >= 1.0) {
                    front ^= 1;
                    blend = 0.0;
                    phase = IDLE;
                }
            }
            default -> {
                if (QUEUE.isEmpty()) {
                    maybeFlood(level, now);
                }
            }
        }
    }

    private static void start(ClientLevel level) {
        for (int i = 0; i < 2; i++) {
            LAYER[i] = new byte[AirFlood.CELLS * AirFlood.CELL_BYTES];
        }
        flood = new AirFlood();
        texture = Textures.create3D("Gale indoor air", AirFlood.SX, AirFlood.SY, AirFlood.SZ, GL30C.GL_RGBA8UI,
                GL30C.GL_RGBA_INTEGER, GL11C.GL_UNSIGNED_BYTE, GL11C.GL_NEAREST, GL12C.GL_CLAMP_TO_EDGE);
        upload = NativeMemory.alloc(16 * 16 * 16 * 4).order(ByteOrder.nativeOrder());
        runningLevel = level;
        running = true;
        phase = IDLE;
        front = 0;
        blend = 0.0;
        stale = true;
        sectorSet = false;
        lastFlood = System.nanoTime() - LEARN_NS;
        learned = -1L;
        floods = 0;
        floodNs = slowestNs = 0L;
        AirFaces.reset();
    }

    /** The client left a level, or the feature went off: nothing is kept. A flood still running writes into arrays let go here. */
    public static void release() {
        if (!running) {
            return;
        }
        running = false;
        runningLevel = null;
        job = null;
        if (texture != 0 && !AtmosClient.stopped()) {
            GpuResources.deleteTexture(texture);
        }
        texture = 0;
        if (upload != null) {
            NativeMemory.free(upload);
            upload = null;
        }
        LAYER[0] = LAYER[1] = null;
        LAYER_READY[0] = LAYER_READY[1] = false;
        flood = null;
        QUEUE.clear();
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        Arrays.fill(FACES, OPEN);
        windowFor = Long.MIN_VALUE;
        if (worker != null) {
            worker.shutdown();
            worker = null;
        }
        if (floods > 0) {
            Gale.LOGGER.info("Indoor air off: {}", describe());
        }
    }

    /** Floods so far and their time on the worker thread. */
    public static String describe() {
        return floods == 0 ? "no flood yet" : String.format(java.util.Locale.ROOT, "%d floods, %.1f ms on average, %.1f ms at most",
                floods, floodNs / 1e6 / floods, slowestNs / 1e6);
    }

    // ---- the blocks ----

    private static int slotOf(int sx, int sy, int sz) {
        return sx & NX - 1 | (sy & NY - 1) << 3 | (sz & NZ - 1) << 5;
    }

    private static void moveWindow(int x0, int y0, int z0) {
        wx0 = x0;
        wy0 = y0;
        wz0 = z0;
        stale = true;
        for (int z = z0; z < z0 + NZ; z++) {
            for (int y = y0; y < y0 + NY; y++) {
                for (int x = x0; x < x0 + NX; x++) {
                    int slot = slotOf(x, y, z);
                    long key = SectionPos.asLong(x, y, z);
                    if (SLOT_KEY[slot] != key) {
                        SLOT_KEY[slot] = key;
                        FACES[slot] = OPEN;
                        QUEUE.add(key);
                    }
                }
            }
        }
    }

    private static void queueChunk(int chunkX, int chunkZ) {
        if (chunkX < wx0 || chunkX >= wx0 + NX || chunkZ < wz0 || chunkZ >= wz0 + NZ || windowFor == Long.MIN_VALUE) {
            return;
        }
        for (int y = wy0; y < wy0 + NY; y++) {
            QUEUE.add(SectionPos.asLong(chunkX, y, chunkZ));
        }
    }

    /** A block changed: its section is read again when air passes the new block differently. */
    public static void onBlockChanged(BlockPos pos, BlockState before, BlockState after) {
        if (!running || AirFaces.of(before) == AirFaces.of(after)) {
            return;
        }
        int sx = pos.getX() >> 4;
        int sy = pos.getY() >> 4;
        int sz = pos.getZ() >> 4;
        long key = SectionPos.asLong(sx, sy, sz);
        if (SLOT_KEY[slotOf(sx, sy, sz)] == key) {
            QUEUE.add(key);
        }
    }

    private static void scan(ClientLevel level) {
        long start = System.nanoTime();
        do {
            long key = QUEUE.removeFirstLong();
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            int slot = slotOf(sx, sy, sz);
            if (SLOT_KEY[slot] != key) {
                continue;
            }
            LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, false);
            if (chunk == null) {
                // Not loaded: open until its chunk arrives (queueChunk).
                continue;
            }
            int index = chunk.getSectionIndexFromSectionY(sy);
            byte[] faces = index >= 0 && index < chunk.getSectionsCount() ? read(chunk.getSection(index)) : OPEN;
            if (!Arrays.equals(FACES[slot], faces)) {
                FACES[slot] = faces;
                stale = true;
            }
        } while (!QUEUE.isEmpty() && System.nanoTime() - start < SCAN_BUDGET_NS);
    }

    private static byte[] read(LevelChunkSection section) {
        if (section.hasOnlyAir()) {
            return OPEN;
        }
        if (!READER.bind(section)) {
            byte[] out = new byte[4096];
            for (int i = 0; i < 4096; i++) {
                out[i] = (byte) AirFaces.of(section.getBlockState(i & 15, i >> 8, i >> 4 & 15));
            }
            return out;
        }
        int size = READER.paletteSize();
        if (size > 4096) {
            // The global palette: its ids are every block state's.
            COLLECT.byId = null;
        } else {
            if (COLLECT.byId == null || COLLECT.byId.length < size) {
                COLLECT.byId = new byte[Math.max(64, size)];
            }
            boolean one = true;
            for (int id = 0; id < size; id++) {
                COLLECT.byId[id] = (byte) AirFaces.of(READER.valueFor(id));
                one &= COLLECT.byId[id] == COLLECT.byId[0];
            }
            if (one && size > 0) {
                return uniform(COLLECT.byId[0]);
            }
        }
        COLLECT.out = new byte[4096];
        COLLECT.index = 0;
        READER.forEachId(COLLECT);
        byte[] out = COLLECT.out;
        COLLECT.out = null;
        return out;
    }

    private static byte[] uniform(byte faces) {
        if (faces == 0) {
            return OPEN;
        }
        byte[] all = UNIFORM[faces & 255];
        if (all == null) {
            all = UNIFORM[faces & 255] = new byte[4096];
            Arrays.fill(all, faces);
        }
        return all;
    }

    /** Palette ids in storage order, {@code y << 8 | z << 4 | x}. */
    private static final class Collect implements IntConsumer {
        byte[] byId;
        byte[] out;
        int index;

        @Override
        public void accept(int id) {
            out[index++] = byId != null ? byId[id] : (byte) AirFaces.of(READER.valueFor(id));
        }
    }

    // ---- the flood ----

    private static void maybeFlood(ClientLevel level, long now) {
        Wind.global(level, 1f, WIND);
        double turns = Math.atan2(WIND.dirZ, WIND.dirX) / SECTOR;
        double off = turns - sector;
        off -= 16.0 * Math.rint(off / 16.0);
        if (!sectorSet || Math.abs(off) > 0.5 + SECTOR_SLACK) {
            sectorSet = true;
            sector = (int) Math.rint(turns) & 15;
            stale = true;
        }
        float indoor = GaleConfig.indoorSway.get().floatValue();
        if (indoor != floodIndoor) {
            floodIndoor = indoor;
            stale = true;
        }
        long uploads = ColumnField.uploadCount();
        if (!stale && (uploads == learned || now - lastFlood < LEARN_NS)) {
            return;
        }
        stale = false;
        learned = uploads;
        lastFlood = now;
        int target = LAYER_READY[front] ? front ^ 1 : front;
        int[] min = LAYER_MIN[target];
        min[0] = wx0 << 4;
        min[1] = wy0 << 4;
        min[2] = wz0 << 4;
        float[] tops = flood.tops;
        for (int z = 0; z < AirFlood.SZ; z++) {
            for (int x = 0; x < AirFlood.SX; x++) {
                float top = ColumnField.windTop(min[0] + x, min[2] + z);
                tops[z << 7 | x] = top < -1e8f ? AirFlood.UNKNOWN : top - min[1];
            }
        }
        double angle = sector * SECTOR;
        if (worker == null) {
            worker = new ThreadPoolExecutor(1, 1, 10L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(r, "gale-air");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
            worker.allowCoreThreadTimeOut(true);
        }
        phase = FLOODING;
        job = new Job(FACES.clone(), min.clone(), (float) Math.cos(angle), (float) Math.sin(angle), indoor,
                flood, LAYER[target]);
        worker.execute(job);
    }

    private static void finishFlood() {
        if (!job.done) {
            return;
        }
        if (job.failed) {
            broken = true;
            release();
            return;
        }
        floods++;
        floodNs += job.took;
        slowestNs = Math.max(slowestNs, job.took);
        int target = LAYER_READY[front] ? front ^ 1 : front;
        boolean all = !LAYER_READY[target];
        uploadsLeft = 0;
        for (int i = 0; i < SLOTS; i++) {
            TO_UPLOAD[i] = all || flood.changed[i];
            if (TO_UPLOAD[i]) {
                uploadsLeft++;
            }
        }
        phase = UPLOADING;
    }

    private static void uploadSome(long now) {
        if (uploadsLeft > 0) {
            Uploads.begin(4);
            try {
                int budget = UPLOADS_PER_FRAME;
                for (int i = 0; i < SLOTS && budget > 0; i++) {
                    if (TO_UPLOAD[i]) {
                        TO_UPLOAD[i] = false;
                        uploadsLeft--;
                        budget--;
                        uploadSection((i & 7) << 4, (i >> 3 & 3) << 4, (i >> 5) << 4);
                    }
                }
            } finally {
                Uploads.end();
            }
        }
        if (uploadsLeft > 0) {
            return;
        }
        if (!LAYER_READY[front]) {
            // The first result: nothing to blend from, so it fades in from the plain shelter.
            LAYER_READY[front] = true;
            front ^= 1;
        } else {
            LAYER_READY[front ^ 1] = true;
        }
        phase = RAMPING;
        blend = 0.0;
        rampStart = now;
    }

    private static void uploadSection(int x0, int y0, int z0) {
        byte[] a = LAYER[0];
        byte[] b = LAYER[1];
        upload.clear();
        for (int z = z0; z < z0 + 16; z++) {
            for (int y = y0; y < y0 + 16; y++) {
                int at = (y << 14 | z << 7 | x0) * AirFlood.CELL_BYTES;
                for (int x = 0; x < 16; x++, at += 2) {
                    upload.put(a[at]).put(a[at + 1]).put(b[at]).put(b[at + 1]);
                }
            }
        }
        upload.flip();
        AtmosGl.texSubImage3D(15, texture, x0, y0, z0, 16, 16, 16, GL30C.GL_RGBA_INTEGER, GL11C.GL_UNSIGNED_BYTE, upload);
    }
}

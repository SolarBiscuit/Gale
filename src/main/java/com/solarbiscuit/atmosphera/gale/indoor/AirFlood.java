package com.solarbiscuit.atmosphera.gale.indoor;

import java.util.Arrays;

/**
 * Gale 0.13.0: how far the wind blows into closed spaces. Pure (no Minecraft types), so it can be tested alone; one instance
 * holds its work arrays and is used by one thread at a time.
 * <p>
 * Air starts outdoors, in every cell at or above the height the wind reaches down to in its column, and spreads from cell to
 * cell where neither block closes the face between them ({@link AirFaces}). A step with the wind costs little, across it more
 * and against it most, so an open door on the windward side blows about 20 blocks into a room, one in a side wall about 7 and
 * one on the lee side about 3. A cell's sway factor falls with its cost; a cell no air reaches gets the indoor factor, or the
 * old 35% deep in a natural cave. Each reached cell also gets the direction the air comes in.
 * <p>
 * Closed cells take the value of the cell above them, else below, else the calmest beside them: a plant's foot stands on one.
 */
public final class AirFlood {
    public static final int SX = 128, SY = 64, SZ = 128;
    public static final int CELLS = SX * SY * SZ;
    /** Chunk sections in the window, and bytes per cell of a layer (sway factor, direction). */
    public static final int SECTIONS = 8 * 4 * 8, CELL_BYTES = 2;
    /** The factor of an outdoor cell. */
    public static final int OUTDOORS = 255;
    /** {@link #run}'s height for a column that is not known: outdoors all the way down. */
    public static final float UNKNOWN = -1e9f;

    /** Air is spent at this cost. */
    static final int LIMIT = 240;
    private static final int WITH = 12, ACROSS = 34, AGAINST = 80, VERTICAL = 30, LEAVES = 60;
    private static final int UNREACHED = 255;
    /** Sway deep in a natural cave: what a roof left of it before 0.13.0. */
    private static final float CAVE = 0.35f;
    private static final int CAVE_DEPTH = 16;
    /** Share of the step in a cell's direction; the rest is the direction of the cell the air came from. */
    private static final float TURN = 0.35f;

    private static final int[] STEP = {-1, 1, -(SX * SZ), SX * SZ, -SX, SX};
    private static final int[] STEP_X = {-1, 1, 0, 0, 0, 0};
    private static final int[] STEP_Z = {0, 0, 0, 0, -1, 1};

    /** Input: {@link AirFaces} per cell, {@code y << 14 | z << 7 | x} in window coordinates. */
    public final byte[] faces = new byte[CELLS];
    /** Input: per column {@code z << 7 | x}, the height the wind reaches down to, above the window's floor. */
    public final float[] tops = new float[SX * SZ];
    /** Output: the sections whose part of the layer changed, {@code sx | sy << 3 | sz << 5} in texel coordinates. */
    public final boolean[] changed = new boolean[SECTIONS];

    private final byte[] cost = new byte[CELLS];
    private final byte[] flow = new byte[CELLS];
    private final byte[] value = new byte[CELLS];
    private final int[] floor = new int[SX * SZ];
    private final boolean[] naturalAbove = new boolean[SX * SZ];
    private final int[][] bucket = new int[LIMIT][];
    private final int[] bucketSize = new int[LIMIT];
    private final int[] stepCost = new int[6];

    /**
     * Fills a layer.
     *
     * @param windX  the wind's direction (unit length)
     * @param indoor sway factor of a cell no air reaches
     * @param minX   the window's lowest block (a multiple of 16; likewise y and z)
     * @param layer  {@link #CELL_BYTES} per cell at {@code (y & 63) << 14 | (z & 127) << 7 | (x & 127)}, x, y, z in the
     *               world; {@link #changed} is set by comparing with what it held
     */
    public void run(float windX, float windZ, float indoor, int minX, int minY, int minZ, byte[] layer) {
        steps(windX, windZ);
        Arrays.fill(cost, (byte) UNREACHED);
        Arrays.fill(bucketSize, 0);
        for (int i = 0; i < floor.length; i++) {
            float top = tops[i];
            floor[i] = top <= 0f ? 0 : top >= SY ? SY : (int) Math.ceil(top - 1e-3f);
        }
        seed(windX, windZ);
        spread();
        values(indoor);
        write(minX, minY, minZ, layer);
    }

    private void steps(float windX, float windZ) {
        for (int d = 0; d < 6; d++) {
            if (d == 2 || d == 3) {
                stepCost[d] = VERTICAL;
                continue;
            }
            float along = STEP_X[d] * windX + STEP_Z[d] * windZ;
            // Full tail wind from 40 degrees off the axis on, so a wind at 45 degrees still enters by a door.
            stepCost[d] = Math.round(along >= 0f ? ACROSS + (WITH - ACROSS) * Math.min(1f, along * 1.3f)
                    : ACROSS - (AGAINST - ACROSS) * along);
        }
    }

    /** The first step in from every outdoor cell beside one that is not. */
    private void seed(float windX, float windZ) {
        int wind = pack(windX, windZ);
        for (int z = 0; z < SZ; z++) {
            for (int x = 0; x < SX; x++) {
                int column = z << 7 | x;
                int low = floor[column];
                if (low >= SY) {
                    continue;
                }
                if (low > 0) {
                    relax(low << 14 | column, 2, 0, wind);
                }
                if (x > 0) {
                    seedSide(column, low, floor[column - 1], 0, wind);
                }
                if (x < SX - 1) {
                    seedSide(column, low, floor[column + 1], 1, wind);
                }
                if (z > 0) {
                    seedSide(column, low, floor[column - SX], 4, wind);
                }
                if (z < SZ - 1) {
                    seedSide(column, low, floor[column + SX], 5, wind);
                }
            }
        }
    }

    private void seedSide(int column, int low, int other, int d, int wind) {
        for (int y = low; y < other; y++) {
            relax(y << 14 | column, d, 0, wind);
        }
    }

    /** Dijkstra with one bucket per cost: the costs are small whole numbers. */
    private void spread() {
        for (int c = 0; c < LIMIT; c++) {
            // The bucket cannot grow while it is read: every step costs something.
            int[] cells = bucket[c];
            for (int i = 0, n = bucketSize[c]; i < n; i++) {
                int cell = cells[i];
                if ((cost[cell] & 255) != c) {
                    continue;
                }
                int x = cell & 127;
                int z = cell >> 7 & 127;
                int y = cell >> 14;
                int from = flow[cell];
                if (x > 0) {
                    relax(cell, 0, c, from);
                }
                if (x < SX - 1) {
                    relax(cell, 1, c, from);
                }
                if (y > 0) {
                    relax(cell, 2, c, from);
                }
                if (y < SY - 1) {
                    relax(cell, 3, c, from);
                }
                if (z > 0) {
                    relax(cell, 4, c, from);
                }
                if (z < SZ - 1) {
                    relax(cell, 5, c, from);
                }
            }
        }
    }

    private void relax(int from, int d, int spent, int direction) {
        int to = from + STEP[d];
        int there = faces[to];
        if ((faces[from] >> d & 1) != 0 || (there >> (d ^ 1) & 1) != 0 || (to >> 14) >= floor[to & 0x3FFF]) {
            return;
        }
        int c = spent + stepCost[d] + ((there & AirFaces.SLOW) != 0 ? LEAVES : 0);
        if (c >= LIMIT || c >= (cost[to] & 255)) {
            return;
        }
        cost[to] = (byte) c;
        flow[to] = (byte) (d == 2 || d == 3 ? direction : pack(
                unpackX(direction) * (1f - TURN) + STEP_X[d] * TURN, unpackZ(direction) * (1f - TURN) + STEP_Z[d] * TURN));
        int[] cells = bucket[c];
        int n = bucketSize[c];
        if (cells == null || n == cells.length) {
            cells = bucket[c] = cells == null ? new int[256] : Arrays.copyOf(cells, n * 2);
        }
        cells[n] = to;
        bucketSize[c] = n + 1;
    }

    /** The sway factor of every open cell, from the top down (a cave needs its ceiling). */
    private void values(float indoor) {
        Arrays.fill(naturalAbove, true);
        int calm = factor(indoor);
        int cave = Math.max(calm, factor(CAVE));
        int[] byCost = new int[LIMIT];
        for (int c = 0; c < LIMIT; c++) {
            float left = 1f - (float) c / LIMIT;
            byCost[c] = factor(indoor + (1f - indoor) * left * left * (3f - 2f * left));
        }
        for (int y = SY - 1; y >= 0; y--) {
            for (int column = 0; column < SX * SZ; column++) {
                int cell = y << 14 | column;
                int here = faces[cell];
                if ((here & (AirFaces.UP | AirFaces.DOWN)) != 0) {
                    naturalAbove[column] = (here & AirFaces.NATURAL) != 0;
                }
                if (y >= floor[column]) {
                    value[cell] = (byte) OUTDOORS;
                    flow[cell] = 0;
                    continue;
                }
                int c = cost[cell] & 255;
                int v;
                if (c == UNREACHED) {
                    v = calm;
                    flow[cell] = 0;
                } else {
                    v = byCost[c];
                }
                if (v < cave && naturalAbove[column] && tops[column] - y > CAVE_DEPTH) {
                    v = cave;
                }
                value[cell] = (byte) v;
            }
        }
    }

    private void write(int minX, int minY, int minZ, byte[] layer) {
        Arrays.fill(changed, false);
        for (int y = 0; y < SY; y++) {
            int ty = y + minY & SY - 1;
            for (int z = 0; z < SZ; z++) {
                int tz = z + minZ & SZ - 1;
                for (int x = 0; x < SX; x++) {
                    int cell = y << 14 | z << 7 | x;
                    int source = (faces[cell] & AirFaces.SOLID) == AirFaces.SOLID ? neighbor(cell, x, y, z) : cell;
                    byte v = source < 0 ? (byte) OUTDOORS : value[source];
                    byte f = source < 0 ? 0 : flow[source];
                    int tx = x + minX & SX - 1;
                    int out = (ty << 14 | tz << 7 | tx) * CELL_BYTES;
                    if (layer[out] != v || layer[out + 1] != f) {
                        layer[out] = v;
                        layer[out + 1] = f;
                        changed[tx >> 4 | ty >> 4 << 3 | tz >> 4 << 5] = true;
                    }
                }
            }
        }
    }

    /** The open cell a closed one takes its value from, or -1. */
    private int neighbor(int cell, int x, int y, int z) {
        if (y < SY - 1 && open(cell + STEP[3])) {
            return cell + STEP[3];
        }
        if (y > 0 && open(cell + STEP[2])) {
            return cell + STEP[2];
        }
        int best = -1;
        if (x > 0) {
            best = calmer(best, cell - 1);
        }
        if (x < SX - 1) {
            best = calmer(best, cell + 1);
        }
        if (z > 0) {
            best = calmer(best, cell - SX);
        }
        if (z < SZ - 1) {
            best = calmer(best, cell + SX);
        }
        return best;
    }

    private int calmer(int best, int cell) {
        return open(cell) && (best < 0 || (value[cell] & 255) < (value[best] & 255)) ? cell : best;
    }

    private boolean open(int cell) {
        return (faces[cell] & AirFaces.SOLID) != AirFaces.SOLID;
    }

    /** A factor below 1 as a byte: 1 to 254, so {@link #OUTDOORS} is only ever outdoors. */
    static int factor(float f) {
        return Math.max(1, Math.min(254, Math.round(f * 255f)));
    }

    /** A direction as two numbers of 4 bits, 1 to 15 for -1 to 1; 0 is kept for "as the wind blows". */
    public static int pack(float x, float z) {
        float length = (float) Math.sqrt(x * x + z * z);
        if (length < 1e-3f) {
            return 0;
        }
        return 8 + Math.round(7f * x / length) | 8 + Math.round(7f * z / length) << 4;
    }

    public static float unpackX(int packed) {
        return ((packed & 15) - 8) / 7f;
    }

    public static float unpackZ(int packed) {
        return ((packed >> 4 & 15) - 8) / 7f;
    }
}
